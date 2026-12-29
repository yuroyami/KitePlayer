package io.github.yuroyami.kiteplayer.output

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.TreeMap

private const val RGBA_OUTPUT_USAGE: Long =
    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT

/**
 * Which waiting image the Compose bridge hands over at a refresh whose frame time is
 * [frameTimeNanos], with [refreshNanos] the refresh interval or 0 where unknown (#738).
 * [heldTargets] are the targets of the waiting images, oldest first. A target is due at the refresh
 * nearest it, so the answer is the newest image whose target is at most half a refresh after the
 * frame time, or -1 when none is due yet. The caller releases the waiting images before the answer,
 * because a later image is already due.
 */
internal fun dueHeldImage(heldTargets: List<Long>, frameTimeNanos: Long, refreshNanos: Long): Int {
    val latest = frameTimeNanos + refreshNanos.coerceAtLeast(0L) / 2
    return heldTargets.indexOfLast { it <= latest }
}

/**
 * One image the Compose bridge draws for a frame under smooth motion (#696), with the timestamp the
 * hand-over picks it by. A [weight] of 1 is the next picture alone. A weight between 0 and 1 is the
 * shown picture and the next one mixed in linear light, by the next picture's share.
 */
internal data class SmoothMotionDraw(val timestampNanos: Long, val weight: Float)

/**
 * The images for one new frame under smooth motion (#696). [replacesWaiting] is true when the image
 * still waiting from the frame before is due at the same refresh as this frame's mix, so the mix
 * takes its place.
 */
internal data class SmoothMotionPlan(val draws: List<SmoothMotionDraw>, val replacesWaiting: Boolean = false)

/** A mix whose weight is this close to 0 or 1 changes no 8-bit value, so it is drawn as a plain picture. */
private const val SMOOTH_MOTION_WEIGHT_FLOOR = 1f / 256f

/**
 * Plans the images the Compose bridge draws for a frame aimed at [nextTargetNanos] under smooth
 * motion (#696). The frame on screen is aimed at [shownTargetNanos], or null when there is none.
 * [refreshNanos] is the refresh interval, or 0 where unknown, and [edgeAnchorNanos] is one refresh
 * edge, a Choreographer frame time, or null before the first one. [waitingTargetNanos] is the
 * timestamp of the newest image not yet handed over, or null.
 *
 * The answer is the next picture alone at its target, unless the frame change falls inside a
 * refresh. Then it is the two pictures mixed at that refresh's edge, by [SmoothMotion]'s weight, and
 * the next picture alone at the edge after it. A generation change is never mixed.
 */
internal fun planSmoothMotion(
    shownTargetNanos: Long?,
    nextTargetNanos: Long,
    sameGeneration: Boolean,
    refreshNanos: Long,
    edgeAnchorNanos: Long?,
    waitingTargetNanos: Long?,
): SmoothMotionPlan {
    val alone = SmoothMotionPlan(listOf(SmoothMotionDraw(nextTargetNanos, 1f)))
    if (shownTargetNanos == null || !sameGeneration || refreshNanos <= 0 || edgeAnchorNanos == null) return alone
    val edge = edgeAnchorNanos + (nextTargetNanos - edgeAnchorNanos).floorDiv(refreshNanos) * refreshNanos
    val weight = io.github.yuroyami.kiteplayer.spi.SmoothMotion.nextFrameWeight(
        shownTargetNanos, nextTargetNanos, edge, refreshNanos,
    )
    if (weight < SMOOTH_MOTION_WEIGHT_FLOOR || weight > 1f - SMOOTH_MOTION_WEIGHT_FLOOR) return alone
    // An image is due at the refresh nearest its timestamp, as dueHeldImage decides.
    val replaces = waitingTargetNanos != null &&
        waitingTargetNanos > edge - refreshNanos / 2 && waitingTargetNanos <= edge + refreshNanos / 2
    return SmoothMotionPlan(
        listOf(SmoothMotionDraw(edge, weight), SmoothMotionDraw(edge + refreshNanos, 1f)),
        replaces,
    )
}

/** An accepted timed release keeps its terminal outcome even if renderer close wins the race. */
internal fun acceptedTimedReleaseCompletion(recordFailure: () -> Unit): (Boolean) -> Unit =
    { rendered -> if (!rendered) recordFailure() }

/**
 * Turns direct MediaCodec output into immutable RGBA hardware [Bitmap] frames for a GPU client.
 *
 * MediaCodec writes vendor YUV into an external-OES [SurfaceTexture]. One GLES2 shader pass writes
 * RGBA_8888 into an [ImageReader], and [Bitmap.wrapHardwareBuffer] gives the client a Skia-readable
 * hardware image. No video pixels enter Kotlin or CPU memory.
 *
 * The composited target preserves Android's exact SDR RGB spaces. Android 12+ decoders may feed it
 * 10-bit/HDR sources by performing the platform's hardware HDR-to-SDR tone map first. The decoder
 * must accept that request, and any recognized contradictory output metadata is rejected before a
 * frame is exposed. The client callback may run on the renderer's GL thread and must return
 * promptly. Subtitle composition remains the client's job.
 *
 * Smooth motion (#696). With `RenderQuality.smoothMotion` on and the display's refresh known, each
 * frame is drawn into a picture of its own first. A frame change that falls inside a refresh then
 * gives two images: the two pictures mixed in linear light for that refresh, by the weight that
 * [io.github.yuroyami.kiteplayer.spi.SmoothMotion] gives, and the new picture alone for the next.
 * A frame from another generation is never mixed. With smooth motion off, each frame is drawn
 * straight into its image, as before.
 */
public class AndroidGpuImageVideoRenderer(
    private val onImage: (AndroidGpuImageFrame) -> Unit,
) : VideoRenderer {
    init {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Android GPU hardware images require API 29"
        }
    }

    private val presented = atomic(0L)
    private val superseded = atomic(0L)
    private val failed = atomic(0L)
    private val releaseCompletion = acceptedTimedReleaseCompletion { failed.incrementAndGet() }
    private val closed = atomic(false)
    private val bridgeFailure = atomic<Throwable?>(null)
    private val eventFlow = MutableSharedFlow<RendererEvent>(replay = 4, extraBufferCapacity = 4)
    private val bridge = OesRgbaBridge(::publishImage, ::recordSuperseded, ::bridgeFailed) {
        eventFlow.tryEmit(RendererEvent.SurfaceAvailable)
    }

    /**
     * The render-quality passes. This tier blits OES to an RGBA8 image, so eight bits is
     * what the dither spreads across; anything it cannot do it ignores, as the SPI allows.
     *
     * Asking for a kernel also changes the SIZE of that image. The blit normally refuses to
     * enlarge, because enlarging in an intermediate buffer wastes memory when the drawing step
     * can do it just as well. On Android it cannot: Compose maps every FilterQuality above None
     * onto one boolean, `isFilterBitmap`, so High and Low are the same bilinear and the kernel
     * has nowhere else to run. With one requested, the blit takes the enlargement itself and
     * Compose then draws at 1:1. Ask for none and the old size law holds, bit for bit.
     *
     * That enlargement is paid for in memory: the queue holds six buffers, and they grow from the
     * source's size to the viewport's. A 480p film on a 1080p phone goes from about 8 MB to about
     * 50 MB. It is bounded by the display and it is opt-in, which is why the cost is taken rather
     * than capped, but it is a cost and it belongs next to the switch that spends it.
     *
     * The animation upscaler lets the blit enlarge for the same reason, and runs ahead of it: the
     * picture is drawn at its own size, debanded there if asked, the network doubles it, and the
     * blit then takes the doubled picture to the viewport with the kernel, the colour controls and
     * the dither. It runs only past the network's 1.2x rule, and a GPU that cannot draw into half
     * floats skips it, once, with a log line saying why.
     */
    override fun setRenderQuality(quality: io.github.yuroyami.kiteplayer.RenderQuality) {
        bridge.ditherStep.set(if (quality.dither) 1f / 255f else 0f)
        // Same 1/16384 scale as the Metal packer, for the same reason recorded there: a one step
        // band survives a smaller threshold and the pass would then do nothing.
        bridge.debandThreshold.set(if (quality.deband) quality.debandThreshold / 16384f else 0f)
        bridge.debandRange.set(quality.debandRange)
        bridge.debandGrain.set(if (quality.deband) quality.debandGrain / 16384f else 0f)
        bridge.bicubic.set(quality.scaler == io.github.yuroyami.kiteplayer.VideoScaler.CatmullRom)
        bridge.linearLight.set(quality.linearLight)
        bridge.animationUpscaler.set(quality.animationUpscaler)
        bridge.smoothMotion.set(quality.smoothMotion)
    }

    /** True where the display's refresh is known: the bridge then mixes the refresh of a frame change (#696). */
    override val blendsFrames: Boolean get() = displayVsyncNanos != null

    override fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {
        // The Android half: the OES-to-RGBA blit is the ONE hook this tier has, and it
        // now applies the same unit-domain law every other renderer does. A paused picture
        // takes the new colours at the next latch, which the engine's redraw brings (#463).
        bridge.adjust.set(GlState.packGlAdjust(adjustments))
    }

    /**
     * The flash guard's mode (#500). The blit measures each picture it latches and dims it while a
     * flashing run lasts. Android has no system setting to follow, so `FollowSystem` is off here.
     */
    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        val on = mode == io.github.yuroyami.kiteplayer.FlashGuard.On
        // A change of mode starts the history afresh, as taking the picture off does.
        if (bridge.flashGuardOn.getAndSet(on) != on) bridge.flashGuardForgets.set(true)
    }

    /** False: the blit runs at each latch only, so a held picture shows a change from a redraw (#463). */
    override val redrawsHeldPicture: Boolean get() = false
    private val codecTarget = MediaCodecSurfaceTarget(initialSurface = bridge.surface)
    private val directFactory = MediaCodecVideoDecoderFactory(
        target = codecTarget,
        applyCodecRotation = false,
        outputAdmission = MediaCodecOutputAdmission(::composeMediaCodecOutputContract),
    )
    private val decoderFactory = object : VideoDecoderFactory {
        override val name: String = "Android MediaCodec Compose GPU"

        override suspend fun create(stream: PlayerStreamInfo, hwdec: io.github.yuroyami.kiteplayer.HwdecPolicy): VideoDecoder? {
            if (closed.value || !hwdec.allowsMediaCodec()) return null
            bridgeFailure.value?.let { throw IllegalStateException("the Android GPU bridge failed", it) }
            val size = stream.videoSize ?: refuseMediaCodec("the stream has no coded video size")
            if (!bridge.supports(size)) refuseMediaCodec("the GPU cannot hold a picture of ${size.width}x${size.height}")
            // A refusal reaches the engine with its reason, under every policy (#1409).
            return directFactory.create(stream, hwdec)?.let { decoder ->
                BridgeGuardedVideoDecoder(decoder) { bridgeFailure.value }
            }
        }
    }

    /** Frames whose completed RGBA hardware image reached [onImage]. */
    public val presentedFrames: Long get() = presented.value

    /** Frames coalesced by SurfaceTexture or skipped while no Compose viewport is active. */
    public val supersededFrames: Long get() = superseded.value

    /** Frames rejected or released without reaching the bridge Surface. */
    public val failedFrames: Long get() = failed.value

    // lostFrames stays null (#139): MediaCodec's report here says that the bridge took a frame, not
    // that the display showed it, and Compose draws the picture with no report for each frame.

    override val events: Flow<RendererEvent> = eventFlow.asSharedFlow()

    private val hdrAnnouncer = HdrAnnouncer { eventFlow.tryEmit(it) }

    override fun videoDecoderFactories(): List<VideoDecoderFactory> = listOf(decoderFactory)

    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = setOf(HwSurfaceKind.MediaCodecBuffer)

    override fun supports(format: PlayerPixelFormat): Boolean = format == PlayerPixelFormat.Opaque

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        if (closed.value) {
            frame.close()
            failed.incrementAndGet()
            return false
        }
        val direct = frame as? DirectSurfaceVideoFrame
        if (direct == null || direct.target !== codecTarget) {
            frame.close()
            failed.incrementAndGet()
            return false
        }
        val accepted = direct.renderAt(
            targetNanos = targetNanos,
            beforeRender = { timestamp ->
                bridge.prepareFrame(
                    timestamp, direct.size, direct.rotationDegrees, direct.colorSpace, direct.mirrored, direct.crop,
                    direct.generation, direct.pts,
                )
            },
            onRenderFailed = bridge::cancelFrame,
            onReleased = releaseCompletion,
        )
        if (!accepted) failed.incrementAndGet()
        // The codec rolled HDR off to SDR on request, because this tier's bitmap is SDR.
        if (accepted) (direct as? MediaCodecBufferFrame)?.toneMappedFrom?.let(hdrAnnouncer::announce)
        return accepted
    }

    override fun vsyncIntervalNanos(): Long? = displayVsyncNanos

    /**
     * Two refreshes where the refresh is known (#738). The bridge's SurfaceTexture takes a frame at
     * once and does not wait for its timestamp, so the bridge cannot aim a frame. It holds up to
     * three drawn images instead, and hands Compose each image at the refresh nearest its target.
     * Two refreshes give the blit a refresh to finish before the target, and at a frame rate equal
     * to the refresh they keep at most two images waiting behind the one shown.
     *
     * No anchor is given: the choice at each refresh already rounds a target to the nearest edge.
     */
    override val presentLeadNanos: Long get() = (displayVsyncNanos ?: 0L) * 2

    /** Fed by the view that owns the surface; see AndroidSurfaceVideoRenderer.setDisplayRefreshRate. */
    @Volatile
    private var displayVsyncNanos: Long? = null

    /** A change while attached is announced as [RendererEvent.VsyncChanged], as on the surface renderer. */
    public fun setDisplayRefreshRate(hz: Float) {
        val nanos = if (hz > 0f) (1_000_000_000.0 / hz).toLong() else null
        val changed = nanos != displayVsyncNanos
        displayVsyncNanos = nanos
        bridge.refreshNanos.set(nanos ?: 0L)
        if (changed && nanos != null) eventFlow.tryEmit(RendererEvent.VsyncChanged(nanos))
    }

    override fun setViewport(width: Int, height: Int, scale: Float) {
        if (!closed.value) bridge.setViewport(width, height, scale)
    }

    /** Compose scales the picture; here the mode only sizes the buffer, so Fill keeps its detail (#1403). */
    override fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        if (!closed.value) bridge.setScaleMode(mode)
    }

    /**
     * The viewer's turn and zoom reach the picture where Compose draws it; here they only size the
     * buffer (#428, #1403).
     */
    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        if (closed.value) return
        bridge.setQuarterTurned(transform.rotationDegrees == 90 || transform.rotationDegrees == 270)
        bridge.setZoom(transform.zoom)
    }

    /**
     * Hands a 360 degree picture to the client whole while its view is projected (#460), because
     * the client then draws a view into it, which enlarges a part of it: fitting the picture to the
     * viewport first would throw away the detail the view shows. The picture keeps its own size,
     * up to 4096 pixels on its longer side, and no kernel or upscaler enlarges it.
     *
     * That is paid for in memory: the queue holds six buffers, so a 4K picture holds about 180 MB
     * where a fitted one on a 1080p phone holds about 15 MB. Any other picture, and one whose view
     * is switched to the flat picture, is fitted to the viewport as before. This renderer draws no
     * view itself, so [projects] answers false.
     */
    override fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {
        if (!closed.value) bridge.setWholePicture(projection != null && view.projected)
    }

    override suspend fun setOverlay(overlay: SubtitleOverlay?): Unit = Unit

    override suspend fun sampleShown(columns: Int, rows: Int): io.github.yuroyami.kiteplayer.spi.ShownSample? {
        // MediaCodec hands the picture over on its own thread, after present returned.
        kotlinx.coroutines.delay(READBACK_DELAY_MILLIS)
        if (closed.value) return null
        return bridge.sample(columns, rows)?.let { io.github.yuroyami.kiteplayer.spi.ShownSample(it) }
    }

    /**
     * Lets no frame accepted so far reach [onImage] (#530): the bridge drops the frames still on
     * their way through it, and returns once none of them can be published any more. The image
     * already handed to [onImage] is the client's to take off the screen, as the subtitles are.
     */
    override fun clearPicture() {
        if (closed.value) return
        bridge.clearPictures()
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        var failure: Throwable? = null
        try {
            codecTarget.clearGeometryConsumer()
            runCatching { codecTarget.update(null) }.onFailure {
                failure = it
                eventFlow.tryEmit(RendererEvent.Failed(it.message ?: "MediaCodec could not leave the Compose GPU Surface"))
            }
        } finally {
            runCatching { bridge.close() }.onFailure { closeFailure ->
                val first = failure
                if (first == null) failure = closeFailure else first.addSuppressed(closeFailure)
            }
        }
        failure?.let { throw it }
    }

    private fun publishImage(frame: AndroidGpuImageFrame) {
        if (closed.value) {
            frame.close()
            recordSuperseded(1L)
            return
        }
        try {
            val presentsFrame = frame.presentsFrame
            onImage(frame)
            if (presentsFrame) {
                presented.incrementAndGet()
                // Best effort: Compose draws the image next, and the window reports no single one.
                frame.pts?.let { eventFlow.tryEmit(RendererEvent.FramePresented(it, atNanos = System.nanoTime(), exact = false)) }
            }
        } catch (failure: Exception) {
            frame.close()
            bridgeFailed(failure)
        }
    }

    private fun recordSuperseded(count: Long) {
        if (count > 0L) superseded.addAndGet(count)
    }

    private fun bridgeFailed(failure: Throwable) {
        if (closed.value) return
        bridgeFailure.compareAndSet(expect = null, update = failure)
        KiteLog.log(BRIDGE_LOG_TAG, "Android GPU image bridge failed: ${failure.stackTraceToString()}")
        failed.incrementAndGet()
        eventFlow.tryEmit(RendererEvent.Failed(failure.message ?: "the Android GPU image bridge failed"))
    }

    private companion object {
        const val BRIDGE_LOG_TAG = "KiteGpuBridge"
    }
}

