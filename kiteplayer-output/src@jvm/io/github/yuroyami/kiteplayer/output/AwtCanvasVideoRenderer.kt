package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.FlashGuard
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.SphericalView
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SphericalLens
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFlashGuard
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.awt.Canvas
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Fills a packed integer raster with one frame's pixels, one ARGB value per pixel, no row padding.
 *
 * The seam exists for the boundary reason its Android and Web twins exist for:
 * `:kiteplayer-output` must not depend on KiteFFmpeg, so a renderer here cannot read a frame's
 * pixels itself and is handed the conversion instead. The implementation lives where KiteFFmpeg
 * is already a dependency.
 *
 * An `IntArray` rather than a `ByteArray` because that is what a `BufferedImage` of type
 * `TYPE_INT_RGB` stores, so the converted pixels land directly in the image's own backing buffer
 * with no second copy on the way to the screen.
 */
public fun interface AwtFramePainter {
    /**
     * @param destination exactly `width * height` entries, each `0xRRGGBB` with the top byte free.
     * @return false when this frame cannot be painted; the renderer counts it failed and carries on.
     */
    public fun paintArgb(frame: VideoFrame, destination: IntArray, width: Int, height: Int): Boolean

    /**
     * Whether painting [frame] rolls HDR off to standard dynamic range.
     *
     * The renderer publishes `RendererEvent.ToneMapEngaged` on the strength of this and nothing
     * else. The default is false, which is the truthful answer for a painter that does not
     * convert colour: a painter that DOES must say so, because only it can tell tone mapping
     * apart from handing HDR through untouched.
     */
    public fun toneMapped(frame: VideoFrame): Boolean = false
}

/**
 * Draws over every frame an [AwtCanvasVideoRenderer] composes, after the picture and the subtitles.
 *
 * It exists for player controls: nothing a toolkit draws can appear above a native canvas, so what
 * must show over the picture is drawn into the same frame. [paint] runs on whichever thread paints
 * the frame, with the renderer's paint lock held, so it reads only what is safe from any thread
 * and never waits.
 */
public fun interface AwtCanvasDecoration {
    /** Draws into a canvas of [width] by [height], in the canvas's own coordinates. */
    public fun paint(graphics: java.awt.Graphics2D, width: Int, height: Int)
}

/**
 * Draws frames onto an AWT canvas, on the engine's video scheduler rather than Compose's clock.
 *
 * ### Why this exists next to the Compose renderer
 *
 * Compose draws the whole window as one scene on one clock, so heavy UI work delays the picture.
 * This renderer paints a heavyweight AWT canvas off that clock through a `BufferStrategy`, which
 * the window server presents independently. Measured: with the Compose frame
 * clock choked to 8 percent of its rate, a canvas painted this way kept 100 percent of its own.
 *
 * ### The ownership rule that matters most
 *
 * Every frame handed to [present] is closed exactly once, on every path including refusal. A leak
 * here is 3.11 MB per 1080p frame, so the paths that refuse are the ones worth reading: no canvas,
 * no peer yet, a zero-sized canvas, a painter that declines the frame, and a closed renderer.
 * Each closes and counts.
 *
 * ### Where the painting happens, said plainly because it is easy to assume otherwise
 *
 * [present] converts and paints on the thread that calls it, which is the engine's video
 * scheduler. That is already independent of Compose, which is the decoupling this path exists
 * for; it is NOT independent of the engine, and a slow present slows the schedule that called it,
 * an [AwtCanvasDecoration] included, since it paints in the same call. There is no queue and no painter thread here,
 * so nothing is ever superseded inside this renderer and [supersededFrames] stays zero: the
 * counter exists because the view's ledger sums one number across every renderer it builds, and a
 * renderer with nothing to report reports nothing rather than being absent from the sum.
 *
 * Every member may be called from any thread, and the engine does so: [present] on its video
 * scheduler, [setOverlay] on the subtitle raster lane and the actor, the picture controls on the
 * actor, and a resize on the AWT event thread. One paint lock serialises every draw, and
 * [setCanvas] and [close] take it too, so a canvas handed back is fenced from the paint in flight.
 * The fence waits for that paint for at most 500 ms and then goes on without it (#691), because the
 * view calls [setCanvas] under AWT's tree lock and a paint that builds a `BufferStrategy` may want
 * that lock, so an unbounded wait could deadlock the event thread (#225). See [setCanvas] for what
 * a paint that outlives the wait can still do.
 */
