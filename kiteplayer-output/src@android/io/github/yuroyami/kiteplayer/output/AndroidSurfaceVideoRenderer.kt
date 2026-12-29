package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.DisplayRateMatch
import io.github.yuroyami.kiteplayer.spi.SphericalLens
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.toAndroidBitmap
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import kotlin.math.roundToInt
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.HdrPolicy
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.coverageBitmap
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Draws frames into a [Surface] the caller owns.
 *
 * The conversion from the decoder's pixel format to RGBA is supplied by the caller through [convert],
 * because it lives in whichever backend produced the frame. This module knows how to put pixels on a
 * Surface and nothing about how they were decoded, which is why the converter arrives as a function
 * rather than as a dependency.
 *
 * ### The Surface belongs to the caller
 *
 * The constructor stores the Surface and never calls `release()` on it, because it never owned it: it
 * belongs to whichever view, window or codec handed it over, and that owner releases it on its own
 * schedule. The one rule the caller has to keep is the other side of the same coin: close this
 * renderer before releasing or replacing the Surface. [close] waits for a lock or a post already in
 * flight, so once it returns nothing here will touch the Surface again. Releasing it first instead
 * leaves this renderer drawing into a dead handle, which on Android is not an exception but a native
 * abort.
 *
 * ### Why it has its own worker
 *
 * Converting a frame on the CPU and pushing it through a software canvas costs milliseconds, and at
 * 1080p enough of them that doing it inside [present] starves everything: the presentation schedule
 * slips, and with the process saturated the audio feeder cannot keep the device fed either. So
 * [present] hands the frame to a worker and returns at once, which is what the renderer contract
 * allows for exactly this reason.
 *
 * Only the newest frame is kept. When the renderer cannot keep up, a new frame replaces the one still
 * waiting rather than a queue building, which is the right trade for a slow renderer: the engine's
 * schedule stays intact and the picture updates as often as this renderer manages, instead of the
 * whole player being dragged down to its speed. The one slot is written out by hand rather than taken
 * from a conflated channel, because a conflated channel discards the displaced element silently, and a
 * silently discarded frame is a decoder buffer that is never closed and never counted. Owning the slot
 * means the displaced frame is closed and counted, which is both correct and visible in
 * [supersededFrames].
 *
 * ### One seam for Android graphics
 *
 * Every `Surface`, `Canvas` and `Bitmap` call sits behind [CanvasTarget], and everything above that
 * seam is ordinary Kotlin: the ownership rules, the byte validation and the geometry. That
 * is what lets the whole of this class be tested on a development machine, where the Android graphics
 * classes exist as stubs that throw the moment they are called. The real Surface is proved separately,
 * once, by a device test.
 *
 * ### The rules this obeys
 *
 * The frame belongs to this renderer from the moment [present] is called and is closed exactly once,
 * including when it is superseded before being drawn, when conversion fails, and when the renderer is
 * closed while it is still in hand. Losing the Surface is an event and not an exception: the renderer
 * refuses frames while it is gone, counts them, says so once through [events], and starts drawing again
 * by itself when a lock next succeeds. It never calls back into the player and never stops playback,
 * because a backgrounded window should not stop the sound.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
