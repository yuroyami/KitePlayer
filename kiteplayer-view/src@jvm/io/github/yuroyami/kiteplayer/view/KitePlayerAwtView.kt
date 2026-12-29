@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.VideoSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import io.github.yuroyami.kitecanvas.surface.SurfaceCanvas
import io.github.yuroyami.kitecanvas.surface.SurfaceSize
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.WindowStateListener
import java.util.EnumMap
import javax.accessibility.Accessible
import javax.accessibility.AccessibleContext
import javax.swing.SwingUtilities
import kotlin.time.Duration

/**
 * A desktop player view: an ordinary AWT canvas that a renderer paints video into.
 *
 * It exists for the reason the Android and iOS views exist. A platform component painted by its
 * own thread keeps its frame rate when the surrounding UI is busy, where video drawn as part of
 * the UI's own scene stops when that scene stops. On desktop that is the difference between a
 * heavy Compose window stuttering the picture and not.
 *
 * A view with no [rendererFactory] of its own uses [PlayerViewDefaults.rendererFactory], which the
 * `kiteplayer` module's `KitePlayer(config)` sets when it builds a player on the FFmpeg backend, so
 * `view.player = player` is the whole setup; see that object for the rule.
 * The renderer is attached as soon as the player and a factory exist, before the canvas has a peer,
 * so a renderer-coupled decoder can take part in decoder selection; the canvas is then handed over
 * and taken back as AWT creates and destroys the peer. Unlike the Android view there is no separate subtitle component: a desktop
 * renderer composites overlays into the same canvas, which is what the engine's overlay contract
 * already expects of it.
 *
 * **Compose content drawn over this view cannot receive mouse input, and that is a platform rule
 * rather than a bug here.** macOS delivers a click to the topmost NATIVE view under the pointer,
 * and this canvas is one; anything Compose paints above it afterwards is invisible to that
 * decision. Controls that must be clickable ON TOP of video belong in a borderless window owned by
 * this view's window, which is measurably the only arrangement that works. Controls that do not
 * overlap the video need nothing special. Measured across seven arrangements, in
 * `kiteplayer-sample-desktop/INTEROP-SPIKE.md`.
 *
 * Call [release] when the owner is permanently destroyed. Removing the canvas from its container
 * is not proof it will not be reused, so that alone does not release it.
 *
 * All members must be used from the AWT event dispatch thread, which is where the lifecycle
 * callbacks that drive this arrive.
 */
public open class KitePlayerAwtView : SurfaceCanvas() {

    private val ledger = AwtViewLedger()

    private val missingRenderer = MissingRendererNotice("KitePlayerAwtView")