public class AwtCanvasVideoRenderer(
    private val painter: AwtFramePainter,
    private val onVideoGeometry: (VideoSize, Int) -> Unit = { _, _ -> },
) : VideoRenderer {

    private val presented = AtomicLong(0)
    private val superseded = AtomicLong(0)
    private val failed = AtomicLong(0)

    public val presentedFrames: Long get() = presented.get()
    public val supersededFrames: Long get() = superseded.get()
    public val failedFrames: Long get() = failed.get()

    private val eventFlow = MutableSharedFlow<RendererEvent>(extraBufferCapacity = 8)
    override val events: Flow<RendererEvent> get() = eventFlow

    private val hdrAnnouncer = HdrAnnouncer { eventFlow.tryEmit(it) }

    private val lock = Any()
    private var canvas: Canvas? = null
    private var closed = false

    /** Holds the BufferStrategy's own size, which is why it is per renderer and not a singleton. */
    internal var presenter: CanvasPresenter = AwtCanvasPresenter()

    /** How recent a frame means the picture plays, so its next frame draws a turned view; a test widens it. */
    internal var playingWindowNanos: Long = PLAYING_WINDOW_NANOS

    /** The flash guard's clock, in nanoseconds: when each picture is painted. */
    internal var guardNanos: () -> Long = System::nanoTime

    /**
     * Held for the whole of a paint, so one thread at a time draws into the one BufferStrategy
     * (#225). Fair, so a waiting fence goes before the next frame's paint.
     */
    private val paintLock = java.util.concurrent.locks.ReentrantLock(true)

    /**
     * Waits for the paint in flight, then runs [block]. Bounded, because the view calls this under
     * AWT's tree lock, which a paint that builds a BufferStrategy may want.
     */
    private inline fun <T> fenced(block: () -> T): T {
        val held = paintLock.tryLock(CANVAS_FENCE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            return block()
        } finally {
            if (held) paintLock.unlock()
        }
    }

    /**
     * Repaints the retained picture when the canvas changes size.
     *
     * Without it a resize while PAUSED leaves the old geometry on screen until something else
     * happens to repaint: no frame is arriving to trigger one. Attached in [setCanvas] and removed
     * there and in [close], because a listener left on a canvas the view has thrown away keeps
     * this renderer alive with it.
     */
    private val resizeListener = object : java.awt.event.ComponentAdapter() {
        override fun componentResized(event: java.awt.event.ComponentEvent) {
            repaintRetained()
        }
    }

    /**
     * The last frame converted, kept so an overlay or control change can redraw without a frame.
     * Null before the first frame and after [clearPicture], when a repaint draws the background and
     * the cues alone.
     */
    private var lastImage: BufferedImage? = null

    /** The whole image behind [lastImage], before any crop: the one the next frame must not write into. */
    private var lastWhole: BufferedImage? = null

    /**
     * The image shown before [lastWhole], which the next frame of the same size is converted into
     * rather than a new one (#839). A 1080p image is 8.3 MB, which the JVM also fills with zeros.
     */
    private var spare: BufferedImage? = null
    private var lastSize: VideoSize? = null
    private var lastRotation: Int = 0
    private var lastMirrored: Boolean = false
    /** The flash guard's factor for [lastImage], so a repaint draws it as it was drawn. */
    private var lastDim: Float = 1f
    /** The full raster behind [lastImage] and where the shown part starts in it, for the view into a sphere (#587). */
    private var lastRaster: IntArray? = null
    private var lastStride: Int = 0
    private var lastLeft: Int = 0
    private var lastTop: Int = 0

    /** The projection whose view is drawn, or null while the picture draws flat. */
    private var sphere: VideoProjection? = null
    private var sphereView: SphericalView = SphericalView()

    /** The view's map and its image, used only inside a paint. */
    private val sphereRemap = SphereViewRemap()
    private var viewImage: BufferedImage? = null

    /** When the last frame was presented, and when a paint last read the view, on [System.nanoTime]. */
    private val lastPresentNanos = AtomicLong(Long.MIN_VALUE / 2)
    private val paintReadNanos = AtomicLong(Long.MIN_VALUE / 2)
    private val repaintAskedNanos = AtomicLong(0)
    private val repaintPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The thread a turned view is redrawn on while no frame comes, made at the first turn. */
    private var lateRepaints: java.util.concurrent.ScheduledExecutorService? = null

    private var overlay: SubtitleOverlay? = null
    private var decoration: AwtCanvasDecoration? = null
    private var scaleMode: VideoScale = VideoScale.Fit
    private var transform: VideoTransform = VideoTransform.Identity

    private val flashGuard = java.util.concurrent.atomic.AtomicReference(FlashGuard.FollowSystem)

    /** Set when the picture is taken off or the mode changes, so the next picture starts the guard afresh. */
    private val guardForgets = java.util.concurrent.atomic.AtomicBoolean(false)

    @OptIn(KitePlayerLowLevelApi::class)
    private val guard = VideoFlashGuard()
    @OptIn(KitePlayerLowLevelApi::class)
    private val guardCells = FloatArray(VideoFlashGuard.MEASURES)

    /**
     * The flash guard's mode (#500). This renderer measures each picture it paints and dims it while
     * a flashing run lasts. It cannot read a system setting, so [FlashGuard.FollowSystem] is off here.
     */
    override fun setFlashGuard(mode: FlashGuard) {
        // A change of mode starts the history afresh, as taking the picture off does.
        if (flashGuard.getAndSet(mode) == mode) return
        guardForgets.set(true)
        // A paused picture held dimmed is brightened at once when the guard stops dimming, rather
        // than at the next frame, which a paused player never paints (#737).
        if (mode != FlashGuard.On) {
            val wasDimmed = synchronized(lock) { (lastDim < 1f).also { lastDim = 1f } }
            if (wasDimmed) repaintChange()
        }
    }

    /** The flash guard's factor for [pixels], measured on a sparse lattice of them: 1 when the guard is off. */
    @OptIn(KitePlayerLowLevelApi::class)
    private fun dimFor(pixels: IntArray, width: Int, height: Int): Float {
        if (flashGuard.get() != FlashGuard.On) return 1f
        return synchronized(guard) {
            if (guardForgets.getAndSet(false)) guard.reset()
            VideoFlashGuard.cellsFromPackedRgb(pixels, width, height, into = guardCells)
            guard.factorFor(guardCells, guardNanos())
        }
    }

    /** Says that this painter rolled HDR off to SDR while painting. */
    private fun announceToneMap(frame: VideoFrame) {
        if (painter.toneMapped(frame)) hdrAnnouncer.announce(frame.colorSpace.transfer.name)
    }

    override fun supports(format: PlayerPixelFormat): Boolean = true

    /** No hardware surface: the painter converts every frame on the CPU, a hardware frame through its downloaded copy. */
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

    override fun vsyncIntervalNanos(): Long? = try {
        // The default screen's mode; 0 and REFRESH_RATE_UNKNOWN both mean "no answer". Headless
        // JVMs (CI) throw, which is the same honest null.
        val rate = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
            .defaultScreenDevice.displayMode.refreshRate
        if (rate > 0) 1_000_000_000L / rate else null
    } catch (unavailable: Throwable) {
        null
    }

    override fun setViewport(width: Int, height: Int, scale: Float): Unit = Unit

    /**
     * The canvas in device pixels: its size times the scale of the screen it is on. The engine lays
     * subtitles out for this size, rule 2 of docs/subtitle-placement.md, and the presenter draws
     * them back at one overlay pixel to one device pixel. Null before a canvas with a size exists.
     */
    override val outputSize: VideoSize?
        get() {
            val target = synchronized(lock) { if (closed) null else canvas } ?: return null
            return devicePixels(target)
        }

    /** The size of [target] in the pixels of its screen, or null while it has no size. */
    private fun devicePixels(target: Canvas): VideoSize? {
        val width = target.width
        val height = target.height
        if (width <= 0 || height <= 0) return null
        val transform = target.graphicsConfiguration?.defaultTransform
        val scaleX = transform?.scaleX?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val scaleY = transform?.scaleY?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        return VideoSize((width * scaleX).roundToInt(), (height * scaleY).roundToInt())
    }

    /** The canvas has no shader, so the engine warns when a render quality is set (#769). */
    override val appliesRenderQuality: Boolean get() = false

    /** The canvas paints the decoded picture as it is, so the engine warns when picture controls are set (#610). */
    override val appliesAdjustments: Boolean get() = false

    override fun setScaleMode(mode: VideoScale) {
        synchronized(lock) { scaleMode = mode }
        repaintChange()
    }

    override fun setTransform(transform: VideoTransform) {
        val reshaped = synchronized(lock) {
            val before = this.transform.orient(lastRotation, lastMirrored).rotationDegrees
            this.transform = transform
            val after = transform.orient(lastRotation, lastMirrored).rotationDegrees
            lastSize?.takeIf { before != after }?.let { it to after }
        }
        // A turn changed while a picture is held reshapes the view at once, not with the next frame (#428).
        reshaped?.let { (size, turn) -> onVideoGeometry(size, turn) }
        repaintChange()
    }

    /** The whole sphere and a tile of it, which this renderer draws a view into on the processor (#587). */
    @OptIn(KitePlayerInternalApi::class)
    override fun projects(kind: ProjectionKind): Boolean = SphericalLens.draws(kind)

    /**
     * Draws the view into a 360 degree picture while [view] is projected, over the whole canvas, as
     * the Compose canvas path draws it: the scale mode, the framing and the picture's turn do not
     * apply, because the view's field of view is its zoom. A change redraws the retained picture at
     * once, so a paused player turns with the viewer.
     */
    @OptIn(KitePlayerInternalApi::class)
    override fun setProjection(projection: VideoProjection?, view: SphericalView) {
        val repaints = synchronized(lock) {
            if (closed) return
            val drawn = projection?.takeIf { view.projected && SphericalLens.draws(it.kind) }
            val changed = drawn != sphere || (drawn != null && view != sphereView)
            sphere = drawn
            sphereView = view
            if (!changed) return
            repaintLane()
        }
        scheduleRepaint(repaints)
    }

    /** The thread of the repaints that wait, made with the first one. Only with [lock] held. */
    private fun repaintLane(): java.util.concurrent.ScheduledExecutorService =
        lateRepaints ?: java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "kiteplayer-awt-repaint").apply { isDaemon = true }
        }.also { lateRepaints = it }

    /**
     * Redraws for a change of how the picture is shown. With a picture held it goes through
     * [scheduleRepaint]: a pinch changes the framing up to 120 times a second on the engine's actor,
     * and a paint of the whole window for each step held up play, pause and seek (#1438).
     */
    private fun repaintChange() {
        val repaints = synchronized(lock) {
            if (closed) return
            if (lastImage != null) repaintLane() else null
        }
        if (repaints == null) repaintRetained() else scheduleRepaint(repaints)
    }

    private val sharpenPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Draws the view into a 360 degree picture once more when frames stop coming, on a screen with
     * more pixels than points: at its full detail, which costs too much for each frame (#1439).
     */
    private fun sharpenWhenStill() {
        val repaints = synchronized(lock) {
            if (closed || sphere == null) return
            repaintLane()
        }
        if (!sharpenPending.compareAndSet(false, true)) return
        try {
            repaints.schedule(
                {
                    sharpenPending.set(false)
                    if (framesArrive()) sharpenWhenStill() else repaintRetained()
                },
                playingWindowNanos,
                java.util.concurrent.TimeUnit.NANOSECONDS,
            )
        } catch (closedMeanwhile: java.util.concurrent.RejectedExecutionException) {
            sharpenPending.set(false)
        }
    }

    /** Whether the last frame is so recent that the picture plays. */
    private fun framesArrive(): Boolean = System.nanoTime() - lastPresentNanos.get() < playingWindowNanos

    /**
     * Redraws the retained picture with the view and the cues as they now are, off the caller's
     * thread, because a turn builds the view's map again and the engine tells this renderer on its
     * actor. While frames arrive the next one draws the change, so the redraw waits a moment and is
     * dropped when a paint read the change after it was asked for. Changes made while one waits
     * share it.
     */
    private fun scheduleRepaint(repaints: java.util.concurrent.ScheduledExecutorService) {
        val asked = System.nanoTime()
        repaintAskedNanos.set(asked)
        if (!repaintPending.compareAndSet(false, true)) return
        val playing = asked - lastPresentNanos.get() < playingWindowNanos
        try {
            repaints.schedule(
                {
                    repaintPending.set(false)
                    if (paintReadNanos.get() < repaintAskedNanos.get()) repaintRetained()
                },
                if (playing) playingWindowNanos else 0L,
                java.util.concurrent.TimeUnit.NANOSECONDS,
            )
        } catch (closedMeanwhile: java.util.concurrent.RejectedExecutionException) {
            repaintPending.set(false)
        }
    }

    /**
     * The canvas to paint into, or null to fence all painting off the previous one.
     *
     * The view calls this with null while AWT is about to destroy the peer, so the call waits for the
     * paint in flight before it lets the previous canvas go. The wait is bounded at 500 ms (#691): the
     * view calls this under AWT's tree lock, which a paint that builds a `BufferStrategy` may want, so
     * waiting for ever could deadlock the event thread (#225). Every paint that starts after this
     * returns sees the new canvas, or none. A paint that was already running and outlives the wait,
     * which takes a stall such as a long garbage collection, keeps the previous canvas it read and
     * can still finish drawing into its `BufferStrategy` while the peer goes, where AWT drops the
     * picture or the paint fails. The picture held is painted into the new canvas off the caller's
     * thread, so a paused player shows it there too (#1502).
     */
    public fun setCanvas(canvas: Canvas?) {
        val previous = fenced {
            synchronized(lock) {
                val old = this.canvas
                this.canvas = canvas
                old
            }
        }
        if (previous !== canvas) {
            previous?.removeComponentListener(resizeListener)
            canvas?.addComponentListener(resizeListener)
            val repaints = synchronized(lock) { if (closed || canvas == null || lastImage == null) null else repaintLane() }
            if (repaints != null) scheduleRepaint(repaints)
        }
    }

    /** The reasons already said, so a file that fails on every picture says it once (#1436). */
    private val saidFailures: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun sayOnce(what: String, failure: Throwable) {
        val reason = "$what: ${failure.message ?: failure::class.simpleName}"
        if (saidFailures.size < MAX_SAID_FAILURES && saidFailures.add(reason)) KiteLog.log(LOG_TAG, reason)
    }

    /** Closes a frame that nobody will see, and counts it. */
    private fun refuse(frame: VideoFrame): Boolean {
        frame.close()
        failed.incrementAndGet()
        return false
    }

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        val target = synchronized(lock) { if (closed) null else canvas }
        if (target == null) return refuse(frame)
        val width = frame.size.width
        val height = frame.size.height
        if (width <= 0 || height <= 0) return refuse(frame)
        val image = try {
            takeSpare(width, height) ?: BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        } catch (full: OutOfMemoryError) {
            // An 8K picture takes 133 MB. Without them the picture is lost, and not the film.
            sayOnce("no memory for a ${width}x$height picture", full)
            return refuse(frame)
        }
        val raster = (image.raster.dataBuffer as java.awt.image.DataBufferInt).data
        val painted = try {
            painter.paintArgb(frame, raster, width, height)
        } catch (t: Throwable) {
            sayOnce("a ${frame.pixelFormat} picture could not be drawn", t)
            return refuse(frame)
        }
        val crop = frame.crop?.takeIf { !it.isEmpty && it.fits(width, height) }
        // The crop comes off first and shares the pixels, so everything after it, the fit, the
        // turn, the overlay and the geometry the view hears, sees only what is left (#497).
        val shown = if (crop == null) {
            image
        } else {
            image.getSubimage(crop.left, crop.top, width - crop.left - crop.right, height - crop.top - crop.bottom)
        }
        val size = frame.size.cropped(crop)
        val rotation = frame.rotationDegrees
        val mirrored = frame.mirrored
        val pts = frame.pts
        if (painted) announceToneMap(frame) else sayOnce("a ${frame.pixelFormat} picture could not be drawn", UnsupportedOperationException("the converter does not take it"))
        frame.close()
        if (!painted) {
            failed.incrementAndGet()
            return false
        }
        // Measured before it is shown, so the picture that completes a run is already dimmed.
        val dim = dimFor(raster, width, height)
        val shownTurn = synchronized(lock) {
            if (closed) {
                failed.incrementAndGet()
                return false
            }
            // The image this one replaces is the next frame's to fill, once no paint holds it.
            spare = lastWhole?.takeIf { it !== image }
            lastWhole = image
            lastImage = shown
            lastRaster = raster
            lastStride = width
            lastLeft = crop?.left ?: 0
            lastTop = crop?.top ?: 0
            lastSize = size
            lastRotation = rotation
            lastMirrored = mirrored
            lastDim = dim
            transform.orient(rotation, mirrored).rotationDegrees
        }
        lastPresentNanos.set(System.nanoTime())
        // The view shapes itself for the picture as the viewer turned it (#428).
        onVideoGeometry(size, shownTurn)
        // Counted and reported only once the strategy showed it. A canvas with no peer or no size
        // draws nothing, and the picture stays retained for the next repaint (#290).
        if (!paintNow()) {
            lastPresentNanos.set(Long.MIN_VALUE / 2)
            failed.incrementAndGet()
            return false
        }
        presented.incrementAndGet()
        if (devicePixels(target)?.let { it.width > target.width } == true) sharpenWhenStill()
        // Best effort by design: the AWT blit returned, which is the closest this path can
        // observe to pixels on glass.
        eventFlow.tryEmit(RendererEvent.FramePresented(pts, atNanos = System.nanoTime(), exact = false))
        return true
    }

    /**
     * The spare image when it has this size, for the next frame to be converted into. A paint holds
     * [paintLock] from reading the picture to showing it, and a paint that started before the
     * spare was replaced may still be drawing it, so the lock is taken once before the image is
     * handed out: no later paint can read it, because it is no longer the picture. Null when the
     * size differs, or when a paint holds the lock past the fence's limit, and the caller then
     * makes a new image.
     */
    private fun takeSpare(width: Int, height: Int): BufferedImage? {
        val candidate = synchronized(lock) {
            spare?.takeIf { it.width == width && it.height == height }.also { spare = null }
        } ?: return null
        if (!paintLock.tryLock(CANVAS_FENCE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
        paintLock.unlock()
        reused.incrementAndGet()
        return candidate
    }

    /** Spare images handed out instead of new ones. Tests only. */
    internal val reusedImages: Long get() = reused.get()
    private val reused = java.util.concurrent.atomic.AtomicLong()

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        synchronized(lock) {
            if (closed) return
            this.overlay = overlay
            // An animated subtitle changes with each picture, and a paint of its own would draw every
            // picture twice (#1508). While frames arrive the next one carries the change.
            if (lastImage != null && System.nanoTime() - lastPresentNanos.get() < playingWindowNanos) repaintLane() else null
        }.let { repaints -> if (repaints == null) repaintRetained() else scheduleRepaint(repaints) }
    }

    /**
     * What to draw over every frame, or null for nothing. The retained picture is painted again at
     * once, so a paused player shows the change.
     */
    public fun setDecoration(decoration: AwtCanvasDecoration?) {
        synchronized(lock) {
            if (closed) return
            this.decoration = decoration
        }
        repaintRetained()
    }

    /** Paints the retained picture again, for a decoration that has something new to draw. */
    public fun repaint() {
        repaintRetained()
    }

    /**
     * Forgets the retained picture and paints the background with the cues over it (#530). There is
     * no queue here, so the retained picture is the only frame there is to forget.
     */
    override fun clearPicture() {
        synchronized(lock) {
            if (closed) return
            lastImage = null
            lastRaster = null
            lastSize = null
            // The taken-off picture can be the next frame's to fill, as a replaced one is.
            spare = lastWhole
            lastWhole = null
        }
        guardForgets.set(true)
        paintNow()
    }

    /**
     * Redraws what is already on screen, the picture or, with none, the background.
     *
     * A paused player still changes what should be visible: a subtitle cue arrives or leaves, the
     * scale mode changes, the picture controls move, and a sound with no picture can carry cues
     * too. Without this the screen would keep the old composition until the next frame, which for
     * a paused player is forever.
     */
    private fun repaintRetained() {
        val open = synchronized(lock) { !closed }
        if (open) paintNow()
    }

    /**
     * Paints the retained picture, or the background with none, and answers true only when it reached
     * the screen. A canvas that goes away in the middle of a paint makes AWT throw, and that costs
     * this one paint and not the playback (#1436).
     */
    private fun paintNow(): Boolean {
        paintLock.lock()
        try {
            return paintHeld()
        } catch (gone: RuntimeException) {
            sayOnce("a paint into the canvas failed", gone)
            return false
        } finally {
            paintLock.unlock()
        }
    }

    /** Only with [paintLock] held. */
    private fun paintHeld(): Boolean {
        val target: Canvas
        val image: BufferedImage?
        val size: VideoSize?
        val rotation: Int
        val mirrored: Boolean
        val mode: VideoScale
        val currentTransform: VideoTransform
        val dim: Float
        val over: AwtCanvasDecoration?
        val raster: IntArray?
        val stride: Int
        val left: Int
        val top: Int
        val projection: VideoProjection?
        val view: SphericalView
        synchronized(lock) {
            if (closed) return false
            target = canvas ?: return false
            image = lastImage
            raster = lastRaster
            stride = lastStride
            left = lastLeft
            top = lastTop
            projection = sphere
            view = sphereView
            paintReadNanos.set(System.nanoTime())
            size = lastSize
            rotation = lastRotation
            mirrored = lastMirrored
            mode = scaleMode
            currentTransform = transform
            dim = lastDim
            over = decoration
        }
        if (!target.isDisplayable) return false
        if (image == null || size == null) return presenter.present(target, null, null, overlaySnapshot(), 1f, over)
        if (projection != null && raster != null) {
            return paintSphereView(target, raster, stride, left, top, size, projection, view, dim, over)
        }
        val layout = frameLayout(
            canvasWidth = target.width,
            canvasHeight = target.height,
            size = size,
            rotationDegrees = rotation,
            mode = mode,
            transform = currentTransform,
            mirrored = mirrored,
        ) ?: return false
        return presenter.present(target, image, layout, overlaySnapshot(), dim, over)
    }

    private fun overlaySnapshot(): SubtitleOverlay? = synchronized(lock) { overlay }

    /**
     * Draws the view into the retained picture and hands it to the presenter as a picture that
     * fills the canvas. It is drawn at the canvas's size, or at the picture's own detail when that
     * is less, and the presenter's bilinear scale fills the rest (see [SphereViewRemap.viewSize]).
     * On a screen with more pixels than points the size counts pixels while the picture stands, and
     * points while frames arrive, which costs a quarter on a screen with a scale of 2 (#1439).
     * Only with [paintLock] held, which is what keeps [sphereRemap] and [viewImage] to one paint at
     * a time.
     */
    private fun paintSphereView(
        target: Canvas,
        raster: IntArray,
        stride: Int,
        left: Int,
        top: Int,
        size: VideoSize,
        projection: VideoProjection,
        view: SphericalView,
        dim: Float,
        over: AwtCanvasDecoration?,
    ): Boolean {
        val canvasWidth = target.width
        val canvasHeight = target.height
        if (canvasWidth <= 0 || canvasHeight <= 0) return false
        val room = devicePixels(target)?.takeIf { !framesArrive() } ?: VideoSize(canvasWidth, canvasHeight)
        val (width, height) = SphereViewRemap.viewSize(room.width, room.height, size.width, projection, view)
        val drawn = viewImage?.takeIf { it.width == width && it.height == height }
            ?: BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also { viewImage = it }
        val pixels = (drawn.raster.dataBuffer as java.awt.image.DataBufferInt).data
        sphereRemap.draw(raster, stride, left, top, size.width, size.height, projection, view, pixels, width, height)
        val layout = frameLayout(canvasWidth, canvasHeight, VideoSize(width, height), rotationDegrees = 0, mode = VideoScale.Stretch)
            ?: return false
        return presenter.present(target, drawn, layout, overlaySnapshot(), dim, over)
    }

    /** Lets the canvas go and stops painting, after the paint in flight, waited for as [setCanvas] does. */
    override fun close() {
        fenced { closeFenced() }
    }

    private fun closeFenced() {
        val released = synchronized(lock) {
            if (closed) return
            closed = true
            lateRepaints?.shutdownNow()
            lateRepaints = null
            val old = canvas
            canvas = null
            lastImage = null
            lastRaster = null
            lastWhole = null
            spare = null
            viewImage = null
            lastSize = null
            overlay = null
            decoration = null
            old
        }
        released?.removeComponentListener(resizeListener)
    }
}

/** How long [AwtCanvasVideoRenderer.setCanvas] and its close wait for a paint in flight. */
private const val CANVAS_FENCE_TIMEOUT_MS = 500L

private const val LOG_TAG = "KitePlayer/awt"

/** Enough different reasons to say; a message that carries a changing number must not fill the log. */
private const val MAX_SAID_FAILURES = 16

/** A frame within this long means the picture plays, and its next frame will draw a turned view. */
private const val PLAYING_WINDOW_NANOS = 100_000_000L
