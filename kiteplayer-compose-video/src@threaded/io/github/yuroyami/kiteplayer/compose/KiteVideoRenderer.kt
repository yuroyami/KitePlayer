package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking

/**
 * The frame published for [KiteVideo] to draw: an image plus the presentation facts the bitmap
 * itself cannot carry, the aspect-corrected display width, the quarter turn, the mirror and the
 * crop.
 */
internal class KiteVideoFrame(
    /** Gives the image. A software frame's live image installs its pixels on this call, so make it in the draw phase. */
    private val imageSource: () -> ImageBitmap,
    val size: VideoSize,
    val rotationDegrees: Int,
    val requiresCommitFence: Boolean = false,
    private val release: () -> Unit = {},
    /** Mirrored left to right before the turn. */
    val mirrored: Boolean = false,
    /**
     * The edges of [image] that are not part of the picture, taken off before the mirror and the
     * turn (#497). Always one that fits [size]; null when the whole image is the picture.
     */
    val crop: PictureCrop? = null,
    /**
     * The flash guard's factor for this picture (#500): 1, the usual case, draws it as the picture
     * controls make it, and below 1 dims it while a flashing run lasts.
     */
    val dim: Float = 1f,
    /** True when the picture controls are in the pixels already, so the draw applies none (#1424). */
    val adjusted: Boolean = false,
    /** Told once, when a draw has recorded this picture (#1423). */
    private val onDrawn: () -> Unit = {},
) : AutoCloseable {
    constructor(
        image: ImageBitmap,
        size: VideoSize,
        rotationDegrees: Int,
        requiresCommitFence: Boolean = false,
        release: () -> Unit = {},
        mirrored: Boolean = false,
        crop: PictureCrop? = null,
        dim: Float = 1f,
        adjusted: Boolean = false,
    ) : this({ image }, size, rotationDegrees, requiresCommitFence, release, mirrored, crop, dim, adjusted)

    /** The image to draw. Read it in the draw phase only. */
    val image: ImageBitmap get() = imageSource()

    /** The size of what is shown: [size] less [crop]. */
    val shownSize: VideoSize get() = size.cropped(crop)

    private val closed = atomic(false)
    private val drawnTold = atomic(false)

    /** A node has recorded this picture. Several nodes and redraws of a held one count once. */
    internal fun noteDrawn() {
        if (drawnTold.compareAndSet(expect = false, update = true)) onDrawn()
    }

    /** Guarded by KiteVideoState's frame fence; one image may be drawn by several nodes. */
    internal var gpuCompletionCounted: Boolean = false

    override fun close() {
        if (closed.compareAndSet(expect = false, update = true)) release()
    }
}

/**
 * The subtitle overlay published for [KiteVideo] to draw above the picture: each item keeps its
 * authored position in the OVERLAY's own viewport
 * units, and the draw phase scales that viewport onto the component, the same output-space law
 * the Metal renderer obeys.
 */
internal class KiteVideoOverlay(
    val items: List<Item>,
    val viewportWidth: Int,
    val viewportHeight: Int,
) {
    internal class Item(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val image: ImageBitmap,
        /** Gives an image of coverage its colour (#1378). Null for an image that has colours. */
        val tint: ColorFilter? = null,
    )
}

