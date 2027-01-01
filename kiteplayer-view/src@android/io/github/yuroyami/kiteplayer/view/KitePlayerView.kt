package io.github.yuroyami.kiteplayer.view

import kotlin.time.Duration
import android.app.PictureInPictureParams
import kotlin.time.Duration.Companion.milliseconds
import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import io.github.yuroyami.kiteplayer.DisplayRateMatch
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kitecanvas.surface.KiteSurfaceView
import io.github.yuroyami.kitecanvas.surface.SurfaceClient
import io.github.yuroyami.kitecanvas.surface.SurfaceKind
import io.github.yuroyami.kitecanvas.surface.SurfaceSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/**
 * A reusable Android player view for layouts, programmatic UI, and Compose `AndroidView` interop.
 *
 * This artifact owns only Android view lifecycle and layout. A view with no [rendererFactory] of its
 * own uses [PlayerViewDefaults.rendererFactory], which `KitePlayer(config)` sets when it builds a
 * player on the FFmpeg backend, so `view.player = player` is the whole setup; see that object for
 * the rule. The renderer is attached as soon as both the
 * player and a factory exist, even before the Surface does, so renderer-coupled hardware decoders
 * can take part in decoder selection. Media may open before or after that: a player that decoded
 * without a renderer moves to the renderer's own decoder when the renderer arrives. Surface creation and destruction are forwarded into
 * that same renderer generation; temporary backgrounding does not reconstruct the player or decoder.
 *
 * Subtitles use a transparent view above the Surface, so cue changes can redraw while video is paused.
 * That view covers the whole player, bars included, and this view gives its size to the renderer
 * through `setViewport`, so the engine lays the text out for it: docs/subtitle-placement.md. The
 * renderer adapter reports subtitle overlays and video geometry through the callbacks supplied by
 * this view.
 *
 * Call [release] when the owner is permanently destroyed. An Activity normally does that from
 * `onDestroy`; an `AndroidView` wrapper does it from its `onRelease` callback. Merely detaching this
 * view from a window is not proof that it will not be reused, so detachment does not release it.
 *
 * All members must be used from the main thread, where Android delivers the callbacks that drive them.
 *
 * The picture lies under the window by default, so it does not turn with this view, and before Android
 * 14 it does not fade. A view that has to do either is made with [VideoSurfaceKind.Texture], in code or
 * with `surfaceKind="texture"`, with no prefix, in a layout (#1445).
 */