public class AndroidSurfaceVideoRenderer internal constructor(
    /** Converts a frame to tightly packed RGBA, one byte per component, no row padding. */
    private val convert: (VideoFrame) -> ByteArray,
    /** Where finished pictures go. Production locks a real Surface; a host test records the calls. */
    private val target: CanvasTarget,
    /** Present only for renderer generations that can negotiate direct MediaCodec output. */
    private val codecTarget: MediaCodecSurfaceTarget? = null,
    /** A separate UI layer used when MediaCodec owns the video Surface. */
    private val overlayConsumer: ((SubtitleOverlay?) -> Unit)? = null,
    /** Keeps the view geometry in step with both direct and software decoder output. */
    geometryConsumer: ((VideoSize, Int, PictureCrop?) -> Unit)? = null,
    /** Whether [convert] rolls this frame's HDR off to SDR. See the public constructors. */
    private val toneMapped: (VideoFrame) -> Boolean = { false },
    /** The flash guard's clock, in nanoseconds: when each picture is drawn. A host test passes its own. */
    private val flashNanos: () -> Long = System::nanoTime,
    /** The Android version, which decides whether MediaCodec reports each shown frame. A host test passes its own. */
    sdkInt: Int = Build.VERSION.SDK_INT,
) : VideoRenderer {

    /**
     * The renderer as a caller builds it: pictures are drawn into [surface] from this renderer's own
     * thread.
     *
     * [surface] is stored and never released here. Close this renderer before releasing or replacing
     * it.
     *
     * This renderer draws software-decoded frames only: MediaCodec never writes into [surface], no
     * HDR shows, the display is not asked for the rate of the video, and [setSurface] throws. For
     * those, use the constructor that takes `onOverlay` and give the Surface to [setSurface].
     *
     * Give the Surface a format of 8 bits for each channel, such as `PixelFormat.RGBX_8888`. A plain
     * `SurfaceView` has RGB 565, which shows bands in skies and dark scenes (#1397).
     *
     * @param convert converts a frame to tightly packed RGBA, one byte per component, no row padding.
     *   It may give the same array each time. The renderer reads the array until its next call, to draw
     *   a held picture again.
     */
    public constructor(
        surface: Surface,
        convert: (VideoFrame) -> ByteArray,
    ) : this(convert = convert, target = SurfaceCanvasTarget(surface))

    /**
     * Builds a renderer before its display Surface exists.
     *
     * Attach this renderer before opening media so its paired MediaCodec factory participates in
     * decoder selection, then forward every Surface lifecycle change through [setSurface]. Software
     * frames still use [convert] as a fallback. [onOverlay] should draw into a separate view above the
     * Surface because MediaCodec owns the video Surface while the direct path is active.
     *
     * [toneMapped] answers whether [convert] rolls a frame's HDR off to SDR, because only the
     * converter knows. The renderer then reports `RendererEvent.ToneMapEngaged`. The default
     * answers false, for a converter that never tone maps.
     *
     * [onVideoGeometry] hears the stored size, the turn and the crop of the pictures MediaCodec
     * writes straight into the Surface. Nothing draws those pictures, so the view that owns the
     * Surface is what hides the cropped edges (#497).
     */
    public constructor(
        convert: (VideoFrame) -> ByteArray,
        onOverlay: (SubtitleOverlay?) -> Unit,
        onVideoGeometry: (VideoSize, Int, PictureCrop?) -> Unit = { _, _, _ -> },
        toneMapped: (VideoFrame) -> Boolean = { false },
    ) : this(
        convert = convert,
        targets = AndroidSurfaceTargets(null, onVideoGeometry),
        overlayConsumer = onOverlay,
        toneMapped = toneMapped,
    )

    private constructor(
        convert: (VideoFrame) -> ByteArray,
        targets: AndroidSurfaceTargets,
        overlayConsumer: ((SubtitleOverlay?) -> Unit)? = null,
        toneMapped: (VideoFrame) -> Boolean,
    ) : this(
        convert = convert,
        target = targets.canvas,
        codecTarget = targets.codec,
        overlayConsumer = overlayConsumer,
        geometryConsumer = targets.geometryConsumer,
        toneMapped = toneMapped,
    )

    /** The one door to the view's layout, for the direct and the software picture (#1414). */
    private val geometry: ViewGeometryReporter? = geometryConsumer?.let(::ViewGeometryReporter)

    init {
        geometry?.let { codecTarget?.reportGeometryTo(it::picture) }
    }

    private val presented = atomic(0L)
    private val superseded = atomic(0L)
    private val failed = atomic(0L)
    private val reportsEveryRender = mediaCodecReportsEveryRender(sdkInt)
    private val lost = atomic(0L)

    /** Set once a frame with no report for each frame was shown: a posted canvas, or MediaCodec before Android 14. */
    private val unreported = atomic(false)
    private val closed = atomic(false)

    /** The single frame waiting to be drawn. Newest wins, and the displaced one is closed here. */
    private val pending = atomic<VideoFrame?>(null)

    /**
     * Orders the worker's take of a frame and its last look before drawing against [clearPicture]:
     * a frame taken under one [pictureEpoch] is not drawn once the epoch has moved on.
     */
    private val pictureLock = Any()

    /** Moved on by each [clearPicture]. Read and written only under [pictureLock]. */
    private var pictureEpoch = 0L

    /**
     * True from a clear until a picture of the current [pictureEpoch] is drawn. While it holds, a
     * subtitle change redraws the black canvas with the new cues, because no frame is coming to
     * carry them. Read and written only under [pictureLock].
     */
    private var pictureCleared = false

    /** The [pictureEpoch] whose clear the worker has shown. Worker thread only. */
    private var blankedEpoch = 0L

    /** The cues the worker last drew over the background, or null for none. Worker thread only. */
    private var blankedCues: SubtitleOverlay? = null

    /** The overlay to composite above the picture. Written by the engine, read by the worker. */
    private val overlay = atomic<SubtitleOverlay?>(null)

    /** The ruling scale mode; written by the engine, read at each draw. */
    private val scaleMode = atomic(io.github.yuroyami.kiteplayer.VideoScale.Fit)

    /** The ruling framing controls, under the same ownership as the scale mode. */
    private val videoTransform = atomic(io.github.yuroyami.kiteplayer.VideoTransform.Identity)

    /**
     * The engine's picture controls as Android's colour-matrix convention (offsets 0..255), or
     * null for neutral. Baked here, once per setting; the drawing thread hands the CURRENT value
     * to the target before each frame, and the target rebuilds its paint filter only on change.
     */
    private val videoColorMatrix = atomic<FloatArray?>(null)

    /** The picture controls while their gamma is not 1: a colour filter has no power curve, so the pixels take them (#1424). */
    private val pixelAdjustments = atomic<io.github.yuroyami.kiteplayer.VideoAdjustments?>(null)

    /** Reusable bytes for [pixelAdjustments]. Worker thread only. */
    private var adjustedRgba = EMPTY_BYTES

    /** The size of the last canvas the worker locked. The overlay drawn into it covers it whole. */
    private val lastCanvasSize = atomic<VideoSize?>(null)

    /** The size a host gave through [setViewport], in pixels, or null before it says anything. */
    private val hostViewport = atomic<VideoSize?>(null)

    /** Wakes the worker. Conflated, so a signal sent before it waits is kept rather than lost. */
    private val signal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** True between a lost Surface and the next successful post, so each transition is reported once. */
    private val surfaceIsLost = atomic(false)

    /**
     * The last few transitions are replayed, so a collector that attaches after the Surface went away
     * still learns that it did. A renderer that only ever spoke to whoever was already listening would
     * report surface loss to nobody in the one case it matters, which is a loss that happens at startup.
     */
    private val eventFlow = MutableSharedFlow<RendererEvent>(
        replay = 8,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<RendererEvent> = eventFlow.asSharedFlow()

    private val hdrAnnouncer = HdrAnnouncer { eventFlow.tryEmit(it) }

    /**
     * How the last software picture was drawn, so a change of its look draws it again from
     * those pixels (#541), or null when no software picture is on screen. Worker thread only.
     */
    private var held: HeldPicture? = null

    private class HeldPicture(
        /** The converter's own array, which it leaves alone until the next frame. */
        val rgba: ByteArray,
        val size: VideoSize,
        val rotationDegrees: Int,
        val mirrored: Boolean,
        val framePts: Pts,
        val crop: PictureCrop?,
        val epoch: Long,
        /** The flash guard's factor the picture was drawn with. */
        val flashFactor: Float,
    )

    private val flashGuardOn = atomic(false)

    /** Set when the picture is taken off or the mode changes, so the next picture starts the guard afresh. */
    private val flashGuardForgets = atomic(false)

    /** The flash guard (#500) and whether it ran on the last picture. Worker thread only. */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private val flashGuard = io.github.yuroyami.kiteplayer.spi.VideoFlashGuard()
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private val flashCells = FloatArray(io.github.yuroyami.kiteplayer.spi.VideoFlashGuard.MEASURES)
    private var flashGuarding = false

    /**
     * The flash guard's mode (#500). The software path measures each picture it converts and dims it
     * while a flashing run lasts. A MediaCodec picture released to the Surface has no stage to dim
     * it in, so while the guard is on MediaCodec's pictures take the GL route instead, where a GL
     * pass measures and dims each one (#562); the engine builds the decoder again at each change,
     * because [flashGuardChoosesDecoder] answers true. Android has no system setting to follow, so
     * `FollowSystem` is off here.
     */
    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        val on = mode == io.github.yuroyami.kiteplayer.FlashGuard.On
        if (flashGuardOn.getAndSet(on) != on) {
            flashGuardForgets.value = true
            activeWindow.value?.forgetFlashes()
            // A held picture is drawn again, so turning the guard off undims it at once.
            requestRedraw()
        }
    }

    /** The flash guard's factor for [picture], measured on a sparse lattice of it. Worker thread only. */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private fun flashFactorFor(picture: ByteArray, size: VideoSize): Float {
        val on = flashGuardOn.value
        val forget = flashGuardForgets.getAndSet(false)
        if (on != flashGuarding || forget) flashGuard.reset()
        flashGuarding = on
        if (!on) return 1f
        io.github.yuroyami.kiteplayer.spi.VideoFlashGuard.cellsFromRgba(picture, size.width, size.height, into = flashCells)
        return flashGuard.factorFor(flashCells, flashNanos())
    }

    /** A change of the overlay, the adjustments, the scale or the framing waits to be drawn. */
    private val redrawWanted = atomic(false)

    /** False from a MediaCodec frame until the next software picture is drawn. */
    private val softwareShowing = atomic(codecTarget == null)

    /**
     * The drawing thread, held so [close] can end it.
     *
     * `newSingleThreadContext` starts a real thread, and closing the dispatcher is the only thing that
     * stops it. A renderer that dropped this on the floor would leak one thread per instance, which for
     * a player that reopens its output on every track change is a thread per track.
     */
    private val dispatcher: CloseableCoroutineDispatcher = newSingleThreadContext("kiteplayer-surface-draw")

    private val worker = CoroutineScope(dispatcher + SupervisorJob())

    private val workerJob: Job = worker.launch {
        try {
            while (!closed.value) {
                signal.receive()
                drawPending()
                redrawHeld()
                blankIfCleared()
            }
        } catch (_: ClosedReceiveChannelException) {
            // close() closed the signal channel. That is the ordinary way out of this loop, not a fault.
        }
    }

    /**
     * Frames the display showed. From Android 14 a hardware frame counts when MediaCodec reports it
     * rendered. Before that, and for every software frame, it counts when its picture was posted to
     * the Surface, which the display can still drop.
     */
    public val presentedFrames: Long get() = presented.value

    /**
     * Frames replaced in the waiting slot by a newer one before they could be drawn, or let go
     * because the picture was taken off before they were drawn.
     *
     * A non-zero count here means this renderer is the bottleneck, not the decoder and not the clock.
     * At 1080p it will be, because both the conversion and the draw are on the CPU. That is what a
     * hardware renderer fixes.
     */
    public val supersededFrames: Long get() = superseded.value

    /**
     * Frames that reached no Surface for a reason other than being superseded: a conversion that
     * failed or returned the wrong number of bytes, a frame refused while the Surface was gone, a lock
     * or a post the Surface would not give, a draw that threw, or a frame still in hand when the
     * renderer closed. From Android 14 it also counts a hardware frame the display dropped after its
     * release, because a newer frame was shown in its place.
     */
    public val failedFrames: Long get() = failed.value

    /**
     * MediaCodec frames released to the Surface that the display never showed, counted in
     * [failedFrames] too (#139). From Android 14 MediaCodec reports each frame the display showed,
     * so a released frame with no report was lost. Before Android 14 no such report is promised,
     * so this reads null: a loss there goes unseen. A software frame gets no such report either.
     * Once this renderer has shown one, this reads null for the rest of the renderer's life.
     */
    override val lostFrames: Long? get() = if (reportsEveryRender && !unreported.value) lost.value else null

    override fun videoDecoderFactories(): List<VideoDecoderFactory> =
        codecTarget?.let { target ->
            val direct = MediaCodecVideoDecoderFactory(
                target,
                // Read at each decoder's creation, so a policy change applies from the next open.
                outputAdmission = MediaCodecOutputAdmission { requirement ->
                    directSurfaceOutputContract(requirement, toneMap = hdrPolicy.value == HdrPolicy.ToneMap)
                },
                // The viewer's turn reaches a MediaCodec picture through a new decoder, which the
                // engine builds when the turn changes (#428).
                viewerTransform = { videoTransform.value },
                // A Dolby Vision decoder of the device's own, on the direct path only (#485).
                dolbyVisionDecoders = ::listedMediaCodecDecoders,
            )
            listOf(
                ViewDecoderRoutes(
                    // The guard, or a 360 degree stream, sends MediaCodec's pictures through the GL pass.
                    wantsGl = { stream -> flashGuardOn.value || stream.projection?.let { SphericalLens.draws(it.kind) } == true },
                    direct = direct::create,
                    glDecoder = { stream, hwdec -> createGlDecoder(target, stream, hwdec) },
                    unavailable = { reason ->
                        KiteLog.log(GL_ROUTE_LOG_TAG, reason)
                        noteLostFlashGuard(reason)
                    },
                ),
            )
        }.orEmpty()

    /**
     * True on a view, where the flash guard moves MediaCodec's pictures from the view's Surface to
     * the GL route and back (#562), so the engine builds the decoder again when the guard changes.
     */
    override val flashGuardChoosesDecoder: Boolean get() = codecTarget != null

    /** The next pictures go to the Surface with nothing that dims them, so the engine warns (#1402). */
    internal fun noteLostFlashGuard(reason: String) {
        if (flashGuardOn.value) eventFlow.tryEmit(RendererEvent.FlashGuardLost(reason))
    }

    /** The view into a 360 degree picture while one is projected, or null to draw flat (#586). */
    private val sphereLook = atomic<ViewSphereLook?>(null)

    /**
     * A view's GL pass draws a view into an equirectangular picture or a tile of one (#586). The
     * pictures of such a stream take the GL route; where MediaCodec or the Android version cannot
     * give it, the route logs why and the picture plays flat. This answers false once such a flat
     * picture shows, and the engine then warns (#1399).
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    override fun projects(kind: io.github.yuroyami.kiteplayer.ProjectionKind): Boolean =
        codecTarget != null && SphericalLens.draws(kind) && !(sphereLook.value != null && flatShowing.value)

    /** True while the newest picture came from a path that only draws flat, not from the GL route. */
    private val flatShowing = atomic(false)

    /** The projection the engine told last. A new one starts with no picture of its own. */
    private val toldProjection = atomic<io.github.yuroyami.kiteplayer.VideoProjection?>(null)

    /** True while the GL route draws a view into the sphere. */
    private val projecting: Boolean
        get() = sphereLook.value != null && activeWindow.value != null && !flatShowing.value

    /** A picture went to the screen, [flat] or through the GL route. Only a change does any work. */
    private fun noteFlat(flat: Boolean) {
        if (flatShowing.getAndSet(flat) != flat) frameProjectedView()
    }

    /**
     * Gives the host the box to lay the Surface out for: all of its own while a view into the sphere
     * shows, and the picture otherwise (#1399). The host's zoom, pan and aspect are a flat picture's.
     */
    private fun frameProjectedView() {
        geometry?.project(if (projecting) hostViewport.value else null)
        tellTransform()
    }

    /** The transform the host heard last, so it lays out once for each change. */
    private val toldTransform = atomic<io.github.yuroyami.kiteplayer.VideoTransform?>(null)

    private fun tellTransform() {
        val shown = if (projecting) io.github.yuroyami.kiteplayer.VideoTransform.Identity else videoTransform.value
        if (toldTransform.getAndSet(shown) != shown) onVideoTransform?.invoke(shown)
    }

    /** Draws the view while [view] is projected, and draws the last picture again at a change of it. */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    override fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {
        val drawn = projection
            ?.takeIf { view.projected && SphericalLens.draws(it.kind) }
            ?.let { ViewSphereLook(it, view) }
        if (toldProjection.getAndSet(projection) != projection) flatShowing.value = false
        val before = sphereLook.getAndSet(drawn)
        if (before == drawn) return
        if ((before == null) != (drawn == null)) frameProjectedView()
        activeWindow.value?.redraw()
    }

    /** The GL route's pass while its decoder lives (#562), or null on the direct path. */
    private val activeWindow = atomic<ViewGlWindow?>(null)

    /**
     * A decoder whose pictures a GL pass draws into the view's Surface, dimmed while they flash
     * (#562), or null when MediaCodec cannot decode [stream] for the GL route. The decoder writes
     * into the pass's texture and leaves the turn to the pass, which can mirror too. The view
     * hears the shape of the turned picture, as it does on the direct path, so it sizes its Surface
     * and hides a container crop as before.
     */
    private suspend fun createGlDecoder(
        viewTarget: MediaCodecSurfaceTarget,
        stream: io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo,
        hwdec: io.github.yuroyami.kiteplayer.HwdecPolicy,
    ): io.github.yuroyami.kiteplayer.spi.VideoDecoder? {
        val size = stream.videoSize ?: return null
        var refusal: String? = null
        val window = ViewGlWindow(
            viewTarget = viewTarget,
            flashGuardOn = { flashGuardOn.value },
            orientation = { turn, mirrored -> videoTransform.value.orient(turn, mirrored).let { it.rotationDegrees to it.mirrored } },
            onDrawn = { shown -> if (!shown && !closed.value) superseded.incrementAndGet() },
            sphere = { sphereLook.value },
            pictureCrop = stream.cropFitting(size),
        )
        try {
            window.codecTarget.reportGeometryOnto(viewTarget) {
                videoTransform.value.orient(stream.rotationDegrees, stream.mirrored).rotationDegrees
            }
            val factory = MediaCodecVideoDecoderFactory(
                window.codecTarget,
                applyCodecRotation = false,
                outputAdmission = MediaCodecOutputAdmission { requirement ->
                    val route = chooseViewVideoRoute(
                        requirement,
                        flashGuardOn = flashGuardOn.value,
                        projection = stream.projection?.kind,
                        toneMapDirect = hdrPolicy.value == HdrPolicy.ToneMap,
                    )
                    refusal = route.unavailable
                    route.contract.takeIf { route.glWindow }
                },
            )
            val decoder = factory.create(stream, hwdec)
            if (decoder == null) {
                window.close()
                return null
            }
            activeWindow.value = window
            flatShowing.value = false
            frameProjectedView()
            return GlRouteDecoder(decoder, window) { activeWindow.compareAndSet(window, null) }
        } catch (failure: Throwable) {
            window.close()
            // The route knows what the viewer loses, and the decoder only that it has no output.
            if (failure is Exception && failure !is kotlinx.coroutines.CancellationException) {
                refusal?.let { throw IllegalStateException(it, failure) }
            }
            throw failure
        }
    }

    /** Closes the GL route's pass after its decoder, which writes into it. */
    private class GlRouteDecoder(
        private val delegate: io.github.yuroyami.kiteplayer.spi.VideoDecoder,
        private val window: ViewGlWindow,
        private val onClosed: () -> Unit,
    ) : io.github.yuroyami.kiteplayer.spi.VideoDecoder by delegate {
        override fun close() {
            try {
                delegate.close()
            } finally {
                onClosed()
                window.close()
            }
        }
    }

    private val hdrPolicy = atomic(HdrPolicy.Auto)

    /**
     * HDR from the decoder goes to the Surface as it is under [HdrPolicy.Auto], and the system shows
     * it as HDR on a display that can. Under [HdrPolicy.ToneMap] the next open asks MediaCodec for
     * SDR, and a software frame is tone mapped by the converter either way.
     */
    override fun setHdrPolicy(policy: HdrPolicy) {
        hdrPolicy.value = policy
    }

    /** What the display can show of HDR, fed by the view; null until it says. */
    private val displayHdr = atomic<DisplayHdr?>(null)

    private class DisplayHdr(val types: IntArray, val headroom: Float)

    /**
     * What the display this renderer's Surface is on can show of HDR: the `Display.HdrCapabilities`
     * types it supports and how far beyond standard white it goes now, or 1 when unknown. Fed by the
     * view, because a Surface does not know its display. Until it is fed, the renderer reports
     * nothing about HDR on the direct path, where only the display decides.
     */
    public fun setDisplayHdr(types: IntArray, headroom: Float) {
        displayHdr.value = DisplayHdr(types.copyOf(), headroom.coerceAtLeast(1f))
    }

    /**
     * True when HDR shows as HDR here (#447): under [HdrPolicy.Auto], on the direct codec path,
     * which hands the codec's HDR to the system, and on a display that says it supports PQ or HLG.
     * The software path tone maps every frame, and a display the view has not described yet counts
     * as standard range, so the variant choice keeps SDR until the view says otherwise. The flash
     * guard needs pictures in standard range too, so it asks for the SDR variant (#1402).
     */
    override val showsHdr: Boolean
        get() = hdrPolicy.value == HdrPolicy.Auto && !flashGuardOn.value && codecTarget != null &&
            displayShowsHdr(displayHdr.value?.types)

    /**
     * Neither target has a shader: the canvas paints, and MediaCodec releases straight to the
     * Surface. So the engine warns when a render quality is set (#769).
     */
    override val appliesRenderQuality: Boolean get() = false

    /**
     * Only the canvas target draws the picture controls, through its paint. A view with a
     * MediaCodec target releases most of its frames straight to the Surface, with no paint, so it
     * answers false and the engine warns `PictureControlsUnavailable` instead of a slider that
     * moves nothing (#767).
     */
    override val appliesAdjustments: Boolean
        get() = codecTarget == null

    /**
     * True while the picture on screen came through the software path, whose pixels this renderer
     * keeps and draws again at a change of its look, playing or not (#541). False after a MediaCodec
     * frame, which goes to the Surface and leaves no copy, so a paused picture takes a change of its
     * look only from the engine decoding it again (#463).
     */
    override val redrawsHeldPicture: Boolean get() = softwareShowing.value

    /**
     * Says what happened to an HDR frame the codec sent to the Surface: tone mapped on request,
     * shown as HDR by a display that supports its transfer, or tone mapped by the system for one
     * that does not.
     */
    private fun announceDirectRange(frame: DirectSurfaceVideoFrame) {
        (frame as? MediaCodecBufferFrame)?.toneMappedFrom?.let {
            hdrAnnouncer.announce(it)
            return
        }
        val color = frame.colorSpace
        if (!color.isHdr) return
        val display = displayHdr.value ?: return
        val shown = when (color.transfer) {
            ColorTransfer.Pq -> display.types.any {
                it == Display.HdrCapabilities.HDR_TYPE_HDR10 ||
                    it == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS ||
                    it == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
            }
            else -> display.types.any { it == Display.HdrCapabilities.HDR_TYPE_HLG }
        }
        if (shown) {
            hdrAnnouncer.announceShown(color.transfer.name, display.headroom)
        } else {
            hdrAnnouncer.announce(color.transfer.name)
        }
    }

    /** MediaCodec buffers go straight to the Surface; every other format uses the software fallback. */
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> =
        if (codecTarget != null) setOf(HwSurfaceKind.MediaCodecBuffer) else emptySet()

    override fun supports(format: PlayerPixelFormat): Boolean =
        format != PlayerPixelFormat.Opaque || codecTarget != null

    /**
     * Queues [frame] for drawing and returns immediately.
     *
     * Returns true because the frame was accepted for presentation, which is what the engine is asking.
     * Whether it is ultimately drawn or replaced by a newer one is this renderer's business, and is
     * reported through [presentedFrames] and [supersededFrames]. False means this frame will never be
     * drawn: the renderer is closed, or the Surface is gone. The frame is closed either way.
     */
    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        matchFrameRate(frame.pts.micros, targetNanos / 1_000L, frame.generation.value)
        if (closed.value) {
            frame.close()
            failed.incrementAndGet()
            return false
        }
        val window = activeWindow.value
        if (frame is DirectSurfaceVideoFrame && window != null && frame.target === window.codecTarget) {
            return presentThroughWindow(frame, window, targetNanos)
        }
        if (frame is DirectSurfaceVideoFrame) {
            if (frame.target !== codecTarget) {
                frame.close()
                failFrame("a MediaCodec frame belongs to a different Surface target")
                return false
            }
            val framePtsUs = frame.pts.micros
            tellEdges(frame)
            // Where MediaCodec reports every shown frame, a frame counts as presented when the
            // display showed it, and one the display dropped counts as failed (#139).
            val exact = reportsEveryRender
            val report = if (!exact) null else object : MediaCodecDisplayReport {
                override fun displayed(atNanos: Long) {
                    presented.incrementAndGet()
                    eventFlow.tryEmit(RendererEvent.FramePresented(Pts(framePtsUs), atNanos = atNanos, exact = true))
                }

                override fun lost() {
                    if (closed.value) return
                    failed.incrementAndGet()
                    lost.incrementAndGet()
                }
            }
            val accepted = frame.renderAt(targetNanos, displayReport = report) { rendered ->
                if (rendered) {
                    noteSurfaceAvailable()
                    if (!exact) {
                        unreported.value = true
                        presented.incrementAndGet()
                        // Best effort before Android 14: the codec released the buffer toward the
                        // Surface, and the display may still drop it.
                        eventFlow.tryEmit(
                            RendererEvent.FramePresented(Pts(framePtsUs), atNanos = System.nanoTime(), exact = false),
                        )
                    }
                } else if (!closed.value) {
                    failed.incrementAndGet()
                }
            }
            directFrames.value = true
            noteFlat(true)
            if (!accepted) {
                failWithLostSurface("there is no live Surface for the MediaCodec frame")
            } else {
                softwareShowing.value = false
                announceDirectRange(frame)
            }
            return accepted
        }
        directFrames.value = false
        noteFlat(true)
        if (!targetIsValid()) {
            frame.close()
            failWithLostSurface("the Surface is no longer valid")
            return false
        }
        // Replace whatever was waiting. The displaced frame is closed and counted here, because nothing
        // else will ever see it.
        val displaced = pending.getAndSet(frame)
        if (displaced != null) {
            displaced.close()
            superseded.incrementAndGet()
        }
        // Read `closed` again, after the store. close() writes it before it drains the slot, so between
        // the two of them at least one sees the other's work and the frame is never left in the slot
        // with no worker alive to take it.
        if (closed.value) {
            drainPending()
            return false
        }
        signal.trySend(Unit)
        return true
    }

    /**
     * Releases a picture of the GL route into its pass (#562), which draws it into the view's
     * Surface at [targetNanos]. MediaCodec reports that the pass took a picture, not that the
     * display showed it, so a picture counts as presented when it is released, as before Android 14.
     */
    private fun presentThroughWindow(frame: DirectSurfaceVideoFrame, window: ViewGlWindow, targetNanos: Long): Boolean {
        val framePtsUs = frame.pts.micros
        val size = frame.size
        val rotation = frame.rotationDegrees
        val mirrored = frame.mirrored
        val generation = frame.generation
        tellEdges(frame)
        val accepted = frame.renderAt(
            targetNanos = targetNanos,
            beforeRender = { timestamp -> window.prepareFrame(timestamp, size, rotation, mirrored, generation) },
            onRenderFailed = window::cancelFrame,
        ) { rendered ->
            if (rendered) {
                noteSurfaceAvailable()
                unreported.value = true
                presented.incrementAndGet()
                eventFlow.tryEmit(RendererEvent.FramePresented(Pts(framePtsUs), atNanos = System.nanoTime(), exact = false))
            } else if (!closed.value) {
                failed.incrementAndGet()
            }
        }
        directFrames.value = true
        noteFlat(false)
        if (accepted) {
            softwareShowing.value = false
            announceDirectRange(frame)
        } else {
            failed.incrementAndGet()
        }
        return accepted
    }

    /**
     * Tells the view which edges of a MediaCodec picture it hides. The decoder reports what the file asks for, and the player
     * can cut more, from one picture to the next (#1649).
     */
    private fun tellEdges(frame: VideoFrame) {
        val turn = videoTransform.value.orient(quarterTurn(frame.rotationDegrees), frame.mirrored).rotationDegrees
        geometry?.picture(frame.size, turn, frame.crop)
    }

    /** The picture of MediaCodec read back from where it went (#1668): the GL route's texture, or the view's own Surface. */
    override suspend fun sampleShown(columns: Int, rows: Int): io.github.yuroyami.kiteplayer.spi.ShownSample? {
        // MediaCodec hands the picture over on its own thread, after present returned.
        kotlinx.coroutines.delay(READBACK_DELAY_MILLIS)
        if (closed.value || softwareShowing.value) return null
        activeWindow.value?.let { window ->
            return window.sample(columns, rows)?.let { io.github.yuroyami.kiteplayer.spi.ShownSample(it) }
        }
        val surface = codecTarget?.snapshot()?.takeIf { it.isDisplayable }?.surface ?: return null
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        return readBack(surface, columns, rows, handler)?.let { io.github.yuroyami.kiteplayer.spi.ShownSample(it, isTurned = true) }
    }

    /** Draws whatever is waiting, if anything. Worker thread only. */
    private fun drawPending() {
        var epoch = 0L
        val frame = synchronized(pictureLock) {
            epoch = pictureEpoch
            pending.getAndSet(null)
        } ?: return
        val framePts = frame.pts
        val size = frame.size
        val rotation = quarterTurn(frame.rotationDegrees)
        val mirrored = frame.mirrored
        val crop = frame.crop
        // This renderer cuts the crop itself, so the view hears the shape of what is left and no
        // crop of its own to apply, turned as the viewer turned it (#428).
        geometry?.picture(size.cropped(crop), videoTransform.value.orient(rotation, mirrored).rotationDegrees, null)
        if (toneMapped(frame)) hdrAnnouncer.announce(frame.colorSpace.transfer.name)
        // The converter may write into the array of the held picture, so that one is gone now, whether
        // or not this frame is drawn.
        held = null
        val converted = try {
            convert(frame)
        } catch (failure: Throwable) {
            failFrame(failure.message ?: "the converter failed")
            null
        } finally {
            // Ownership ends here. Everything below works on bytes this renderer owns.
            frame.close()
        }
        val picture = converted?.takeIf { hasWholePicture(it, size) } ?: return
        if (synchronized(pictureLock) { pictureEpoch != epoch }) {
            // The picture was taken off while this frame was converted (#530).
            superseded.incrementAndGet()
            return
        }
        // Taken before the draw reads the overlay and the settings, so a change that comes after
        // that read still asks for its own redraw.
        val wanted = redrawWanted.getAndSet(false)
        // Measured before it is drawn, so the picture that completes a flashing run is already dimmed.
        val flashFactor = flashFactorFor(picture, size)
        if (draw(picture, size, rotation, mirrored, framePts, crop, epoch, redraw = false, flashFactor = flashFactor)) {
            held = HeldPicture(picture, size, rotation, mirrored, framePts, crop, epoch, flashFactor)
            softwareShowing.value = true
        } else if (wanted) {
            redrawWanted.value = true
        }
    }

    /**
     * Draws the held software picture again when its look changed and no newer frame drew the change
     * first (#541), so a picture held for seconds, as cover art or a slideshow is, shows a new subtitle
     * line on time. Not a frame: it counts in none of the frame counters and reports no presentation.
     * Worker thread only.
     */
    private fun redrawHeld() {
        if (!redrawWanted.getAndSet(false)) return
        val picture = held ?: return
        if (!softwareShowing.value) return
        val current = synchronized(pictureLock) { pictureEpoch == picture.epoch && !pictureCleared }
        if (!current) return
        // A turn the viewer changed while the picture is held reshapes the Surface too (#428).
        geometry?.picture(
            picture.size.cropped(picture.crop),
            videoTransform.value.orient(picture.rotationDegrees, picture.mirrored).rotationDegrees,
            null,
        )
        draw(
            picture.rgba, picture.size, picture.rotationDegrees, picture.mirrored, picture.framePts, picture.crop,
            picture.epoch, redraw = true,
            // A held picture is not measured again: it keeps its factor until the guard goes off.
            flashFactor = if (flashGuardOn.value && !flashGuardForgets.value) picture.flashFactor else 1f,
        )
    }

    /** Asks the worker to draw the held picture again with its new look. */
    private fun requestRedraw() {
        redrawWanted.value = true
        signal.trySend(Unit)
    }

    /**
     * Takes the picture off (#530): the frame waiting for the worker goes, a frame the worker is
     * converting is not drawn, and the worker blanks the Surface. Nothing here waits, because the
     * engine calls this from its own loop.
     */
    override fun clearPicture() {
        if (closed.value) return
        synchronized(pictureLock) {
            pending.getAndSet(null)?.let { waiting ->
                waiting.close()
                superseded.incrementAndGet()
            }
            pictureEpoch += 1
            pictureCleared = true
        }
        // Taking the picture off starts the flash guard's history afresh.
        flashGuardForgets.value = true
        // The GL route's pass holds the view's Surface, so it shows the black itself (#562).
        activeWindow.value?.clear()
        // And leaves the display free to choose its own rate until a picture comes back (#598).
        clearFrameRate()
        signal.trySend(Unit)
    }

    /**
     * Withdraws the frame rate request when playback ended (#598). The last picture stays, and the
     * display is free to choose its own rate again. A picture that plays again measures afresh.
     */
    override fun playbackEnded() {
        if (closed.value) return
        clearFrameRate()
    }

    /**
     * Shows the background while the picture is off: once for each clear, and again for each change
     * of the cues this renderer draws itself. Worker thread only.
     */
    private fun blankIfCleared() {
        var epoch = 0L
        val cleared = synchronized(pictureLock) {
            epoch = pictureEpoch
            pictureCleared
        }
        if (!cleared) return
        val cues = if (overlayConsumer == null) overlay.value?.takeIf { it.images.isNotEmpty() } else null
        val fresh = epoch != blankedEpoch
        if (!fresh && cues === blankedCues) return
        blankedEpoch = epoch
        blankedCues = cues
        drawBlank(fresh, cues)
    }

    /**
     * Shows the background in place of a picture taken off. Worker thread only.
     *
     * A Surface that a MediaCodec decoder may write into again, with the cues drawn in a view of
     * their own, is blanked through EGL at a [fresh] clear, because EGL lets go of the Surface
     * afterwards and a canvas never does: a decoder can never take a Surface a canvas has held. When
     * EGL cannot take it, which is what happens once a canvas holds it already, and on every other
     * Surface, this draws a black canvas with [cues] over it. A Surface that will not lock is left
     * as it is: no frame was lost, and the next one says so.
     */
    private fun drawBlank(fresh: Boolean, cues: SubtitleOverlay?) {
        if (!targetIsValid()) return
        // The GL route's pass holds the Surface and blanked it in clearPicture (#562).
        if (activeWindow.value != null) return
        if (fresh && codecTarget != null && overlayConsumer != null && blankTarget()) return
        val canvas = runCatching { target.lock() }.getOrNull() ?: return
        try {
            canvas.clearToBlack()
            noteCanvasSize(canvas.width, canvas.height)
            cues?.let { drawOverlay(canvas, it) }
        } catch (_: Throwable) {
            // Nothing to count: no frame was being drawn.
        } finally {
            val _ = runCatching { target.post(canvas) }
        }
    }

    /**
     * True when [rgba] holds exactly the tightly packed picture of [size]. A converter that returns
     * another number of bytes has a bug, and the choice here is between a typed failure and a picture
     * drawn from whatever was in the buffer. So the frame is counted, reported and refused, and no
     * partial picture is ever drawn.
     *
     * The bytes go to the bitmap as they are. An `ARGB_8888` bitmap stores a pixel as R, G, B and A in
     * that order, which is the order the converter writes (#1415). The alpha byte is not used: video is
     * opaque, and a converter that writes a zero alpha would otherwise draw nothing at all.
     */
    private fun hasWholePicture(rgba: ByteArray, size: VideoSize): Boolean {
        val width = size.width
        val height = size.height
        if (width <= 0 || height <= 0) {
            failFrame("a ${width}x$height frame has no pixels to draw")
            return false
        }
        val required = width.toLong() * height.toLong() * RGBA_BYTES_PER_PIXEL
        if (rgba.size.toLong() != required) {
            failFrame("the converter returned ${rgba.size} bytes for a ${width}x$height frame, which needs $required")
            return false
        }
        return true
    }

    /**
     * Locks the Surface, draws one picture and always gives the canvas back. Worker thread only.
     *
     * The `finally` is the load-bearing part. A locked canvas holds a buffer that belongs to the
     * Surface, and a lock that is not posted is never released: the next lock blocks or fails, and the
     * picture freezes on whatever was last drawn. So a draw that throws still reaches the post, and only
     * then is the failure counted.
     *
     * Losing the Surface is not a failure of the renderer. It is counted against the frame, reported
     * once as a transition, and then the worker carries on: the next lock that succeeds says so and
     * drawing resumes. Nothing here calls the player.
     *
     * A [redraw] of the held picture is not a frame, so it counts nothing and reports only a loss.
     * Returns true when the picture was posted.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    private fun draw(
        picture: ByteArray,
        size: VideoSize,
        rotationDegrees: Int,
        mirrored: Boolean,
        framePts: Pts,
        crop: PictureCrop?,
        epoch: Long,
        redraw: Boolean,
        flashFactor: Float = 1f,
    ): Boolean {
        fun lost(detail: String): Boolean {
            if (redraw) reportSurfaceLost(detail) else failWithLostSurface(detail)
            return false
        }
        if (!targetIsValid()) return lost("the Surface went away before a canvas could be locked")
        val canvas = try {
            target.lock()
        } catch (refusal: Throwable) {
            return lost(refusal.message ?: "the Surface refused a canvas")
        } ?: return lost("the Surface refused a canvas")

        var drawFailure: Throwable? = null
        var postFailure: Throwable? = null
        try {
            // Everything outside the picture is black, and opaquely so: the buffer that comes back from
            // a lock holds whatever was drawn into it two frames ago, and a letterbox that is not
            // cleared shows it.
            canvas.clearToBlack()
            noteCanvasSize(canvas.width, canvas.height)
            val inPixels = pixelAdjustments.value
            target.setVideoColorMatrix(if (inPixels != null) null else dimColorMatrix(videoColorMatrix.value, flashFactor))
            val layout = frameLayout(
                canvas.width, canvas.height, size, rotationDegrees,
                // The host gave the canvas the shape of the picture, so nothing is left to fit.
                if (onVideoTransform == null) scaleMode.value else io.github.yuroyami.kiteplayer.VideoScale.Stretch,
                drawnTransform(), mirrored, crop,
            )
            if (layout == null) {
                drawFailure = IllegalStateException(
                    "a ${size.width}x${size.height} frame has no place on a ${canvas.width}x${canvas.height} canvas",
                )
            } else {
                val shown = if (inPixels == null) picture else {
                    adjustRgba(picture, inPixels, flashFactor, into = adjustedRgba).also { adjustedRgba = it }
                }
                canvas.drawFrame(shown, size.width, size.height, layout)
                overlay.value?.let { active ->
                    if (active.images.isNotEmpty()) drawOverlay(canvas, active)
                }
            }
        } catch (failure: Throwable) {
            drawFailure = failure
        } finally {
            try {
                target.post(canvas)
            } catch (failure: Throwable) {
                postFailure = failure
            }
        }

        // A post that throws is the Surface going away underneath a draw that had already started, so it
        // is reported as the loss it is rather than as a fault of this renderer.
        if (postFailure != null) return lost(postFailure.message ?: "the Surface refused the finished picture")
        if (drawFailure != null) {
            val detail = drawFailure.message ?: "drawing the picture failed"
            if (redraw) eventFlow.tryEmit(RendererEvent.FrameFailed(detail)) else failFrame(detail)
            return false
        }
        if (redraw) {
            noteSurfaceAvailable()
            return true
        }
        unreported.value = true
        presented.incrementAndGet()
        // A clear that came while this was drawn keeps the cleared state for the blank that follows.
        synchronized(pictureLock) { if (pictureEpoch == epoch) pictureCleared = false }
        noteSurfaceAvailable()
        // Best effort by design: the canvas was posted, the closest this CPU path can observe.
        eventFlow.tryEmit(
            RendererEvent.FramePresented(framePts, atNanos = System.nanoTime(), exact = false),
        )
        return true
    }

    /**
     * Draws the overlay over the whole canvas, rule 1 of docs/subtitle-placement.md: its viewport
     * maps onto the canvas, each axis on its own. The picture's fit, turn, zoom and pan play no
     * part, because the engine laid the text out upright for this canvas, which [outputSize]
     * reports.
     */
    private fun drawOverlay(canvas: TargetCanvas, active: SubtitleOverlay) {
        if (active.viewportWidth <= 0 || active.viewportHeight <= 0) return
        val scaleX = canvas.width.toFloat() / active.viewportWidth
        val scaleY = canvas.height.toFloat() / active.viewportHeight
        for ((imageIndex, image) in active.images.withIndex()) {
            canvas.drawOverlayImage(
                bitmap = image.bitmap,
                left = image.x * scaleX,
                top = image.y * scaleY,
                drawWidth = image.bitmap.width * scaleX,
                drawHeight = image.bitmap.height * scaleY,
                contentHash = active.contentHash,
                imageIndex = imageIndex,
            )
        }
    }

    /** Remembers the canvas size for [outputSize], allocating only when the size changes. */
    private fun noteCanvasSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val known = lastCanvasSize.value
        if (known == null || known.width != width || known.height != height) {
            lastCanvasSize.value = VideoSize(width, height)
        }
    }

    /** [CanvasTarget.isValid] must never be the reason a frame is lost, so a throwing one reads false. */
    private fun targetIsValid(): Boolean = try {
        target.isValid()
    } catch (_: Throwable) {
        false
    }

    /** [CanvasTarget.blank], where a throw reads as false and the caller draws a black canvas instead. */
    private fun blankTarget(): Boolean = try {
        target.blank(SURFACE_FENCE_TIMEOUT_MS)
    } catch (_: Throwable) {
        false
    }

    /** Counts the frame and reports the loss, once per transition. */
    private fun failWithLostSurface(detail: String) {
        failed.incrementAndGet()
        reportSurfaceLost(detail)
    }

    /** Reports the loss once per transition, without counting a frame. */
    private fun reportSurfaceLost(detail: String) {
        if (surfaceIsLost.compareAndSet(expect = false, update = true)) {
            eventFlow.tryEmit(RendererEvent.SurfaceLost(detail))
        }
    }

    /** The first post to succeed after a loss says so, once. */
    private fun noteSurfaceAvailable() {
        if (surfaceIsLost.compareAndSet(expect = true, update = false)) {
            eventFlow.tryEmit(RendererEvent.SurfaceAvailable)
        }
    }

    /** Counts the frame and reports why. The Surface is fine; this frame was not. */
    private fun failFrame(detail: String) {
        failed.incrementAndGet()
        eventFlow.tryEmit(RendererEvent.FrameFailed(detail))
    }

    /** Closes and counts a frame nobody will draw. */
    private fun drainPending() {
        val stranded = pending.getAndSet(null) ?: return
        stranded.close()
        failed.incrementAndGet()
    }

    override fun vsyncIntervalNanos(): Long? = displayVsyncNanos

    /** True while the frames handed over are MediaCodec frames, which wait for their target (#738). */
    private val directFrames = atomic(false)

    /**
     * Two refreshes while MediaCodec frames come, as the `releaseOutputBuffer` documentation
     * advises: the codec gets the buffer with its target, and the display shows it at that refresh.
     * A software frame is drawn at once, so it gets no lead.
     */
    override val presentLeadNanos: Long
        get() = if (directFrames.value) (displayVsyncNanos ?: 0L) * 2 else 0L

    /** The last refresh edge sampled, while MediaCodec frames come and the interval is known. */
    override fun vsyncAnchorNanos(): Long? =
        if (directFrames.value && displayVsyncNanos != null) vsyncAnchor else null

    /**
     * One past refresh edge, from the main thread's Choreographer, whose frame time is on the
     * `System.nanoTime` base of the engine's clock. Sampled again each second, so a display that
     * runs a little off its nominal rate cannot drift out of phase.
     */
    @Volatile private var vsyncAnchor: Long? = null
    private val anchorSampling = atomic(false)
    private val anchorCallback = Choreographer.FrameCallback { frameTimeNanos -> anchorSampled(frameTimeNanos) }

    private fun startAnchorSampling() {
        if (!anchorSampling.compareAndSet(expect = false, update = true)) return
        val posted = runCatching { Handler(Looper.getMainLooper()).post { postAnchorSample(0L) } }.getOrDefault(false)
        if (!posted) anchorSampling.value = false
    }

    /** Main thread only, because Choreographer belongs to the thread's looper. */
    private fun postAnchorSample(delayMillis: Long) {
        val _ = runCatching {
            Choreographer.getInstance().postFrameCallbackDelayed(anchorCallback, delayMillis)
        }.onFailure { anchorSampling.value = false }
    }

    private fun anchorSampled(frameTimeNanos: Long) {
        if (closed.value || displayVsyncNanos == null) {
            vsyncAnchor = null
            anchorSampling.value = false
            return
        }
        vsyncAnchor = frameTimeNanos
        postAnchorSample(ANCHOR_RESAMPLE_MILLIS)
    }

    /**
     * The display's interval, fed by whoever owns the Surface: the renderer itself cannot ask,
     * because a Surface does not know its display. `KitePlayerView` in `kiteplayer-view` calls
     * this from the view's own display and again on every surface change, and a change while
     * attached is announced as [RendererEvent.VsyncChanged].
     */
    @Volatile
    private var displayVsyncNanos: Long? = null

    /**
     * The OS's own frame-rate matching (API 30+): the display can switch to the video's cadence.
     * The rate comes from the frames themselves, and under [DisplayRateMatch.Always] first from what
     * the file states, so a television changes its mode before the film and not in its first scene
     * (#1400). It is the rate frames reach the screen, so it follows a new stream and a new speed
     * on the same Surface (#598); a new Surface starts a new request, and taking the picture off
     * withdraws it.
     */
    @Volatile private var matchedSurface: Surface? = null
    @Volatile private var frameRateRequest = SurfaceFrameRateRequest()

    @Volatile private var displayRateMatch = DisplayRateMatch.Seamless

    /** The rate the file states, or the last one measured, or null. Only [DisplayRateMatch.Always] uses it. */
    @Volatile private var knownFrameRate: Double? = null

    /** Frames since the last withdrawal. One alone is a held picture drawn again, and asks for nothing. */
    private val framesSinceClear = atomic(0)

    /** Whether the video asks the display for its frame rate, and how far the display may go for it (#1400). */
    public fun setDisplayRateMatch(match: DisplayRateMatch) {
        if (displayRateMatch == match || closed.value) return
        clearFrameRate()
        displayRateMatch = match
        askKnownFrameRate()
    }

    override fun setContentFrameRate(framesPerSecond: Double?) {
        if (knownFrameRate == framesPerSecond && !frameRateRequest.nothingAsked) return
        knownFrameRate = framesPerSecond
        askKnownFrameRate()
    }

    /** Under [DisplayRateMatch.Always], asks before anything is measured. */
    private fun askKnownFrameRate() {
        if (displayRateMatch != DisplayRateMatch.Always || closed.value) return
        val write = frameRateWriter ?: return
        val surface = matchedSurface ?: return
        val fps = knownFrameRate?.let(frameRateRequest::askKnown) ?: return
        val _ = runCatching { write(surface, fps, true) }
    }

    /**
     * Writes a rate to a Surface, or null below API 30. The last value says whether the display may go
     * black for it. Host tests put a recorder here.
     */
    internal var frameRateWriter: ((Surface, Float, Boolean) -> Unit)? =
        if (android.os.Build.VERSION.SDK_INT >= 30) ::writeSurfaceFrameRate else null

    private fun matchFrameRate(ptsUs: Long, targetUs: Long, generation: Long) {
        if (displayRateMatch == DisplayRateMatch.Off) return
        val write = frameRateWriter ?: return
        val surface = matchedSurface ?: return
        // A video that plays again after its end asked for nothing since, and its rate is known.
        if (framesSinceClear.incrementAndGet() == 2 && frameRateRequest.nothingAsked) askKnownFrameRate()
        // A target on a refresh edge sits up to half a refresh off the frame's ideal time (#738).
        val slackUs = if (vsyncAnchorNanos() != null) (displayVsyncNanos ?: 0L) / 1_000L else 0L
        val fps = frameRateRequest.offer(ptsUs, targetUs, generation, slackUs) ?: return
        knownFrameRate = fps.toDouble()
        val _ = runCatching { write(surface, fps, displayRateMatch == DisplayRateMatch.Always) }
    }

    /** Withdraws the rate asked for: zero is no preference. The next frames measure again. */
    private fun clearFrameRate() {
        val write = frameRateWriter ?: return
        // A fresh object, not a reset, as in setSurface: present may be inside the old one.
        frameRateRequest = SurfaceFrameRateRequest()
        framesSinceClear.value = 0
        val surface = matchedSurface ?: return
        // A rate that is never asked for has nothing to withdraw.
        if (displayRateMatch == DisplayRateMatch.Off) return
        val _ = runCatching { write(surface, 0f, displayRateMatch == DisplayRateMatch.Always) }
    }

    public fun setDisplayRefreshRate(hz: Float) {
        val nanos = if (hz > 0f) (1_000_000_000.0 / hz).toLong() else null
        val changed = nanos != displayVsyncNanos
        displayVsyncNanos = nanos
        if (changed && nanos != null) eventFlow.tryEmit(RendererEvent.VsyncChanged(nanos))
        if (nanos == null) vsyncAnchor = null else if (!closed.value) startAnchorSampling()
    }

    /**
     * The size of the surface the overlay is drawn on, from its host. `KitePlayerView` gives the
     * size of its subtitle layer here, which only the host knows while the codec owns the video
     * Surface.
     */
    override fun setViewport(width: Int, height: Int, scale: Float) {
        val pixelWidth = (width * scale).roundToInt()
        val pixelHeight = (height * scale).roundToInt()
        hostViewport.value = if (pixelWidth > 0 && pixelHeight > 0) VideoSize(pixelWidth, pixelHeight) else null
        if (projecting) frameProjectedView()
    }

    /**
     * The size the engine lays subtitles out for, rule 2 of docs/subtitle-placement.md. When a
     * separate layer draws them, it is the size the host gave through [setViewport]. Otherwise it
     * is the canvas this renderer draws them into, known from the first frame, and the host's size
     * before that.
     */
    override val outputSize: VideoSize?
        get() = if (overlayConsumer != null) hostViewport.value else lastCanvasSize.value ?: hostViewport.value

    override fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        if (scaleMode.getAndSet(mode) != mode) requestRedraw()
    }

    override fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {
        pixelAdjustments.value = adjustments.takeIf { it.gamma != 1f }
        videoColorMatrix.value = if (adjustments.isIdentity) {
            null
        } else {
            // The engine's unit-domain law respelled into Android's convention: the translation
            // column moves to the 0..255 domain, everything else is the same matrix.
            adjustments.toColorMatrix().also { values ->
                values[4] *= 255f
                values[9] *= 255f
                values[14] *= 255f
                values[19] *= 255f
            }
        }
        // A software picture is drawn again with them at once (#541). A MediaCodec picture takes
        // them with its next frame, and the engine decodes a paused one again to show it (#463).
        requestRedraw()
    }

    /**
     * Hears the viewer's framing controls, for a host that places the Surface itself (#1398).
     *
     * MediaCodec writes the whole picture into the Surface, so a zoom, a pan and a forced aspect can
     * only move and scale the Surface, which its host does. Set this before the renderer is attached.
     * This renderer then draws a software picture over the whole Surface, turned and mirrored but with
     * no framing of its own, so both kinds of picture are framed once. Null, the default, frames a
     * software picture here and leaves a MediaCodec picture unframed. The calls come from the engine,
     * not from the main thread.
     */
    @Volatile
    public var onVideoTransform: ((io.github.yuroyami.kiteplayer.VideoTransform) -> Unit)? = null

    override val framesHeldPicture: Boolean get() = onVideoTransform != null || redrawsHeldPicture

    /** The framing this renderer draws with: only the turn and the mirrors where the host does the rest. */
    private fun drawnTransform(): io.github.yuroyami.kiteplayer.VideoTransform {
        val asked = videoTransform.value
        if (onVideoTransform == null) return asked
        return io.github.yuroyami.kiteplayer.VideoTransform(
            rotationDegrees = asked.rotationDegrees,
            mirrorHorizontal = asked.mirrorHorizontal,
            mirrorVertical = asked.mirrorVertical,
        )
    }

    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        val changed = videoTransform.getAndSet(transform) != transform
        tellTransform()
        // The same as the adjustments.
        if (changed) requestRedraw()
    }

    /**
     * Stores the overlay for the worker to composite above every following picture. A software
     * picture is drawn again with it at once, however long the picture is held (#541); a MediaCodec
     * picture's cues are drawn by the layer above it.
     */
    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        val external = overlayConsumer
        if (external != null) {
            // A delegated overlay is the external layer's alone: storing it
            // here too made the software path burn every cue into the video AND hand it to the
            // view, so each subtitle drew twice, once without the view's rotation mapping.
            this.overlay.value = null
            external(overlay)
        } else {
            this.overlay.value = overlay
            requestRedraw()
        }
    }

    /**
     * Replaces the display Surface without replacing this renderer or its paired decoder.
     *
     * Replacing a non-null Surface never waits for a frame to finish drawing. The drawing thread
     * picks it up at its next lock. Passing null waits until no canvas
     * is locked on the old Surface, which `SurfaceHolder.Callback.surfaceDestroyed` requires, but for
     * one second at most: a lock can itself be waiting on the main thread, and then the wait would
     * never end. Giving up is reported as [RendererEvent.SurfaceLost].
     */
    public fun setSurface(surface: Surface?) {
        val directTarget = codecTarget
            ?: throw IllegalStateException("this renderer was built for one Surface, which its constructor took")
        if (closed.value) return
        // A new surface has no matched rate yet; the next frames measure it again (API 30+).
        // A fresh object, not a reset: the schedule thread may be inside the old one right now.
        // surfaceChanged hands the same Surface again on every resize, which must not restart the
        // three second measurement, and a replaced Surface gives back the rate it asked for (#739).
        val previous = matchedSurface
        if (surface !== previous) {
            val write = frameRateWriter
            if (previous != null && write != null && displayRateMatch != DisplayRateMatch.Off) {
                val _ = runCatching { write(previous, 0f, displayRateMatch == DisplayRateMatch.Always) }
            }
            matchedSurface = surface
            frameRateRequest = SurfaceFrameRateRequest()
            askKnownFrameRate()
        }
        runCatching { directTarget.update(surface) }
            .onFailure { failure ->
                // The decoder prepares its own recovery, and it needs this renderer for that (#1391).
                reportSurfaceLost(failure.message ?: "MediaCodec could not switch its output Surface")
            }
        // A hop onto the drawing thread here once waited behind every frame still to be drawn,
        // for as long as frames kept coming, and Android reported the app as not responding.
        if (surface != null) return
        val switching = target as? SwitchingSurfaceCanvasTarget ?: return
        if (!switching.fence(SURFACE_FENCE_TIMEOUT_MS)) {
            reportSurfaceLost("a draw still held the Surface $SURFACE_FENCE_TIMEOUT_MS ms after it was destroyed")
        }
    }

    /**
     * Stops drawing and gives everything back except the Surface, which was never this renderer's.
     *
     * The order is the whole point, and every step is there because leaving it out loses something:
     * mark closed first so [present] stops accepting frames, close the signal so the worker's wait ends,
     * then cancel and join the worker so a lock or a post already in flight finishes and the frame it
     * was drawing is closed. Only then is the slot drained, which is final because nothing is left
     * running to refill it, and only then are the pixel buffers and the drawing thread released.
     *
     * This blocks the caller until the worker is done, but for one second at most, because a lock of
     * the canvas can itself wait on the main thread, which may be the caller (#1417). A worker that is
     * still stuck then gives back what it holds when it ends.
     */
    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        // The Surface outlives this renderer, and would hold the display at the film's rate (#1500).
        clearFrameRate()
        geometry?.close()
        overlayConsumer?.invoke(null)
        signal.close()
        worker.cancel()
        val ended = runBlocking { withTimeoutOrNull(SURFACE_FENCE_TIMEOUT_MS) { workerJob.join() } } != null
        drainPending()
        // A clear right before the close finds its worker gone, so the background is drawn here,
        // while the Surface is still this renderer's (#1500).
        if (ended) blankIfCleared()
        val _ = codecTarget?.let { directTarget ->
            directTarget.clearGeometryConsumer()
            runCatching { directTarget.update(null) }
        }
        if (ended) {
            releaseDrawing()
        } else {
            KiteLog.log(LOG_TAG, "a draw still held the Surface $SURFACE_FENCE_TIMEOUT_MS ms after the renderer closed")
            workerJob.invokeOnCompletion { releaseDrawing() }
        }
    }

    /** Once the worker has ended: what only it used. */
    private fun releaseDrawing() {
        held = null
        adjustedRgba = EMPTY_BYTES
        target.release()
        dispatcher.close()
    }

    private companion object {
        private const val RGBA_BYTES_PER_PIXEL: Long = 4L
        private val EMPTY_BYTES: ByteArray = ByteArray(0)

        /** A draw holds its canvas for tens of milliseconds, so only a stuck one outlasts this. */
        private const val SURFACE_FENCE_TIMEOUT_MS: Long = 1_000L

        const val LOG_TAG: String = "KiteSurface"
        const val GL_ROUTE_LOG_TAG: String = "KiteViewGl"

        /** How often the refresh edge is sampled again: one main-thread callback a second. */
        private const val ANCHOR_RESAMPLE_MILLIS: Long = 1_000L
    }
}