/**
 * The renderer that feeds [KiteVideoState]: the fourth instance of the proven newest-wins shape
 * (Apple CALayer, AppKit, Android Surface, now Compose), differing only in where a finished
 * picture goes: not to a platform surface but into snapshot state, whose one reader is the draw
 * phase of [KiteVideo].
 *
 * The ownership rules are identical to its three siblings: the frame belongs to this renderer
 * from the moment [present] is called and is closed exactly once, including when superseded,
 * when conversion fails and when the renderer closes with it still in hand. [present] hands the
 * frame to the worker and returns at once. Only the newest frame is kept, and the displaced one
 * is closed and counted here because nothing else will ever see it.
 *
 * The software conversion is honest CPU work, and a stated last resort: RGBA bytes, then one
 * ImageBitmap per published frame. The YUV image path replaces that and owns
 * measuring both.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class KiteVideoRenderer(
    /** Converts a frame to tightly packed RGBA, one byte per component, no row padding. */
    private val convert: (VideoFrame) -> ByteArray,
    /** Whether [convert] rolls a frame's HDR off to SDR, which only the converter knows. */
    private val toneMapped: (VideoFrame) -> Boolean = { false },
    /** Releases what [convert] holds. Called once by close, on the worker, after the last conversion. */
    private val closeConverter: () -> Unit = {},
    /** Lets go of the arrays [convert] keeps for the next frame. Called on the worker after a still picture (#1442). */
    private val trimConverter: () -> Unit = {},
    /** Builds the drawable image and, when pooled, its asynchronous-consumer lease. */
    private val makeImage: (rgba: ByteArray, width: Int, height: Int) -> FrameImage,
    /** Publishes the newest finished frame, or null at close. Production writes snapshot state. */
    private val publish: (KiteVideoFrame?) -> Unit,
    /** Releases whatever backs [makeImage]. Called by close after the worker has been joined. */
    private val releaseImages: () -> Unit = {},
    /** Releases published-frame bookkeeping after the platform producer has been destroyed. */
    private val releasePublishedFrames: () -> Unit = {},
    /** Builds a premultiplied overlay image. Production asks [overlayImageBitmap]. */
    private val makeOverlayImage: (rgba: ByteArray, width: Int, height: Int) -> ImageBitmap =
        { rgba, width, height -> overlayImageBitmap(rgba, width, height) },
    /** Builds the image of a typeset one's coverage, drawn in its one colour (#1378). Production asks [coverageImageBitmap]. */
    private val makeCoverageImage: (coverage: ByteArray, width: Int, height: Int) -> ImageBitmap =
        { coverage, width, height -> coverageImageBitmap(coverage, width, height) },
    /** Publishes the active overlay, or null when it clears or the renderer closes. */
    private val publishOverlay: (KiteVideoOverlay?) -> Unit = {},
    /** Publishes the engine's scale mode into the draw-phase state. */
    private val publishScaleMode: (io.github.yuroyami.kiteplayer.VideoScale) -> Unit = {},
    /** Publishes the engine's picture controls into the draw-phase state. */
    private val publishAdjustments: (io.github.yuroyami.kiteplayer.VideoAdjustments) -> Unit = {},
    /** Publishes the engine's framing controls into the draw-phase state. */
    private val publishTransform: (io.github.yuroyami.kiteplayer.VideoTransform) -> Unit = {},
    /** Publishes the sampling the draw phase should scale the picture with. */
    private val publishFilterQuality: (androidx.compose.ui.graphics.FilterQuality) -> Unit = {},
    /** Publishes the 360 degree picture to draw a view into, or null for the flat picture (#460). */
    private val publishSphere: (SphereView?) -> Unit = {},
    /** Publishes the stereo layout to draw as an anaglyph, or null for the picture as it comes (#697). */
    private val publishAnaglyph: (io.github.yuroyami.kiteplayer.Stereo3dLayout?) -> Unit = {},
    /**
     * Publishes whether the flash guard is on, which the draw phase reads before it uses a frame's
     * factor, so a picture held dimmed brightens when the guard is turned off (#737).
     */
    private val publishFlashGuardOn: (Boolean) -> Unit = {},
    /** Optional platform GPU tier. Software frames still use this renderer's worker. */
    private val hardwareRenderer: KiteVideoHardwareRenderer? = null,
    /** The flash guard's clock, in nanoseconds: when each converted picture is about to show. */
    private val guardNanos: () -> Long = monotonicNanos(),
    /** The clock that tells a still picture from a video frame (#1442). */
    private val stillNanos: () -> Long = monotonicNanos(),
) : VideoRenderer {

    override fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        publishScaleMode(mode)
        // The hardware tier sizes its images for the area the picture covers (#1403).
        if (!closed.value) hardwareRenderer?.setScaleMode(mode)
        scaleMode.value = mode
        refitStill()
    }

    // What the view shows of a picture, which sizes a still one (#1442).
    private val scaleMode = atomic(io.github.yuroyami.kiteplayer.VideoScale.Fit)
    private val transform = atomic(io.github.yuroyami.kiteplayer.VideoTransform.Identity)

    // Both need every pixel of the picture.
    private val anaglyphDrawn = atomic(false)
    private val sphereDrawn = atomic(false)

    /** The still picture shown smaller than it was decoded, or null. Worker thread only. */
    private var still: Still? = null

    /** Whether [still] is set, for the threads that change the view. */
    private val stillHeld = atomic(false)

    /**
     * A still picture and its frame, kept open so a view that grows can get the picture again. The
     * decoded planes cost a third of an RGBA copy.
     */
    private class Still(val frame: VideoFrame, val shown: androidx.compose.ui.unit.IntSize, val dim: Float, val epoch: Long)

    private fun dropStill() {
        still?.frame?.close()
        still = null
        stillHeld.value = false
    }

    /** Wakes the worker to look whether the still picture is large enough for what the view shows now. */
    private fun refitStill() {
        if (stillHeld.value) signal.trySend(Unit)
    }

    private fun sizeForStill(size: VideoSize, rotation: Int, headroom: Float): androidx.compose.ui.unit.IntSize? =
        if (anaglyphDrawn.value || sphereDrawn.value) null
        else stillPixelSize(size, rotation, surfaceWidth.value, surfaceHeight.value, scaleMode.value, transform.value, headroom)

    /** Makes the still picture again when the view shows more of it than it holds. Worker thread only. */
    private fun refitStillNow() {
        val held = still ?: return
        val gone = kotlinx.atomicfu.locks.synchronized(pictureLock) { pictureEpoch != held.epoch }
        if (gone) return dropStill()
        val frame = held.frame
        val rotation = quarterTurn(frame.rotationDegrees)
        val needed = sizeForStill(frame.size, rotation, 1f)
        if (needed != null && needed.width <= held.shown.width && needed.height <= held.shown.height) return
        // Half as large again as the view needs, so a window that is dragged larger does not make
        // the picture again for each of its sizes.
        val target = if (needed == null) null else sizeForStill(frame.size, rotation, 1.5f)
        still = null
        stillHeld.value = false
        val rgba = try {
            convert(frame)
        } catch (failure: Throwable) {
            frame.close()
            return failFrame(failure.message ?: "the converter failed")
        }
        show(frame, rgba, target, held.dim, held.epoch, again = true)
        trimConverter()
    }

    /**
     * The draw applies the controls with a colour filter, so a change shows at once. Where that
     * filter has no power curve, a gamma other than 1 moves all of them into the pixels: the worker
     * writes them into a software picture and the platform GPU tier draws them in its blit. Each
     * frame says which it is, so no frame gets them twice (#1424).
     */
    override fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {
        val inPixels = adjustments.takeIf { it.gamma != 1f && !gammaFilterDrawable }
        pixelAdjustments.value = inPixels
        hardwareRenderer?.setAdjustments(inPixels ?: io.github.yuroyami.kiteplayer.VideoAdjustments.Identity)
        publishAdjustments(adjustments)
    }

    /** The controls the pixels take, or null while the draw's filter can apply them all. */
    private val pixelAdjustments = atomic<io.github.yuroyami.kiteplayer.VideoAdjustments?>(null)

    /** Whether the last software picture has the controls in its pixels. */
    private val lastAdjusted = atomic(false)

    /**
     * The flash guard's mode (#500). This renderer guards the pictures it converts itself; it cannot
     * read a system setting, so [io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem] is off here.
     * The platform GPU tier guards its own pictures in its blit, so the mode goes on to it.
     */
    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        // A change of mode starts the history afresh, as taking the picture off does.
        if (flashGuard.getAndSet(mode) != mode) guardForgets.value = true
        publishFlashGuardOn(mode == io.github.yuroyami.kiteplayer.FlashGuard.On)
        hardwareRenderer?.setFlashGuard(mode)
    }

    private val flashGuard = atomic(io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem)

    /** The detector and its grid, the worker's alone. */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private val guard = io.github.yuroyami.kiteplayer.spi.VideoFlashGuard()
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private val guardCells = FloatArray(io.github.yuroyami.kiteplayer.spi.VideoFlashGuard.MEASURES)

    /** Set when the picture is taken off or the mode changes, so the worker starts the guard afresh. */
    private val guardForgets = atomic(false)

    /**
     * The flash guard's factor for [rgba], measured on a sparse lattice of it. Worker thread only.
     * 1 when the guard is off.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private fun dimFor(rgba: ByteArray, width: Int, height: Int): Float {
        if (flashGuard.value != io.github.yuroyami.kiteplayer.FlashGuard.On) return 1f
        if (guardForgets.getAndSet(false)) guard.reset()
        io.github.yuroyami.kiteplayer.spi.VideoFlashGuard.cellsFromRgba(rgba, width, height, into = guardCells)
        return guard.factorFor(guardCells, guardNanos())
    }

    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        publishTransform(transform)
        // The hardware tier sizes its images for the turned picture (#428); the draw turns it.
        if (!closed.value) hardwareRenderer?.setTransform(transform)
        this.transform.value = transform
        refitStill()
    }

    /** The whole sphere and a tile of it, where this platform runs the program that draws views (#460). */
    override fun projects(kind: io.github.yuroyami.kiteplayer.ProjectionKind): Boolean =
        sphereViewsDrawable && io.github.yuroyami.kiteplayer.spi.SphericalLens.draws(kind)

    /**
     * The draw phase draws the view into a 360 degree picture that this renderer [projects], while
     * the view is projected (#460), and the flat picture otherwise. The hardware tier is told the
     * projection only when the view is drawn, so that it hands over the whole picture rather than
     * one fitted to the area, whose detail the view would enlarge away.
     */
    override fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {
        val drawn = projection?.takeIf { view.projected && projects(it.kind) }
        publishSphere(drawn?.let { SphereView(it, view) })
        sphereDrawn.value = drawn != null
        refitStill()
        if (!closed.value) hardwareRenderer?.setProjection(drawn, view)
    }

    /**
     * Where Skia draws the picture, which runs the anaglyph's program (#697). The Android GPU tier
     * hands over pictures already fitted, and Android has no anaglyph yet, so it draws none.
     */
    override val drawsAnaglyph: Boolean
        get() = anaglyphsDrawable && hardwareRenderer == null

    override fun setAnaglyph(layout: io.github.yuroyami.kiteplayer.Stereo3dLayout?) {
        publishAnaglyph(layout?.takeIf { drawsAnaglyph })
        anaglyphDrawn.value = layout != null && drawsAnaglyph
        refitStill()
    }

    /**
     * The render-quality ladder reaches TWO places from here, and it has to reach both.
     *
     * The scaler is Compose's own: the draw phase enlarges the published image, so the kernel is
     * a `filterQuality` on that one call. Dithering, debanding and the animation upscaler are not
     * Compose's to do, so they go on to the platform GPU tier, which is the only thing in this path
     * holding a shader.
     * Forgetting the second half is why a dither could be switched on and change nothing on the
     * Android GPU tier: the engine talks to THIS renderer, never to the one underneath it.
     */
    override fun setRenderQuality(quality: io.github.yuroyami.kiteplayer.RenderQuality) {
        publishFilterQuality(
            when (quality.scaler) {
                io.github.yuroyami.kiteplayer.VideoScaler.CatmullRom ->
                    androidx.compose.ui.graphics.FilterQuality.High
                io.github.yuroyami.kiteplayer.VideoScaler.Bilinear ->
                    androidx.compose.ui.graphics.FilterQuality.Low
            },
        )
        hardwareRenderer?.setRenderQuality(quality)
    }

    /** The images of the published overlay, by the bitmap each was made of. */
    private var overlayImages: Map<io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap, ImageBitmap> = emptyMap()

    /** The contentHash the published overlay was built from, so an unchanged one is not rebuilt. */
    private var overlayHash: Long = Long.MIN_VALUE

    private val presented = atomic(0L)
    private val superseded = atomic(0L)
    private val failed = atomic(0L)
    private val closed = atomic(false)

    /** Set once when a converter refuses the backend's frame type; see [UnsupportedFrameType]. */
    private val unsupportedPairing = atomic(false)

    /** Orders the overlay publications against close's final null. */
    private val overlayPublishLock = kotlinx.atomicfu.locks.SynchronizedObject()

    /** The single frame waiting to be converted. Newest wins; the displaced one is closed here. */
    private val pending = atomic<VideoFrame?>(null)

    /**
     * Orders a conversion's take and publication against [clearPicture]. The worker takes the
     * waiting frame and reads [pictureEpoch] in one hold, and publishes in another only if the
     * epoch has not moved, so a frame accepted before a clear never reaches the screen after it.
     */
    private val pictureLock = kotlinx.atomicfu.locks.SynchronizedObject()

    /** Moved on by each [clearPicture]. Read and written only under [pictureLock]. */
    private var pictureEpoch = 0L

    /** Wakes the worker. Conflated, so a signal sent before it waits is kept rather than lost. */
    private val signal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val eventFlow = MutableSharedFlow<RendererEvent>(
        replay = 8,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<RendererEvent> = eventFlow.asSharedFlow()

    /**
     * When this renderer last said that it tone mapped, in milliseconds on [toneMapClock]. It says
     * so at most once a second: the engine warns once per open and ignores the rest, and a once
     * only announcement left every later HDR item on this renderer without its warning. Worker only.
     */
    private var toneMapSaidAt = Long.MIN_VALUE
    private val toneMapClock = kotlin.time.TimeSource.Monotonic.markNow()

    private val dispatcher: CloseableCoroutineDispatcher = newSingleThreadContext("kiteplayer-kitevideo")
    private val worker = CoroutineScope(dispatcher + SupervisorJob())
    private val workerJob: Job = worker.launch {
        try {
            while (!closed.value) {
                signal.receive()
                refitStillNow()
                convertPending()
            }
        } catch (_: ClosedReceiveChannelException) {
            // close() closed the signal channel. The ordinary way out, not a fault.
        }
    }

    /** Carries platform surface failures through the one renderer event stream exposed to core. */
    private val hardwareEventJob: Job? = hardwareRenderer?.let { renderer ->
        worker.launch {
            renderer.events.collect(eventFlow::emit)
        }
    }

    /** Frames whose picture was published for drawing. */
    val presentedFrames: Long get() = presented.value + (hardwareRenderer?.presentedFrames ?: 0L)

    /**
     * Frames replaced in the waiting slot by a newer one before they could be converted, or let go
     * because the picture was taken off before they were published.
     */
    val supersededFrames: Long get() = superseded.value + (hardwareRenderer?.supersededFrames ?: 0L)

    /** Frames that published nothing: a bad conversion, a failed image build, a close in flight. */
    val failedFrames: Long get() = failed.value + (hardwareRenderer?.failedFrames ?: 0L)

    /** Per-published-frame CPU cost of convert plus image build. See [KiteVideoFrameCost]. */
    private val cost = FrameCostTracker()

    fun costSnapshot(): KiteVideoFrameCost = cost.snapshot()

    override suspend fun sampleShown(columns: Int, rows: Int): io.github.yuroyami.kiteplayer.spi.ShownSample? =
        if (closed.value || !lastFromHardware.value) null else hardwareRenderer?.sampleShown(columns, rows)

    override fun videoDecoderFactories() = hardwareRenderer?.videoDecoderFactories().orEmpty()

    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> =
        hardwareRenderer?.supportedHardwareSurfaces().orEmpty()

    override fun supports(format: PlayerPixelFormat): Boolean =
        format != PlayerPixelFormat.Opaque || hardwareRenderer?.supports(format) == true

    override fun accepts(shape: io.github.yuroyami.kiteplayer.spi.FrameShape): Boolean = when (shape) {
        is io.github.yuroyami.kiteplayer.spi.FrameShape.Memory -> shape.pixelFormat != PlayerPixelFormat.Opaque
        is io.github.yuroyami.kiteplayer.spi.FrameShape.Surface -> hardwareRenderer?.accepts(shape) == true
    }

    /** True while the last frame went to [hardwareRenderer] rather than this renderer's own image (#736). */
    private val lastFromHardware = atomic(false)

    /**
     * The hardware tier's answer while its frame is the one shown, because its blit runs only when
     * a codec frame latches and a held picture there shows a change only after the engine decodes
     * it again (#736); this renderer's own image is drawn again by Compose, so true otherwise, but
     * for a picture with the controls in its pixels.
     */
    override val redrawsHeldPicture: Boolean
        get() = if (lastFromHardware.value) hardwareRenderer?.redrawsHeldPicture ?: true
        else pixelAdjustments.value == null && !lastAdjusted.value

    /**
     * The hardware tier's lead while its frame is the one shown, because it holds its images until
     * their refresh (#738). This renderer's own image is drawn at once, so it asks for none.
     */
    override val presentLeadNanos: Long
        get() = if (lastFromHardware.value) hardwareRenderer?.presentLeadNanos ?: 0L else 0L

    /** The hardware tier's answer: it mixes frames for smooth motion where the refresh is known (#696). */
    override val blendsFrames: Boolean get() = hardwareRenderer?.blendsFrames ?: false

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        if (closed.value) {
            frame.close()
            failed.incrementAndGet()
            return false
        }
        val hardware = hardwareRenderer
        val surface = frame.hardwareSurface
        if (hardware != null && surface != null && surface in hardware.supportedHardwareSurfaces()) {
            lastFromHardware.value = true
            if (stillHeld.value) {
                // The still picture is behind this one now, and must not be made again over it.
                kotlinx.atomicfu.locks.synchronized(pictureLock) { pictureEpoch += 1 }
                refitStill()
            }
            return hardware.present(frame, targetNanos)
        }
        lastFromHardware.value = false
        val displaced = pending.getAndSet(frame)
        if (displaced != null) {
            displaced.close()
            superseded.incrementAndGet()
        }
        // Re-read after the store: close() writes `closed` before draining the slot, so between
        // the two of them the frame is never stranded with no worker alive to take it.
        if (closed.value) {
            drainPending()
            return false
        }
        signal.trySend(Unit)
        return true
    }

    /** Converts and publishes whatever is waiting, if anything. Worker thread only. */
    private fun convertPending() {
        var epoch = 0L
        val frame = kotlinx.atomicfu.locks.synchronized(pictureLock) {
            epoch = pictureEpoch
            pending.getAndSet(null)
        } ?: return
        dropStill()
        // A refused PAIRING is refused for this renderer's whole life. Retrying it per
        // frame pays the same doomed conversion thirty times a second and republishes the same
        // sentence; the frame is still closed and still counted, because silence would be worse.
        if (unsupportedPairing.value) {
            frame.close()
            failed.incrementAndGet()
            return
        }
        // The cost clock starts before the conversion and stops after the image build, because
        // that pair is exactly the CPU work this software path pays per published frame.
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        if (toneMapped(frame)) {
            val now = toneMapClock.elapsedNow().inWholeMilliseconds
            if (toneMapSaidAt == Long.MIN_VALUE || now - toneMapSaidAt >= 1_000L) {
                toneMapSaidAt = now
                eventFlow.tryEmit(RendererEvent.ToneMapEngaged(transfer = frame.colorSpace.transfer.name))
            }
        }
        val size = frame.size
        val rgba = try {
            convert(frame)
        } catch (refusal: UnsupportedFrameType) {
            unsupportedPairing.value = true
            // Every frame of this backend would fail the same way, so the renderer is finished.
            failed.incrementAndGet()
            eventFlow.tryEmit(RendererEvent.Failed(refusal.message ?: "this renderer cannot read the backend's frames"))
            null
        } catch (failure: Throwable) {
            failFrame(failure.message ?: "the converter failed")
            null
        }
        if (rgba == null) return frame.close()

        val width = size.width
        val height = size.height
        if (width <= 0 || height <= 0) {
            frame.close()
            failFrame("a ${width}x$height frame has no pixels to draw")
            return
        }
        val required = width.toLong() * height.toLong() * RGBA_BYTES_PER_PIXEL
        if (rgba.size.toLong() != required) {
            frame.close()
            failFrame("the converter returned ${rgba.size} bytes for a ${width}x$height frame, which needs $required")
            return
        }

        // Measured before the image is built, so the picture that completes a run is already dimmed.
        val dim = dimFor(rgba, width, height)
        val now = stillNanos()
        val alone = size != lastSize || now - lastPictureNanos >= STILL_AFTER_NANOS
        lastSize = size
        lastPictureNanos = now
        // The crop counts pixels of the whole picture, so a cropped one stays whole.
        val target = if (alone && frame.crop == null) sizeForStill(size, quarterTurn(frame.rotationDegrees), 1f) else null
        show(frame, rgba, target, dim, epoch, again = false, started)
        // One picture is likely all there is for a while, and its arrays are as large as it is.
        if (alone) trimConverter()
    }

    // The last picture's size and time, which tell a still from a video. Worker thread only.
    private var lastSize: VideoSize? = null
    private var lastPictureNanos = 0L

    /**
     * Builds the image of [frame] from [rgba] and publishes it, at [target] when it is a still
     * picture shown smaller than it is. Closes the frame, or keeps it for [refitStillNow]. Worker
     * thread only.
     */
    private fun show(
        frame: VideoFrame,
        rgba: ByteArray,
        target: androidx.compose.ui.unit.IntSize?,
        dim: Float,
        epoch: Long,
        again: Boolean,
        started: kotlin.time.TimeSource.Monotonic.ValueTimeMark = kotlin.time.TimeSource.Monotonic.markNow(),
    ) {
        val size = frame.size
        val rotation = quarterTurn(frame.rotationDegrees)
        val mirrored = frame.mirrored
        val crop = frame.crop?.takeIf { !it.isEmpty && it.fits(size.width, size.height) }
        val pts = frame.pts
        val inPixels = pixelAdjustments.value
        // Ownership ends here for a picture shown whole. Everything below works on this renderer's bytes.
        if (target == null) frame.close()
        val image = try {
            val fitted = if (target == null) rgba else areaAveraged(rgba, size.width, size.height, target.width, target.height)
            makeImage(
                if (inPixels != null) adjustPixels(fitted, inPixels) else fitted,
                target?.width ?: size.width,
                target?.height ?: size.height,
            )
        } catch (failure: Throwable) {
            if (target != null) frame.close()
            failFrame(failure.message ?: "building the image failed")
            return
        }
        if (!again) cost.record(started.elapsedNow().inWholeNanoseconds)
        val finished = KiteVideoFrame(
            imageSource = { image.image },
            size = size,
            rotationDegrees = rotation,
            requiresCommitFence = image.requiresCommitFence,
            release = image.release,
            mirrored = mirrored,
            crop = crop,
            dim = dim,
            adjusted = inPixels != null,
            // Best effort: the display list has the picture, and nothing tells when it is on glass.
            onDrawn = {
                if (!again) {
                    eventFlow.tryEmit(
                        RendererEvent.FramePresented(pts, atNanos = io.github.yuroyami.kiteplayer.MonotonicClock.System.nanos(), exact = false),
                    )
                }
            },
        )
        lastAdjusted.value = inPixels != null
        val current = kotlinx.atomicfu.locks.synchronized(pictureLock) {
            if (pictureEpoch == epoch) publish(finished)
            pictureEpoch == epoch
        }
        if (!current) {
            // The picture was taken off while this frame was converted (#530).
            if (target != null) frame.close()
            finished.close()
            if (!again) superseded.incrementAndGet()
            return
        }
        if (target != null) {
            still = Still(frame, target, dim, epoch)
            stillHeld.value = true
            // The view may have changed while this picture was made.
            refitStill()
        }
        if (!again) presented.incrementAndGet()
    }

    /**
     * Takes the picture off (#530). The GPU tier first makes sure nothing it accepted can still
     * arrive, then the frame waiting for the worker goes, a conversion in flight is told its
     * picture is gone, and null is published, so [KiteVideo] draws the subtitles alone over
     * whatever lies behind it until the next frame.
     */
    override fun clearPicture() {
        if (closed.value) return
        hardwareRenderer?.clearPicture()
        kotlinx.atomicfu.locks.synchronized(pictureLock) {
            if (closed.value) return
            pending.getAndSet(null)?.let { waiting ->
                waiting.close()
                superseded.incrementAndGet()
            }
            pictureEpoch += 1
            publish(null)
        }
        refitStill()
        guardForgets.value = true
    }

    /** Forwarded to the hardware renderer, which may hold a frame rate request (#598). */
    override fun playbackEnded() {
        if (closed.value) return
        hardwareRenderer?.playbackEnded()
    }

    /** Counts the frame and reports why. The renderer is fine; this frame was not. */
    private fun failFrame(detail: String) {
        failed.incrementAndGet()
        eventFlow.tryEmit(RendererEvent.FrameFailed(detail))
    }

    /** Closes and counts a frame nobody will convert. */
    private fun drainPending() {
        val stranded = pending.getAndSet(null) ?: return
        stranded.close()
        failed.incrementAndGet()
    }

    override fun vsyncIntervalNanos(): Long? = null

    override fun setViewport(width: Int, height: Int, scale: Float) {
        surfaceWidth.value = (width * scale).toInt()
        surfaceHeight.value = (height * scale).toInt()
        if (!closed.value) hardwareRenderer?.setViewport(width, height, scale)
        refitStill()
    }

    private val surfaceWidth = atomic(0)
    private val surfaceHeight = atomic(0)

    /**
     * KiteVideo composites overlays in OUTPUT space, mapping the overlay's viewport onto the whole
     * component, so the engine can rasterise text at these pixels and have it drawn at 1:1 instead
     * of stretched from the video's smaller canvas. Every renderer follows the same rule:
     * docs/subtitle-placement.md.
     */
    override val outputSize: io.github.yuroyami.kiteplayer.VideoSize?
        get() {
            val width = surfaceWidth.value
            val height = surfaceHeight.value
            if (width <= 0 || height <= 0) return null
            return io.github.yuroyami.kiteplayer.VideoSize(width, height)
        }

    /**
     * Converts and publishes the overlay. Inline rather than on the worker: cues change
     * about once a second, a typeset scene sends only what moved, and the engine already calls this
     * off the UI thread. An unchanged contentHash republishes nothing, which keeps a paused picture's draw
     * state untouched.
     */
    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        if (closed.value) return
        if (overlay == null || overlay.images.isEmpty()) {
            if (overlayHash != Long.MIN_VALUE) {
                overlayHash = Long.MIN_VALUE
                overlayImages = emptyMap()
                publishOverlay(null)
            }
            return
        }
        if (overlay.contentHash == overlayHash) return
        var anyFailed = false
        val made = HashMap<io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap, ImageBitmap>()
        val items = overlay.images.mapNotNull { image ->
            val bitmap = image.bitmap
            if (bitmap.width <= 0 || bitmap.height <= 0) return@mapNotNull null
            KiteVideoOverlay.Item(
                x = image.x,
                y = image.y,
                width = bitmap.width,
                height = bitmap.height,
                image = try {
                    // RgbaBitmap compares by identity: a sign that stands still keeps its image (#1378).
                    (overlayImages[bitmap] ?: overlayImageOf(bitmap)).also { made[bitmap] = it }
                } catch (failure: Throwable) {
                    anyFailed = true
                    eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "building an overlay image failed"))
                    return@mapNotNull null
                },
                tint = bitmap.coverage?.let { ColorFilter.tint(Color(it.color)) },
            )
        }
        /* Both halves. A failed image build must NOT advance the hash: recording the
         * content as published would skip the retry the next setOverlay call is, and the text
         * would simply never appear. And a close that raced this build must win: publishing
         * after close would hand a dead renderer's images to a live composition. */
        kotlinx.atomicfu.locks.synchronized(overlayPublishLock) {
            // Checked and published under one lock: the plain check let a close
            // land between it and the publish, pinning a dead renderer's cues on screen for ever.
            if (closed.value) return
            if (!anyFailed) overlayHash = overlay.contentHash
            overlayImages = made
            publishOverlay(
                KiteVideoOverlay(
                    items = items,
                    viewportWidth = overlay.viewportWidth,
                    viewportHeight = overlay.viewportHeight,
                ),
            )
        }
    }

    private fun overlayImageOf(bitmap: io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap): ImageBitmap =
        bitmap.coverage?.let { makeCoverageImage(it.bytes, bitmap.width, bitmap.height) }
            ?: makeOverlayImage(bitmap.pixels, bitmap.width, bitmap.height)

    /**
     * Stops converting and publishes null so no closed renderer's picture outlives it.
     *
     * The order is its siblings': mark closed so [present] refuses, close the signal so the
     * worker's wait ends, join the worker so a conversion in flight finishes with the buffers it
     * started with, then drain the slot (final, because nothing is left running to refill it),
     * publish the null, close the converter on the worker's thread and release that thread. A
     * step that throws does not stop the steps after it; the first failure is thrown at the end.
     */
    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        var failure: Throwable? = null
        fun step(action: () -> Unit) {
            try {
                action()
            } catch (caught: Throwable) {
                if (failure == null) failure = caught
            }
        }
        step { hardwareRenderer?.close() }
        signal.close()
        worker.cancel()
        runBlocking { workerJob.join() }
        hardwareEventJob?.let { runBlocking { it.join() } }
        step {
            drainPending()
            // The worker has ended, so its still picture is this thread's to close.
            dropStill()
            publish(null)
            releasePublishedFrames()
            kotlinx.atomicfu.locks.synchronized(overlayPublishLock) { publishOverlay(null) }
        }
        // After the join and the null publish: no worker can ask for an image and no reader
        // should be handed one, so the image storage goes back now.
        step(releaseImages)
        // The worker's job has ended, so its thread is idle: the converter closes where it ran.
        step { runBlocking(dispatcher) { closeConverter() } }
        dispatcher.close()
        failure?.let { throw it }
    }

    private companion object {
        private const val RGBA_BYTES_PER_PIXEL: Long = 4L
    }
}

/** A monotonic clock in nanoseconds from its first reading. */
internal fun monotonicNanos(): () -> Long {
    val start = kotlin.time.TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeNanoseconds }
}
