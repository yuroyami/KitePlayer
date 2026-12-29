@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import platform.UIKit.UIAccessibilityIsVoiceOverRunning
import platform.UIKit.setIsAccessibilityElement
import platform.UIKit.setAccessibilityValue
import platform.UIKit.setAccessibilityTraits
import platform.UIKit.setAccessibilityLabel
import platform.UIKit.UIAccessibilityTraitUpdatesFrequently
import kotlin.time.Duration
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kitecanvas.surface.KiteSurfaceUIView
import io.github.yuroyami.kitecanvas.surface.LayerKind
import platform.UIKit.setAccessibilityElementsHidden
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectZero
import platform.QuartzCore.CALayer
import platform.QuartzCore.CAMetalLayer
import platform.QuartzCore.CATransaction
import platform.QuartzCore.kCAGravityResizeAspect
import platform.UIKit.UIColor
import platform.UIKit.UIImage
import platform.UIKit.UIImageView
import platform.UIKit.UIScreen
import platform.UIKit.UIView
import platform.UIKit.UIViewContentMode

/**
 * The reusable player view of iOS and tvOS: a black [UIView] whose video layer's whole lifecycle
 * is handled here.
 *
 * Assign [player] and the view does the rest: while it is in a window it keeps a renderer
 * attached over its own layer, and when it leaves the window it closes that renderer and
 * detaches. The player is never owned here: opening media, playing, seeking and closing stay
 * the caller's, and removing the view from its window only stops the picture, never the
 * playback, because a backgrounded view should not stop the sound.
 *
 * With no [rendererFactory] of its own, the view uses [PlayerViewDefaults.rendererFactory], which
 * `KitePlayer(config)` sets when it builds a player on the FFmpeg backend; see that object for the
 * rule. The default adapter in `kiteplayer` uses
 * Metal: VideoToolbox frames wrap into textures with no copy and software
 * frames upload in their native format. [preferMetal] set false before the view enters a window
 * asks that adapter for its CPU-converter CALayer fallback. A custom backend can install its own
 * adapter without this view depending on KiteFFmpeg or the output implementation.
 *
 * All members must be used from the main thread, where UIKit delivers the callbacks that drive
 * them.
 */
public class KitePlayerUIView : UIView(frame = CGRectZero.readValue()) {

    /**
     * KiteCanvas's hosts of the two video layers: a plain layer for CG frames and a Metal layer. Each
     * host keeps its layer at its own bounds, with the content scale and the Metal drawable size of
     * its window.
     */
    private val videoHost = KiteSurfaceUIView(LayerKind.Plain)
    private val metalHost = KiteSurfaceUIView(LayerKind.Metal)
    private val videoLayer: CALayer get() = videoHost.surfaceLayer
    private val metalLayer: CAMetalLayer get() = metalHost.surfaceLayer as CAMetalLayer

    /**
     * False asks an installed adapter for its CG fallback. Read when a renderer is CREATED
     * (entering a window with a player attached); flipping it later applies from the next
     * attachment, which is the same honest boundary every other view property has.
     */
    public var preferMetal: Boolean = true

    /** Counters accumulated across closed renderer generations, mirroring the Android view. */
    private var presentedBefore = 0L
    private var supersededBefore = 0L
    private var failedBefore = 0L

    /**
     * Which of the two layers the NEWEST renderer generation drew into, or null before the first
     * one. Kept past that generation's close, because both layers hold their last
     * content on the glass; it is the visible layer, and the one [hasPicture] answers about.
     */
    private var showingMetal: Boolean? = null

    /** Presented frames of CLOSED generations that drew into the Metal layer. */
    private var metalPresentedBefore = 0L

    /**
     * The renderer adapter for this view. Null uses [PlayerViewDefaults.rendererFactory], which the
     * `kiteplayer` module's `KitePlayer(config)` sets when it builds a player on the FFmpeg backend. A
     * view with neither remains a valid UIKit container, attaches no renderer and logs that once;
     * installing one later rebuilds immediately.
     */
    public var rendererFactory: ApplePlayerViewRendererFactory? = null
        set(value) {
            if (field === value) return
            field = value
            binding.configurationChanged()
        }