/**
 * True when a display of `Display.HdrCapabilities` [types] shows HDR as HDR (#447): HDR10, HDR10+,
 * Dolby Vision or HLG. Null, a display nobody described, counts as standard range.
 */
internal fun displayShowsHdr(types: IntArray?): Boolean = types?.any {
    it == Display.HdrCapabilities.HDR_TYPE_HDR10 ||
        it == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS ||
        it == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION ||
        it == Display.HdrCapabilities.HDR_TYPE_HLG
} == true

/** One shared lifecycle target for the direct codec producer and the software Canvas fallback. */
private class AndroidSurfaceTargets(
    initialSurface: Surface?,
    val geometryConsumer: ((VideoSize, Int, PictureCrop?) -> Unit)? = null,
) {
    val codec = MediaCodecSurfaceTarget(initialSurface)
    val canvas: CanvasTarget = SwitchingSurfaceCanvasTarget(codec)
}

/**
 * Lazily swaps the software fallback's Canvas target on the renderer worker.
 *
 * [isValid] only reads the shared lifecycle state. Every delegate change happens under [inUse],
 * which the drawing thread holds from [lock] to [post], so a Surface callback cannot recycle a
 * bitmap or replace a delegate underneath an active draw. [fence] waits on that lock and nothing
 * else, never on the drawing thread's queue of frames.
 */