internal fun isComposeGpuColorRepresentable(color: ColorSpaceInfo): Boolean =
    androidRgbColorSpaceOrNull(color) != null

/**
 * Shares MediaCodec parsing/probing with SurfaceView while expressing Compose's narrower target.
 *
 * A standard range source keeps its own colour, a guess as much as a declaration: the codec hears
 * the guess as its default, and the image is tagged with what the codec reports (#1422). An HDR
 * source asks the decoder for SDR output, from Android 12. That tone map gives limited-range
 * BT.709, which is then the trusted output colour.
 */
internal fun composeMediaCodecOutputContract(
    requirement: MediaCodecStreamRequirement,
    sdkInt: Int = Build.VERSION.SDK_INT,
): MediaCodecOutputContract? {
    val sourceColor = requirement.colorSpace
    if (!canRepresentMediaCodecColorExactly(sourceColor)) return null
    if (sourceColor == null || !sourceColor.isHdr) {
        val namesPrimaries = sourceColor != null && sourceColor.primaries != ColorPrimaries.Unspecified
        if (namesPrimaries && !isComposeGpuColorRepresentable(sourceColor)) return null
        return MediaCodecOutputContract(
            validateOutput = { detected -> detected.reliable && isComposeGpuColorRepresentable(detected.colorSpace) },
        )
    }
    if (sdkInt < Build.VERSION_CODES.S) return null
    return MediaCodecOutputContract(
        requestedColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
        trustedOutputColor = COMPOSE_TONE_MAPPED_OUTPUT,
        validateOutput = { detected ->
            detected.reliable && detected.colorSpace.isComposeToneMappedOutput()
        },
    )
}

private val COMPOSE_TONE_MAPPED_OUTPUT: ColorSpaceInfo = ColorSpaceInfo()

private fun ColorSpaceInfo.isComposeToneMappedOutput(): Boolean =
    matrix == ColorMatrix.Bt709 &&
        primaries == ColorPrimaries.Bt709 &&
        transfer == ColorTransfer.Bt709 &&
        rangeSpecified &&
        !fullRange

/** Makes an asynchronous EGL/ImageReader failure observable through core's decoder recovery path. */
private class BridgeGuardedVideoDecoder(
    private val delegate: VideoDecoder,
    private val failureOrNull: () -> Throwable?,
) : VideoDecoder {
    override val hardware get() = delegate.hardware
    override val output get() = delegate.output
    override val isDrained: Boolean get() = delegate.isDrained
    override fun setSpeed(speed: Double) = delegate.setSpeed(speed)
    override val damagedInputs: Long get() = delegate.damagedInputs

    override suspend fun send(packet: PlayerPacket?): Boolean {
        checkBridge()
        val accepted = delegate.send(packet)
        checkBridge()
        return accepted
    }

    override suspend fun receive(): VideoFrame? {
        checkBridge()
        val frame = delegate.receive()
        failureOrNull()?.let { cause ->
            frame?.close()
            throw IllegalStateException("the Android GPU bridge failed: ${cause.message}", cause)
        }
        return frame
    }

    override suspend fun flush(newGeneration: Generation) {
        checkBridge()
        delegate.flush(newGeneration)
        checkBridge()
    }

    override fun skipNonReferenceFrames(skip: Boolean) = delegate.skipNonReferenceFrames(skip)

    override fun close() = delegate.close()

    private fun checkBridge() {
        failureOrNull()?.let {
            throw IllegalStateException("the Android GPU bridge failed: ${it.message}", it)
        }
    }
}

/**
 * One immutable hardware image and its explicit ImageReader lease.
 *
 * The consumer must close this frame only after it has retired the image from drawing. Until then
 * the ImageReader slot remains acquired, so the EGL producer cannot overwrite pixels being sampled.
 * Failing to close frames applies bounded BufferQueue backpressure instead of corrupting an image.
 */
public class AndroidGpuImageFrame internal constructor(
    public val bitmap: Bitmap,
    public val size: VideoSize,
    public val rotationDegrees: Int,
    private val release: () -> Unit,
    /** True when the picture is to be mirrored left to right before it is turned. */
    public val mirrored: Boolean = false,
) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** False for an image that shows a frame already presented by its mix (#696), so it counts once. */
    @Volatile internal var presentsFrame: Boolean = true

    /** True when the picture controls are drawn into [bitmap] already, so its drawer applies none. */
    @Volatile public var appliesAdjustments: Boolean = false
        internal set

    /** The time of the frame it shows, or null when nobody told it. */
    @Volatile internal var pts: io.github.yuroyami.kiteplayer.Pts? = null

    override fun close() {
        if (closed.compareAndSet(false, true)) release()
    }
}