public open class KitePlayerView(
    context: Context,
    attrs: AttributeSet?,
    defStyleAttr: Int,
    /** What the picture is shown in. It cannot change later. */
    public val surfaceKind: VideoSurfaceKind,
) : FrameLayout(context, attrs, defStyleAttr) {

    @JvmOverloads
    public constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
        this(context, attrs, defStyleAttr, surfaceKindOf(attrs))

    /** A view made in code whose picture is shown in [surfaceKind]. */
    public constructor(context: Context, surfaceKind: VideoSurfaceKind) : this(context, null, 0, surfaceKind)

    /**
     * KiteCanvas's host of the video surface: a SurfaceView whose life cycle the client set in `init`
     * follows. It gives the surface 8 bits for each channel, where Android's own default is RGB 565,
     * which showed bands in software-decoded pictures (#1397).
     */
    private val surfaceView = KiteSurfaceView(
        context,
        if (surfaceKind == VideoSurfaceKind.Texture) SurfaceKind.Texture else SurfaceKind.Overlay,
    )

    /** The surface the host reported ready, or null between its gone and the next ready. */
    private var currentSurface: Surface? = null
    private val subtitleView = SubtitleOverlayView(context)
    private var videoAspect: Float = 0f
    private var videoCrop: CropShare? = null
    private var videoScale: VideoScale = VideoScale.Fit
    private var videoTransform: VideoTransform = VideoTransform.Identity
    private var rendererGeneration: Long = 0L

    /**
     * Counters accumulated across closed renderer generations, so a surface bounce (a rotation,
     * a backgrounding) does not zero what the diagnostics already saw.
     */
    private var presentedBefore = 0L
    private var supersededBefore = 0L
    private var failedBefore = 0L

    private val missingRenderer = MissingRendererNotice("KitePlayerView")

    private val binding = SurfaceBinding<KitePlayer, AndroidPlayerViewRenderer>(
        createSession = {
            (rendererFactory ?: PlayerViewDefaults.rendererFactory ?: run { missingRenderer.note(); null })?.let { factory ->
                val generation = ++rendererGeneration
                val renderer = factory.create(
                    onOverlay = { overlay ->
                        // Built here, on the engine's thread, so the main thread only draws them (#1420).
                        val prepared = subtitleView.prepare(overlay)
                        runForRenderer(generation) { subtitleView.show(prepared) }
                    },
                    onVideoGeometry = { size, rotationDegrees, crop ->
                        runForRenderer(generation) {
                            setVideoGeometry(size, rotationDegrees, crop)
                        }
                    },
                    onScaleMode = { mode ->
                        runForRenderer(generation) { setVideoScale(mode) }
                    },
                    onTransform = { transform ->
                        runForRenderer(generation) { setVideoTransform(transform) }
                    },
                )
                try {
                    // Before the attach, so the first open already knows the display (#1418).
                    renderer.prepareForAttach(currentSurface, display?.refreshRate ?: 0f, displayHdr(), rateMatchFor(surfaceKind, displayRateMatch))
                    reportSubtitleArea(renderer)
                    renderer
                } catch (configurationFailure: Throwable) {
                    // The renderer has not reached SurfaceBinding yet, so that binding cannot
                    // own rollback. Invalidate its callbacks and close it here before propagating
                    // the failed construction transaction.
                    rendererGeneration += 1L
                    try {
                        renderer.close()
                    } catch (closeFailure: Throwable) {
                        if (closeFailure !== configurationFailure) {
                            configurationFailure.addSuppressed(closeFailure)
                        }
                    } finally {
                        subtitleView.show(subtitleView.prepare(null))
                        setVideoGeometry(null, 0, null)
                    }
                    throw configurationFailure
                }
            }
        },
        attach = { player, renderer -> player.attachRenderer(renderer) },
        // A closed player refuses every command with IllegalStateException, and the view then shows
        // nothing, as its detach already treats a closed player (#603).
        refusesAttach = ::closedPlayerRefusal,
        detach = { player, renderer ->
            try {
                player.detachRenderer(expected = renderer)
            } catch (_: IllegalStateException) {
                // The ordinary teardown order is close-the-player-then-clear-the-view, and a
                // closed player refuses every command, including this one. Closing already
                // detached everything, so there is nothing left to undo. Found by the sample
                // smoke's teardownCompleted key; the same latent throw existed here.
            }
        },
        close = { renderer ->
            rendererGeneration += 1L
            try {
                renderer.close()
            } finally {
                presentedBefore += renderer.presentedFrames
                supersededBefore += renderer.supersededFrames
                failedBefore += renderer.failedFrames
                subtitleView.show(subtitleView.prepare(null))
                setVideoGeometry(null, 0, null)
            }
        },
        sessionNeedsSurface = false,
    )

    /**
     * Creates the renderer attached to [player]. Null uses [PlayerViewDefaults.rendererFactory], and
     * the view stays headless when that is null too.
     *
     * Replacing the factory closes and detaches the current renderer before creating and attaching
     * its replacement.
     */
    public var rendererFactory: AndroidPlayerViewRendererFactory? = null
        set(value) {
            if (field === value) return
            field = value
            binding.configurationChanged()
        }

    /**
     * The player whose picture this view shows. Assigning replaces the previous pairing; null
     * detaches. Playback never depends on this being set.
     */
    public var player: KitePlayer? = null
        set(value) {
            // The same player again changes nothing. Without this, every Compose update restarted
            // the state watch and told a screen reader the state again (#937).
            if (field === value) return
            field = value
            // A view with no player shows its background, and not the last frame for as long as the
            // page is open (#1500).
            if (value == null) binding.activeSession?.clearPicture()
            binding.setOwner(value)
            updateAccessibilityState()
            watchPlayer()
            rebuildControls()
            // A copy, because a watcher may leave from its own call.
            playerWatchers.toList().forEach { it(value) }
        }

    /** Hear each new [player], for what follows this view from outside (#1421). Main thread only. */
    internal val playerWatchers: MutableList<(KitePlayer?) -> Unit> = mutableListOf()

    /** The part of this view the picture is in, larger or smaller than it by the scale mode. */
    internal val pictureView: View get() = surfaceView

    /**
     * Draws default controls over the picture: play and pause, previous and next for a queue, the
     * seek bar with its buffered ranges, the times, a mute button, menus for the audio and subtitle
     * tracks, the quality and the speed, and picture in picture and full screen buttons when
     * [onPictureInPicture] and [onFullScreen] are set. False by default.
     *
     * They are plain platform views, with no other library. A tap on the picture shows or hides
     * them, they hide by themselves while the player plays, and a finger dragged sideways over the
     * picture scrubs. Every control takes the focus of a keyboard or a D-pad, and has a name and a
     * role for a screen reader. While they show, subtitles stand above them. They do what
     * `KitePlayerControls` of `kiteplayer-compose-ui` does, from the same [PlayerControlsModel].
     */
    public var showsControls: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            rebuildControls()
        }

    /** Every word the controls show or a screen reader says, in the language of the application by default. */
    public var controlsStrings: PlayerControlsStrings = PlayerControlsStrings.ofApp()
        set(value) {
            field = value
            controlsOverlay?.let { overlay ->
                overlay.model.strings = value
                overlay.refresh()
            }
        }

    /** What the full screen button does, or null for no such button. The window is the application's. */
    public var onFullScreen: (() -> Unit)? = null
        set(value) {
            field = value
            controlsOverlay?.model?.onFullScreen = value
        }

    /** Set it while your window shows the player full screen, so the button offers the way back. */
    public var isFullScreen: Boolean = false
        set(value) {
            field = value
            controlsOverlay?.model?.isFullScreen = value
        }

    /** What the picture in picture button does, or null for no such button. See [enterPictureInPicture]. */
    public var onPictureInPicture: (() -> Unit)? = null
        set(value) {
            field = value
            controlsOverlay?.model?.onPictureInPicture = value
        }

    /**
     * Buttons of your own in the controls, in the order they stand in: an icon, a name and an action each,
     * in the row at the top or in the one at the bottom. Assign a new list to change one while the player
     * plays. In a narrow player the ones with no place stand in the menu for more.
     */
    public var controlsButtons: List<PlayerControlsButton> = emptyList()
        set(value) {
            field = value
            controlsOverlay?.model?.buttons = value
        }

    /** The player's own buttons to leave out of the controls, for example the speed for a live channel. */
    public var hiddenControlsButtons: Set<PlayerControlsStandardButton> = emptySet()
        set(value) {
            field = value
            controlsOverlay?.model?.hiddenButtons = value
        }

    /** What the back button at the top does, or null for no such button. Leaving the player is the application's. */
    public var onBack: (() -> Unit)? = null
        set(value) {
            field = value
            controlsOverlay?.model?.onBack = value
        }

    /** What the controls do beyond their buttons and their words, such as the fade of the sleep timer. */
    public var controlsOptions: PlayerControlsOptions = PlayerControlsOptions.Default
        set(value) {
            field = value
            controlsOverlay?.model?.options = value
        }

    /**
     * The model behind the controls, to show or hide them from code, or null while [showsControls]
     * is false, no player is set, or the view has left its window. Leaving the window stops the
     * controls following the player, and coming back builds them again (#941).
     */
    public val controls: PlayerControlsModel? get() = controlsOverlay?.model

    private var controlsOverlay: ControlsOverlay? = null
    private var controlsScope: CoroutineScope? = null

    /** Drops the controls and their scope, so nothing follows the player for them any more. */
    private fun dropControls() {
        controlsOverlay?.let { old ->
            old.close()
            old.model.close()
            removeView(old)
        }
        controlsScope?.cancel()
        controlsOverlay = null
        controlsScope = null
    }

    /** Builds the controls for the player and the switch as they stand now, and drops the old ones. */
    private fun rebuildControls() {
        dropControls()
        val paired = player
        // A view outside a window follows nothing; attaching builds them (#941).
        if (!showsControls || paired == null || !attached) return
        val scope = CoroutineScope(SupervisorJob() + MainLooper)
        val model = PlayerControlsModel(paired, scope, controlsStrings)
        model.recommendedHideAfter = { asked -> recommendedControlsTimeout(asked) }
        model.onFullScreen = onFullScreen
        model.isFullScreen = isFullScreen
        model.screenReaderRuns = { screenReaderRuns() }
        model.onPictureInPicture = onPictureInPicture
        model.buttons = controlsButtons
        model.hiddenButtons = hiddenControlsButtons
        model.options = controlsOptions
        model.onBack = onBack
        controlsScope = scope
        // Added last, so the controls are above the picture and the subtitles.
        controlsOverlay = ControlsOverlay(context, model, scope).also {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    /**
     * A picture over the video until the first picture of the item is there, where the view would be black (#1728). Any [Drawable] that the app loaded.
     * It fits as the film does, comes back for the next item, stays when an item fails to open, and then fades away. See
     * [posterOptions] for the end and for sound alone. Null by default. The player loads nothing for it.
     */
    public var poster: Drawable?
        get() = posterDriver.picture
        set(value) {
            posterDriver.picture = value
        }

    /** Whether the item's own cover, `KitePlayer.coverArt`, is the poster while [poster] is null. False by default. */
    public var showsCoverAsPoster: Boolean
        get() = posterDriver.usesCover
        set(value) {
            posterDriver.usesCover = value
        }

    /** When the poster shows and how fast it fades. */
    public var posterOptions: PosterOptions
        get() = posterDriver.options
        set(value) {
            posterDriver.options = value
        }

    private val posterImage = PosterImage(context)

    private val posterDriver: PosterDriver<Drawable> = PosterDriver(
        MainLooper,
        decode = { bytes -> decodePoster(bytes)?.let { BitmapDrawable(resources, it) } },
        draw = ::drawPoster,
    )

    private fun drawPoster(look: PosterLook<Drawable>) {
        posterImage.fadeMillis = posterOptions.fadeMillis
        posterImage.draw(look)
    }

    /** Points the poster at the player while the view is in a window, where alone it follows one. */
    private fun followPoster() {
        val shown = player
        when {
            shown == null -> posterDriver.unfollow()
            attached -> posterDriver.follow(shown.state, shown.pictureShown, shown.coverArt)
            else -> posterDriver.close()
        }
    }

    /**
     * Keeps the display from dimming and locking while the player plays video and this view is on
     * screen, through [View.setKeepScreenOn]. True by default. A paused or ended player, or one
     * that plays audio only, lets the display sleep again.
     */
    public var keepDisplayAwake: Boolean = true
        set(value) {
            field = value
            displayAwake.enabled = value
        }

    /**
     * Whether the video asks the display for its own frame rate, on Android 11 and later. The default,
     * [DisplayRateMatch.Seamless], changes the display only where nobody sees the change, which a
     * television never allows. [DisplayRateMatch.Always] lets a television change its mode for a film,
     * with a black screen of one to two seconds, when the viewer allows it in the device's settings.
     * [DisplayRateMatch.Off] never asks. A change takes effect at once (#1400).
     */
    public var displayRateMatch: DisplayRateMatch = DisplayRateMatch.Seamless
        set(value) {
            if (field == value) return
            field = value
            binding.activeSession?.setDisplayRateMatch(rateMatchFor(surfaceKind, value))
        }

    /** The [keepScreenOn] the app had set before the hold, which the release puts back (#932). */
    private var screenOnBefore = false

    private val displayAwake = DisplayAwakeHolder(
        hold = {
            screenOnBefore = keepScreenOn
            keepScreenOn = true
        },
        release = { keepScreenOn = screenOnBefore },
    )

    /**
     * Follows the player's state for the display hold and for what a screen reader hears, only
     * while this view is attached and paired.
     */
    private var stateWatch: Job? = null

    /**
     * Whether this view is attached, by its own two callbacks. isAttachedToWindow cannot say it:
     * Android clears what it reads only after onDetachedFromWindow returns, so the detach used to
     * find the view still attached and start the watch again on a view leaving the screen (#477).
     */
    private var attached = false

    private fun watchPlayer() {
        followPoster()
        stateWatch?.cancel()
        stateWatch = null
        val watched = player
        if (watched == null || !attached) {
            displayAwake.playing = false
            return
        }
        displayAwake.playing = playsVideo(watched.state.value)
        stateWatch = CoroutineScope(MainLooper).launch {
            var announced: Pair<PlaybackStatus, Duration?>? = null
            watched.state.collect { snapshot ->
                displayAwake.playing = playsVideo(snapshot)
                // The status and the duration, never the position: a value that changed on every
                // tick would make a screen reader speak continuously.
                val heard = snapshot.status to snapshot.duration
                if (heard != announced) {
                    announced = heard
                    updateAccessibilityState()
                }
            }
        }
    }

    /**
     * A display can change its mode with no surface change, for example when the frame rate the
     * video asked for takes effect, so a mode change feeds the renderer again (#738).
     */
    private val displayModeListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (attached && displayId == display?.displayId) {
                feedDisplayRefreshRate()
                feedDisplayHdr()
            }
        }
    }

    private val displayManager: DisplayManager?
        get() = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        displayAwake.onScreen = true
        displayManager?.registerDisplayListener(displayModeListener, Handler(Looper.getMainLooper()))
        watchPlayer()
        // Built on the next turn of the loop: a child added while the attach is still being
        // handed to the children would be attached twice.
        if (controlsOverlay == null && showsControls && player != null) {
            post { if (attached && controlsOverlay == null) rebuildControls() }
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        displayAwake.onScreen = false
        displayManager?.unregisterDisplayListener(displayModeListener)
        watchPlayer()
        // The controls follow the player's state and progress, so a view out of its window drops
        // them rather than building a snapshot on every tick for nobody (#941).
        dropControls()
        super.onDetachedFromWindow()
    }

    /** What a screen reader calls this view. English by default; pass a translated one. */
    public var accessibilityVideoLabel: String = DEFAULT_VIDEO_ACCESSIBILITY_LABEL
        set(value) {
            field = value
            updateAccessibilityState()
        }

    /**
     * Builds what a screen reader says about the state from the status, the position and the
     * duration. The default, [accessibilityStateText], is English; pass a translated one.
     */
    public var accessibilityStateFormat: (PlaybackStatus, Duration, Duration?) -> String = ::accessibilityStateText
        set(value) {
            field = value
            updateAccessibilityState()
        }

    /**
     * Re-reads what a screen reader should say about the player and tells the platform.
     *
     * This view calls it when the player is assigned, and while it is on screen, each time the
     * player's status or duration changes. It does not follow the position, because a value that
     * changed on every tick would make a screen reader speak continuously. So the position read
     * out is the one from the last change. An application that wants a fresh position, for example
     * after a seek, calls this beside its own controls.
     */
    public fun updateAccessibilityState() {
        val snapshot = player?.state?.value
        val text = if (snapshot == null) {
            accessibilityStateFormat(PlaybackStatus.Idle, Duration.ZERO, null)
        } else {
            accessibilityStateFormat(
                snapshot.status,
                player?.progress?.value?.position ?: Duration.ZERO,
                snapshot.duration,
            )
        }
        // stateDescription is API 30. Below it the label carries both, which is what a reader on
        // an older phone would otherwise never hear.
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            stateDescription = text
            contentDescription = accessibilityVideoLabel
        } else {
            contentDescription = "$accessibilityVideoLabel. $text"
        }
    }

    /** True until a surface arrives, the first one included: a picture given before it reached nobody (#1501). */
    private var surfaceLost = true

    /**
     * Draws the held picture again on a new surface. The frames that made it went to the old
     * surface, and a paused or ended player makes no next frame, so the player decodes the one on
     * screen once more, keeping its position and its status (#438). A playing player needs
     * nothing, and the player itself tells the two apart.
     */
    private fun redrawHeldPicture() {
        // A closed player refuses; there is then no picture to bring back.
        val _ = runCatching { player?.redrawPicture() }
    }

    /**
     * Marks the surface secure: excluded from screenshots, screen recording and non-secure
     * displays, which is what paid content asks for. Off by default. Reads back what this view
     * last set; the platform does not report the flag.
     *
     * Android applies the flag only when a surface is created. A change while the video shows
     * therefore drops the surface and makes a new one, and the picture blanks for a frame or two.
     *
     * @throws IllegalArgumentException for `true` on a view made with [VideoSurfaceKind.Texture], whose
     *   picture is part of the window. Set `FLAG_SECURE` on the window instead.
     */
    public var secure: Boolean = false
        set(value) {
            require(!value || surfaceKind != VideoSurfaceKind.Texture) {
                "A view made with VideoSurfaceKind.Texture cannot be secure. Set FLAG_SECURE on its window instead."
            }
            if (field == value) return
            field = value
            // The host makes a new surface when one exists, because Android reads the flag only then.
            surfaceView.secure = value
        }

    /**
     * Parameters for `Activity.enterPictureInPictureMode`: the picture's shape as it is shown, from
     * [io.github.yuroyami.kiteplayer.PlayerSnapshot.shownAspect], clamped to what the OS accepts,
     * this view's video area as the source rectangle so the transition starts from the picture, and
     * on API 31 and later auto-enter armed while play is asked for, a stall and a seek included,
     * when [autoEnterWhilePlaying] is set. The activity owns the transition and the manifest; rebuild these whenever the picture
     * or the play state changes, because the OS reads auto-enter from the parameters once rather
     * than watching anything.
     */
    public fun pictureInPictureParams(autoEnterWhilePlaying: Boolean = true): PictureInPictureParams {
        val sourceRect = Rect().takeIf { surfaceView.getGlobalVisibleRect(it) }
        return player?.pictureInPictureParams(autoEnterWhilePlaying, sourceRect)
            ?: buildPictureInPictureParams(null, autoEnterWhilePlaying, sourceRect)
    }

    /**
     * Permanently releases this view's player pairing and active renderer.
     *
     * Call this from an Activity's `onDestroy` or an `AndroidView` wrapper's `onRelease` callback.
     * The [rendererFactory] is retained so the view can be paired again if its owner intentionally
     * reuses it.
     */
    public fun release() {
        player = null
    }

    /** Frames posted to this view's surface, across every renderer this view has built. */
    public val presentedFrames: Long
        get() = presentedBefore + (binding.activeSession?.presentedFrames ?: 0L)

    /** Frames replaced by a newer one before they could be drawn. See the renderer's own docs. */
    public val supersededFrames: Long
        get() = supersededBefore + (binding.activeSession?.supersededFrames ?: 0L)

    /** Frames that reached no surface for a reason other than being superseded. */
    public val failedFrames: Long
        get() = failedBefore + (binding.activeSession?.failedFrames ?: 0L)

    init {
        refuseForceDark()
        // A screen reader saw an unlabelled rectangle. This view IS the video, so it is the
        // element that announces itself; the surface and the subtitle overlay inside it are
        // decoration and stay out of the reader's way.
        contentDescription = accessibilityVideoLabel
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        // TalkBack skips a view that is neither focusable nor clickable, so the controls layer over
        // the picture hid this one (#18). This makes it a stop for screen readers only, from API 28.
        if (android.os.Build.VERSION.SDK_INT >= 28) isScreenReaderFocusable = true
        // Fill lays the surface out larger than this view; the crop is what makes it Fill and
        // not an overflow onto whatever sits next to the video.
        clipChildren = true
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(subtitleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(posterImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.client = object : SurfaceClient {
            override fun onSurfaceReady(surface: Surface, size: SurfaceSize) {
                currentSurface = surface
                binding.activeSession?.setSurface(surface)
                feedDisplayRefreshRate()
                feedDisplayHdr()
                binding.surfaceReady()
                if (surfaceLost) {
                    surfaceLost = false
                    redrawHeldPicture()
                }
            }

            override fun onSurfaceResized(surface: Surface, size: SurfaceSize) {
                binding.activeSession?.setSurface(surface)
                // Re-read on every change: the window may have moved to another display.
                feedDisplayRefreshRate()
                feedDisplayHdr()
            }

            override fun onSurfaceGone(surface: Surface) {
                // setSurface(null) fences both Canvas and codec use before this callback returns,
                // with a time limit, so a stuck draw cannot hang the main thread. The host releases
                // the surface only after this returns.
                binding.activeSession?.setSurface(null)
                currentSurface = null
                binding.surfaceGone()
                surfaceLost = true
            }
        }
    }

    /**
     * A Surface does not know its display, so the view, which does, hands the refresh rate to
     * the renderer. Null display (detached view) feeds 0, which the renderer reads as unknown.
     */
    private fun feedDisplayRefreshRate() {
        binding.activeSession?.setDisplayRefreshRate(display?.refreshRate ?: 0f)
    }

    /**
     * The same reason for HDR: the view hands the renderer what its display can show. Android 14
     * answers per display mode and reports the current headroom; older versions answer per display.
     */
    private fun feedDisplayHdr() {
        val hdr = displayHdr() ?: return
        binding.activeSession?.setDisplayHdr(hdr.types, hdr.headroom)
    }

    private fun displayHdr(): DisplayHdrFacts? {
        // A texture is drawn into the window, which is in standard range.
        if (surfaceKind == VideoSurfaceKind.Texture) return DisplayHdrFacts(IntArray(0), 1f)
        val display = display ?: return null
        val types = if (Build.VERSION.SDK_INT >= 34) {
            display.mode.supportedHdrTypes
        } else {
            @Suppress("DEPRECATION")
            display.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)
        }
        val headroom = if (Build.VERSION.SDK_INT >= 34 && display.isHdrSdrRatioAvailable) display.hdrSdrRatio else 1f
        return DisplayHdrFacts(types, headroom)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val availableWidth = width - paddingLeft - paddingRight
        val availableHeight = height - paddingTop - paddingBottom
        // Subtitles cover the whole padded box, whatever the picture's fit, and the engine lays
        // them out for exactly this size: rules 1 and 2 of docs/subtitle-placement.md.
        layoutChild(subtitleView, paddingLeft, paddingTop, availableWidth, availableHeight)
        binding.activeSession?.let { renderer -> reportSubtitleArea(renderer) }
        val picture = videoBounds(availableWidth, availableHeight, videoAspect, videoScale, videoTransform) ?: return

        val videoLeft = paddingLeft + picture.left
        val videoTop = paddingTop + picture.top
        // Measured again at the size it is about to get: Fill lays the Surface out LARGER than
        // this view measured it, and a child laid out past its measurement is not a contract.
        val crop = videoCrop
        if (crop == null) {
            surfaceView.clipBounds = null
            layoutChild(surfaceView, videoLeft, videoTop, picture.width, picture.height)
        } else {
            // A decoder writing straight into the Surface writes the whole stored picture, so the
            // Surface is laid out larger by what the crop takes and clipped back to the picture.
            // The clip bounds cut the hole the Surface shows through on every version, the same
            // way this view's own clip makes Fill (#497).
            val surface = croppedSurfaceBounds(picture, crop)
            layoutChild(surfaceView, paddingLeft + surface.left, paddingTop + surface.top, surface.width, surface.height)
            surfaceView.clipBounds = Rect(
                picture.left - surface.left,
                picture.top - surface.top,
                picture.left - surface.left + picture.width,
                picture.top - surface.top + picture.height,
            )
        }
    }

    /** Tells [renderer] how large the subtitle layer is, once the layer has a size. */
    private fun reportSubtitleArea(renderer: AndroidPlayerViewRenderer) {
        val layerWidth = subtitleView.width
        val layerHeight = subtitleView.height
        if (layerWidth > 0 && layerHeight > 0) renderer.setViewport(layerWidth, layerHeight, 1f)
    }

    private fun layoutChild(child: View, x: Int, y: Int, childWidth: Int, childHeight: Int) {
        child.measure(
            MeasureSpec.makeMeasureSpec(childWidth.coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(childHeight.coerceAtLeast(0), MeasureSpec.EXACTLY),
        )
        child.layout(x, y, x + childWidth, y + childHeight)
    }

    /** What the layout was last asked for, so a picture of the same shape asks for none (#1414). */
    private var laidOutFor: Triple<VideoSize?, Int, PictureCrop?>? = null

    private fun setVideoGeometry(size: VideoSize?, rotationDegrees: Int, crop: PictureCrop?) {
        val shape = Triple(size, rotationDegrees, crop)
        if (laidOutFor == shape) return
        laidOutFor = shape
        val turn = ((rotationDegrees % 360) + 360) % 360
        val applied = crop?.takeIf { size != null && !it.isEmpty && it.fits(size.width, size.height) }
        val displayAspect = size?.cropped(applied)?.displayAspect ?: 0f
        videoAspect = if (turn == 90 || turn == 270) {
            if (displayAspect > 0f) 1f / displayAspect else 0f
        } else {
            displayAspect
        }
        videoCrop = if (size != null && applied != null) CropShare.of(applied, size, turn) else null
        // The Surface's buffer follows the picture alone, so a new scale mode or view size only
        // moves and scales it in the compositor (#1001). See surfaceBufferSize. A texture is drawn
        // into the window at the size of its view, and has no buffer size to set.
        val buffer = if (surfaceKind == VideoSurfaceKind.Texture) null else size?.let { surfaceBufferSize(it, turn) }
        if (buffer == null) {
            surfaceView.clearBufferSize()
        } else {
            surfaceView.setBufferSize(buffer.width, buffer.height)
        }
        requestLayout()
    }

    /**
     * The mode the player is in, which decides how much of this view the picture covers. Kept
     * across a surface bounce because the player tells every new renderer generation its mode.
     */
    private fun setVideoScale(mode: VideoScale) {
        if (videoScale == mode) return
        videoScale = mode
        requestLayout()
    }

    /**
     * The viewer's zoom, pan and forced aspect, which only move and scale the Surface, so a pinch
     * costs one layout for each step (#1398). The turn is in the geometry the renderer reports.
     */
    private fun setVideoTransform(transform: VideoTransform) {
        if (videoTransform == transform) return
        videoTransform = transform
        requestLayout()
    }

    private fun runForRenderer(generation: Long, block: () -> Unit) {
        val guarded = { if (generation == rendererGeneration) block() }
        if (Looper.myLooper() === Looper.getMainLooper()) guarded() else post(guarded)
    }
}

/**
 * A renderer that can follow the video surface owned by [KitePlayerView].
 *
 * The view owns the [android.view.Surface] and the renderer must not release it. Passing null fences
 * use of the previous Surface with a bounded wait; an unfinished draw must be reported as a failure.
 * Every call comes from the main thread, so an
 * implementation must never wait on work that needs that thread, and should not wait at all for a
 * non-null Surface.
 *
 * The view gives the size of its subtitle layer through `setViewport`. Report that size as
 * `outputSize`, so the engine lays the subtitles out for the layer: docs/subtitle-placement.md.
 */
public interface AndroidPlayerViewRenderer : PlayerViewRenderer {
    public fun setSurface(surface: Surface?)

    /**
     * The refresh rate of the display this view sits on, fed by the view because a Surface does
     * not know its display. 0 means unknown. Default: ignored, for renderers that do not pace.
     */
    public fun setDisplayRefreshRate(hz: Float) {}

    /**
     * What the display this view sits on can show of HDR, fed by the view: the
     * `Display.HdrCapabilities` types it supports, such as `HDR_TYPE_HDR10` and `HDR_TYPE_HLG`, and
     * how far beyond standard white it goes now, or 1 when unknown. Default: ignored, for renderers
     * that report nothing about HDR.
     */
    public fun setDisplayHdr(types: IntArray, headroom: Float) {}

    /**
     * Whether the renderer may ask the display for the frame rate of the video, from
     * [KitePlayerView.displayRateMatch]. Default: ignored, for renderers that never ask.
     */
    public fun setDisplayRateMatch(match: DisplayRateMatch) {}
}

/** A texture has no layer of its own whose rate the display could follow. */
internal fun rateMatchFor(kind: VideoSurfaceKind, asked: DisplayRateMatch): DisplayRateMatch =
    if (kind == VideoSurfaceKind.Texture) DisplayRateMatch.Off else asked

/** What the view knows of its display's HDR. See [AndroidPlayerViewRenderer.setDisplayHdr]. */
internal class DisplayHdrFacts(val types: IntArray, val headroom: Float)

/**
 * Gives a new renderer the Surface and the display before a player gets it. The engine asks whether
 * the renderer shows HDR when it opens an item, and picks the variant by the answer (#1418).
 */
internal fun AndroidPlayerViewRenderer.prepareForAttach(
    surface: Surface?,
    refreshRate: Float,
    hdr: DisplayHdrFacts?,
    rateMatch: DisplayRateMatch,
) {
    setDisplayRateMatch(rateMatch)
    setSurface(surface)
    setDisplayRefreshRate(refreshRate)
    if (hdr != null) setDisplayHdr(hdr.types, hdr.headroom)
}

/** Creates the Android renderer adapter used by [KitePlayerView]. */
public fun interface AndroidPlayerViewRendererFactory {
    /**
     * Creates one renderer generation. UI callbacks may arrive off the main thread; the view safely
     * marshals them before changing its overlay or layout.
     *
     * [onVideoGeometry] carries the stored size and the turn of pictures that a decoder writes
     * straight into the view's Surface, and the crop their container states, or null for none.
     * Nothing draws such a picture, so the view hides the cropped edges itself (#497).
     *
     * Once [onVideoGeometry] reports a picture, the Surface's buffer has that picture's shown size,
     * turned, and no longer the size of the view (#1001). A renderer that draws into the Surface
     * itself sizes its drawing by the canvas it locks.
     */
    public fun create(
        onOverlay: (SubtitleOverlay?) -> Unit,
        onVideoGeometry: (VideoSize, rotationDegrees: Int, crop: PictureCrop?) -> Unit,
        onScaleMode: (VideoScale) -> Unit,
    ): AndroidPlayerViewRenderer

    /**
     * The same, for a renderer that can hand the viewer's zoom, pan and forced aspect to the view
     * through [onTransform] (#1398). The view then places the Surface for them, whatever writes into
     * it, and the renderer draws with no framing of its own. [KitePlayerView] calls this one. The
     * default leaves [onTransform] out, and such a renderer frames what it draws itself.
     */
    public fun create(
        onOverlay: (SubtitleOverlay?) -> Unit,
        onVideoGeometry: (VideoSize, rotationDegrees: Int, crop: PictureCrop?) -> Unit,
        onScaleMode: (VideoScale) -> Unit,
        onTransform: ((VideoTransform) -> Unit)?,
    ): AndroidPlayerViewRenderer = create(onOverlay, onVideoGeometry, onScaleMode)
}

/** The rectangle the picture occupies, relative to the padded content box. */
internal data class VideoBounds(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * What a crop takes off each side of the picture as the view shows it, as a share of that side's
 * whole length, so the pixel aspect has nothing to change and the turn only moves the sides.
 */
internal data class CropShare(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    internal companion object {
        /** [crop] of a [stored] picture, after the clockwise [turn] the view applies to it. */
        fun of(crop: PictureCrop, stored: VideoSize, turn: Int): CropShare {
            val top = crop.top.toFloat() / stored.height
            val bottom = crop.bottom.toFloat() / stored.height
            val left = crop.left.toFloat() / stored.width
            val right = crop.right.toFloat() / stored.width
            return when (turn) {
                // A clockwise quarter turn moves the stored left edge to the top and the top to the right.
                90 -> CropShare(left = bottom, top = left, right = top, bottom = right)
                180 -> CropShare(left = right, top = bottom, right = left, bottom = top)
                270 -> CropShare(left = top, top = right, right = bottom, bottom = left)
                else -> CropShare(left = left, top = top, right = right, bottom = bottom)
            }
        }
    }
}

/**
 * Where the Surface goes so that the part [crop] leaves of it lands exactly on [picture]: larger by
 * what the crop takes, and moved up and left by what it takes there. The caller clips it back.
 */
internal fun croppedSurfaceBounds(picture: VideoBounds, crop: CropShare): VideoBounds {
    val width = (picture.width / (1f - crop.left - crop.right)).roundToInt().coerceAtLeast(picture.width)
    val height = (picture.height / (1f - crop.top - crop.bottom)).roundToInt().coerceAtLeast(picture.height)
    return VideoBounds(
        left = picture.left - (crop.left * width).roundToInt(),
        top = picture.top - (crop.top * height).roundToInt(),
        width = width,
        height = height,
    )
}

/**
 * The size of the buffer behind the Surface while it shows [size] turned clockwise by [turn], or
 * null when there is nothing to show.
 *
 * The size depends on the picture only, never on the scale mode or the view, so the Surface keeps
 * its buffer when either changes, and the compositor scales the buffer to the laid-out Surface.
 * A Surface that took its buffer size from its layout showed the last picture at the old size in
 * the top left corner, with black around it, until the next frame came (#1001). The longer side
 * stops at [MAX_SURFACE_BUFFER_SIDE], which costs a decoder nothing: the compositor maps its frames
 * straight onto the screen.
 */
internal fun surfaceBufferSize(size: VideoSize, turn: Int): VideoSize? {
    val shownWidth = size.displayWidth
    val shownHeight = size.height
    if (shownWidth <= 0 || shownHeight <= 0) return null
    val quarterTurn = turn == 90 || turn == 270
    val width = if (quarterTurn) shownHeight else shownWidth
    val height = if (quarterTurn) shownWidth else shownHeight
    val longest = maxOf(width, height)
    if (longest <= MAX_SURFACE_BUFFER_SIDE) return VideoSize(width, height)
    val scale = MAX_SURFACE_BUFFER_SIDE.toFloat() / longest
    return VideoSize(
        (width * scale).roundToInt().coerceIn(1, MAX_SURFACE_BUFFER_SIDE),
        (height * scale).roundToInt().coerceIn(1, MAX_SURFACE_BUFFER_SIDE),
    )
}

/** The longest side of the Surface's buffer. A DCI 4K picture fits whole. */
internal const val MAX_SURFACE_BUFFER_SIDE: Int = 4096

/**
 * Where the video surface goes for a scale mode.
 *
 * Android is the one platform whose picture is not drawn into a canvas the library owns: with a
 * hardware decoder, MediaCodec writes straight into the Surface, so the only lever left is how
 * big that Surface is. Fit keeps the whole picture and letterboxes it, Fill covers the view and
 * lets the view crop the overhang, Stretch takes the view as it is. Null means there is nothing
 * to lay out yet.
 */
internal fun videoBounds(
    availableWidth: Int,
    availableHeight: Int,
    aspect: Float,
    mode: VideoScale,
    transform: VideoTransform,
): VideoBounds? {
    if (!aspect.isFinite() || aspect <= 0f) return null
    // The order of VideoTransform: the forced aspect, the mode, the zoom about the centre, the pan.
    val fitted = videoBounds(availableWidth, availableHeight, transform.aspectOverride ?: aspect, mode) ?: return null
    if (transform.zoom == 1f && transform.panX == 0f && transform.panY == 0f) return fitted
    val width = (fitted.width * transform.zoom).roundToInt().coerceAtLeast(1)
    val height = (fitted.height * transform.zoom).roundToInt().coerceAtLeast(1)
    return VideoBounds(
        left = fitted.left + (fitted.width - width) / 2 + (width * transform.panX).roundToInt(),
        top = fitted.top + (fitted.height - height) / 2 + (height * transform.panY).roundToInt(),
        width = width,
        height = height,
    )
}

/** [videoBounds] for a picture with no framing controls. */
internal fun videoBounds(
    availableWidth: Int,
    availableHeight: Int,
    aspect: Float,
    mode: VideoScale,
): VideoBounds? {
    if (!aspect.isFinite() || aspect <= 0f || availableWidth <= 0 || availableHeight <= 0) return null
    if (mode == VideoScale.Stretch) return VideoBounds(0, 0, availableWidth, availableHeight)

    // True when the view is wider than the picture, so Fit pins the height and Fill pins the width.
    val viewIsWider = availableWidth.toFloat() / availableHeight.toFloat() > aspect
    val pinHeight = if (mode == VideoScale.Fill) !viewIsWider else viewIsWider
    val width: Int
    val height: Int
    if (pinHeight) {
        height = availableHeight
        val derived = (height * aspect).roundToInt()
        width = if (mode == VideoScale.Fit) derived.coerceIn(1, availableWidth) else derived.coerceAtLeast(1)
    } else {
        width = availableWidth
        val derived = (width / aspect).roundToInt()
        height = if (mode == VideoScale.Fit) derived.coerceIn(1, availableHeight) else derived.coerceAtLeast(1)
    }
    return VideoBounds(
        left = (availableWidth - width) / 2,
        top = (availableHeight - height) / 2,
        width = width,
        height = height,
    )
}

/**
 * The main thread as a coroutine dispatcher, for the view's state watch and its controls. Written here rather than
 * taken from kotlinx-coroutines-android, which no module of this library depends on.
 */
internal object MainLooper : CoroutineDispatcher() {
    private val handler = Handler(Looper.getMainLooper())

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        handler.post(block)
    }
}

/** Whether a screen reader such as TalkBack runs, under which the controls stay (#1367). */
private fun android.view.View.screenReaderRuns(): Boolean =
    context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

/**
 * How long the accessibility settings ask controls with icons to stay, given [asked] (#653): a user
 * who set a longer time to take action gets that time, and a screen reader keeps them while it
 * reads. Android 10 and later answer it; before that the controls keep [asked].
 */
private fun android.view.View.recommendedControlsTimeout(asked: kotlin.time.Duration): kotlin.time.Duration {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return asked
    val manager = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java) ?: return asked
    val millis = manager.getRecommendedTimeoutMillis(
        asked.inWholeMilliseconds.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        android.view.accessibility.AccessibilityManager.FLAG_CONTENT_ICONS or
            android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS,
    )
    return if (millis == Int.MAX_VALUE) kotlin.time.Duration.INFINITE else millis.milliseconds
}