internal class SwitchingSurfaceCanvasTarget(
    private val source: MediaCodecSurfaceTarget,
    /** Production wraps the real Surface; a host test passes a scripted target. */
    private val createDelegate: (Surface) -> CanvasTarget = ::SurfaceCanvasTarget,
    /** Production blanks through EGL; a host test records the call. */
    private val blankSurface: (Surface) -> Boolean = ::blankThroughEgl,
) : CanvasTarget {
    /** Fair, so a waiting [fence] goes next instead of being overtaken by the next frame's lock. */
    private val inUse = ReentrantLock(true)
    private var version: Long = Long.MIN_VALUE
    private var delegate: CanvasTarget? = null
    private var lockedDelegate: CanvasTarget? = null

    /** Kept here because every Surface gets a fresh delegate, and each one must be told. */
    private var videoColorMatrix: FloatArray? = null

    override fun isValid(): Boolean = source.snapshot().isDisplayable

    override fun setVideoColorMatrix(matrix: FloatArray?) {
        inUse.withLock {
            videoColorMatrix = matrix
            (lockedDelegate ?: delegate)?.setVideoColorMatrix(matrix)
        }
    }

    override fun lock(): TargetCanvas? {
        inUse.lock()
        val canvas = try {
            refresh()
            delegate?.let { active ->
                active.setVideoColorMatrix(videoColorMatrix)
                active.lock()?.also { lockedDelegate = active }
            }
        } catch (failure: Throwable) {
            inUse.unlock()
            throw failure
        }
        // A canvas handed out keeps the lock until post gives it back.
        if (canvas == null) inUse.unlock()
        return canvas
    }

    override fun post(canvas: TargetCanvas) {
        val active = lockedDelegate ?: error("no Canvas is locked")
        try {
            active.post(canvas)
        } finally {
            lockedDelegate = null
            inUse.unlock()
        }
    }

    /**
     * Waits up to [timeoutMillis] until no canvas is locked, then follows the published Surface.
     * False means a draw still holds one; the drawing thread follows at its next lock instead.
     */
    fun fence(timeoutMillis: Long): Boolean {
        if (!inUse.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        try {
            refresh()
        } finally {
            inUse.unlock()
        }
        return true
    }

    /**
     * Fills the published Surface with opaque black through EGL and lets go of it again (#530),
     * once no canvas is locked, waiting up to [timeoutMillis] for that. A canvas stays connected to
     * a Surface after its post, and a decoder can then never write into it, so a Surface shared with
     * a MediaCodec decoder is cleared this way. False when a draw still holds a canvas, when no
     * Surface is displayable, or when EGL cannot take it, as when a canvas already holds it; the
     * caller then draws a black canvas.
     */
    override fun blank(timeoutMillis: Long): Boolean {
        if (!inUse.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        try {
            refresh()
            val snapshot = source.snapshot()
            val surface = snapshot.surface?.takeIf { snapshot.isDisplayable } ?: return false
            return blankSurface(surface)
        } finally {
            inUse.unlock()
        }
    }

    /** Only with [inUse] held. */
    private fun refresh() {
        check(lockedDelegate == null) { "cannot replace a Surface while its Canvas is locked" }
        val snapshot = source.snapshot()
        if (snapshot.version == version) return
        delegate?.release()
        delegate = snapshot.surface?.takeIf { snapshot.isDisplayable }?.let(createDelegate)
        version = snapshot.version
    }

    override fun release() {
        inUse.withLock {
            check(lockedDelegate == null) { "cannot release a Surface while its Canvas is locked" }
            delegate?.release()
            delegate = null
            version = Long.MIN_VALUE
        }
    }
}

/**
 * The one place Android graphics are reached from.
 *
 * A locked canvas, a bitmap and a Surface cannot be had on a development machine: the classes exist
 * there as stubs whose every method throws. Putting them behind this interface is what lets the frame
 * ownership, the byte validation and the geometry above it be pinned by ordinary host
 * tests, and leaves exactly one implementation that needs a real device to prove.
 *
 * The lock and the post are separate calls rather than one block, deliberately: the renderer owns the
 * rule that a successful lock always reaches a post, and a rule the seam kept would be a rule only the
 * device could test.
 */
internal interface CanvasTarget {

    /** False once the Surface is gone. Asked before every lock, and cheap enough to ask that often. */
    fun isValid(): Boolean

    /** Locks and returns a canvas, or null when the target would not give one. */
    fun lock(): TargetCanvas?

    /**
     * The colour matrix to draw VIDEO pixels through (Android's 4x5, offsets 0..255), or null
     * for none. Applies to [TargetCanvas.drawFrame] only, never to overlay images; the engine
     * hands the current value before each draw and a target rebuilds its filter only on change.
     * Defaulted so the geometry test doubles keep compiling unfiltered.
     */
    fun setVideoColorMatrix(matrix: FloatArray?) {}

    /** Posts whatever was drawn into [canvas] and gives the lock back. */
    fun post(canvas: TargetCanvas)

    /**
     * Fills the Surface with black without a canvas, so a decoder can still write into it
     * afterwards (#530), waiting up to [timeoutMillis] for a draw in flight. False when this target
     * cannot, and the caller draws a black canvas instead.
     */
    fun blank(timeoutMillis: Long): Boolean = false

    /** Releases the drawing storage this target owns. Never the Surface, which belongs to the caller. */
    fun release()
}

/** One locked canvas, for the length of one frame. */
internal interface TargetCanvas {

    /** The canvas size in pixels, which is the output size the picture is fitted to. */
    val width: Int
    val height: Int

    /** Fills the whole canvas with opaque black, so the letterbox is black and last frame's is gone. */
    fun clearToBlack()

    /**
     * Draws [rgba] ([sourceWidth] by [sourceHeight] pixels, tightly packed, its alpha ignored) where [layout] says, turned by
     * [FrameLayout.rotationDegrees] about the destination centre, and mirrored first when
     * [FrameLayout.mirrored] says so. Only the layout's source rectangle of the bitmap is drawn.
     */
    fun drawFrame(rgba: ByteArray, sourceWidth: Int, sourceHeight: Int, layout: FrameLayout)

    /**
     * Composites one subtitle image above whatever [drawFrame] painted, into the rectangle given
     * in canvas pixels and never turned. The pixels of [bitmap] are premultiplied RGBA, as the cue
     * contract says. The production target uploads them as they are, or the coverage when the bitmap
     * has one (#1378), and caches the upload by [contentHash], so an unchanged overlay uploads nothing.
     */
    fun drawOverlayImage(
        bitmap: RgbaBitmap,
        left: Float,
        top: Float,
        drawWidth: Float,
        drawHeight: Float,
        contentHash: Long,
        imageIndex: Int,
    )
}

/**
 * The production target: a real [Surface], a real [Canvas] and one reusable bitmap.
 *
 * The bitmap is the expensive object here, so it is kept between frames and replaced only when the
 * frame's stored dimensions change. That replacement is safe without any locking because every call
 * into this class comes from the renderer's single drawing thread, so the previous draw has always
 * finished before the next one asks for a bitmap.
 */
internal class SurfaceCanvasTarget(private val surface: Surface) : CanvasTarget {

    /** Filtered because the picture is almost always scaled, and a nearest sample of a scaled frame shimmers. */
    private val paint = Paint().apply {
        isFilterBitmap = true
        isAntiAlias = false
        isDither = false
    }

    /**
     * The video's own paint, split from [paint] so the picture controls never touch subtitles.
     * The filter is rebuilt only when the engine hands a DIFFERENT matrix reference, which is
     * once per user setting, not once per frame.
     */
    private val videoPaint = Paint().apply {
        isFilterBitmap = true
        isAntiAlias = false
        isDither = false
    }
    private var appliedColorMatrix: FloatArray? = null

    override fun setVideoColorMatrix(matrix: FloatArray?) {
        if (matrix === appliedColorMatrix) return
        appliedColorMatrix = matrix
        videoPaint.colorFilter = matrix?.let { android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(it)) }
    }

    private var bitmap: Bitmap? = null

    /** Reused so that drawing a frame allocates nothing at all. */
    private val destination = RectF()
    private val sourceRect = Rect()

    /** Draws coverage in its one colour, which an ALPHA_8 bitmap takes from the paint (#1378). */
    private val tintPaint = Paint(paint)

    /** Uploaded overlay images with the bitmap each came from, for one contentHash, by image index. */
    private var overlayHash: Long = Long.MIN_VALUE
    private val overlayBitmaps = mutableListOf<Pair<RgbaBitmap, Bitmap>>()

    /** The images of the overlay before, which the new one takes when it shows the same bitmap (#1378). */
    private val earlierBitmaps = mutableListOf<Pair<RgbaBitmap, Bitmap>>()

    /**
     * Cue pixels arrive PREMULTIPLIED (the RgbaBitmap contract since the 2026-08-17 audit) and
     * an ARGB_8888 bitmap stores premultiplied, so the upload is a raw copy. The old path here
     * premultiplied by hand and then let setPixels premultiply AGAIN, which turned every
     * antialiased edge and translucent cue darker with each pass.
     * Done once for each bitmap while an overlay shows it.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    private fun overlayBitmapFor(
        source: RgbaBitmap,
        contentHash: Long,
        imageIndex: Int,
    ): Bitmap {
        if (contentHash != overlayHash) {
            dropEarlierBitmaps()
            earlierBitmaps += overlayBitmaps
            overlayBitmaps.clear()
            overlayHash = contentHash
        }
        overlayBitmaps.getOrNull(imageIndex)?.let { return it.second }
        check(imageIndex == overlayBitmaps.size) { "overlay images must be drawn in index order" }
        val kept = earlierBitmaps.indexOfFirst { it.first === source }
        val bitmap = if (kept >= 0) {
            earlierBitmaps.removeAt(kept).second
        } else {
            source.coverage?.let { coverageBitmap(it.bytes, source.width, source.height) }
                ?: PixelBuffer.ofBytes(source.pixels, source.width, source.height, PixelLayout.RgbaBytes, AlphaKind.Premultiplied)
                    .toAndroidBitmap()
        }
        overlayBitmaps += source to bitmap
        return bitmap
    }

    private fun dropEarlierBitmaps() {
        earlierBitmaps.forEach { it.second.recycle() }
        earlierBitmaps.clear()
    }

    override fun isValid(): Boolean = surface.isValid

    override fun lock(): TargetCanvas? {
        // Null means the whole canvas is redrawn, which it is: every frame clears and refills it.
        val canvas = surface.lockCanvas(null) ?: return null
        return SurfaceTargetCanvas(canvas)
    }

    override fun post(canvas: TargetCanvas) {
        surface.unlockCanvasAndPost((canvas as SurfaceTargetCanvas).canvas)
        // The overlay is drawn, so what it did not take is not needed.
        dropEarlierBitmaps()
    }

    override fun release() {
        bitmap?.recycle()
        bitmap = null
        dropEarlierBitmaps()
        overlayBitmaps.forEach { it.second.recycle() }
        overlayBitmaps.clear()
    }

    private inner class SurfaceTargetCanvas(val canvas: Canvas) : TargetCanvas {

        override val width: Int get() = canvas.width

        override val height: Int get() = canvas.height

        override fun clearToBlack() {
            // SRC rather than the default, so the buffer's old contents are replaced and not blended
            // with. A canvas from a lock is recycled memory, not a fresh page.
            canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
        }

        override fun drawFrame(rgba: ByteArray, sourceWidth: Int, sourceHeight: Int, layout: FrameLayout) {
            val picture = PixelBuffer.ofBytes(rgba, sourceWidth, sourceHeight, PixelLayout.RgbaBytes, AlphaKind.Opaque)
                .toAndroidBitmap(reuse = bitmap)
            if (picture !== bitmap) {
                bitmap?.recycle()
                bitmap = picture
            }
            destination.set(layout.drawLeft, layout.drawTop, layout.drawRight, layout.drawBottom)
            val saved = canvas.save()
            try {
                // Positive degrees are clockwise on a canvas, whose y axis points down, and the turn is
                // about the destination centre so that the drawn rectangle lands back on it.
                if (layout.rotationDegrees != 0) {
                    canvas.rotate(layout.rotationDegrees.toFloat(), layout.centerX, layout.centerY)
                }
                // Set after the turn, so it applies to the bitmap before the turn does.
                if (layout.mirrored) canvas.scale(-1f, 1f, layout.centerX, layout.centerY)
                val source = if (layout.cropsSource(sourceWidth, sourceHeight)) {
                    sourceRect.apply {
                        set(layout.sourceLeft, layout.sourceTop, layout.sourceRight, layout.sourceBottom)
                    }
                } else {
                    null
                }
                canvas.drawBitmap(picture, source, destination, videoPaint)
            } finally {
                canvas.restoreToCount(saved)
            }
        }

        override fun drawOverlayImage(
            bitmap: RgbaBitmap,
            left: Float,
            top: Float,
            drawWidth: Float,
            drawHeight: Float,
            contentHash: Long,
            imageIndex: Int,
        ) {
            val uploaded = overlayBitmapFor(bitmap, contentHash, imageIndex)
            val drawn = bitmap.coverage?.let { coverage -> tintPaint.apply { color = coverage.color } } ?: paint
            destination.set(left, top, left + drawWidth, top + drawHeight)
            canvas.drawBitmap(uploaded, null, destination, drawn)
        }
    }
}

/**
 * Fills [surface] with opaque black through a throwaway EGL context and lets go of it again (#530),
 * on the calling thread, leaving nothing current there. Destroying the window surface disconnects it
 * from [surface], which a canvas post never does, so a MediaCodec decoder can still take [surface]
 * afterwards. False when EGL refuses any step, as it does while a decoder or a canvas holds the
 * Surface.
 */
internal fun blankThroughEgl(surface: Surface): Boolean {
    val display = android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY)
    if (display == android.opengl.EGL14.EGL_NO_DISPLAY) return false
    val version = IntArray(2)
    if (!android.opengl.EGL14.eglInitialize(display, version, 0, version, 1)) return false
    var context = android.opengl.EGL14.EGL_NO_CONTEXT
    var window = android.opengl.EGL14.EGL_NO_SURFACE
    try {
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val found = IntArray(1)
        val wanted = intArrayOf(
            android.opengl.EGL14.EGL_RED_SIZE, 8,
            android.opengl.EGL14.EGL_GREEN_SIZE, 8,
            android.opengl.EGL14.EGL_BLUE_SIZE, 8,
            android.opengl.EGL14.EGL_RENDERABLE_TYPE, android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
            android.opengl.EGL14.EGL_SURFACE_TYPE, android.opengl.EGL14.EGL_WINDOW_BIT,
            android.opengl.EGL14.EGL_NONE,
        )
        if (!android.opengl.EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, found, 0) || found[0] == 0) {
            return false
        }
        val config = configs[0] ?: return false
        context = android.opengl.EGL14.eglCreateContext(
            display,
            config,
            android.opengl.EGL14.EGL_NO_CONTEXT,
            intArrayOf(android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, android.opengl.EGL14.EGL_NONE),
            0,
        )
        if (context == android.opengl.EGL14.EGL_NO_CONTEXT) return false
        window = android.opengl.EGL14.eglCreateWindowSurface(
            display,
            config,
            surface,
            intArrayOf(android.opengl.EGL14.EGL_NONE),
            0,
        )
        if (window == android.opengl.EGL14.EGL_NO_SURFACE) return false
        if (!android.opengl.EGL14.eglMakeCurrent(display, window, window, context)) return false
        android.opengl.GLES20.glClearColor(0f, 0f, 0f, 1f)
        android.opengl.GLES20.glClear(android.opengl.GLES20.GL_COLOR_BUFFER_BIT)
        return android.opengl.EGL14.eglSwapBuffers(display, window)
    } finally {
        android.opengl.EGL14.eglMakeCurrent(
            display,
            android.opengl.EGL14.EGL_NO_SURFACE,
            android.opengl.EGL14.EGL_NO_SURFACE,
            android.opengl.EGL14.EGL_NO_CONTEXT,
        )
        if (window != android.opengl.EGL14.EGL_NO_SURFACE) android.opengl.EGL14.eglDestroySurface(display, window)
        if (context != android.opengl.EGL14.EGL_NO_CONTEXT) android.opengl.EGL14.eglDestroyContext(display, context)
        // Android counts initialisations, so this ends only this one and leaves other users' EGL alone.
        android.opengl.EGL14.eglTerminate(display)
        android.opengl.EGL14.eglReleaseThread()
    }
}

/** Asks the display for [fps]; zero withdraws the request. API 30+. */
@android.annotation.TargetApi(30)
private fun writeSurfaceFrameRate(surface: Surface, fps: Float, mayGoBlack: Boolean) {
    if (mayGoBlack && Build.VERSION.SDK_INT >= 31) {
        surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS)
    } else {
        // Two arguments mean "only if seamless" on every version.
        surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
    }
}