/** Owns one EGL context, its decoder input Surface, and the leased RGBA output queue. */
private class OesRgbaBridge(
    private val publish: (AndroidGpuImageFrame) -> Unit,
    private val recordSuperseded: (Long) -> Unit,
    private val reportFailure: (Throwable) -> Unit,
    /** Asks for the picture again, now that the view can show it, or more of it (#1501). */
    private val wantPicture: () -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("kiteplayer-compose-gpu").apply { start() }
    private val handler = Handler(thread.looper)
    private val imageThread = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        HandlerThread("kiteplayer-compose-gpu-images").apply { start() }
    } else {
        null
    }
    private val imageHandler = imageThread?.let { Handler(it.looper) }
    private val frameConfigurations = FrameConfigurationBook()
    private val requestedViewport = AtomicReference<GpuViewport?>()

    /** The packed colour law the blit reads per draw; null is bit-exact off. */
    val adjust = AtomicReference<FloatArray?>()

    /** One output step when dithering is on, zero when it is off. Read by the blit. */
    val ditherStep = java.util.concurrent.atomic.AtomicReference(0f)

    /** Above zero turns debanding on and is the flatness threshold in 0..1. Read by the blit. */
    val debandThreshold = java.util.concurrent.atomic.AtomicReference(0f)

    /** Ring radius in source pixels at the first iteration. */
    val debandRange = java.util.concurrent.atomic.AtomicReference(16f)

    /** Grain added back after smoothing, in 0..1. Zero adds none. */
    val debandGrain = java.util.concurrent.atomic.AtomicReference(0f)

    /** True runs the Catmull-Rom kernel AND lets the blit enlarge. Read by the blit. */
    val bicubic = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True scales in linear light: each tap is decoded to light before it is weighted. */
    val linearLight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The animation upscaler's tier. Off is the blit alone, bit for bit. */
    val animationUpscaler = AtomicReference(io.github.yuroyami.kiteplayer.AnimationUpscaler.Off)

    /** True while the flash guard is on, and set when its history must start afresh. Read by the blit. */
    val flashGuardOn = java.util.concurrent.atomic.AtomicBoolean(false)
    val flashGuardForgets = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The display's refresh interval, or 0 where unknown. Read at each hand-over (#738). */
    val refreshNanos = java.util.concurrent.atomic.AtomicLong(0L)

    /** True while smooth motion is asked for (#696). Read at each frame. */
    val smoothMotion = java.util.concurrent.atomic.AtomicBoolean(false)
    private val startup = AtomicReference<Result<GlState>>()
    private val ready = CountDownLatch(1)
    @Volatile private var closed = false

    private val state: GlState
        get() {
            check(ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Android GPU image renderer did not start" }
            return requireNotNull(startup.get()).getOrThrow()
        }

    val surface: Surface get() = state.decoderSurface

    init {
        handler.post {
            startup.set(
                runCatching {
                    GlState.create(
                        handler,
                        imageHandler,
                        frameConfigurations,
                        requestedViewport,
                        adjust,
                        ditherStep,
                        debandThreshold,
                        debandRange,
                        debandGrain,
                        bicubic,
                        linearLight,
                        animationUpscaler,
                        flashGuardOn,
                        flashGuardForgets,
                        refreshNanos,
                        smoothMotion,
                        publish,
                        recordSuperseded,
                        reportFailure,
                        wantPicture,
                    )
                },
            )
            ready.countDown()
        }
        try {
            state
        } catch (failure: Throwable) {
            frameConfigurations.close()
            thread.quitSafely()
            imageThread?.quitSafely()
            thread.join(CLOSE_TIMEOUT_MILLIS)
            imageThread?.join(CLOSE_TIMEOUT_MILLIS)
            check(!thread.isAlive && imageThread?.isAlive != true) {
                "Android GPU image renderer startup threads did not terminate"
            }
            throw failure
        }
    }

    fun prepareFrame(
        timestampNanos: Long,
        size: VideoSize,
        rotationDegrees: Int,
        colorSpace: ColorSpaceInfo,
        mirrored: Boolean = false,
        crop: PictureCrop? = null,
        generation: Generation = Generation.Initial,
        pts: io.github.yuroyami.kiteplayer.Pts? = null,
    ) {
        if (closed) return
        check(size.width > 0 && size.height > 0) {
            "a ${size.width}x${size.height} frame has no drawable geometry"
        }
        check(
            frameConfigurations.register(
                timestampNanos,
                FrameConfiguration(
                    size,
                    normalizedGpuQuarterTurn(rotationDegrees),
                    androidRgbColorSpace(colorSpace),
                    mirrored,
                    crop,
                    generation = generation,
                    pts = pts,
                ),
            ),
        ) { "Android GPU image renderer stopped accepting frame configurations" }
    }

    fun cancelFrame(timestampNanos: Long) {
        check(frameConfigurations.cancel(timestampNanos)) {
            "failed MediaCodec release had no registered GPU frame configuration"
        }
    }

    fun supports(size: VideoSize): Boolean = size.width > 0 && size.height > 0

    /** The latched picture small, for the colours an app follows (#1668). */
    suspend fun sample(columns: Int, rows: Int): ByteArray? = if (closed) null else handler.answer { state.sample(columns, rows) }

    /** Runs [GlState.clearPictures] and waits for it, so nothing older is published afterwards. */
    fun clearPictures() {
        if (closed) return
        runOnGlThread(GlState::clearPictures)
    }

    // The view as it was last given, whether the viewer turns the picture a quarter (#428), and
    // whether the client draws a view into a 360 degree picture, which takes it whole (#460).
    private var viewWidth = 0
    private var viewHeight = 0
    private var viewScale = 1f
    private var quarterTurned = false
    private var wholePicture = false
    private var scaleMode = io.github.yuroyami.kiteplayer.VideoScale.Fit
    private var zoomStep = 1f

    /** Takes how the picture covers the view, which says how many of its pixels are seen (#1403). */
    fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        if (scaleMode == mode) return
        scaleMode = mode
        requestViewport()
    }

    /** Takes the viewer's zoom, in [gpuZoomStep]s: every new size builds the output queue again (#1403). */
    fun setZoom(zoom: Float) {
        val step = gpuZoomStep(zoom)
        if (zoomStep == step) return
        zoomStep = step
        requestViewport()
    }

    fun setViewport(width: Int, height: Int, scale: Float) {
        viewWidth = width
        viewHeight = height
        viewScale = scale
        requestViewport()
    }

    /**
     * Takes whether the viewer turns the picture a quarter (#428). A picture turned a quarter fits
     * a view as the unturned one fits the view with its sides swapped, so the buffer is sized for
     * that and the turned picture is drawn from as many pixels as it shows.
     */
    fun setQuarterTurned(turned: Boolean) {
        if (quarterTurned == turned) return
        quarterTurned = turned
        requestViewport()
    }

    /** Takes whether the client draws a view into the picture, so the buffer holds it whole (#460). */
    fun setWholePicture(whole: Boolean) {
        if (wholePicture == whole) return
        wholePicture = whole
        requestViewport()
    }

    private fun requestViewport() {
        if (closed) return
        val viewport = if (quarterTurned) {
            physicalGpuViewport(viewHeight, viewWidth, viewScale)
        } else {
            physicalGpuViewport(viewWidth, viewHeight, viewScale)
        }?.copy(whole = wholePicture, scale = scaleMode, zoom = zoomStep)
        if (requestedViewport.getAndSet(viewport) == viewport) return
        if (!handler.post {
                runCatching(state::viewportChanged).onFailure(reportFailure)
            } && !closed
        ) {
            reportFailure(IllegalStateException("Android GPU image renderer thread is stopped"))
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val isGlThread = Thread.currentThread() === thread
        var failure: Throwable? = null
        try {
            failure = cleanupFailure(failure) { runOnGlThread(GlState::beginClose) }
            imageThread?.quitSafely()
            if (Thread.currentThread() !== imageThread) {
                imageThread?.join(CLOSE_TIMEOUT_MILLIS)
                check(imageThread?.isAlive != true) {
                    "Android GPU image fence thread did not terminate"
                }
            } else {
                failure = cleanupFailure(failure) {
                    error("Android GPU image renderer cannot close from its image callback")
                }
            }
            failure = cleanupFailure(failure) { runOnGlThread(GlState::finishClose) }
        } finally {
            thread.quitSafely()
            if (!isGlThread) {
                thread.join(CLOSE_TIMEOUT_MILLIS)
                check(!thread.isAlive) { "Android GPU image renderer thread did not terminate" }
            }
        }
        failure?.let { throw it }
    }

    private fun runOnGlThread(block: (GlState) -> Unit) {
        if (Thread.currentThread() === thread) {
            block(state)
            return
        }
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        check(handler.post {
            try {
                block(state)
            } catch (caught: Throwable) {
                failure.set(caught)
            } finally {
                finished.countDown()
            }
        }) { "Android GPU image renderer thread is stopped" }
        check(finished.await(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            "Android GPU image renderer did not answer"
        }
        failure.get()?.let { throw it }
    }

    private companion object {
        const val START_TIMEOUT_SECONDS = 5L
        const val CLOSE_TIMEOUT_MILLIS = 5_000L
    }
}

/** EGL state is bridge-Handler confined; [frameConfigurations] is the thread-safe codec handoff. */
internal class GlState private constructor(
    private val handler: Handler,
    private val imageHandler: Handler?,
    private val frameConfigurations: FrameConfigurationBook,
    private val requestedViewport: AtomicReference<GpuViewport?>,
    private val publish: (AndroidGpuImageFrame) -> Unit,
    private val recordSuperseded: (Long) -> Unit,
    private val reportFailure: (Throwable) -> Unit,
    /** Asks for the picture again, now that the view can show it, or more of it (#1501). */
    private val wantPicture: () -> Unit,
    private val display: EGLDisplay,
    private val config: EGLConfig,
    private val context: EGLContext,
    private val pbuffer: EGLSurface,
    private val texture: Int,
    private val surfaceTexture: SurfaceTexture,
    val decoderSurface: Surface,
    /** The production blit, over MediaCodec's external texture. */
    private val blit: BlitProgram,
    /** The packed colour law, written by setAdjustments on any thread. */
    private val adjust: AtomicReference<FloatArray?>,
    private val ditherStep: java.util.concurrent.atomic.AtomicReference<Float>,
    private val debandThreshold: java.util.concurrent.atomic.AtomicReference<Float>,
    private val debandRange: java.util.concurrent.atomic.AtomicReference<Float>,
    private val debandGrain: java.util.concurrent.atomic.AtomicReference<Float>,
    private val bicubic: java.util.concurrent.atomic.AtomicBoolean,
    private val linearLight: java.util.concurrent.atomic.AtomicBoolean,
    private val animationUpscaler: AtomicReference<io.github.yuroyami.kiteplayer.AnimationUpscaler>,
    private val flashGuardOn: java.util.concurrent.atomic.AtomicBoolean,
    private val flashGuardForgets: java.util.concurrent.atomic.AtomicBoolean,
    private val refreshNanos: java.util.concurrent.atomic.AtomicLong,
    private val smoothMotion: java.util.concurrent.atomic.AtomicBoolean,
) : AutoCloseable {
    /** Advances per draw so the debanding ring and its grain do not sit still. */
    private val debandSeed = java.util.concurrent.atomic.AtomicInteger(0)

    /** The flash guard (#500): the detector, its reading of each picture, and whether it ran last. */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private val flashGuard = io.github.yuroyami.kiteplayer.spi.VideoFlashGuard()
    private val flashMeter = GlFlashMeter()
    private var flashGuarding = false

    /**
     * The flash guard's factor for the picture latched in [texture], measured through [transform]
     * before the picture is drawn: 1 outside a flashing run and while the guard is off.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
    private fun flashFactor(sourceSize: VideoSize): Float {
        val on = flashGuardOn.get()
        val forget = flashGuardForgets.getAndSet(false)
        if (on != flashGuarding || forget) flashGuard.reset()
        flashGuarding = on
        if (!on) return 1f
        val cells = flashMeter.measure {
            blit.draw(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture, transform, TEX_COORDS,
                sourceSize.width, sourceSize.height,
                adjust = null, ditherStep = 0f, debandThreshold = 0f, debandRange = 0f, debandGrain = 0f,
                debandSeed = 0f, bicubic = false, linearLight = false,
            )
        }
        glCheck("measure the picture for the flash guard")
        return flashGuard.factorFor(cells, System.nanoTime())
    }

    private var samplePicture: GlSmallPicture? = null
    private var sampleSize = 0L

    /** The latched picture drawn into [columns] by [rows] texels, whole and as it is stored, without the picture controls (#1668). */
    fun sample(columns: Int, rows: Int): ByteArray? {
        val source = configuredBufferSize ?: return null
        if (closed || !hasLatchedFrame) return null
        val size = columns.toLong() shl 32 or rows.toLong()
        val small = samplePicture?.takeIf { sampleSize == size } ?: GlSmallPicture(columns, rows).also {
            samplePicture?.close()
            samplePicture = it
            sampleSize = size
        }
        val rgba = small.read {
            blit.draw(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture, wholeTransform, TEX_COORDS,
                source.width, source.height,
                adjust = null, ditherStep = 0f, debandThreshold = 0f, debandRange = 0f, debandGrain = 0f,
                debandSeed = 0f, bicubic = false, linearLight = false,
            )
        }
        glCheck("read the picture small")
        return topRowFirst(rgba, columns, rows)
    }

    private val transform = FloatArray(16)

    /** [transform] before the crop, for [sample]. */
    private val wholeTransform = FloatArray(16)
    private var outputQueue: OutputQueue? = null
    private var outputSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    /**
     * The size of the picture this renderer outputs, which is what the crop leaves of the codec's
     * buffer. Everything after the texture lookup works on it alone.
     */
    private var configuredSourceSize: VideoSize? = null

    /** The size of the codec's buffer, the stored picture before its crop. */
    private var configuredBufferSize: VideoSize? = null

    /** The container's crop of the buffer, applied to the texture lookup (#497). */
    private var configuredCrop: PictureCrop? = null
    private var configuredOutputSize: VideoSize? = null
    private var configuredRotation = 0
    private var configuredMirrored = false
    private var configuredColorSpace: AndroidRgbColorSpace = AndroidRgbColorSpace.Srgb
    private var currentSurface: EGLSurface = pbuffer
    private var hasLatchedFrame = false
    private var lastLatchedTimestamp = 0L
    @Volatile private var closed = false
    private val queueFence = Any()

    /** Drawn images not yet handed to the client, oldest first, each with its target (#738). This handler only. */
    private val held = ArrayDeque<HeldImage>()

    /** Created on this handler's thread, whose looper it needs. */
    private val choreographer by lazy { android.view.Choreographer.getInstance() }
    private val refreshCallback = android.view.Choreographer.FrameCallback(::handOverDue)
    private var refreshPosted = false

    private class HeldImage(val queue: OutputQueue, val lease: ImageLease, val frame: AndroidGpuImageFrame, val targetNanos: Long)

    /** The last Choreographer frame time this thread saw, a refresh edge, or null before the first (#696). */
    private var lastFrameTimeNanos: Long? = null

    /**
     * Smooth motion's two finished pictures (#696), each an RGBA texture of the output size with its
     * framebuffer. They exist only while smooth motion is on and the refresh is known.
     */
    private var smoothTextures = IntArray(0)
    private var smoothFramebuffers = IntArray(0)
    private var smoothSize: VideoSize? = null

    /** Which of [smoothTextures] holds the picture on screen, or -1 when none does. */
    private var shownIndex = -1
    private var shownTargetNanos = 0L
    private var shownGeneration: Generation? = null

    /** Draws a finished picture alone, or two mixed in linear light (#696). */
    private var mixProgram: MixProgram? = null
    private val allQueues = mutableSetOf<OutputQueue>()

    /** The network for the chosen tier, held only while a picture needs it. */
    private var upscale: AnimationUpscaleGl? = null

    /** The blit body over an ordinary texture, which is what the doubled picture is. */
    private var plainBlit: BlitProgram? = null
    private var debandFirst: DebandFirstGl? = null
    private var debandFirstRefused = false
    private var halfSizes: HalfSizesGl? = null
    private var halfSizesRefused = false

    /** Tiers this context could not run, each logged once and never tried again. */
    private val refusedUpscalers = mutableSetOf<io.github.yuroyami.kiteplayer.AnimationUpscaler>()

    private fun configure(
        size: VideoSize,
        rotationDegrees: Int,
        colorSpace: AndroidRgbColorSpace,
        mirrored: Boolean,
        crop: PictureCrop?,
    ) {
        if (closed || size.width <= 0 || size.height <= 0) return
        val rotation = normalizedGpuQuarterTurn(rotationDegrees)
        val viewport = requestedViewport.get()
        val enlarge = bicubic.get() ||
            animationUpscaler.get() != io.github.yuroyami.kiteplayer.AnimationUpscaler.Off
        val applied = crop?.takeIf { !it.isEmpty && it.fits(size.width, size.height) }
        val visible = size.cropped(applied)
        val outputSize = if (viewport?.whole == true) {
            wholeGpuOutputSize(visible)
        } else {
            fittedGpuOutputSize(visible, rotation, viewport, enlarge)
        }
        // A crop that moves without changing what is left needs no new output, only the next lookup.
        configuredCrop = applied
        val bufferChanged = size != configuredBufferSize
        configuredBufferSize = size
        if (bufferChanged) surfaceTexture.setDefaultBufferSize(size.width, size.height)
        val sourceChanged = visible != configuredSourceSize
        val metadataChanged =
            sourceChanged || rotation != configuredRotation || colorSpace != configuredColorSpace ||
                mirrored != configuredMirrored
        val outputChanged = outputSize != configuredOutputSize
        val queuePresenceChanged = (outputSize == null) != (outputQueue == null)
        if (
            !metadataChanged &&
            !outputChanged &&
            !queuePresenceChanged
        ) return
        configuredSourceSize = visible
        configuredOutputSize = outputSize
        configuredRotation = rotation
        configuredMirrored = mirrored
        configuredColorSpace = colorSpace
        if (outputSize == null) {
            if (outputQueue != null) destroyOutput(force = false)
        } else {
            rebuildOutput()
        }
    }

    /**
     * Lets no frame accepted so far reach the client (#530). The frames still waiting in the
     * SurfaceTexture are marked so that their latch draws nothing, and the output queue retires,
     * which refuses to publish the images already drawn into it and keeps the client's leases until
     * they come back. The next frame builds a fresh queue, because configure finds none. Run on
     * this handler, so every publication posted before it has already run.
     */
    fun clearPictures() {
        if (closed) return
        // Taking the picture off starts the flash guard's history afresh.
        flashGuardForgets.set(true)
        lostPicture = false
        shownOutputSize = null
        frameConfigurations.discardPending()
        dropHeld()
        releaseSmooth()
        if (outputQueue != null) destroyOutput(force = false)
    }

    fun viewportChanged() {
        if (closed) return
        val bufferSize = configuredBufferSize ?: return
        configure(bufferSize, configuredRotation, configuredColorSpace, configuredMirrored, configuredCrop)
        val output = configuredOutputSize ?: return
        val shown = shownOutputSize
        // A playing film brings its next frame at the new size by itself. A paused one keeps the last
        // picture, or none, so the engine is told and decodes it once more.
        if (if (shown == null) lostPicture else output.width > shown.width || output.height > shown.height) {
            lostPicture = false
            shownOutputSize = output
            wantPicture()
        }
    }

    /** The size of the last picture drawn, or null with none. */
    private var shownOutputSize: VideoSize? = null

    /** True when a picture came while the view had no size, so nobody saw it. */
    private var lostPicture = false

    private fun drawNewestFrame() {
        if (closed) return
        surfaceTexture.updateTexImage()
        val timestamp = surfaceTexture.timestamp
        val matched = frameConfigurations.takeExact(timestamp)
        if (matched == null) {
            // SurfaceTexture may leave more than one callback queued for the buffer already latched
            // by the first callback. A stale callback can arrive after an intervening frame, so the
            // last timestamp alone is insufficient: retain bounded identities that already received
            // an exact presented/superseded outcome.
            if (
                hasLatchedFrame && timestamp == lastLatchedTimestamp ||
                frameConfigurations.wasResolved(timestamp)
            ) return
            error(
                "SurfaceTexture produced timestamp $timestamp without its MediaCodec frame " +
                    "configuration (${frameConfigurations.describeMissing(timestamp)})",
            )
        }
        hasLatchedFrame = true
        lastLatchedTimestamp = timestamp
        recordSuperseded(matched.skippedFrames)
        val frameConfiguration = matched.configuration
        if (frameConfiguration.discarded) {
            // Accepted before the renderer was told that no picture plays (#530).
            recordSuperseded(1L)
            return
        }
        configure(
            frameConfiguration.size,
            frameConfiguration.rotationDegrees,
            frameConfiguration.androidColorSpace,
            frameConfiguration.mirrored,
            frameConfiguration.crop,
        )
        val outputSize = configuredOutputSize
        val sourceSize = configuredSourceSize ?: frameConfiguration.size
        if (outputSize == null) {
            // The frame reached the bridge, but there is deliberately no Compose node to receive it.
            lostPicture = true
            shownOutputSize = null
            recordSuperseded(1L)
            return
        }
        val queue = checkNotNull(outputQueue) { "an active GPU viewport has no RGBA output queue" }
        lostPicture = false
        shownOutputSize = outputSize
        if (!queue.beginOutput()) {
            // ImageReader would be allowed to block the GL producer while all immutable buffers are
            // still leased by Compose. Dropping this newest latch keeps render and close bounded.
            recordSuperseded(1L)
            return
        }
        // Smooth motion draws into a picture of its own first; without it nothing changes (#696).
        val smooth = smoothMotion.get() && refreshNanos.get() > 0
        if (!smooth && smoothSize != null) releaseSmooth()
        var reservedOutputs = 1
        try {
            surfaceTexture.getTransformMatrix(transform)
            transform.copyInto(wholeTransform)
            val crop = configuredCrop
            val bufferSize = configuredBufferSize
            if (crop != null && bufferSize != null) cropTextureTransform(transform, crop, bufferSize)
            makeCurrent(outputSurface)
            val seed = (debandSeed.getAndIncrement() % 1024).toFloat()
            val controls = adjust.get()
            val adjusted = dimGlAdjust(controls, flashFactor(sourceSize))
            val upscaler = upscalerFor(sourceSize, outputSize)
            val nextIndex = if (smooth) {
                ensureSmooth(outputSize)
                if (shownIndex == 0) 1 else 0
            } else {
                -1
            }
            val framebuffer = if (smooth) smoothFramebuffers[nextIndex] else 0
            // The external texture's chroma has half the rows and columns, so its outermost centre
            // is a whole source texel in.
            val inside = if (crop != null) CROPPED_READ_MARGIN else 0f
            val small = drawsSmall(sourceSize.width, sourceSize.height, outputSize.width, outputSize.height)
            if (!small) halfSizes?.releaseTextures()
            val drawnAhead = if (upscaler != null) {
                drawUpscaledOrRefuse(upscaler, outputSize, seed, adjusted, framebuffer, inside)
            } else if (small) {
                drawSmallOrNot(sourceSize, outputSize, seed, adjusted, framebuffer, inside)
            } else {
                drawDebandedThenScaledOrNot(sourceSize, outputSize, seed, adjusted, framebuffer, inside)
            }
            if (!drawnAhead) {
                if (smooth) GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
                GLES20.glViewport(0, 0, outputSize.width, outputSize.height)
                blit.draw(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    texture,
                    transform,
                    TEX_COORDS,
                    sourceSize.width,
                    sourceSize.height,
                    adjusted,
                    ditherStep.get(),
                    debandThreshold.get(),
                    debandRange.get(),
                    debandGrain.get(),
                    seed,
                    bicubic.get(),
                    linearLight.get(),
                    inside,
                )
            }
            glCheck("draw external texture")
            if (!smooth) {
                swapOutput(timestamp, OutputFacts(controls != null, frameConfiguration.pts))
                reservedOutputs = 0
                return
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val generation = frameConfiguration.generation
            val plan = planSmoothMotion(
                shownTargetNanos = shownTargetNanos.takeIf { shownIndex >= 0 },
                nextTargetNanos = timestamp,
                sameGeneration = shownGeneration == generation,
                refreshNanos = refreshNanos.get(),
                edgeAnchorNanos = lastFrameTimeNanos,
                waitingTargetNanos = held.lastOrNull()?.targetNanos,
            )
            // The mix takes the place of the picture still waiting for the same refresh.
            if (plan.replacesWaiting) held.removeLast().frame.close()
            var draws = plan.draws
            if (draws.size > 1) {
                // The second image shows a frame its mix already counted. With no room for it, the
                // frame is drawn alone rather than lost for the sake of a mix.
                if (queue.beginOutput(carriesOutcome = false)) {
                    reservedOutputs++
                } else {
                    draws = listOf(SmoothMotionDraw(timestamp, 1f))
                }
            }
            val program = mixProgram ?: MixProgram(linkProgram(MIX_VERTEX_SHADER, MIX_FRAGMENT_SHADER)).also { mixProgram = it }
            val shown = if (shownIndex >= 0) smoothTextures[shownIndex] else smoothTextures[nextIndex]
            for (draw in draws) {
                GLES20.glViewport(0, 0, outputSize.width, outputSize.height)
                program.draw(shown, smoothTextures[nextIndex], draw.weight)
                glCheck("draw smooth motion's picture")
                swapOutput(draw.timestampNanos, OutputFacts(controls != null, frameConfiguration.pts))
                reservedOutputs--
            }
            shownIndex = nextIndex
            shownTargetNanos = timestamp
            shownGeneration = generation
        } catch (failure: Throwable) {
            repeat(reservedOutputs) {
                check(queue.cancelOutput()) { "the failed RGBA swap lost its output ownership" }
            }
            throw failure
        }
    }

    /** What an output's image cannot say: whether the picture controls are in it, and its frame's time. */
    private class OutputFacts(val adjusted: Boolean, val pts: io.github.yuroyami.kiteplayer.Pts?)

    /** The facts of the outputs on their way, by timestamp. */
    private val outputFacts = java.util.concurrent.ConcurrentHashMap<Long, OutputFacts>()

    /** Finishes the drawn output and queues it to the ImageReader with [timestampNanos]. */
    private fun swapOutput(timestampNanos: Long, facts: OutputFacts) {
        // Outputs of a queue that was closed are never asked for, and they are few.
        if (outputFacts.size > MAX_OUTPUT_FACTS) outputFacts.clear()
        outputFacts[timestampNanos] = facts
        // API 33 exposes Image.getFence(), so that path waits on a second handler and lets this
        // GL thread pipeline subsequent blits. API 29-32 have no public acquire-fence API for
        // Bitmap; glFinish is the portable correctness fallback there.
        if (imageHandler == null) {
            GLES20.glFinish()
            glCheck("finish RGBA output")
        }
        // The image carries the frame's target, so the hand-over can pick by it (#738).
        EGLExt.eglPresentationTimeANDROID(display, outputSurface, timestampNanos)
        eglCheck(EGL14.eglSwapBuffers(display, outputSurface), "swap RGBA output")
    }

    /**
     * The network for this frame, sized for its source, or null for the blit alone: when no tier
     * is chosen, when the picture is not enlarged past the network's rule, or when this context
     * refused the tier. A picture that stops needing the network gives its textures back.
     */
    private fun upscalerFor(sourceSize: VideoSize, outputSize: VideoSize): AnimationUpscaleGl? {
        val tier = animationUpscaler.get()
        val network = Anime4kNetwork.of(tier)
        if (network == null || tier in refusedUpscalers) {
            releaseUpscaler()
            return null
        }
        if (!Anime4kNetwork.runsAt(sourceSize.width, sourceSize.height, outputSize.width, outputSize.height)) {
            upscale?.releaseTextures()
            return null
        }
        return try {
            val current = upscale?.takeIf { it.network === network } ?: run {
                releaseUpscaler()
                AnimationUpscaleGl.create(network).also { upscale = it }
            }
            if (plainBlit == null) plainBlit = BlitProgram(linkProgram(VERTEX_SHADER, PLAIN_FRAGMENT_SHADER))
            current.resize(sourceSize.width, sourceSize.height)
            current
        } catch (failure: Exception) {
            refuseUpscaler(tier, failure)
            null
        }
    }

    private fun drawUpscaledOrRefuse(
        upscaler: AnimationUpscaleGl,
        outputSize: VideoSize,
        seed: Float,
        adjusted: FloatArray?,
        outputFramebuffer: Int,
        inside: Float,
    ): Boolean =
        try {
            drawUpscaled(
                upscaler,
                blit,
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                texture,
                transform,
                checkNotNull(plainBlit),
                outputFramebuffer,
                outputSize.width,
                outputSize.height,
                adjusted,
                ditherStep.get(),
                debandThreshold.get(),
                debandRange.get(),
                debandGrain.get(),
                seed,
                bicubic.get(),
                linearLight.get(),
                inside,
            )
            glCheck("draw the upscaled picture")
            true
        } catch (failure: Exception) {
            refuseUpscaler(animationUpscaler.get(), failure)
            false
        }

    /**
     * Debanding with the kernel takes two passes (#845): the deband at the source's size into a
     * texture, then the kernel from it. Returns false when the frame asks for only one of them, or
     * when this context cannot hold the texture, and the blit then draws alone, debanding first.
     */
    private fun drawDebandedThenScaledOrNot(
        sourceSize: VideoSize,
        outputSize: VideoSize,
        seed: Float,
        adjusted: FloatArray?,
        outputFramebuffer: Int,
        inside: Float,
    ): Boolean {
        if (debandThreshold.get() <= 0f || !bicubic.get() || debandFirstRefused) {
            debandFirst?.releaseTextures()
            return false
        }
        return try {
            val pass = debandFirst ?: DebandFirstGl.create().also { debandFirst = it }
            pass.resize(sourceSize.width, sourceSize.height)
            if (plainBlit == null) plainBlit = BlitProgram(linkProgram(VERTEX_SHADER, PLAIN_FRAGMENT_SHADER))
            drawDebandedThenScaled(
                pass,
                blit,
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                texture,
                transform,
                checkNotNull(plainBlit),
                outputFramebuffer,
                outputSize.width,
                outputSize.height,
                adjusted,
                ditherStep.get(),
                debandThreshold.get(),
                debandRange.get(),
                debandGrain.get(),
                seed,
                linearLight.get(),
                inside,
            )
            glCheck("draw the debanded picture with the kernel")
            true
        } catch (failure: Exception) {
            debandFirstRefused = true
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            debandFirst?.close()
            debandFirst = null
            for (attempt in 0 until 16) if (GLES20.glGetError() == GLES20.GL_NO_ERROR) break
            KiteLog.log(UPSCALE_LOG_TAG, "debanding with the kernel is one pass on this GPU: ${failure.message}")
            false
        }
    }

    /**
     * Draws a picture shown under half its size through half sizes of it (#1441). Returns false when
     * this context cannot hold one, and the blit then draws alone.
     */
    private fun drawSmallOrNot(
        sourceSize: VideoSize,
        outputSize: VideoSize,
        seed: Float,
        adjusted: FloatArray?,
        outputFramebuffer: Int,
        inside: Float,
    ): Boolean {
        if (halfSizesRefused) return false
        return try {
            val halves = halfSizes ?: HalfSizesGl().also { halfSizes = it }
            if (plainBlit == null) plainBlit = BlitProgram(linkProgram(VERTEX_SHADER, PLAIN_FRAGMENT_SHADER))
            halves.draw(
                blit, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture, transform, sourceSize.width, sourceSize.height,
                checkNotNull(plainBlit), TEX_COORDS, outputFramebuffer, outputSize.width, outputSize.height,
                adjusted, ditherStep.get(), debandThreshold.get(), debandRange.get(), debandGrain.get(), seed,
                linearLight.get(), inside,
            )
            glCheck("draw the picture through its half sizes")
            true
        } catch (failure: Exception) {
            halfSizesRefused = true
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            halfSizes?.releaseTextures()
            for (attempt in 0 until 16) if (GLES20.glGetError() == GLES20.GL_NO_ERROR) break
            KiteLog.log(UPSCALE_LOG_TAG, "a small picture is one pass on this GPU: ${failure.message}")
            false
        }
    }

    private fun refuseUpscaler(tier: io.github.yuroyami.kiteplayer.AnimationUpscaler, failure: Exception) {
        refusedUpscalers += tier
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        releaseUpscaler()
        // A failed pass can leave an error flag behind, and the blit's own check must not read it.
        for (attempt in 0 until 16) if (GLES20.glGetError() == GLES20.GL_NO_ERROR) break
        KiteLog.log(UPSCALE_LOG_TAG, "the animation upscaler's $tier tier is off on this GPU: ${failure.message}")
    }

    private fun releaseUpscaler() {
        upscale?.close()
        upscale = null
    }

    private fun rebuildOutput() {
        val sourceSize = checkNotNull(configuredSourceSize) { "RGBA output has no source size" }
        val outputSize = checkNotNull(configuredOutputSize) { "RGBA output has no viewport size" }
        check(
            HardwareBuffer.isSupported(
                outputSize.width,
                outputSize.height,
                HardwareBuffer.RGBA_8888,
                1,
                RGBA_OUTPUT_USAGE,
            ),
        ) {
            "Android cannot allocate a ${outputSize.width}x${outputSize.height} GPU RGBA output"
        }
        destroyOutput(force = false)
        val reader = ImageReader.newInstance(
            outputSize.width,
            outputSize.height,
            PixelFormat.RGBA_8888,
            MAX_ACQUIRED_IMAGES,
            RGBA_OUTPUT_USAGE,
        )
        var surface = EGL14.EGL_NO_SURFACE
        var queue: OutputQueue? = null
        try {
            surface = EGL14.eglCreateWindowSurface(
                display,
                config,
                reader.surface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
            check(surface !== EGL14.EGL_NO_SURFACE) {
                "EGL could not target the RGBA ImageReader: 0x${EGL14.eglGetError().toString(16)}"
            }
            val createdQueue = OutputQueue(
                reader = reader,
                frameSize = sourceSize,
                rotationDegrees = configuredRotation,
                mirrored = configuredMirrored,
                colorSpace = configuredColorSpace,
                reportFailure = reportFailure,
                recordSuperseded = recordSuperseded,
                onCapacityAvailable = { available ->
                    (imageHandler ?: handler).post { acquireAndPublish(available) }
                },
                onClosed = { closedQueue -> synchronized(queueFence) { allQueues.remove(closedQueue) } },
            )
            queue = createdQueue
            synchronized(queueFence) { allQueues += createdQueue }
            reader.setOnImageAvailableListener(
                { acquireAndPublish(createdQueue) },
                imageHandler ?: handler,
            )
            outputQueue = createdQueue
            outputSurface = surface
        } catch (failure: Throwable) {
            if (surface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (queue != null) queue.forceClose() else reader.close()
            throw failure
        }
    }

    private fun acquireAndPublish(queue: OutputQueue) {
        if (closed || !queue.active || !queue.hasAcquisitionCapacity) return
        var image: Image? = null
        var registered = false
        try {
            val acquired = queue.reader.acquireNextImage() ?: return
            image = acquired
            if (!queue.register(acquired)) return
            registered = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) waitForAcquireFence(acquired)
            if (closed || !queue.active) return
            val buffer = checkNotNull(acquired.hardwareBuffer) {
                "RGBA ImageReader returned an image without a HardwareBuffer"
            }
            val bitmap = checkNotNull(buffer.use {
                Bitmap.wrapHardwareBuffer(it, queue.bitmapColorSpace)
            }) { "Android could not wrap the RGBA HardwareBuffer as a Bitmap" }
            bitmap.setHasAlpha(false)
            lateinit var lease: ImageLease
            lease = ImageLease(acquired, bitmap) { queue.remove(lease) }
            if (!queue.promote(acquired, lease)) return
            image = null // Ownership moved into the published lease.
            publishOnGlThread(
                queue,
                lease,
                acquired.timestamp,
                AndroidGpuImageFrame(
                    bitmap,
                    queue.frameSize,
                    queue.rotationDegrees,
                    lease::close,
                    queue.mirrored,
                ).also {
                    val facts = outputFacts.remove(acquired.timestamp)
                    it.appliesAdjustments = facts?.adjusted == true
                    it.pts = facts?.pts
                },
            )
        } catch (failure: Throwable) {
            val outcomeWasPending = if (registered) {
                image?.let(queue::markFailed) == true
            } else {
                queue.failNextUnacquired()
            }
            if (outcomeWasPending) reportFailure(failure)
        } finally {
            image?.let { acquired ->
                queue.remove(acquired)
                acquired.close()
            }
        }
    }

    /**
     * Holding, publication and force-close all run on this handler, removing their check/use race.
     * The image waits with its target until a refresh picks it (#738).
     */
    private fun publishOnGlThread(queue: OutputQueue, lease: ImageLease, targetNanos: Long, frame: AndroidGpuImageFrame) {
        if (!handler.post {
                if (closed || !queue.active) {
                    frame.close()
                } else {
                    held.addLast(HeldImage(queue, lease, frame, targetNanos))
                    // The oldest image is never shown: a newer one is already waiting behind it.
                    while (held.size > MAX_HELD_IMAGES) held.removeFirst().frame.close()
                    postRefresh()
                }
            }
        ) {
            frame.close()
        }
    }

    private fun postRefresh() {
        if (refreshPosted || held.isEmpty()) return
        refreshPosted = true
        choreographer.postFrameCallback(refreshCallback)
    }

    /** At each refresh, hands the client the newest image due and closes the older ones. */
    private fun handOverDue(frameTimeNanos: Long) {
        refreshPosted = false
        if (closed) return
        lastFrameTimeNanos = frameTimeNanos
        val due = dueHeldImage(held.map { it.targetNanos }, frameTimeNanos, refreshNanos.get())
        if (due >= 0) {
            val skipped = List(due) { held.removeFirst() }
            val chosen = held.removeFirst()
            // A frame whose mix is skipped is still presented by the picture after it (#696).
            if (!chosen.queue.carriesOutcome(chosen.lease)) {
                skipped.lastOrNull { it.queue === chosen.queue && it.queue.carriesOutcome(it.lease) }
                    ?.let { chosen.queue.transferOutcome(it.lease, chosen.lease) }
            }
            skipped.forEach { it.frame.close() }
            val presentsFrame = chosen.queue.carriesOutcome(chosen.lease)
            if (chosen.queue.markPublished(chosen.lease)) {
                chosen.frame.presentsFrame = presentsFrame
                publish(chosen.frame)
            } else {
                chosen.frame.close()
            }
        }
        postRefresh()
    }

    /** Frees smooth motion's two pictures, which also forgets the picture on screen (#696). */
    private fun releaseSmooth() {
        if (smoothTextures.isNotEmpty()) {
            GLES20.glDeleteFramebuffers(smoothFramebuffers.size, smoothFramebuffers, 0)
            GLES20.glDeleteTextures(smoothTextures.size, smoothTextures, 0)
        }
        smoothTextures = IntArray(0)
        smoothFramebuffers = IntArray(0)
        smoothSize = null
        shownIndex = -1
        shownGeneration = null
    }

    /** Makes smooth motion's two pictures the output's size. A new size forgets the picture on screen. */
    private fun ensureSmooth(size: VideoSize) {
        if (smoothSize == size) return
        releaseSmooth()
        val textures = IntArray(2).also { GLES20.glGenTextures(2, it, 0) }
        val framebuffers = IntArray(2).also { GLES20.glGenFramebuffers(2, it, 0) }
        smoothTextures = textures
        smoothFramebuffers = framebuffers
        smoothSize = size
        for (index in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
            // Nearest, because each picture is read at its own size: a plain picture copies exactly.
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, size.width, size.height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffers[index])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, textures[index], 0,
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "smooth motion's picture is incomplete: 0x${status.toString(16)}" }
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        glCheck("allocate smooth motion's pictures")
    }

    /** Closes every waiting image. Each closes its own lease once, which returns its ImageReader image. */
    private fun dropHeld() {
        while (held.isNotEmpty()) held.removeFirst().frame.close()
    }

    private fun destroyOutput(force: Boolean) {
        // A waiting image belongs to the queue that goes now, so it is never handed over.
        dropHeld()
        releaseSmooth()
        val surface = outputSurface
        val queue = outputQueue
        outputSurface = EGL14.EGL_NO_SURFACE
        outputQueue = null
        var failure: Throwable? = null
        failure = cleanupFailure(failure) { queue?.reader?.setOnImageAvailableListener(null, null) }
        if (surface !== EGL14.EGL_NO_SURFACE) {
            failure = cleanupFailure(failure) { makeCurrent(pbuffer) }
            failure = cleanupFailure(failure) {
                eglCheck(EGL14.eglDestroySurface(display, surface), "destroy RGBA output")
            }
        }
        if (force) {
            synchronized(queueFence) { allQueues.toList() }.forEach(OutputQueue::forceClose)
        } else {
            queue?.retire()
        }
        failure?.let { throw it }
    }

    fun beginClose() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        if (refreshPosted) {
            failure = cleanupFailure(failure) { choreographer.removeFrameCallback(refreshCallback) }
            refreshPosted = false
        }
        failure = cleanupFailure(failure) { surfaceTexture.setOnFrameAvailableListener(null) }
        failure = cleanupFailure(failure) {
            outputQueue?.reader?.setOnImageAvailableListener(null, null)
        }
        recordSuperseded(frameConfigurations.close())
        failure?.let { throw it }
    }

    fun finishClose() {
        beginClose()
        var failure: Throwable? = null
        failure = cleanupFailure(failure) { makeCurrent(pbuffer) }
        failure = cleanupFailure(failure) { destroyOutput(force = true) }
        failure = cleanupFailure(failure, decoderSurface::release)
        failure = cleanupFailure(failure, surfaceTexture::release)
        failure = cleanupFailure(failure) { releaseUpscaler() }
        failure = cleanupFailure(failure) {
            debandFirst?.close()
            debandFirst = null
        }
        failure = cleanupFailure(failure) {
            halfSizes?.close()
            halfSizes = null
        }
        failure = cleanupFailure(failure) { flashMeter.close() }
        failure = cleanupFailure(failure) { samplePicture?.close() }
        failure = cleanupFailure(failure) {
            GLES20.glDeleteProgram(blit.program)
            plainBlit?.let { GLES20.glDeleteProgram(it.program) }
            plainBlit = null
            mixProgram?.let { GLES20.glDeleteProgram(it.program) }
            mixProgram = null
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            glCheck("delete bridge resources")
        }
        failure = cleanupFailure(failure) {
            eglCheck(
                EGL14.eglMakeCurrent(
                    display,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                ),
                "clear current context",
            )
            currentSurface = EGL14.EGL_NO_SURFACE
        }
        failure = cleanupFailure(failure) {
            eglCheck(EGL14.eglDestroySurface(display, pbuffer), "destroy pbuffer")
        }
        failure = cleanupFailure(failure) {
            eglCheck(EGL14.eglDestroyContext(display, context), "destroy context")
        }
        failure = cleanupFailure(failure) { eglCheck(EGL14.eglTerminate(display), "terminate") }
        failure = cleanupFailure(failure) { eglCheck(EGL14.eglReleaseThread(), "release thread") }
        failure?.let { throw it }
    }

    override fun close() {
        beginClose()
        finishClose()
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (currentSurface === surface) return
        eglCheck(EGL14.eglMakeCurrent(display, surface, surface, context), "make current")
        currentSurface = surface
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE = 16
        const val MAX_ACQUIRED_IMAGES = 6

        /** Drawn images that wait for their refresh (#738): the lead keeps two, one more absorbs jitter. */
        const val MAX_HELD_IMAGES = 3
        val VERTICES: ByteBuffer = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val TEX_COORDS: ByteBuffer = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        /**
         * The blit's vertex half.
         *
         * Beyond the quad it carries three derived facts the fragment cannot recover on its own:
         * where the fragment sits in SOURCE texels, and the two vectors that step one source texel
         * in the sampling space the texture matrix defines. Those two are transformed with w = 0,
         * which makes them directions rather than points, so a crop offset cannot leak into a step
         * and a flip or a quarter turn carries into them correctly.
         */
        const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform highp vec2 uSourceSize;
            varying vec2 vTexCoord;
            varying vec2 vSourceCoord;
            varying vec2 vStepX;
            varying vec2 vStepY;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vSourceCoord = aTexCoord * uSourceSize;
                vStepX = (uTexMatrix * vec4(1.0 / uSourceSize.x, 0.0, 0.0, 0.0)).xy;
                vStepY = (uTexMatrix * vec4(0.0, 1.0 / uSourceSize.y, 0.0, 0.0)).xy;
            }
        """
        /**
         * What the production blit samples: MediaCodec's external texture.
         *
         * The extension line has to precede every declaration, which is why the sampler's type is
         * a macro and the body below is shared verbatim rather than duplicated.
         */
        const val EXTERNAL_SAMPLER_HEADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            #define KP_SAMPLER samplerExternalOES
        """

        /**
         * The same body over an ORDINARY texture, which is what the device test compiles.
         *
         * Only a producer such as MediaCodec can fill an external texture, so a test holding one
         * could not put a known pattern in and would prove nothing about the arithmetic below.
         * This header and [EXTERNAL_SAMPLER_HEADER] differ by the sampler's type and nothing else.
         */
        const val PLAIN_SAMPLER_HEADER = """
            precision highp float;
            #define KP_SAMPLER sampler2D
        """

        /** The sRGB curve both ways, shared by the blit and the smooth motion mix (#696). */
        const val LIGHT_CURVE = """
            /* The sRGB curve, both ways, for linear-light scaling: the same curve the Metal body
             * uses, so both renderers average the same light. */
            vec3 kpToLight(vec3 v) {
                v = clamp(v, 0.0, 1.0);
                return mix(pow((v + 0.055) / 1.055, vec3(2.4)), v / 12.92, step(v, vec3(0.04045)));
            }

            vec3 kpFromLight(vec3 light) {
                light = max(light, 0.0);
                return mix(1.055 * pow(light, vec3(1.0 / 2.4)) - 0.055, light * 12.92, step(light, vec3(0.0031308)));
            }
        """

        /** Every line of arithmetic the blit runs, over whichever sampler the header declared. */
        const val FRAGMENT_BODY = """
            uniform KP_SAMPLER uTexture;
            uniform mat3 uColorMatrix;
            uniform vec3 uColorOffset;
            uniform float uColorEnabled;
            uniform float uGammaExponent;
            uniform float uGammaEnabled;
            uniform float uDitherStep;
            uniform float uDebandThreshold;
            uniform float uDebandRange;
            uniform float uDebandGrain;
            uniform float uDebandSeed;
            uniform float uBicubic;
            uniform float uLinearLight;
            uniform float uInside;
            uniform vec2 uSourceSize;
            varying vec2 vTexCoord;
            varying vec2 vSourceCoord;
            varying vec2 vStepX;
            varying vec2 vStepY;

            /* Where to read the texel that lies off source texels away. uInside keeps the read that
             * many texels inside the picture that the crop leaves (#1440): the sampler stops at the
             * edge of the buffer, and mixed the first hidden row into the last shown one. Zero
             * reads as before, bit for bit. */
            vec2 kpAt(vec2 off) {
                if (uInside > 0.0) {
                    vec2 margin = min(vec2(uInside), uSourceSize * 0.5);
                    off = clamp(vSourceCoord + off, margin, uSourceSize - margin) - vSourceCoord;
                }
                return vTexCoord + off.x * vStepX + off.y * vStepY;
            }

            float kpHash(vec2 p, float seed) {
                return fract(sin(dot(vec3(p, seed), vec3(12.9898, 78.233, 37.719))) * 43758.5453);
            }

            /* The 8x8 ordered Bayer value for a pixel, in 0..63: the matrix the Metal body spells
             * out literally, which is what lets both renderers band a gradient the same way.
             *
             * Computed rather than read from a const array, because GLES2 cannot index an array
             * with a non-constant expression. With a as x XOR y, bit by bit, the value interleaves
             * a0 y0 a1 y1 a2 y2, most significant first, so neighbours differ in the top bits and
             * the raised pixels spread over the tile. GLES2 has no integer XOR either, and each
             * bit of a is mod(xb + yb, 2). Without the XOR, and with the coarse bits on top, the
             * threshold rose in blocks and drew a dot grid at an 8 pixel pitch (#605). */
            float kpBayer8(vec2 pixel) {
                vec2 p = floor(mod(pixel, 8.0));
                float x = p.x;
                float y = p.y;
                float xb0 = mod(x, 2.0);
                float xb1 = mod(floor(x / 2.0), 2.0);
                float xb2 = floor(x / 4.0);
                float yb0 = mod(y, 2.0);
                float yb1 = mod(floor(y / 2.0), 2.0);
                float yb2 = floor(y / 4.0);
                float a0 = mod(xb0 + yb0, 2.0);
                float a1 = mod(xb1 + yb1, 2.0);
                float a2 = mod(xb2 + yb2, 2.0);
                return 32.0 * a0 + 16.0 * yb0 + 8.0 * a1 + 4.0 * yb1 + 2.0 * a2 + yb2;
            }

""" + LIGHT_CURVE + """

            /* Catmull-Rom's weight, B = 0 and C = 0.5, written out. */
            float kpCubicWeight(float x) {
                float a = abs(x);
                if (a < 1.0) return ((1.5 * a - 2.5) * a) * a + 1.0;
                if (a < 2.0) return ((-0.5 * a + 2.5) * a - 4.0) * a + 2.0;
                return 0.0;
            }

            /* Sixteen taps at texel centres, NOT the four bilinear fetches of the usual trick.
             *
             * That trick folds each PAIR of texels into one fetch, which needs both of the pair's
             * weights to be non-negative so the sample lands inside the pair. Catmull-Rom's lobes
             * go negative, the sample lands past the pair, and the kernel silently degrades to the
             * bilinear it exists to replace. It compiles, it costs four taps, it sharpens nothing.
             * Sixteen exact taps are the honest price. */
            vec4 kpBicubic(float inLight) {
                vec2 f = fract(vSourceCoord - 0.5);
                vec2 first = -1.0 - f;
                vec4 sum = vec4(0.0);
                float weight = 0.0;
                for (int j = 0; j < 4; j++) {
                    float dy = first.y + float(j);
                    float wy = kpCubicWeight(dy);
                    for (int i = 0; i < 4; i++) {
                        float dx = first.x + float(i);
                        float w = kpCubicWeight(dx) * wy;
                        vec4 tap = texture2D(uTexture, kpAt(vec2(dx, dy)));
                        if (inLight > 0.5) tap.rgb = kpToLight(tap.rgb);
                        sum += w * tap;
                        weight += w;
                    }
                }
                return sum / weight;
            }

            /* The sampler's bilinear, done by hand on four texel centres so that each tap can be
             * decoded to light before it is weighted. Weighting light rather than code values is
             * the whole of linear-light scaling, and it is what the Metal body's second pass does
             * with the hardware's bilinear over a texture of light. */
            vec4 kpBilinearLight() {
                vec2 f = fract(vSourceCoord - 0.5);
                vec2 near = -f;
                vec2 far = 1.0 - f;
                vec3 a = kpToLight(texture2D(uTexture, kpAt(near)).rgb);
                vec3 b = kpToLight(texture2D(uTexture, kpAt(vec2(far.x, near.y))).rgb);
                vec3 c = kpToLight(texture2D(uTexture, kpAt(vec2(near.x, far.y))).rgb);
                vec3 d = kpToLight(texture2D(uTexture, kpAt(far)).rgb);
                return vec4(mix(mix(a, b, f.x), mix(c, d, f.x), f.y), 1.0);
            }

            void main() {
                /* One draw runs debanding or the kernel. A frame that asks for both takes two
                 * draws, the deband into a texture at the source's size and then the kernel, as
                 * on Metal (#845); deband wins here only where that texture is refused. Linear
                 * light is not exclusive with either: it changes how the centre sample is
                 * weighted, and the ring replaces it only where the neighbourhood is flat, where
                 * light and code values average alike. */
                vec4 c;
                if (uDebandThreshold > 0.0) {
                    /* One difference from the Metal body, stated rather than hidden: there the
                     * pass runs on the Y, Cb and Cr planes BEFORE the matrix, which is where mpv
                     * does it. MediaCodec hands this tier an external texture that is already RGB,
                     * so the ring is walked on the converted colour. Same shape, same threshold
                     * law, one conversion later. */
                    if (uLinearLight > 0.5) {
                        c = kpBilinearLight();
                        c.rgb = kpFromLight(c.rgb);
                    } else {
                        c = texture2D(uTexture, kpAt(vec2(0.0)));
                    }
                    float angle = kpHash(gl_FragCoord.xy, uDebandSeed) * 6.2831853;
                    float ca = cos(angle);
                    float sa = sin(angle);
                    /* The ring is walked in SOURCE texels, which is what the radius means and what
                     * the Metal body already did. Rotating the source basis rather than the raw
                     * coordinate also keeps the ring round when the two axes scale differently. */
                    vec2 dir = vec2(ca, sa) * uDebandRange;
                    vec2 perp = vec2(-sa, ca) * uDebandRange;
                    vec3 a = texture2D(uTexture, kpAt(dir)).rgb;
                    vec3 b = texture2D(uTexture, kpAt(-dir)).rgb;
                    vec3 d = texture2D(uTexture, kpAt(perp)).rgb;
                    vec3 e = texture2D(uTexture, kpAt(-perp)).rgb;
                    vec3 avg = (a + b + d + e) * 0.25;
                    /* Per channel, and against the AVERAGE rather than the worst tap: a one step
                     * band is smaller than any usable worst-tap threshold, so that test would
                     * reject exactly what this pass exists to fix. */
                    vec3 flat3 = step(abs(c.rgb - avg), vec3(uDebandThreshold));
                    c.rgb = mix(c.rgb, avg, flat3);
                    if (uDebandGrain > 0.0) {
                        /* ONE value added to all three channels. That shifts Y and leaves Cb and
                         * Cr untouched, so it is the luma-only grain the Metal body applies, said
                         * in the space this tier is handed. */
                        float g = (kpHash(gl_FragCoord.xy + 17.0, uDebandSeed) - 0.5) * uDebandGrain;
                        c.rgb = clamp(c.rgb + vec3(g), 0.0, 1.0);
                    }
                } else if (uBicubic > 0.5) {
                    c = kpBicubic(uLinearLight);
                    if (uLinearLight > 0.5) c.rgb = kpFromLight(c.rgb);
                } else if (uLinearLight > 0.5) {
                    c = kpBilinearLight();
                    c.rgb = kpFromLight(c.rgb);
                } else {
                    c = texture2D(uTexture, kpAt(vec2(0.0)));
                }
                if (uColorEnabled > 0.5) {
                    c.rgb = clamp(uColorMatrix * c.rgb + uColorOffset, 0.0, 1.0);
                }
                /* The gamma curve, on the matrix's output and only when asked, so a gamma of 1
                 * writes the same bits as before. The floor at zero is for the kernel, whose
                 * ringing can dip below black, where the power is undefined. */
                if (uGammaEnabled > 0.5) {
                    c.rgb = pow(max(c.rgb, 0.0), vec3(uGammaExponent));
                }
                /* Last, and only when asked: one output step of centred ordered noise, the same
                 * amplitude and the same centring law as the Metal path. Zero is the
                 * plain write, bit for bit. */
                if (uDitherStep > 0.0) {
                    float pattern = (kpBayer8(gl_FragCoord.xy) + 0.5) / 64.0 - 0.5;
                    c.rgb = clamp(c.rgb + pattern * uDitherStep, 0.0, 1.0);
                }
                gl_FragColor = c;
            }
        """

        const val FRAGMENT_SHADER = EXTERNAL_SAMPLER_HEADER + FRAGMENT_BODY

        /**
         * The same body over an ordinary texture: what draws the animation upscaler's doubled
         * picture, and what the device tests compile.
         */
        const val PLAIN_FRAGMENT_SHADER = PLAIN_SAMPLER_HEADER + FRAGMENT_BODY

        /** The quad for smooth motion's pictures, read at their own size with no transform (#696). */
        const val MIX_VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        /**
         * Smooth motion's draw (#696): the next picture alone at a weight of 1, copied bit for bit,
         * or the shown and the next one mixed in linear light by the next one's weight, as on Metal.
         */
        const val MIX_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uShown;
            uniform sampler2D uNext;
            uniform float uWeight;
            varying vec2 vTexCoord;
""" + LIGHT_CURVE + """
            void main() {
                vec4 next = texture2D(uNext, vTexCoord);
                if (uWeight >= 1.0) {
                    gl_FragColor = next;
                } else {
                    vec3 shown = kpToLight(texture2D(uShown, vTexCoord).rgb);
                    gl_FragColor = vec4(kpFromLight(mix(shown, kpToLight(next.rgb), uWeight)), 1.0);
                }
            }
        """

        /**
         * The quad's texture coordinates turned upside down, for drawing a picture into a texture
         * whose row 0 is the picture's TOP row, which is the animation upscaler's picture space.
         * The blit's coordinates put the picture's bottom row at row 0, as GL does.
         */
        val TEX_COORDS_TOP_FIRST: ByteBuffer = floatBuffer(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

        /** The texture matrix that draws a top-first texture upright: t becomes 1 - t. */
        val TOP_FIRST_TEXTURE_MATRIX: FloatArray = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )

        /** How far inside a cropped picture the reads of MediaCodec's texture stay, in source texels. */
        const val CROPPED_READ_MARGIN = 1f

        const val UPSCALE_LOG_TAG = "KiteGpuBridge"

        const val MAX_OUTPUT_FACTS = 32

        /**
         * The Android half: the engine's ONE colour-matrix law and its gamma curve, packed for
         * the blit. Nine COLUMN-major 3x3 values, three unit-domain offsets and the matrix flag,
         * exactly the Metal pack transposed, because GLES2 refuses transpose=true. Then the
         * curve's exponent, one over gamma, and its own flag. Null means both are disabled,
         * which keeps the untouched path bit-exact.
         */
        fun packGlAdjust(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments): FloatArray? {
            if (adjustments.isIdentity) return null
            val m = adjustments.toColorMatrix()
            return floatArrayOf(
                m[0], m[5], m[10],
                m[1], m[6], m[11],
                m[2], m[7], m[12],
                m[4], m[9], m[14],
                if (adjustments.copy(gamma = 1f).isIdentity) 0f else 1f,
                1f / adjustments.gamma,
                if (adjustments.gamma != 1f) 1f else 0f,
            )
        }

        fun create(
            handler: Handler,
            imageHandler: Handler?,
            frameConfigurations: FrameConfigurationBook,
            requestedViewport: AtomicReference<GpuViewport?>,
            adjust: AtomicReference<FloatArray?>,
            ditherStep: java.util.concurrent.atomic.AtomicReference<Float>,
            debandThreshold: java.util.concurrent.atomic.AtomicReference<Float>,
            debandRange: java.util.concurrent.atomic.AtomicReference<Float>,
            debandGrain: java.util.concurrent.atomic.AtomicReference<Float>,
            bicubic: java.util.concurrent.atomic.AtomicBoolean,
            linearLight: java.util.concurrent.atomic.AtomicBoolean,
            animationUpscaler: AtomicReference<io.github.yuroyami.kiteplayer.AnimationUpscaler>,
            flashGuardOn: java.util.concurrent.atomic.AtomicBoolean,
            flashGuardForgets: java.util.concurrent.atomic.AtomicBoolean,
            refreshNanos: java.util.concurrent.atomic.AtomicLong,
            smoothMotion: java.util.concurrent.atomic.AtomicBoolean,
            publish: (AndroidGpuImageFrame) -> Unit,
            recordSuperseded: (Long) -> Unit,
            reportFailure: (Throwable) -> Unit,
            wantPicture: () -> Unit,
        ): GlState {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display !== EGL14.EGL_NO_DISPLAY) { "EGL has no display" }
            var initialized = false
            var context = EGL14.EGL_NO_CONTEXT
            var pbuffer = EGL14.EGL_NO_SURFACE
            var texture = 0
            var surfaceTexture: SurfaceTexture? = null
            var decoderSurface: Surface? = null
            var program = 0
            try {
                val version = IntArray(2)
                eglCheck(EGL14.eglInitialize(display, version, 0, version, 1), "initialize")
                initialized = true
                val configs = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                eglCheck(
                    EGL14.eglChooseConfig(
                        display,
                        intArrayOf(
                            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
                            EGL14.EGL_RED_SIZE, 8,
                            EGL14.EGL_GREEN_SIZE, 8,
                            EGL14.EGL_BLUE_SIZE, 8,
                            EGL14.EGL_ALPHA_SIZE, 8,
                            EGLExt.EGL_RECORDABLE_ANDROID, 1,
                            EGL14.EGL_NONE,
                        ),
                        0,
                        configs,
                        0,
                        configs.size,
                        count,
                        0,
                    ) && count[0] > 0,
                    "choose config",
                )
                val config = requireNotNull(configs[0])
                context = EGL14.eglCreateContext(
                    display,
                    config,
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                    0,
                )
                check(context !== EGL14.EGL_NO_CONTEXT) { "EGL could not create a GLES2 context" }
                pbuffer = EGL14.eglCreatePbufferSurface(
                    display,
                    config,
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                    0,
                )
                check(pbuffer !== EGL14.EGL_NO_SURFACE) { "EGL could not create a pbuffer" }
                eglCheck(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context), "make initial context current")
                /* GL_DITHER is ENABLED by default in GLES2 and is a second, uncontrolled
                 * dithering stage: the driver may perturb the fragment on its way into the
                 * framebuffer with a pattern of its own. It shows on nothing here (the device
                 * test's Bayer readback is identical either way on the emulator's driver), and
                 * that is exactly why it is turned off rather than left alone: dithering writes values
                 * that deliberately sit BETWEEN two levels, which is the one case a driver that
                 * does dither would land on top of. One ordered pattern in the picture, ours. */
                GLES20.glDisable(GLES20.GL_DITHER)
                texture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
                check(texture != 0) { "GLES could not create an external texture" }
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                glCheck("configure external texture")
                surfaceTexture = SurfaceTexture(texture).apply {
                    setDefaultBufferSize(DEFAULT_BUFFER_SIZE, DEFAULT_BUFFER_SIZE)
                }
                decoderSurface = Surface(surfaceTexture)
                program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
                val blit = BlitProgram(program)
                val state = GlState(
                    handler = handler,
                    imageHandler = imageHandler,
                    frameConfigurations = frameConfigurations,
                    requestedViewport = requestedViewport,
                    publish = publish,
                    recordSuperseded = recordSuperseded,
                    reportFailure = reportFailure,
                    wantPicture = wantPicture,
                    display = display,
                    config = config,
                    context = context,
                    pbuffer = pbuffer,
                    texture = texture,
                    surfaceTexture = surfaceTexture,
                    decoderSurface = decoderSurface,
                    blit = blit,
                    adjust = adjust,
                    ditherStep = ditherStep,
                    debandThreshold = debandThreshold,
                    debandRange = debandRange,
                    debandGrain = debandGrain,
                    bicubic = bicubic,
                    linearLight = linearLight,
                    animationUpscaler = animationUpscaler,
                    flashGuardOn = flashGuardOn,
                    flashGuardForgets = flashGuardForgets,
                    refreshNanos = refreshNanos,
                    smoothMotion = smoothMotion,
                )
                surfaceTexture.setOnFrameAvailableListener(
                    {
                        runCatching(state::drawNewestFrame).onFailure(reportFailure)
                    },
                    handler,
                )
                return state
            } catch (failure: Throwable) {
                var teardownFailure: Throwable? = failure
                teardownFailure = cleanupFailure(teardownFailure) { decoderSurface?.release() }
                teardownFailure = cleanupFailure(teardownFailure) { surfaceTexture?.release() }
                if (program != 0) {
                    teardownFailure = cleanupFailure(teardownFailure) { GLES20.glDeleteProgram(program) }
                }
                if (texture != 0) {
                    teardownFailure = cleanupFailure(teardownFailure) {
                        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
                    }
                }
                if (initialized) {
                    teardownFailure = cleanupFailure(teardownFailure) {
                        EGL14.eglMakeCurrent(
                            display,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT,
                        )
                    }
                    if (pbuffer !== EGL14.EGL_NO_SURFACE) {
                        teardownFailure = cleanupFailure(teardownFailure) {
                            EGL14.eglDestroySurface(display, pbuffer)
                        }
                    }
                    if (context !== EGL14.EGL_NO_CONTEXT) {
                        teardownFailure = cleanupFailure(teardownFailure) {
                            EGL14.eglDestroyContext(display, context)
                        }
                    }
                    teardownFailure = cleanupFailure(teardownFailure) { EGL14.eglTerminate(display) }
                    teardownFailure = cleanupFailure(teardownFailure) { EGL14.eglReleaseThread() }
                }
                throw requireNotNull(teardownFailure)
            }
        }
    }
}

/** Smooth motion's draw over two finished pictures (#696). The caller binds the target and its viewport. */
internal class MixProgram(val program: Int) {
    private val position = GLES20.glGetAttribLocation(program, "aPosition")
    private val texCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
    private val shownSampler = GLES20.glGetUniformLocation(program, "uShown")
    private val nextSampler = GLES20.glGetUniformLocation(program, "uNext")
    private val weightUniform = GLES20.glGetUniformLocation(program, "uWeight")

    /** Draws [next] alone at a [weight] of 1, else [shown] and [next] mixed in linear light. */
    fun draw(shown: Int, next: Int, weight: Float) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shown)
        GLES20.glUniform1i(shownSampler, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, next)
        GLES20.glUniform1i(nextSampler, 1)
        GLES20.glUniform1f(weightUniform, weight)
        GlState.VERTICES.position(0)
        GlState.TEX_COORDS.position(0)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, GlState.VERTICES)
        GLES20.glEnableVertexAttribArray(texCoord)
        GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 0, GlState.TEX_COORDS)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(position)
        GLES20.glDisableVertexAttribArray(texCoord)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }
}

/**
 * The blit's program and where its inputs go. The production blit reads MediaCodec's external
 * texture through [GlState.FRAGMENT_SHADER]; the same body over an ordinary texture,
 * [GlState.PLAIN_FRAGMENT_SHADER], draws the animation upscaler's doubled picture.
 */
internal class BlitProgram(val program: Int) {
    private val position = GLES20.glGetAttribLocation(program, "aPosition")
    private val texCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
    private val sampler = GLES20.glGetUniformLocation(program, "uTexture")
    private val texMatrixUniform = GLES20.glGetUniformLocation(program, "uTexMatrix")
    private val colorMatrixUniform = GLES20.glGetUniformLocation(program, "uColorMatrix")
    private val colorOffsetUniform = GLES20.glGetUniformLocation(program, "uColorOffset")
    private val colorEnabledUniform = GLES20.glGetUniformLocation(program, "uColorEnabled")
    private val gammaExponentUniform = GLES20.glGetUniformLocation(program, "uGammaExponent")
    private val gammaEnabledUniform = GLES20.glGetUniformLocation(program, "uGammaEnabled")
    private val ditherStepUniform = GLES20.glGetUniformLocation(program, "uDitherStep")
    private val debandThresholdUniform = GLES20.glGetUniformLocation(program, "uDebandThreshold")
    private val debandRangeUniform = GLES20.glGetUniformLocation(program, "uDebandRange")
    private val debandGrainUniform = GLES20.glGetUniformLocation(program, "uDebandGrain")
    private val debandSeedUniform = GLES20.glGetUniformLocation(program, "uDebandSeed")
    private val sourceSizeUniform = GLES20.glGetUniformLocation(program, "uSourceSize")
    private val bicubicUniform = GLES20.glGetUniformLocation(program, "uBicubic")
    private val linearLightUniform = GLES20.glGetUniformLocation(program, "uLinearLight")
    private val insideUniform = GLES20.glGetUniformLocation(program, "uInside")

    init {
        check(
            position >= 0 && texCoord >= 0 && sampler >= 0 &&
                texMatrixUniform >= 0 && sourceSizeUniform >= 0,
        ) {
            "Android GPU image shader interface was optimized away"
        }
    }

    /**
     * Draws [texture] over the bound framebuffer's viewport. [texCoords] says which way up the
     * picture lands, and [sourceWidth] by [sourceHeight] is the size of what [texture] holds.
     */
    fun draw(
        textureTarget: Int,
        texture: Int,
        textureMatrix: FloatArray,
        texCoords: ByteBuffer,
        sourceWidth: Int,
        sourceHeight: Int,
        adjust: FloatArray?,
        ditherStep: Float,
        debandThreshold: Float,
        debandRange: Float,
        debandGrain: Float,
        debandSeed: Float,
        bicubic: Boolean,
        linearLight: Boolean,
        /** How far inside the picture every read stays, in source texels, or 0 for no bound (#1440). */
        inside: Float = 0f,
    ) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(textureTarget, texture)
        GLES20.glUniform1i(sampler, 0)
        GLES20.glUniformMatrix4fv(texMatrixUniform, 1, false, textureMatrix, 0)
        // The picture controls at the one hook the direct-to-Surface tier has.
        if (adjust == null) {
            GLES20.glUniform1f(colorEnabledUniform, 0f)
            GLES20.glUniform1f(gammaEnabledUniform, 0f)
        } else {
            GLES20.glUniformMatrix3fv(colorMatrixUniform, 1, false, adjust, 0)
            GLES20.glUniform3f(colorOffsetUniform, adjust[9], adjust[10], adjust[11])
            GLES20.glUniform1f(colorEnabledUniform, adjust[12])
            GLES20.glUniform1f(gammaExponentUniform, adjust[13])
            GLES20.glUniform1f(gammaEnabledUniform, adjust[14])
        }
        // The source's own size, which is what makes a tap offset mean one SOURCE texel
        // rather than one output texel. The vertex half turns it into the two step vectors.
        GLES20.glUniform2f(
            sourceSizeUniform,
            sourceWidth.coerceAtLeast(1).toFloat(),
            sourceHeight.coerceAtLeast(1).toFloat(),
        )
        GLES20.glUniform1f(ditherStepUniform, ditherStep)
        GLES20.glUniform1f(debandThresholdUniform, debandThreshold)
        GLES20.glUniform1f(debandRangeUniform, debandRange)
        GLES20.glUniform1f(debandGrainUniform, debandGrain)
        GLES20.glUniform1f(debandSeedUniform, debandSeed)
        GLES20.glUniform1f(bicubicUniform, if (bicubic) 1f else 0f)
        GLES20.glUniform1f(linearLightUniform, if (linearLight) 1f else 0f)
        GLES20.glUniform1f(insideUniform, inside)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glEnableVertexAttribArray(texCoord)
        GlState.VERTICES.position(0)
        texCoords.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, GlState.VERTICES)
        GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
}

/** One ImageReader generation shared by the GL producer and API-33 fence-wait handler. */
private class OutputQueue(
    val reader: ImageReader,
    val frameSize: VideoSize,
    val rotationDegrees: Int,
    val mirrored: Boolean,
    val colorSpace: AndroidRgbColorSpace,
    private val reportFailure: (Throwable) -> Unit,
    private val recordSuperseded: (Long) -> Unit,
    private val onCapacityAvailable: (OutputQueue) -> Unit,
    private val onClosed: (OutputQueue) -> Unit,
) {
    private val book = OutputGenerationLeaseBook<Image, ImageLease>(GlState.MAX_ACQUIRED_IMAGES)
    val bitmapColorSpace: ColorSpace = colorSpace.toAndroidColorSpace()

    val active: Boolean get() = book.active
    val hasAcquisitionCapacity: Boolean get() = book.hasAcquisitionCapacity

    fun beginOutput(carriesOutcome: Boolean = true): Boolean = book.beginOutput(carriesOutcome)

    fun hasCapacityFor(count: Int): Boolean = book.hasCapacityFor(count)

    fun carriesOutcome(lease: ImageLease): Boolean = book.carriesOutcome(lease)

    fun transferOutcome(from: ImageLease, to: ImageLease): Boolean = book.transferOutcome(from, to)

    fun cancelOutput(): Boolean = book.cancelOutput()

    fun register(image: Image): Boolean = book.register(image)

    fun promote(image: Image, lease: ImageLease): Boolean = book.promote(image, lease)

    fun markPublished(lease: ImageLease): Boolean = book.markPublished(lease)

    fun markFailed(image: Image): Boolean = book.markFailed(image)

    fun failNextUnacquired(): Boolean = book.failNextUnacquired()

    fun remove(image: Image) {
        val resolution = book.removeImage(image)
        recordSuperseded(resolution.supersededFrames)
        if (resolution.closeReader) closeReader() else if (book.active) onCapacityAvailable(this)
    }

    fun remove(lease: ImageLease) {
        val resolution = book.removeLease(lease)
        recordSuperseded(resolution.supersededFrames)
        if (resolution.closeReader) closeReader() else if (book.active) onCapacityAvailable(this)
    }

    /** Stops production but keeps the reader alive until every published lease is returned. */
    fun retire() {
        val resolution = book.retire()
        recordSuperseded(resolution.supersededFrames)
        if (resolution.closeReader) closeReader()
    }

    /** Final renderer teardown: the producer is gone, so callbacks and leases can be forced shut. */
    fun forceClose() {
        val closure = book.forceDrain()
        recordSuperseded(closure.supersededFrames)
        closure.images.forEach { image -> runCatching(image::close).onFailure(reportFailure) }
        closure.leases.forEach { lease -> runCatching(lease::close).onFailure(reportFailure) }
        if (closure.closeReader) closeReader()
    }

    private fun closeReader() {
        runCatching(reader::close).onFailure(reportFailure)
        onClosed(this)
    }

}

/** Pure ownership state for an output generation; split out so retirement is host-testable. */
internal class OutputGenerationLeaseBook<I : Any, L : Any>(
    private val capacity: Int = Int.MAX_VALUE,
) {
    init {
        require(capacity > 0)
    }

    private val fence = Any()
    private var accepting = true
    private var readerClosed = false

    /**
     * One entry per swap not yet acquired, oldest first: true when the swap carries its frame's
     * outcome. A frame drawn as a mix and then alone gives two swaps and one outcome (#696).
     */
    private val unacquired = ArrayDeque<Boolean>()
    private val unacquiredFrames: Int get() = unacquired.size

    /** Leases already handed to the client, so none is published twice. */
    private val published = mutableSetOf<L>()
    private val images = mutableMapOf<I, Boolean>()
    private val leases = mutableMapOf<L, Boolean>()

    val active: Boolean get() = synchronized(fence) { accepting && !readerClosed }
    val hasCapacity: Boolean get() = hasCapacityFor(1)

    /** True when [count] more outputs fit, as a mix and the picture after it need two (#696). */
    fun hasCapacityFor(count: Int): Boolean = synchronized(fence) {
        accepting && !readerClosed && unacquiredFrames + images.size + leases.size + count <= capacity
    }
    val hasAcquisitionCapacity: Boolean get() = synchronized(fence) {
        accepting &&
            !readerClosed &&
            unacquiredFrames > 0 &&
            images.size + leases.size < capacity
    }

    /**
     * Registers a successful GL producer attempt before eglSwapBuffers can wake ImageReader.
     * [carriesOutcome] is false for the second image of one frame, so the frame counts once.
     */
    fun beginOutput(carriesOutcome: Boolean = true): Boolean = synchronized(fence) {
        if (
            !accepting ||
            readerClosed ||
            unacquiredFrames + images.size + leases.size >= capacity
        ) return@synchronized false
        unacquired.addLast(carriesOutcome)
        true
    }

    /** Cancels the most recent producer attempt when eglSwapBuffers itself fails. */
    fun cancelOutput(): Boolean = synchronized(fence) {
        if (unacquired.isEmpty()) return@synchronized false
        unacquired.removeLast()
        true
    }

    fun register(image: I): Boolean = synchronized(fence) {
        if (
            !accepting ||
            readerClosed ||
            unacquired.isEmpty() ||
            images.size + leases.size >= capacity ||
            images.containsKey(image)
        ) return@synchronized false
        images[image] = unacquired.removeFirst()
        true
    }

    fun promote(image: I, lease: L): Boolean = synchronized(fence) {
        if (!accepting || leases.containsKey(lease)) return@synchronized false
        val outcomePending = images.remove(image) ?: return@synchronized false
        leases[lease] = outcomePending
        true
    }

    /** Resolves the renderer outcome while retaining the lease until Compose's GPU fence retires. */
    fun markPublished(lease: L): Boolean = synchronized(fence) {
        if (!accepting || !leases.containsKey(lease) || lease in published) return@synchronized false
        published += lease
        leases[lease] = false
        true
    }

    /** True while [lease] still carries its frame's outcome, so publishing it presents the frame. */
    fun carriesOutcome(lease: L): Boolean = synchronized(fence) { leases[lease] == true }

    /**
     * Moves the outcome of [from], which is about to close unpublished, to [to], which is about to
     * be published without one, so a frame shown only by its second image still counts as presented.
     */
    fun transferOutcome(from: L, to: L): Boolean = synchronized(fence) {
        if (leases[from] != true || leases[to] != false || to in published) return@synchronized false
        leases[from] = false
        leases[to] = true
        true
    }

    /** Transfers an in-flight image's renderer outcome to the failure counter. */
    fun markFailed(image: I): Boolean = synchronized(fence) {
        if (images[image] != true) return@synchronized false
        images[image] = false
        true
    }

    /** Transfers an acquire failure's oldest not-yet-acquired output to the failure counter. */
    fun failNextUnacquired(): Boolean = synchronized(fence) {
        if (!accepting || unacquired.isEmpty()) return@synchronized false
        unacquired.removeFirst()
    }

    fun removeImage(image: I): OutputGenerationResolution = synchronized(fence) {
        val superseded = if (images.remove(image) == true) 1L else 0L
        OutputGenerationResolution(markReaderClosedIfDrained(), superseded)
    }

    fun removeLease(lease: L): OutputGenerationResolution = synchronized(fence) {
        published -= lease
        val superseded = if (leases.remove(lease) == true) 1L else 0L
        OutputGenerationResolution(markReaderClosedIfDrained(), superseded)
    }

    fun retire(): OutputGenerationResolution = synchronized(fence) {
        if (!accepting) return@synchronized OutputGenerationResolution(closeReader = false, supersededFrames = 0L)
        accepting = false
        val superseded = resolveEveryPendingOutcome()
        OutputGenerationResolution(markReaderClosedIfDrained(), superseded)
    }

    fun forceDrain(): Drain<I, L> = synchronized(fence) {
        accepting = false
        val closeReader = !readerClosed
        readerClosed = true
        val superseded = resolveEveryPendingOutcome()
        Drain(images.keys.toList(), leases.keys.toList(), closeReader, superseded).also {
            images.clear()
            leases.clear()
            published.clear()
        }
    }

    private fun resolveEveryPendingOutcome(): Long {
        var resolved = unacquired.count { it }.toLong()
        unacquired.clear()
        images.entries.forEach { entry ->
            if (entry.value) {
                resolved++
                entry.setValue(false)
            }
        }
        leases.entries.forEach { entry ->
            if (entry.value) {
                resolved++
                entry.setValue(false)
            }
        }
        return resolved
    }

    private fun markReaderClosedIfDrained(): Boolean {
        if (accepting || readerClosed || images.isNotEmpty() || leases.isNotEmpty()) return false
        readerClosed = true
        return true
    }

    internal class Drain<I : Any, L : Any>(
        val images: List<I>,
        val leases: List<L>,
        val closeReader: Boolean,
        val supersededFrames: Long,
    )
}

internal data class OutputGenerationResolution(
    val closeReader: Boolean,
    val supersededFrames: Long,
)

internal data class FrameConfiguration(
    val size: VideoSize,
    val rotationDegrees: Int,
    val androidColorSpace: AndroidRgbColorSpace = AndroidRgbColorSpace.Srgb,
    val mirrored: Boolean = false,
    val crop: PictureCrop? = null,
    /** Accepted before a clear (#530): its latch draws nothing. */
    val discarded: Boolean = false,
    /** The frame's generation, so smooth motion never mixes across a seek or a switch (#696). */
    val generation: Generation = Generation.Initial,
    /** The frame's own time, told once it is handed over (#1423). */
    val pts: io.github.yuroyami.kiteplayer.Pts? = null,
)

/**
 * Narrows a SurfaceTexture lookup [transform] to the part of a [buffer] picture that [crop] leaves,
 * in place, so the quad samples only that part and the blit's one-pixel steps stay one stored pixel
 * once the source size it is given is the cropped one (#497).
 *
 * The lookup's own coordinates run from the bottom left of the picture as shown, so the bottom
 * count moves the lower edge and the top count the upper one. The matrix is column major, as GL
 * and `getTransformMatrix` keep it, and the crop goes before it: the result is the transform
 * times a scale and offset, which changes only its first, second and last columns.
 */
internal fun cropTextureTransform(transform: FloatArray, crop: PictureCrop, buffer: VideoSize) {
    val width = buffer.width.toFloat()
    val height = buffer.height.toFloat()
    val scaleX = (buffer.width - crop.left - crop.right) / width
    val scaleY = (buffer.height - crop.top - crop.bottom) / height
    val offsetX = crop.left / width
    val offsetY = crop.bottom / height
    for (row in 0 until 4) {
        transform[12 + row] += offsetX * transform[row] + offsetY * transform[4 + row]
        transform[row] *= scaleX
        transform[4 + row] *= scaleY
    }
}

internal data class GpuViewport(
    val width: Int,
    val height: Int,
    /** True while the client draws a view into a 360 degree picture, which then goes whole (#460). */
    val whole: Boolean = false,
    /** How the client scales the picture into the view (#1403). */
    val scale: io.github.yuroyami.kiteplayer.VideoScale = io.github.yuroyami.kiteplayer.VideoScale.Fit,
    /** The viewer's zoom, as [gpuZoomStep] gives it (#1403). */
    val zoom: Float = 1f,
)

/**
 * The zoom a buffer is sized for: the next of a few steps, so that a pinch does not build a new
 * output queue for each of its movements (#1403). A zoom out keeps the size of no zoom.
 */
internal fun gpuZoomStep(zoom: Float): Float = GPU_ZOOM_STEPS.firstOrNull { zoom <= it } ?: GPU_ZOOM_STEPS.last()

private val GPU_ZOOM_STEPS = floatArrayOf(1f, 1.5f, 2f, 3f, 4f)

/** The longest side of a 360 degree picture handed over whole (#460), which bounds its six buffers. */
internal const val WHOLE_PICTURE_MAX_SIDE: Int = 4096

/**
 * The buffer for a 360 degree picture handed over whole (#460): the picture's own size, or that
 * size scaled down until its longer side is [WHOLE_PICTURE_MAX_SIDE].
 */
internal fun wholeGpuOutputSize(sourceSize: VideoSize): VideoSize? {
    if (sourceSize.width <= 0 || sourceSize.height <= 0) return null
    val longer = maxOf(sourceSize.width, sourceSize.height)
    if (longer <= WHOLE_PICTURE_MAX_SIDE) return VideoSize(sourceSize.width, sourceSize.height)
    val share = WHOLE_PICTURE_MAX_SIDE.toDouble() / longer
    return VideoSize(
        width = (sourceSize.width * share).toInt().coerceAtLeast(1),
        height = (sourceSize.height * share).toInt().coerceAtLeast(1),
    )
}

/** Converts the renderer contract's logical extent into a safe physical-pixel bound. */
internal fun physicalGpuViewport(width: Int, height: Int, scale: Float): GpuViewport? {
    if (width <= 0 || height <= 0 || !scale.isFinite() || scale <= 0f) return null
    val physicalWidth =
        (width.toDouble() * scale.toDouble()).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
    val physicalHeight =
        (height.toDouble() * scale.toDouble()).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
    if (physicalWidth <= 0 || physicalHeight <= 0) return null
    return GpuViewport(physicalWidth, physicalHeight)
}

/**
 * Sizes the unrotated RGBA buffer for the footprint the picture has on the display: the largest
 * area that fits the view, the smallest that covers it under Fill, the view itself under Stretch,
 * each times the zoom (#1403). What overhangs the view counts, because the client draws the buffer
 * that large.
 *
 * Pixel aspect is reflected in the target footprint, while the original [VideoSize] remains frame
 * metadata for Compose layout. A quarter turn swaps the fitted footprint back into the unrotated
 * buffer's axes. Each axis is capped independently: the original frame metadata makes Compose
 * restore pixel aspect, so forcing this intermediate RGBA buffer back to display aspect would
 * unnecessarily discard resolution on the other axis at native anamorphic size.
 *
 * The buffer never grows past the source unless [allowUpscale] says otherwise, because enlarging
 * here would spend memory on pixels the drawing step can invent just as well. [allowUpscale] is
 * what a requested kernel sets, and only that: on Android the drawing step CANNOT invent them any
 * better, so the enlargement has to happen where the kernel is. It enlarges to the fitted area and
 * no further: the queue holds six buffers, and one for a filled or zoomed 4K screen would take
 * hundreds of megabytes.
 */
internal fun fittedGpuOutputSize(
    sourceSize: VideoSize,
    rotationDegrees: Int,
    viewport: GpuViewport?,
    allowUpscale: Boolean = false,
): VideoSize? {
    if (sourceSize.width <= 0 || sourceSize.height <= 0) return null
    if (viewport == null || viewport.width <= 0 || viewport.height <= 0) return null
    val displayWidth = sourceSize.displayWidth.takeIf { it > 0 } ?: sourceSize.width
    val rotation = normalizedGpuQuarterTurn(rotationDegrees)
    val quarterTurned = rotation == 90 || rotation == 270
    val contentWidth = (if (quarterTurned) sourceSize.height else displayWidth).toLong()
    val contentHeight = (if (quarterTurned) displayWidth else sourceSize.height).toLong()
    val narrower = contentWidth * viewport.height <= contentHeight * viewport.width
    val byHeight = (contentWidth * viewport.height / contentHeight).coerceIn(1, Int.MAX_VALUE.toLong()) to viewport.height.toLong()
    val byWidth = viewport.width.toLong() to (contentHeight * viewport.width / contentWidth).coerceIn(1, Int.MAX_VALUE.toLong())
    val fitted = if (narrower) byHeight else byWidth
    val shown = when (viewport.scale) {
        io.github.yuroyami.kiteplayer.VideoScale.Fit -> fitted
        io.github.yuroyami.kiteplayer.VideoScale.Fill -> if (narrower) byWidth else byHeight
        io.github.yuroyami.kiteplayer.VideoScale.Stretch -> viewport.width.toLong() to viewport.height.toLong()
    }
    val zoom = viewport.zoom.coerceAtLeast(1f).toDouble()

    /** One axis of the buffer, from the source's own [stored] pixels, the [area] shown and the [fit]. */
    fun axis(stored: Int, area: Long, fit: Long): Int {
        val wanted = minOf(stored.toLong(), (area * zoom).toLong())
        return (if (allowUpscale) maxOf(wanted, fit) else wanted).toInt().coerceAtLeast(1)
    }
    return if (quarterTurned) {
        VideoSize(axis(sourceSize.width, shown.second, fitted.second), axis(sourceSize.height, shown.first, fitted.first))
    } else {
        VideoSize(axis(sourceSize.width, shown.first, fitted.first), axis(sourceSize.height, shown.second, fitted.second))
    }
}

internal data class MatchedFrameConfiguration(
    val configuration: FrameConfiguration,
    val skippedFrames: Long,
)

/**
 * Configurations are registered immediately before MediaCodec releases each buffer. The exact
 * release timestamp becomes SurfaceTexture's timestamp; skipped older buffers are discarded when
 * the newest texture is latched, so a format change cannot relabel an older queued frame. Codec
 * registration races GL consumption and close, so every operation is one bounded critical section.
 */
internal class FrameConfigurationBook(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0)
    }

    private val fence = Any()
    private val configurations = TreeMap<Long, FrameConfiguration>()
    private val resolvedTimestamps = linkedSetOf<Long>()
    private var accepting = true
    private var prunedFrames = 0L

    internal val size: Int get() = synchronized(fence) { configurations.size }

    fun describeMissing(timestampNanos: Long): String = synchronized(fence) {
            "requested=$timestampNanos pending=${configurations.size} " +
            "first=${configurations.firstKeyOrNull()} last=${configurations.lastKeyOrNull()} " +
            "pruned=$prunedFrames resolved=${timestampNanos in resolvedTimestamps}/" +
            "${resolvedTimestamps.size} accepting=$accepting"
    }

    fun wasResolved(timestampNanos: Long): Boolean = synchronized(fence) {
        timestampNanos in resolvedTimestamps
    }

    fun register(timestampNanos: Long, configuration: FrameConfiguration): Boolean = synchronized(fence) {
        if (!accepting) return@synchronized false
        if (configurations.put(timestampNanos, configuration) != null) prunedFrames++
        // SurfaceTexture updateTexImage normally latches the newest queued buffer, so stale entries
        // are useful only across a bounded producer pipeline. Exact matching remains mandatory:
        // if a device ever latches a timestamp older than this generous bound, takeExact returns
        // null and the bridge fails into software recovery rather than applying wrong geometry.
        while (configurations.size > capacity) {
            configurations.pollFirstEntry()
            prunedFrames++
        }
        true
    }

    fun takeExact(timestampNanos: Long): MatchedFrameConfiguration? = synchronized(fence) {
        val exact = configurations[timestampNanos] ?: return@synchronized null
        val resolved = configurations.headMap(timestampNanos, true).keys.toList()
        val skippedFrames = prunedFrames + (resolved.size - 1).toLong()
        configurations.headMap(timestampNanos, true).clear()
        rememberResolved(resolved)
        prunedFrames = 0L
        MatchedFrameConfiguration(exact, skippedFrames)
    }

    /**
     * Marks every configuration registered so far as discarded, so its frame is latched and then
     * dropped rather than drawn (#530). A frame registered afterwards is drawn as usual.
     */
    fun discardPending(): Unit = synchronized(fence) {
        configurations.replaceAll { _, configuration -> configuration.copy(discarded = true) }
    }

    /** Removes a configuration whose matching MediaCodec release failed before reaching Surface. */
    fun cancel(timestampNanos: Long): Boolean = synchronized(fence) {
        if (configurations.remove(timestampNanos) != null) return@synchronized true
        // The only absent registered value can be an out-of-order insertion immediately pruned by
        // the capacity bound. Release/cancel are serialized on MediaCodec's one decoder thread.
        if (prunedFrames <= 0L) return@synchronized false
        prunedFrames--
        true
    }

    /** Returns every accepted frame that close prevents SurfaceTexture from consuming. */
    fun close(): Long = synchronized(fence) {
        if (!accepting) return@synchronized 0L
        accepting = false
        val pendingFrames = prunedFrames + configurations.size.toLong()
        configurations.clear()
        resolvedTimestamps.clear()
        prunedFrames = 0L
        pendingFrames
    }

    private fun rememberResolved(timestamps: List<Long>) {
        timestamps.forEach { timestamp ->
            resolvedTimestamps.remove(timestamp)
            resolvedTimestamps += timestamp
        }
        while (resolvedTimestamps.size > RESOLVED_HISTORY_CAPACITY) {
            val oldest = resolvedTimestamps.iterator()
            val _ = oldest.next()
            oldest.remove()
        }
    }

    private companion object {
        const val DEFAULT_CAPACITY = 64
        const val RESOLVED_HISTORY_CAPACITY = DEFAULT_CAPACITY * 2
    }
}

private fun <V> TreeMap<Long, V>.firstKeyOrNull(): Long? = if (isEmpty()) null else firstKey()

private fun <V> TreeMap<Long, V>.lastKeyOrNull(): Long? = if (isEmpty()) null else lastKey()

/** Holds the BufferQueue slot until the display lease expires. */
private class ImageLease(
    private val image: Image,
    @Suppress("unused") private val bitmap: Bitmap,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            image.close()
        } finally {
            onClose()
        }
    }
}

@android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
private fun waitForAcquireFence(image: Image) {
    image.fence.use { fence ->
        if (fence.isValid) {
            check(fence.await(Duration.ofMillis(ACQUIRE_FENCE_TIMEOUT_MILLIS))) {
                "RGBA ImageReader acquire fence did not signal within $ACQUIRE_FENCE_TIMEOUT_MILLIS ms"
            }
        }
    }
}

internal enum class AndroidRgbColorSpace {
    Srgb,
    Bt709,
    SmpteC,
    Bt601Pal,
    Bt2020,
}

internal fun androidRgbColorSpace(color: ColorSpaceInfo): AndroidRgbColorSpace =
    requireNotNull(androidRgbColorSpaceOrNull(color)) {
        "Compose GPU output cannot tag $color as an Android RGB color space"
    }

/**
 * The space of the RGB that the codec's own matrix makes of [color], which its primaries name. The
 * matrix does not have to be the usual one for them: a PAL disc rip has matrix 6 (#1408).
 */
internal fun androidRgbColorSpaceOrNull(color: ColorSpaceInfo): AndroidRgbColorSpace? = when {
    color.isHdr || !canRepresentMediaCodecColorExactly(color) -> null
    else -> when (color.primaries) {
        ColorPrimaries.Bt709 ->
            if (color.transfer == ColorTransfer.Srgb) AndroidRgbColorSpace.Srgb else AndroidRgbColorSpace.Bt709
        // Bt601 is the guess for standard definition, which the codec hears as this standard (#1422).
        ColorPrimaries.Bt601, ColorPrimaries.Smpte170m -> AndroidRgbColorSpace.SmpteC
        ColorPrimaries.Bt470bg -> AndroidRgbColorSpace.Bt601Pal
        ColorPrimaries.Bt2020 -> AndroidRgbColorSpace.Bt2020
        else -> null
    }
}

/**
 * Resolves the classification to a DISPLAY-REFERRED Android color space on purpose.
 *
 * Android's named BT709/SMPTE_C/BT2020 spaces carry the scene OETF (the 0.45 camera curve).
 * Tagging SDR video with them makes color management linearize through the inverse OETF and
 * re-encode for the sRGB destination, which lifts shadows and midtones: measured against
 * FFmpeg's own conversion, an emulator showed code 126 become 137 and 62 become 76, the exact
 * washed-out look every reference player avoids. Players display SDR code values through the
 * display curve, so the tag keeps each standard's PRIMARIES and swaps the transfer for sRGB's.
 * BT.709's primaries are sRGB's, so that case IS plain sRGB.
 */
private fun AndroidRgbColorSpace.toAndroidColorSpace(): ColorSpace = when (this) {
    AndroidRgbColorSpace.Srgb -> ColorSpace.get(ColorSpace.Named.SRGB)
    AndroidRgbColorSpace.Bt709 -> ColorSpace.get(ColorSpace.Named.SRGB)
    AndroidRgbColorSpace.SmpteC -> SMPTE_C_DISPLAY_COLOR_SPACE
    AndroidRgbColorSpace.Bt601Pal -> BT601_PAL_DISPLAY_COLOR_SPACE
    AndroidRgbColorSpace.Bt2020 -> BT2020_DISPLAY_COLOR_SPACE
}

/**
 * sRGB's transfer curve, reused so the display-referred spaces cannot drift from the platform's.
 * All four are lazy so loading this file's class on a host-test stub JVM touches no platform API.
 */
private val SRGB_DISPLAY_TRANSFER: ColorSpace.Rgb.TransferParameters by lazy {
    requireNotNull((ColorSpace.get(ColorSpace.Named.SRGB) as ColorSpace.Rgb).transferParameters) {
        "the platform sRGB space stopped exposing its transfer parameters"
    }
}

private val SMPTE_C_DISPLAY_COLOR_SPACE: ColorSpace by lazy {
    ColorSpace.Rgb(
        "SMPTE C (display referred)",
        floatArrayOf(0.630f, 0.340f, 0.310f, 0.595f, 0.155f, 0.070f),
        ColorSpace.ILLUMINANT_D65,
        SRGB_DISPLAY_TRANSFER,
    )
}

private val BT601_PAL_DISPLAY_COLOR_SPACE: ColorSpace by lazy {
    ColorSpace.Rgb(
        "Rec. ITU-R BT.601 PAL (display referred)",
        floatArrayOf(0.640f, 0.330f, 0.290f, 0.600f, 0.150f, 0.060f),
        ColorSpace.ILLUMINANT_D65,
        SRGB_DISPLAY_TRANSFER,
    )
}

private val BT2020_DISPLAY_COLOR_SPACE: ColorSpace by lazy {
    ColorSpace.Rgb(
        "Rec. ITU-R BT.2020 (display referred)",
        floatArrayOf(0.708f, 0.292f, 0.170f, 0.797f, 0.131f, 0.046f),
        ColorSpace.ILLUMINANT_D65,
        SRGB_DISPLAY_TRANSFER,
    )
}

private const val ACQUIRE_FENCE_TIMEOUT_MILLIS = 2_000L

internal fun floatBuffer(vararg values: Float): ByteBuffer =
    ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .also { buffer ->
            buffer.asFloatBuffer().put(values)
            buffer.position(0)
        }

internal fun linkProgram(vertexSource: String, fragmentSource: String): Int {
    val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
    val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
    return try {
        val program = GLES20.glCreateProgram()
        check(program != 0) { "GLES could not create the Android GPU image program" }
        try {
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            check(linked[0] != 0) {
                "Android GPU image program link failed: ${GLES20.glGetProgramInfoLog(program)}"
            }
            program
        } catch (failure: Throwable) {
            GLES20.glDeleteProgram(program)
            throw failure
        }
    } finally {
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
    }
}

private fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    check(shader != 0) { "GLES could not create an Android GPU image shader" }
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val compiled = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
    if (compiled[0] == 0) {
        val log = GLES20.glGetShaderInfoLog(shader)
        GLES20.glDeleteShader(shader)
        error("Android GPU image shader compilation failed: $log")
    }
    return shader
}

internal fun eglCheck(success: Boolean, operation: String) {
    check(success) { "EGL $operation failed: 0x${EGL14.eglGetError().toString(16)}" }
}

internal fun glCheck(operation: String) {
    val error = GLES20.glGetError()
    check(error == GLES20.GL_NO_ERROR) { "GLES $operation failed: 0x${error.toString(16)}" }
}

private inline fun cleanupFailure(previous: Throwable?, action: () -> Unit): Throwable? = try {
    action()
    previous
} catch (caught: Throwable) {
    previous?.also { it.addSuppressed(caught) } ?: caught
}

internal fun normalizedGpuQuarterTurn(degrees: Int): Int {
    val normalized = ((degrees % 360) + 360) % 360
    return normalized.takeIf { it == 0 || it == 90 || it == 180 || it == 270 } ?: 0
}