    internal val binding = SurfaceBinding<KitePlayer, AwtPlayerViewRenderer>(
        createSession = {
            (rendererFactory ?: PlayerViewDefaults.rendererFactory ?: run { missingRenderer.note(); null })?.let { factory ->
                val renderer = factory.create(
                    onVideoGeometry = { size, rotationDegrees ->
                        ledger.geometry(size.displayAspect, rotationDegrees)
                        floatingWindow?.shapeChanged()
                    },
                )
                try {
                    renderer.setCanvas(rendererCanvas())
                    (renderer as? AwtControlsCanvas)?.setControlsPainter(framePainter())
                    renderer
                } catch (configurationFailure: Throwable) {
                    // Not yet known to SurfaceBinding, so that binding cannot roll it back.
                    // Close it here before propagating the failed construction, exactly as the
                    // Android view does for the same reason.
                    try {
                        renderer.close()
                    } catch (closeFailure: Throwable) {
                        if (closeFailure !== configurationFailure) {
                            configurationFailure.addSuppressed(closeFailure)
                        }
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
                // The ordinary teardown order closes the player before clearing the view, and a
                // closed player refuses every command including this one. Closing already
                // detached everything, so there is nothing left to undo.
            }
        },
        close = { renderer ->
            try {
                renderer.close()
            } finally {
                ledger.absorb(renderer)
            }
        },
        // Headless-capable, like the Android view: the renderer exists as soon as the player does
        // so its decoder factory can be consulted, and losing the canvas does not end it.
        sessionNeedsSurface = false,
    )

    /**
     * Creates the renderer attached to [player]. Null uses [PlayerViewDefaults.rendererFactory], and
     * the view stays headless when that is null too.
     *
     * Replacing the factory closes and detaches the current renderer before creating its
     * replacement.
     */
    public var rendererFactory: AwtPlayerViewRendererFactory? = null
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
        }

    /**
     * Draws default controls over the picture: play and pause, previous and next for a queue, the
     * seek bar with its buffered ranges, the times, the volume, menus for the audio and subtitle
     * tracks, the quality and the speed, and picture in picture and full screen buttons when
     * [onPictureInPicture] and [onFullScreen] are set. False by default.
     *
     * They are painted into the canvas with Java2D, so they need a renderer that is an
     * [AwtControlsCanvas], as the default one is. A click on the picture shows or hides them, and
     * they hide by themselves while the player plays. Space plays or pauses, the left and right
     * arrows move ten seconds, the up and down arrows change the volume, M mutes and F asks for
     * full screen. N and B open the next and the previous item, A, C, Q and S open the menus of the
     * audio, the subtitles, the quality and the speed, P asks for picture in picture, L goes live
     * and R tries a failed item again. While they show, subtitles stand above them. They do what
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
            awtControls?.model?.strings = value
        }

    /** What the full screen button and the F key do, or null for no such button. The window is the application's. */
    public var onFullScreen: (() -> Unit)? = null
        set(value) {
            field = value
            awtControls?.model?.onFullScreen = value
        }

    /** Set it while your window shows the player full screen, so the button offers the way back. */
    public var isFullScreen: Boolean = false
        set(value) {
            field = value
            awtControls?.model?.isFullScreen = value
        }

    /** What the picture in picture button does, or null for no such button. See [KitePlayerPictureInPicture]. */
    public var onPictureInPicture: (() -> Unit)? = null
        set(value) {
            field = value
            awtControls?.model?.onPictureInPicture = value
        }

    /**
     * Buttons of your own in the controls, in the order they stand in: an icon, a name and an action each,
     * in the row at the top or in the one at the bottom. Assign a new list to change one while the player
     * plays. In a narrow player the ones with no place stand in the menu for more. Shift with 1 to 9 presses them
     * in the order of the list.
     */
    public var controlsButtons: List<PlayerControlsButton> = emptyList()
        set(value) {
            field = value
            awtControls?.model?.buttons = value
        }

    /** The player's own buttons to leave out of the controls, for example the speed for a live channel. */
    public var hiddenControlsButtons: Set<PlayerControlsStandardButton> = emptySet()
        set(value) {
            field = value
            awtControls?.model?.hiddenButtons = value
        }

    /** What the back button at the top does, or null for no such button. Leaving the player is the application's. */
    public var onBack: (() -> Unit)? = null
        set(value) {
            field = value
            awtControls?.model?.onBack = value
        }

    /** What the controls do beyond their buttons and their words, such as the fade of the sleep timer. */
    public var controlsOptions: PlayerControlsOptions = PlayerControlsOptions.Default
        set(value) {
            field = value
            awtControls?.model?.options = value
        }

    /** The model behind the controls, to show or hide them from code, or null while [showsControls] is false or no player is set. */
    public val controls: PlayerControlsModel? get() = awtControls?.model

    @Volatile internal var awtControls: AwtPlayerControls? = null
        private set
    private var controlsScope: CoroutineScope? = null
    private val accessibleControls = EnumMap<AwtControl, AccessibleControl>(AwtControl::class.java)
    private val accessibleOwnButtons = mutableMapOf<String, AccessibleOwnButton>()

    /** Builds the controls for the player and the switch as they stand now, and drops the old ones. */
    private fun rebuildControls() {
        awtControls?.close()
        controlsScope?.cancel()
        awtControls = null
        controlsScope = null
        accessibleControls.clear()
        accessibleOwnButtons.clear()
        val paired = player
        if (showsControls && paired != null) {
            val scope = CoroutineScope(SupervisorJob() + AwtEventThread)
            val model = PlayerControlsModel(paired, scope, controlsStrings)
            model.onFullScreen = onFullScreen
            model.isFullScreen = isFullScreen
            model.screenReaderRuns = ::accessibilityClientRuns
            model.onPictureInPicture = onPictureInPicture
            model.buttons = controlsButtons
            model.hiddenButtons = hiddenControlsButtons
            model.options = controlsOptions
            model.onBack = onBack
            controlsScope = scope
            awtControls = AwtPlayerControls(this, model, scope, ::repaintControls).also { it.paintsHere = floatingCanvas == null }
        }
        (binding.activeSession as? AwtControlsCanvas)?.setControlsPainter(framePainter())
        repaintControls()
    }

    private val awtPoster = AwtPoster {
        (binding.activeSession as? AwtControlsCanvas)?.setControlsPainter(framePainter())
        repaintControls()
    }

    /** What the renderer draws over its frames now: the poster while one stands, else the controls, else nothing. */
    private fun framePainter(): AwtControlsPainter? = if (awtPoster.isVisible) overlay else awtControls

    private val posterDriver: PosterDriver<Image> =
        PosterDriver(AwtEventThread, decode = ::pictureOf, draw = { awtPoster.draw(it, posterOptions.fade) })

    /** What each frame gets over its picture: the poster, and the controls above it. */
    private val overlay = AwtControlsPainter { graphics, width, height ->
        awtPoster.paint(graphics, width, height)
        awtControls?.paint(graphics, width, height)
    }

    /**
     * A picture over the video until the first picture of the item is there, where the view would be black (#1728). A `java.awt.Image` that is loaded, such as one from `ImageIO.read`.
     * It fits as the film does, comes back for the next item, stays when an item fails to open, and then fades away. See
     * [posterOptions] for the end and for sound alone. Null by default. The player loads nothing for it.
     */
    public var poster: Image?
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

    /** Points the poster at the player. The floating window shows it too, so it follows with no peer of its own. */
    private fun followPoster() {
        val shown = player
        when {
            shown == null -> posterDriver.unfollow()
            hasPeer || floatingCanvas != null -> posterDriver.follow(shown.state, shown.pictureShown, shown.coverArt)
            else -> posterDriver.close()
        }
    }

    private fun repaintControls() {
        val canvas = binding.activeSession as? AwtControlsCanvas
        if (canvas != null) canvas.repaintControls() else repaint()
    }

    override fun paint(g: Graphics) {
        super.paint(g)
        // A renderer that draws the controls into its frames draws its picture again here: a window
        // that comes back from the Dock or is resized during a pause asks for a paint and nothing
        // else, and the picture would stay erased (#1502).
        val session = binding.activeSession
        if (session is AwtControlsCanvas) {
            if (floatingCanvas == null) session.repaintControls()
            return
        }
        // Any other renderer keeps its picture, unless controls are drawn over the canvas here.
        if (session != null && awtControls == null && !awtPoster.isVisible) return
        // SurfaceCanvas does not clear before a paint, as java.awt.Canvas does, so the controls
        // are drawn over a cleared canvas here.
        g.clearRect(0, 0, width, height)
        (g as? Graphics2D)?.let { overlay.paint(it, width, height) }
    }

    /** What a screen reader calls this view, as its accessible name. English by default; pass a translated one. */
    public var accessibilityVideoLabel: String = DEFAULT_VIDEO_ACCESSIBILITY_LABEL
        set(value) {
            val old = field
            field = value
            getAccessibleContext().firePropertyChange(AccessibleContext.ACCESSIBLE_NAME_PROPERTY, old, value)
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

    /** The state a screen reader reads as this view's accessible description. */
    private var accessibilityState: String = accessibilityStateText(PlaybackStatus.Idle, Duration.ZERO, null)

    /**
     * Re-reads what a screen reader should say about the player and tells the platform.
     *
     * This view calls it when the player is assigned, and while it has its peer, each time the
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
            accessibilityStateFormat(snapshot.status, player?.progress?.value?.position ?: Duration.ZERO, snapshot.duration)
        }
        val old = accessibilityState
        accessibilityState = text
        if (old != text) {
            getAccessibleContext().firePropertyChange(AccessibleContext.ACCESSIBLE_DESCRIPTION_PROPERTY, old, text)
        }
    }

    private var videoAccessibleContext: AccessibleContext? = null

    override fun getAccessibleContext(): AccessibleContext =
        videoAccessibleContext ?: VideoAccessibleContext().also { videoAccessibleContext = it }

    /** The canvas's own context, with the label as its name and the state as its description. */
    private inner class VideoAccessibleContext : AccessibleAWTCanvas() {
        override fun getAccessibleName(): String = accessibilityVideoLabel

        override fun getAccessibleDescription(): String = accessibilityState

        // The controls are painted, so each part is listed here for a screen reader to reach.
        override fun getAccessibleChildrenCount(): Int {
            accessibilityAsked()
            return awtControls?.let { it.reachable().size + it.reachableOwn().size } ?: 0
        }

        override fun getAccessibleChild(i: Int): Accessible? {
            accessibilityAsked()
            val painted = awtControls ?: return null
            val controls = painted.reachable()
            val control = controls.getOrNull(i) ?: return painted.reachableOwn().getOrNull(i - controls.size)?.let { id ->
                accessibleOwnButtons.getOrPut(id) {
                    AccessibleOwnButton(painted, this@KitePlayerAwtView, id).also { it.setAccessibleParent(this@KitePlayerAwtView) }
                }
            }
            return accessibleControls.getOrPut(control) {
                AccessibleControl(painted, this@KitePlayerAwtView, control).also { it.setAccessibleParent(this@KitePlayerAwtView) }
            }
        }
    }

    /** When something last asked for the controls as accessible children, on the clock of [System.nanoTime]. */
    private var accessibilityAskedAt: Long? = null

    private fun accessibilityAsked() {
        accessibilityAskedAt = System.nanoTime()
        // The reader moves among the controls, which counts as a use of them.
        awtControls?.model?.let { if (it.state.value.visible) it.hold(false) }
    }

    /**
     * Whether a screen reader runs, as far as Java can tell (#1367): the Java Access Bridge of Windows
     * is on, or something read the controls as accessible children in the last half minute.
     */
    private fun accessibilityClientRuns(): Boolean =
        System.getProperty("javax.accessibility.assistive_technologies").orEmpty().contains("AccessBridge") ||
            accessibilityAskedAt?.let { System.nanoTime() - it < 30_000_000_000L } == true

    /** Follows the player's state for the display hold and for what a screen reader hears, only while this view has its peer and a player. */
    private var stateWatch: Job? = null

    private fun watchPlayer() {
        followPoster()
        stateWatch?.cancel()
        stateWatch = null
        val watched = player.takeIf { hasPeer }
        displayAwake.playing = playsVideo(watched?.state?.value)
        if (watched == null) return
        stateWatch = CoroutineScope(Dispatchers.Default).launch {
            var announced: Pair<PlaybackStatus, Duration?>? = null
            var playing: Boolean? = null
            watched.state.collect { snapshot ->
                // The status and the duration, never the position; see updateAccessibilityState.
                val heard = snapshot.status to snapshot.duration
                if (heard != announced) {
                    announced = heard
                    // Every member of this view belongs to the event dispatch thread.
                    EventQueue.invokeLater { if (player === watched) updateAccessibilityState() }
                }
                val plays = playsVideo(snapshot)
                if (plays != playing) {
                    playing = plays
                    EventQueue.invokeLater { if (player === watched && hasPeer) displayAwake.playing = plays }
                }
            }
        }
    }

    /**
     * Whether the display and the screen saver stay away while the player plays video and this view, or
     * its floating window, is on screen. A pause, the end, a minimised window and sound alone let it sleep.
     *
     * macOS and Windows are asked through a small program of the system, and Linux through its session bus, which
     * takes Java 16 or later. Where the system refuses, the display sleeps as it would without a player.
     */
    public var keepDisplayAwake: Boolean = true
        set(value) {
            field = value
            displayAwake.enabled = value
        }

    /** Passes each change of the hold on, which a test listens to instead. */
    internal var onDisplayHold: (Boolean) -> Unit = DesktopDisplayAwake::setHeld

    internal val displayAwake = DisplayAwakeHolder(hold = { onDisplayHold(true) }, release = { onDisplayHold(false) })

    /** The window that this view stands in, while the view listens for its minimising. */
    private var watchedWindow: Window? = null

    private val windowWatch = WindowStateListener { updateOnScreen() }

    init {
        addHierarchyListener { change ->
            val shown = (HierarchyEvent.SHOWING_CHANGED or HierarchyEvent.PARENT_CHANGED).toLong()
            if (change.changeFlags and shown != 0L) updateOnScreen()
        }
    }

    private fun updateOnScreen() {
        val window = SwingUtilities.getWindowAncestor(this)
        if (window !== watchedWindow) {
            watchedWindow?.removeWindowStateListener(windowWatch)
            watchedWindow = window
            window?.addWindowStateListener(windowWatch)
        }
        val minimised = window is Frame && window.extendedState and Frame.ICONIFIED != 0
        displayAwake.onScreen = floatingCanvas != null || (isShowing && !minimised)
    }

    /**
     * Permanently releases this view's player pairing and active renderer, and closes an open
     * [KitePlayerPictureInPicture] window. The canvas stays usable: a player set later is shown again.
     */
    public open fun release() {
        floatingWindow?.stop()
        player = null
    }

    /** The open floating window, which hears of a new shape of the picture and of [release] (#1437). */
    @Volatile internal var floatingWindow: FloatingWindow? = null

    /** Draws the held picture into the floating window's canvas again, for a paint that AWT asks of it. */
    internal fun repaintFloating() {
        if (floatingCanvas != null) (binding.activeSession as? AwtControlsCanvas)?.repaintControls()
    }

    /** Whether AWT has given this canvas its peer, as [canvasAvailable] and [canvasLost] report it. */
    private var hasPeer = false

    /**
     * The canvas of an open [KitePlayerPictureInPicture] window, or null when none is open.
     *
     * While it is set the renderer paints there, and this view's own peer events leave the renderer
     * where it is. Setting it moves the live renderer at once; clearing it hands the renderer back.
     */
    internal var floatingCanvas: Canvas? = null
        set(value) {
            if (field === value) return
            field = value
            // The floating window takes its own clicks, so the controls are not drawn into it.
            awtControls?.paintsHere = value == null
            binding.activeSession?.setCanvas(rendererCanvas())
            updateOnScreen()
            followPoster()
        }

    /**
     * The canvas the renderer should paint into: the floating window's while one is open, else this
     * view while it has a peer, else none. Renderer creation and both peer events ask this.
     */
    internal fun rendererCanvas(): Canvas? = floatingCanvas ?: this.takeIf { hasPeer }

    /** The video's display aspect as the renderer last reported it, or 0 when there is none. */
    public val videoDisplayAspect: Float get() = ledger.displayAspect

    /** The video's rotation in degrees as the renderer last reported it. */
    public val videoRotation: Int get() = ledger.rotationDegrees

    /** Frames painted onto this canvas, across every renderer this view has built. */
    public val presentedFrames: Long get() = ledger.presented(binding.activeSession)

    /** Frames replaced by a newer one before they could be drawn. */
    public val supersededFrames: Long get() = ledger.superseded(binding.activeSession)

    /** Frames that reached no canvas for a reason other than being superseded. */
    public val failedFrames: Long get() = ledger.failed(binding.activeSession)

    // SurfaceCanvas reports a ready surface once the peer exists and the size is not empty, and a
    // gone surface in removeNotify BEFORE the peer goes away, for the reason the binding's rule 1
    // gives: a renderer must not be painting into a component that is losing its peer.
    override fun onSurfaceReady(size: SurfaceSize): Unit = canvasAvailable()

    override fun onSurfaceResized(size: SurfaceSize): Unit = Unit

    // The call comes from inside paint, which already asks the renderer for its picture again (#1502).
    override fun onSurfaceRedrawNeeded(): Unit = Unit

    override fun onSurfaceGone(): Unit = canvasLost()

    /**
     * The peer exists, so the renderer may paint. Separate from the host's report so a test can drive
     * the lifecycle without a display, which is the only way this is testable on a build machine.
     */
    internal fun canvasAvailable() {
        hasPeer = true
        binding.activeSession?.setCanvas(rendererCanvas())
        binding.surfaceReady()
        watchPlayer()
    }

    /**
     * The peer is going away. Fences the renderer off this canvas before returning; a renderer
     * painting into an open floating window stays there.
     */
    internal fun canvasLost() {
        hasPeer = false
        binding.activeSession?.setCanvas(rendererCanvas())
        binding.surfaceGone()
        watchPlayer()
    }
}

/** What a view tells its open floating window. */
internal interface FloatingWindow {
    /** The picture has another shape than before, or its first one. May arrive on any thread. */
    fun shapeChanged()

    /** Closes the window and hands the picture back. */
    fun stop()
}

/**
 * Renderer adapter for [KitePlayerAwtView].
 *
 * The view owns the canvas and the renderer must not dispose it. Passing null fences all use of
 * the previous canvas before returning, which is what makes it safe for the view to let AWT
 * destroy the peer afterwards.
 */
public interface AwtPlayerViewRenderer : PlayerViewRenderer {
    public fun setCanvas(canvas: Canvas?)
}

/** Creates the desktop renderer adapter used by [KitePlayerAwtView]. */
public fun interface AwtPlayerViewRendererFactory {
    /**
     * Creates one renderer generation. The callback may arrive off the event dispatch thread; the
     * view only stores what it is given.
     */
    public fun create(
        onVideoGeometry: (VideoSize, rotationDegrees: Int) -> Unit,
    ): AwtPlayerViewRenderer
}

/**
 * The view's own bookkeeping across renderer generations, kept apart from the view so it can be
 * tested without an AWT peer or a running player.
 *
 * A renderer generation ends whenever the factory changes or the pairing is dropped, and its
 * counters die with it. What the diagnostics want is the total for the VIEW, so each ending
 * generation's counts are absorbed here first. Geometry goes the other way and is deliberately
 * reset, because a view with no renderer has no video and reporting the last one's shape would be
 * a stale answer rather than a missing one.
 */
internal class AwtViewLedger {
    private var presentedBefore = 0L
    private var supersededBefore = 0L
    private var failedBefore = 0L

    var displayAspect: Float = 0f
        private set
    var rotationDegrees: Int = 0
        private set

    fun geometry(aspect: Float, rotation: Int) {
        displayAspect = aspect
        rotationDegrees = rotation
    }

    /** Takes over a dying generation's counts and forgets its geometry. */
    fun absorb(renderer: PlayerViewRenderer) {
        presentedBefore += renderer.presentedFrames
        supersededBefore += renderer.supersededFrames
        failedBefore += renderer.failedFrames
        displayAspect = 0f
        rotationDegrees = 0
    }

    fun presented(live: PlayerViewRenderer?): Long = presentedBefore + (live?.presentedFrames ?: 0L)
    fun superseded(live: PlayerViewRenderer?): Long = supersededBefore + (live?.supersededFrames ?: 0L)
    fun failed(live: PlayerViewRenderer?): Long = failedBefore + (live?.failedFrames ?: 0L)
}