    private val missingRenderer = MissingRendererNotice("KitePlayerUIView")

    private val binding = SurfaceBinding<KitePlayer, PlayerViewRenderer>(
        createSession = {
            val useMetal = preferMetal
            (rendererFactory ?: PlayerViewDefaults.rendererFactory ?: run { missingRenderer.note(); null })
                ?.create(videoLayer, metalLayer, useMetal)?.also {
                // Exactly one layer is on the glass. Both stayed visible before,
                // with the Metal layer on top, so its last drawable covered every CG frame a
                // fallback generation delivered afterwards.
                showingMetal = useMetal
                metalLayer.hidden = !useMetal
                videoLayer.hidden = useMetal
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
                // smoke's teardownCompleted key.
            }
        },
        close = { renderer ->
            try {
                renderer.close()
            } finally {
                presentedBefore += renderer.presentedFrames
                supersededBefore += renderer.supersededFrames
                failedBefore += renderer.failedFrames
                if (showingMetal == true) metalPresentedBefore += renderer.presentedFrames
            }
        },
    )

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
            binding.setOwner(value)
            if (value == null) dropPicture()
            followExternalDisplay()
            rebuildControls()
            updateAccessibilityState()
            watchPlayer()
        }

    /**
     * Draws default controls over the picture: play and pause, previous and next for a queue, the
     * seek bar with its buffered ranges, the times, a mute button, menus for the audio and subtitle
     * tracks, the quality and the speed, and picture in picture and full screen buttons when
     * [onPictureInPicture] and [onFullScreen] are set. False by default.
     *
     * They are UIKit buttons, a slider and menus, with no other library. A tap on the picture shows
     * or hides them, they hide by themselves while the player plays, and a finger dragged sideways
     * over the picture scrubs. Every control has a name for VoiceOver, and the seek bar is
     * adjustable. While they show, subtitles stand above them. They do what `KitePlayerControls`
     * of `kiteplayer-compose-ui` does, from the same [PlayerControlsModel].
     */
    public var showsControls: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            rebuildControls()
            updateAccessibilityState()
        }

    /** Every word the controls show or VoiceOver says, in the language of the application by default. */
    public var controlsStrings: PlayerControlsStrings = PlayerControlsStrings.ofApp()
        set(value) {
            field = value
            controlsOverlay?.let { overlay ->
                overlay.model.strings = value
                overlay.refresh()
            }
        }

    /** What the full screen button does, or null for no such button. The screen is the application's. */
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

    /** What the picture in picture button does, or null for no such button. See [KitePlayerPictureInPicture]. */
    public var onPictureInPicture: (() -> Unit)? = null
        set(value) {
            field = value
            controlsOverlay?.model?.onPictureInPicture = value
        }

    /**
     * Buttons of your own in the controls, in the order they stand in: an icon, a name and an action each,
     * in the row at the top or in the one at the bottom. Assign a new list to change one while the player
     * plays. In a narrow player the ones with no place stand in the menu for more. On iOS Shift with 1 to 9 of
     * a hardware keyboard press them in the order of the list. On tvOS a button with no place in the row at
     * the bottom stands in the one at the top.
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

    internal var controlsOverlay: PlayerControlsOverlay? = null
        private set
    private var controlsScope: CoroutineScope? = null

    /** Drops the controls and their scope, so nothing follows the player for them any more. */
    private fun dropControls() {
        controlsOverlay?.let { old ->
            old.close()
            old.model.close()
            old.view.removeFromSuperview()
        }
        controlsScope?.cancel()
        controlsOverlay = null
        controlsScope = null
        setIsAccessibilityElement(true)
    }

    /** Builds the controls for the player and the switch as they stand now, and drops the old ones. */
    private fun rebuildControls() {
        dropControls()
        val paired = player
        if (!showsControls || paired == null) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val model = PlayerControlsModel(paired, scope, controlsStrings)
        // iOS has no recommended timeout for controls, so they stay while VoiceOver reads them (#653).
        model.screenReaderRuns = { UIAccessibilityIsVoiceOverRunning() }
        model.onFullScreen = onFullScreen
        model.isFullScreen = isFullScreen
        model.onPictureInPicture = onPictureInPicture
        model.buttons = controlsButtons
        model.hiddenButtons = hiddenControlsButtons
        model.options = controlsOptions
        model.onBack = onBack
        controlsScope = scope
        controlsOverlay = playerControlsOverlay(model, scope).also { overlay ->
            addSubview(overlay.view)
            overlay.view.setFrame(bounds)
        }
        // VoiceOver does not look inside an element, so the picture inside the controls stands for the video.
        setIsAccessibilityElement(false)
    }

    /**
     * A picture over the video until the first picture of the item is there, where the view would be black (#1728). A `UIImage` that the app loaded.
     * It fits as the film does, comes back for the next item, stays when an item fails to open, and then fades away. See
     * [posterOptions] for the end and for sound alone. Null by default. The player loads nothing for it.
     */
    public var poster: UIImage?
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

    /** The poster, between the picture and the controls. Touches and VoiceOver pass it by. */
    private val posterImage = UIImageView(frame = CGRectZero.readValue())

    private val posterDriver: PosterDriver<UIImage> = PosterDriver(Dispatchers.Main, decode = ::pictureOf, draw = ::drawPoster)

    /** Counts the posters drawn, so a fade that a newer one ended hides nothing. */
    private var posterTurn = 0

    private fun drawPoster(look: PosterLook<UIImage>) {
        val turn = ++posterTurn
        posterImage.contentMode = when (look.scale) {
            VideoScale.Fill -> UIViewContentMode.UIViewContentModeScaleAspectFill
            VideoScale.Stretch -> UIViewContentMode.UIViewContentModeScaleToFill
            else -> UIViewContentMode.UIViewContentModeScaleAspectFit
        }
        if (look.shown) {
            posterImage.layer.removeAllAnimations()
            posterImage.image = look.picture
            posterImage.alpha = 1.0
            posterImage.setHidden(false)
        } else if (!posterImage.isHidden()) {
            UIView.animateWithDuration(
                posterOptions.fadeMillis / 1000.0,
                animations = { posterImage.alpha = 0.0 },
                completion = { if (turn == posterTurn) posterImage.setHidden(true) },
            )
        }
    }

    /** Points the poster at the player while the view is in a window, where alone it follows one. */
    private fun followPoster() {
        val shown = player
        when {
            shown == null -> posterDriver.unfollow()
            window != null -> posterDriver.follow(shown.state, shown.pictureShown, shown.coverArt)
            else -> posterDriver.close()
        }
    }

    /**
     * Keeps the display from dimming and locking while the player plays video and this view is in
     * a window, through the app's idle timer. True by default. A paused or ended player, or one
     * that plays audio only, lets the display sleep again. Every view and composable of this
     * library shares one count of holds, so one of them letting go does not wake the timer while
     * another still plays.
     */
    public var keepDisplayAwake: Boolean = true
        set(value) {
            field = value
            displayAwake.enabled = value
        }

    /**
     * On Apple TV, asks the television for the refresh rate of the video while it plays here, so a film
     * of 24 pictures a second moves evenly. True by default. The system does it only for a viewer who
     * turned "Match Frame Rate" on, and it needs tvOS 17. The screen is black for a few seconds while
     * the television changes, and the player waits for it. The television gets its own rate back when
     * the player stops, ends or fails, and when this view leaves its window. It does nothing on iOS.
     */
    public var matchesDisplayMode: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            watchPlayer()
        }

    private var displayMatching: DisplayMatching? = null

    private val displayAwake = DisplayAwakeHolder(hold = IdleTimerHolds::acquire, release = IdleTimerHolds::release)

    /**
     * Follows the player's state for the display hold and for what VoiceOver hears, only while this
     * view is in a window and paired.
     */
    private var stateWatch: Job? = null

    private fun watchPlayer() {
        followPoster()
        stateWatch?.cancel()
        stateWatch = null
        displayMatching?.close()
        displayMatching = null
        val watched = player
        if (watched == null || window == null) {
            displayAwake.playing = false
            return
        }
        displayAwake.playing = playsVideo(watched.state.value)
        if (matchesDisplayMode) displayMatching = displayMatching(watched)
        stateWatch = CoroutineScope(Dispatchers.Main).launch {
            var announced: Pair<PlaybackStatus, Duration?>? = null
            watched.state.collect { snapshot ->
                displayAwake.playing = playsVideo(snapshot)
                window?.let { displayMatching?.follow(it, snapshot) }
                // The status and the duration, never the position; see updateAccessibilityState.
                val heard = snapshot.status to snapshot.duration
                if (heard != announced) {
                    announced = heard
                    updateAccessibilityState()
                }
            }
        }
    }

    /** What VoiceOver calls this view. English by default; pass a translated one. */
    public var accessibilityVideoLabel: String = DEFAULT_VIDEO_ACCESSIBILITY_LABEL
        set(value) {
            field = value
            setAccessibilityLabel(value)
            controlsOverlay?.picture?.setAccessibilityLabel(value)
        }

    /**
     * Builds what VoiceOver says about the state from the status, the position and the duration.
     * The default, [accessibilityStateText], is English; pass a translated one.
     */
    public var accessibilityStateFormat: (PlaybackStatus, Duration, Duration?) -> String = ::accessibilityStateText
        set(value) {
            field = value
            updateAccessibilityState()
        }

    /**
     * Re-reads what VoiceOver should say about the player and sets it as this view's value.
     *
     * This view calls it when the player is assigned, and while it is in a window, each time the
     * player's status or duration changes. It does not follow the position, because a value that
     * changed on every tick would make VoiceOver speak continuously. So the position read out is
     * the one from the last change. An application that wants a fresh position, for example after
     * a seek, calls this beside its own controls.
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
        setAccessibilityValue(text)
        // With the controls on, the picture inside them is the element VoiceOver meets as the video.
        controlsOverlay?.picture?.let { picture ->
            picture.setAccessibilityLabel(accessibilityVideoLabel)
            picture.setAccessibilityValue(text)
        }
    }

    /** Frames delivered to this view's layer, across every renderer this view has built. */
    public val presentedFrames: Long
        get() = presentedBefore + (binding.activeSession?.presentedFrames ?: 0L)

    /** Frames replaced by a newer one before they could be shown. See the renderer's own docs. */
    public val supersededFrames: Long
        get() = supersededBefore + (binding.activeSession?.supersededFrames ?: 0L)

    /** Frames that reached no layer for a reason other than being superseded. */
    public val failedFrames: Long
        get() = failedBefore + (binding.activeSession?.failedFrames ?: 0L)

    /** Permanently releases this view's renderer pairing. The player itself remains caller-owned. */
    public fun release() {
        player = null
    }

    /**
     * True while the VISIBLE layer holds a picture. The CG layer's close never clears the last
     * delivered contents; a CAMetalLayer keeps its last presented drawable on the glass the
     * same way. Presentation evidence, not playback state.
     *
     * The answer is about the layer the newest generation chose, never about the
     * cumulative frame count, which mixes generations that drew into the other layer entirely.
     */
    public val hasPicture: Boolean
        get() = when (showingMetal) {
            true -> metalPresentedBefore + liveGenerationPresented > 0L
            false -> videoLayer.contents != null
            null -> false
        }

    /** Takes the last picture off the glass, so a player set later does not start behind it (#1390). */
    private fun dropPicture() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        for (layer in listOf(videoLayer, metalLayer)) {
            layer.hidden = true
            layer.contents = null
        }
        CATransaction.commit()
        metalPresentedBefore = 0L
        showingMetal = null
    }

    /** Frames the live generation has presented, or zero between generations. */
    private val liveGenerationPresented: Long
        get() = binding.activeSession?.presentedFrames ?: 0L

    init {
        // VoiceOver saw an unlabelled rectangle. UpdatesFrequently tells it not to re-announce
        // the value on every change, which is what a moving position would otherwise do.
        setIsAccessibilityElement(true)
        setAccessibilityLabel(accessibilityVideoLabel)
        setAccessibilityTraits(UIAccessibilityTraitUpdatesFrequently)
        backgroundColor = UIColor.blackColor
        // The frame shown while a resize settles keeps its shape instead of being stretched (#735).
        metalLayer.contentsGravity = kCAGravityResizeAspect
        for (host in listOf(videoHost, metalHost)) {
            // The hosts only carry the layers: taps and VoiceOver belong to this view.
            host.userInteractionEnabled = false
            host.setAccessibilityElementsHidden(true)
            addSubview(host)
        }
        posterImage.backgroundColor = UIColor.blackColor
        posterImage.clipsToBounds = true
        posterImage.setHidden(true)
        posterImage.setAccessibilityElementsHidden(true)
        addSubview(posterImage)
        // Neither layer shows anything until a renderer generation claims one.
        videoLayer.hidden = true
        metalLayer.hidden = true
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        // Disable the implicit animation, or every rotation shows the video sliding into place.
        CATransaction.begin()
        try {
            CATransaction.setDisableActions(true)
            videoHost.setFrame(bounds)
            metalHost.setFrame(bounds)
            // Each host sizes its layer, the content scale and the Metal drawable in physical pixels
            // in its own layout. That runs now, before the renderer draws again at the new size.
            videoHost.layoutIfNeeded()
            metalHost.layoutIfNeeded()
            val scale = window?.screen?.scale ?: UIScreen.mainScreen.scale
            bounds.useContents {
                // The renderer draws its kept picture again at the new size, so a rotation while
                // paused does not leave the old drawable stretched over the new bounds (#735).
                binding.activeSession?.setViewport(size.width.toInt(), size.height.toInt(), scale.toFloat())
            }
        } finally {
            CATransaction.commit()
        }
        posterImage.setFrame(bounds)
        controlsOverlay?.view?.setFrame(bounds)
    }

    /** True for the view [KitePlayerExternalDisplay] puts on an external screen, which never yields. */
    internal var external: Boolean = false

    private var externalWatch: AutoCloseable? = null

    /**
     * While this view's player shows on an external display, this phone view drops its renderer and
     * shows black, and it takes the picture back when the display lets go (#698).
     */
    private fun followExternalDisplay() {
        if (external) return
        if (window != null && player != null) {
            if (externalWatch == null) externalWatch = listenForExternalDisplays { followExternalDisplay() }
        } else {
            externalWatch?.close()
            externalWatch = null
        }
        val away = showsOnExternalDisplay(player)
        if (window != null && !away) binding.surfaceReady() else binding.surfaceGone()
        // Both layers keep their last picture on the glass, so the phone shows black while away.
        if (away) {
            videoLayer.hidden = true
            metalLayer.hidden = true
        }
    }

    override fun didMoveToWindow() {
        super.didMoveToWindow()
        // A window is this platform's "surface ready"; leaving it is the teardown boundary,
        // because Kotlin/Native exposes no overridable deinit to do it any later.
        if (external) {
            if (window != null) binding.surfaceReady() else binding.surfaceGone()
        } else {
            followExternalDisplay()
        }
        displayAwake.onScreen = window != null
        watchPlayer()
        // The controls follow the player's state and progress, so a view out of its window drops
        // them rather than building a snapshot on every tick for nobody (#941).
        if (window == null) dropControls() else if (controlsOverlay == null) rebuildControls()
    }
}
