@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import platform.AVFoundation.AVQueuedSampleBufferRenderingStatusFailed
import platform.AVFoundation.AVSampleBufferDisplayLayer
import platform.AVFoundation.AVSampleBufferVideoRenderer
import platform.AVFoundation.enqueueSampleBuffer
import platform.AVFoundation.error
import platform.AVFoundation.flush
import platform.AVFoundation.flushAndRemoveImage
import platform.AVFoundation.status
import platform.AVFoundation.sampleBufferRenderer
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferGetSampleAttachmentsArray
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreMedia.CMVideoFormatDescriptionRefVar
import platform.CoreMedia.kCMSampleAttachmentKey_DisplayImmediately
import platform.CoreVideo.CVBufferRemoveAttachment
import platform.CoreVideo.CVPixelBufferPoolCreate
import platform.CoreVideo.CVPixelBufferPoolCreatePixelBuffer
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.CVPixelBufferPoolRefVar
import platform.CoreVideo.CVPixelBufferPoolRelease
import platform.CoreVideo.kCVImageBufferColorPrimariesKey
import platform.CoreVideo.kCVImageBufferGammaLevelKey
import platform.CoreVideo.kCVImageBufferTransferFunctionKey
import platform.CoreVideo.kCVImageBufferYCbCrMatrixKey
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.kCFNumberSInt32Type
import kotlinx.cinterop.IntVar
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetHeightOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferMetalCompatibilityKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess
import platform.Foundation.NSSelectorFromString
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy

/**
 * Presents frames into an `AVSampleBufferDisplayLayer`, on iOS and on macOS.
 *
 * This layer exists for one reason: it is the only content a picture in picture controller accepts
 * from a player that is not the system player. The Metal renderer stays the general path, and this
 * one is chosen when the application wants the small window.
 *
 * Frames arrive as pixel buffers. A hardware frame already is one and is retained rather than
 * copied. A software frame is copied into one, which costs a pass over the picture, so this
 * renderer earns its price only while the small window matters.
 *
 * The engine paces, not the layer. Every sample is marked to display at once, so the video
 * scheduler stays the single authority on when a frame shows. The layer can still carry a control
 * timebase: the picture in picture window reads its progress from that clock, and the mark keeps
 * the clock from holding frames back.
 *
 * Subtitles are drawn into the picture. The layer shows sample buffers and nothing else, and the
 * small window shows only the layer. So while an overlay has text, the picture and the text are
 * composed on the GPU into a new pixel buffer, and that buffer is shown instead. A subtitle change
 * redraws the picture on screen, so a paused picture gains or loses its text at once. A picture
 * that its frame or the viewer turns or mirrors is composed the same way, text or not, because the layer shows
 * a buffer as it is stored. Without a Metal device the text is left out, and the picture shows as
 * it is stored.
 *
 * ### The worker
 *
 * [present] turns the frame into a pixel buffer, hands it to a worker thread and returns at once
 * (#847). The worker measures the picture for the flash guard, composes it on the GPU when it needs
 * that, and hands the sample to the layer. So the video schedule never waits on the GPU. The
 * worker keeps only the newest request: a picture that a newer one replaces before the worker
 * takes it is never shown. A subtitle change, a change of framing or of the flash guard asks the
 * worker to draw the picture on screen again. Only the worker hands samples to the layer, so they
 * reach it in order. A clear takes back what the worker has not shown yet.
 *
 * On macOS 14, iOS 17 and later, the layer's own video renderer takes the samples on the worker.
 * Before that, the layer takes them itself, on the main queue. Apple asks for one of the two per
 * layer, never both.
 *
 * Formats: NV12, planar 4:2:0 whose chroma is interleaved on the way in, and BGRA. Anything else
 * is refused, which the engine counts as a dropped frame rather than a failure.
 *
 * The picture controls in [io.github.yuroyami.kiteplayer.VideoAdjustments] are not applied here:
 * the layer shows the decoded picture as it is.
 *
 * The flash guard works here as on the other renderers (#562, `docs/video-flash-guard.md`). While
 * it is on, each picture the worker shows is measured from a small copy drawn on the GPU. A picture
 * inside a flashing run is composed dimmed into a new pixel buffer, as a picture with text is, so
 * the small window shows it dimmed too. Outside a run the picture reaches the layer as it is
 * stored. Without a Metal device there is no guard.
 */
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
public class SampleBufferVideoRenderer internal constructor(
    private val resolve: MetalPictureResolver,
    private val sink: SampleSink,
    private val makeBurner: () -> SubtitleBurner? = { SubtitleBurner.createOrNull() },
    /** Reads the system's Dim Flashing Lights setting; a test passes its own. */
    private val dimFlashingLights: () -> Boolean = { AppleDimFlashingLights.enabled },
    /** When a picture is shown, in nanoseconds, for the flash guard; a test passes its own clock. */
    private val flashNanos: () -> Long = { AppleHostClock.nanos() },
) : VideoRenderer {

    public constructor(
        layer: AVSampleBufferDisplayLayer,
        resolve: MetalPictureResolver,
    ) : this(resolve = resolve, sink = sampleSinkFor(layer))

    private val presented = atomic(0L)
    private val failed = atomic(0L)
    private val superseded = atomic(0L)
    private val closed = atomic(false)
    private val eventFlow = MutableSharedFlow<RendererEvent>(extraBufferCapacity = 8)
    private val hdrAnnouncer = HdrAnnouncer { eventFlow.tryEmit(it) }

    override val events: Flow<RendererEvent> = eventFlow.asSharedFlow()

    /**
     * Guards everything below it, and every call into the sink. The engine presents from its video
     * worker and publishes subtitles from another thread, and the worker shows what they ask for.
     */
    private val lock = SynchronizedObject()
    private var overlay: SubtitleOverlay? = null

    /** The last picture, one reference held, so a redraw can show it again. */
    private var lastPicture: PlainPicture? = null

    /** True when the sample on screen carries burned-in text. */
    private var showingText = false

    /** True from a clear until the next frame, while the layer shows the text on black or nothing. */
    private var pictureCleared = false

    /** True from a failed layer's flush until a frame finds it rendering again (#597). */
    private var layerLost = false

    /** The viewer's framing, of which this renderer draws the turn and mirror. */
    private var viewerTransform = io.github.yuroyami.kiteplayer.VideoTransform.Identity

    /** What the worker shows next. Newest wins. */
    private var pending: Show? = null

    /** True while the worker shows a request it took. */
    private var showing = false

    /** Counts clears, so the worker drops a sample it composed before the latest one. */
    private var clears = 0L

    /** Counts what makes the flash guard start again: a change of mode and a clear. */
    private var guardResets = 0L

    private val flashGuardMode = atomic(io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem)

    private fun guardWanted(): Boolean = when (flashGuardMode.value) {
        io.github.yuroyami.kiteplayer.FlashGuard.On -> true
        io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem -> dimFlashingLights()
        io.github.yuroyami.kiteplayer.FlashGuard.Off -> false
    }

    /* Worker thread only, and close after the worker is joined. */
    private var burner: SubtitleBurner? = null
    private var burnerTried = false

    /** True while the last picture was measured for the flash guard. */
    private var guarding = false

    /** The value of [guardResets] that the flash guard's history belongs to. */
    private var guardHistory = 0L

    /** Wakes the worker. Conflated, so a signal sent before it waits is kept rather than lost. */
    private val signal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The worker's thread, held so [close] can end it. */
    private val dispatcher: CloseableCoroutineDispatcher = newSingleThreadContext("kiteplayer-sample-buffer")

    private val worker = CoroutineScope(dispatcher + SupervisorJob())

    private val workerJob: Job = worker.launch {
        try {
            while (!closed.value) {
                signal.receive()
                try {
                    showPending()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // A worker that dies shows nothing more, so one picture that fails to compose
                    // counts as a failed frame and the next one gets its own try.
                    failed.incrementAndGet()
                }
            }
        } catch (_: ClosedReceiveChannelException) {
            // close() closed the signal channel, which is the ordinary way out of this loop.
        }
    }

    /** Frames this renderer handed to the layer. */
    public val presentedFrames: Long get() = presented.value

    /** Frames it could not turn into a pixel buffer, or that met a failed layer. */
    public val failedFrames: Long get() = failed.value

    /** Frames a newer frame or a clear replaced before the worker showed them. */
    internal val supersededFrames: Long get() = superseded.value

    /** True when the worker has shown everything it was asked to show. */
    internal val idle: Boolean get() = synchronized(lock) { pending == null && !showing }

    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> =
        setOf(HwSurfaceKind.CoreVideoPixelBuffer)

    override fun supports(format: PlayerPixelFormat): Boolean = format in SUPPORTED

    /**
     * Turns [frame] into a pixel buffer and hands it to the worker. True when the worker took it,
     * which is what the engine asks. False when the renderer is closed or the frame cannot become
     * a pixel buffer.
     */
    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        val picture = frame.use { open ->
            if (closed.value) {
                null
            } else {
                pixelBufferFor(open)?.let { PlainPicture(it, PictureFacts.of(open), targetNanos, flashNanos(), open.pts) }
            }
        }
        if (picture == null) {
            failed.incrementAndGet()
            return false
        }
        val taken = synchronized(lock) {
            if (closed.value) {
                CVPixelBufferRelease(picture.buffer)
                false
            } else {
                lastPicture?.let { CVPixelBufferRelease(it.buffer) }
                lastPicture = picture
                pictureCleared = false
                ask(Show.Picture)
                true
            }
        }
        if (!taken) {
            failed.incrementAndGet()
            return false
        }
        signal.trySend(Unit)
        return true
    }

    override fun vsyncIntervalNanos(): Long? = null

    /** The layer has no shader of this renderer's own, so the engine warns when a render quality is set (#769). */
    override val appliesRenderQuality: Boolean get() = false

    /** The layer shows the decoded picture as it is, so the engine warns when picture controls are set (#610). */
    override val appliesAdjustments: Boolean get() = false

    /** The layer's bounds and gravity belong to whoever owns it, as with the Core Graphics path. */
    override fun setViewport(width: Int, height: Int, scale: Float): Unit = Unit

    /**
     * Takes the viewer's turn and mirror (#428), which are composed into the picture the same way
     * as its frame's own, and redraws the picture on screen when they change what it shows. The
     * zoom, pan and aspect are the layer owner's, as its bounds and gravity are.
     */
    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        synchronized(lock) {
            val before = viewerTransform
            viewerTransform = transform
            if (closed.value || pictureCleared || lastPicture == null) return
            if (before.orient(0, false) == transform.orient(0, false)) return
            ask(Show.Redraw)
        }
        signal.trySend(Unit)
    }

    /**
     * Keeps [overlay] for every frame from now on, and redraws the picture on screen when its text
     * changes, so the change shows while the video is paused too.
     */
    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        synchronized(lock) {
            this.overlay = overlay
            if (closed.value) return
            if (!showingText && !overlay.hasText()) return
            when {
                pictureCleared -> ask(Show.Background)
                lastPicture != null -> ask(Show.Redraw)
                else -> return
            }
        }
        signal.trySend(Unit)
    }

    /**
     * Sets the flash guard (#562). A change starts its history afresh, and a picture on screen that
     * was dimmed is drawn again whole.
     */
    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        if (flashGuardMode.getAndSet(mode) == mode) return
        synchronized(lock) {
            if (closed.value) return
            guardResets++
            val last = lastPicture ?: return
            if (last.dim >= 1f) return
            last.dim = 1f
            if (pictureCleared) return
            ask(Show.Redraw)
        }
        signal.trySend(Unit)
    }

    /**
     * Gives back the picture on screen and shows the text on black while there is text, or takes
     * the picture off the layer when there is none, until the next frame. A subtitle change in
     * between draws the new text the same way.
     */
    override fun clearPicture() {
        synchronized(lock) {
            if (closed.value) return
            lastPicture?.let { CVPixelBufferRelease(it.buffer) }
            lastPicture = null
            pictureCleared = true
            clears++
            guardResets++
            if (overlay.hasText()) {
                ask(Show.Background)
            } else {
                takeBack()
                sink.flushAndRemoveImage()
                showingText = false
                return
            }
        }
        signal.trySend(Unit)
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        signal.close()
        // Cancel before the join, so a worker woken by a signal sent before the close leaves at once.
        worker.cancel()
        runBlocking { workerJob.join() }
        dispatcher.close()
        synchronized(lock) {
            takeBack()
            lastPicture?.let { CVPixelBufferRelease(it.buffer) }
            lastPicture = null
            sink.flushAndRemoveImage()
        }
        burner?.close()
        burner = null
        // A buffer still in the layer keeps its own reference, which outlives the pool's.
        bufferPool.close()
    }

    /** The buffers of software frames, reused rather than made for every frame (#842). */
    private val bufferPool = SoftwareBufferPool()

    /**
     * Gives the worker [show] to do next. A new picture or a background replaces what waits, and a
     * redraw waits behind them, since they draw the newest state too. Called under [lock].
     */
    private fun ask(show: Show) {
        val waiting = pending
        if (show is Show.Redraw && waiting != null) return
        if (waiting is Show.Picture) superseded.incrementAndGet()
        pending = show
    }

    /** Drops what the worker has not taken yet. Called under [lock]. */
    private fun takeBack() {
        if (pending is Show.Picture) superseded.incrementAndGet()
        pending = null
    }

    /** What the worker reads under [lock] before it composes outside it. */
    private class Taken(
        val show: Show,
        /** The picture, with one reference the worker holds and releases. Null for a background. */
        val picture: PlainPicture?,
        val dim: Float,
        val overlay: SubtitleOverlay?,
        val transform: io.github.yuroyami.kiteplayer.VideoTransform,
        val clears: Long,
        val guardResets: Long,
    )

    /** Shows what waits, if anything. Worker thread only. */
    private fun showPending() {
        val taken = synchronized(lock) {
            val show = pending ?: return
            pending = null
            if (closed.value) return
            val picture = if (show is Show.Background) null else (lastPicture ?: return)
            picture?.let { CVPixelBufferRetain(it.buffer) }
            showing = true
            Taken(show, picture, picture?.dim ?: 1f, overlay, viewerTransform, clears, guardResets)
        }
        try {
            if (taken.picture == null) showBackground(taken) else showPicture(taken.picture, taken)
        } finally {
            taken.picture?.let { CVPixelBufferRelease(it.buffer) }
            synchronized(lock) { showing = false }
        }
    }

    /**
     * Measures a new picture for the flash guard, composes it when it needs that, and hands the
     * sample to the layer. Worker thread only.
     */
    private fun showPicture(picture: PlainPicture, taken: Taken) {
        val newPicture = taken.show is Show.Picture
        var dim = taken.dim
        if (newPicture) {
            dim = flashFactorFor(picture, taken.guardResets)
            synchronized(lock) { if (guardResets == taken.guardResets) picture.dim = dim }
        }
        val text = taken.overlay?.takeIf { it.hasText() }
        val facts = picture.facts.orientedBy(taken.transform)
        val burned = if (text != null || facts.needsRedraw || dim < 1f) burn(picture, facts, text, dim) else null
        val sample = sampleBufferFor(burned ?: picture.buffer, picture.targetNanos)
        // The sample holds its own reference to the image, so the burned buffer's can go now.
        burned?.let { CVPixelBufferRelease(it) }
        synchronized(lock) {
            if (closed.value || clears != taken.clears) {
                // Cleared or closed while it was composed: the layer must not show it.
                sample?.let { CFRelease(it) }
                if (newPicture) superseded.incrementAndGet()
                return
            }
            if (sample == null) {
                if (newPicture) failed.incrementAndGet()
                return
            }
            markDisplayImmediately(sample)
            val failure = recoverIfFailed()
            sink.enqueue(sample)
            showingText = burned != null && text != null
            // A frame that met a failed layer is not counted as shown: the layer had dropped what it
            // had, and only the next frame tells whether it renders again.
            if (newPicture) {
                if (failure == null) {
                    presented.incrementAndGet()
                    // Best effort: the layer has the sample and reports no showing of it.
                    eventFlow.tryEmit(
                        RendererEvent.FramePresented(picture.pts, atNanos = AppleHostClock.nanos(), exact = false),
                    )
                } else {
                    failed.incrementAndGet()
                }
            }
            redrawIfChanged(taken, dim)
        }
    }

    /**
     * Asks for another redraw when the text, the framing or the flash guard changed while the
     * worker composed the sample it just showed. Called under [lock].
     */
    private fun redrawIfChanged(taken: Taken, dim: Float) {
        val last = lastPicture ?: return
        val textChanged = overlay !== taken.overlay && (taken.overlay.hasText() || overlay.hasText())
        val turnChanged = viewerTransform.orient(0, false) != taken.transform.orient(0, false)
        if (textChanged || turnChanged || last.dim != dim) {
            ask(Show.Redraw)
            signal.trySend(Unit)
        }
    }

    /**
     * Shows the text on black while the overlay has text, and takes the picture off the layer
     * otherwise. Without a Metal device the text is left out, as it is from a picture. Worker
     * thread only.
     */
    private fun showBackground(taken: Taken) {
        val text = taken.overlay?.takeIf { it.hasText() }
        val burned = text?.let { burnBackground(it) }
        val sample = burned?.let { sampleBufferFor(it, AppleHostClock.nanos()) }
        // The sample holds its own reference to the image, so the burned buffer's can go now.
        burned?.let { CVPixelBufferRelease(it) }
        synchronized(lock) {
            if (closed.value || !pictureCleared || clears != taken.clears) {
                sample?.let { CFRelease(it) }
                return
            }
            if (sample == null) {
                sink.flushAndRemoveImage()
                showingText = false
                return
            }
            markDisplayImmediately(sample)
            recoverIfFailed()
            sink.enqueue(sample)
            showingText = true
            if (overlay !== taken.overlay) {
                ask(Show.Background)
                signal.trySend(Unit)
            }
        }
    }

    /**
     * Flushes the layer when it has failed, as an interruption or a media services reset leaves
     * it, since a failed layer shows nothing more until it is flushed (#597), and says so once
     * with the layer's error. A layer found rendering after that says it is back. The reason, or
     * null when the layer had not failed. Called under [lock].
     */
    private fun recoverIfFailed(): String? {
        val failure = sink.failure()
        if (failure == null) {
            if (layerLost) {
                layerLost = false
                eventFlow.tryEmit(RendererEvent.SurfaceAvailable)
            }
            return null
        }
        sink.flush()
        if (!layerLost) {
            layerLost = true
            eventFlow.tryEmit(RendererEvent.SurfaceLost("the sample buffer layer failed: $failure"))
        }
        return failure
    }

    /** The burner, made the first time the worker needs it. Worker thread only. */
    private fun burner(): SubtitleBurner? {
        if (!burnerTried) {
            burnerTried = true
            burner = makeBurner()
        }
        return burner
    }

    /** The text drawn on black, or null when it cannot be. Worker thread only. */
    private fun burnBackground(text: SubtitleOverlay): CVPixelBufferRef? = burner()?.burnBackground(text)

    /**
     * The flash guard's factor for a new [picture], 1 while the guard is off or there is no Metal
     * device. [resets] is the count of resets the worker read with the picture. Worker thread only.
     */
    private fun flashFactorFor(picture: PlainPicture, resets: Long): Float {
        val wanted = guardWanted()
        if (wanted != guarding || resets != guardHistory) burner?.forgetFlashes()
        guarding = wanted
        guardHistory = resets
        if (!wanted) return 1f
        return burner()?.flashFactor(picture.buffer, picture.facts, picture.flashNanos) ?: 1f
    }

    /** The composed picture, or null to show it as stored. Worker thread only. */
    private fun burn(picture: PlainPicture, facts: PictureFacts, text: SubtitleOverlay?, dim: Float): CVPixelBufferRef? {
        val composed = burner()?.burn(picture.buffer, facts, text, dim) ?: return null
        if (facts.colorSpace.willToneMap()) hdrAnnouncer.announce(facts.colorSpace.transfer.name)
        return composed
    }

    /** A hardware frame is retained. A software frame is copied. Null refuses the frame. */
    private fun pixelBufferFor(frame: VideoFrame): CVPixelBufferRef? =
        when (val picture = resolve.resolve(frame)) {
            is MetalPicture.CorePixelBuffer -> CVPixelBufferRetain(picture.buffer.reinterpret())
            is MetalPicture.SoftwarePlanes -> try {
                copyIntoPixelBuffer(picture, frame.colorSpace.fullRange, frame.colorSpace, bufferPool)
            } finally {
                // The planes are copied, so the resolver may have its arrays back (#840).
                picture.release()
            }
            null -> null
        }

    private fun sampleBufferFor(pixels: CVPixelBufferRef, targetNanos: Long): CMSampleBufferRef? =
        memScoped {
            val description = alloc<CMVideoFormatDescriptionRefVar>()
            if (CMVideoFormatDescriptionCreateForImageBuffer(null, pixels, description.ptr) != 0) return null
            val timing = alloc<CMSampleTimingInfo>()
            // Nanoseconds as the timescale, which is exactly what the engine's clock counts in.
            CMTimeMake(targetNanos, NANOS_PER_SECOND).place(timing.presentationTimeStamp.ptr)
            CMTimeMake(0, NANOS_PER_SECOND).place(timing.decodeTimeStamp.ptr)
            CMTimeMake(0, NANOS_PER_SECOND).place(timing.duration.ptr)
            val sample = alloc<CMSampleBufferRefVar>()
            val status = CMSampleBufferCreateReadyWithImageBuffer(
                allocator = null,
                imageBuffer = pixels,
                formatDescription = description.value,
                sampleTiming = timing.ptr,
                sampleBufferOut = sample.ptr,
            )
            description.value?.let { CFRelease(it) }
            if (status != 0) null else sample.value
        }

    /** A picture as it left its frame: the pixels, the facts the composer needs, and its times. */
    private class PlainPicture(
        val buffer: CVPixelBufferRef,
        val facts: PictureFacts,
        val targetNanos: Long,
        /** When it was presented, for the flash guard. */
        val flashNanos: Long,
        val pts: io.github.yuroyami.kiteplayer.Pts,
    ) {
        /** The flash guard's factor this picture is shown with, kept for a redraw of it. Under the lock. */
        var dim: Float = 1f
    }

    /** A request to the worker. */
    private sealed interface Show {
        /** A new picture, the last one: measured for the flash guard, shown, and counted. */
        data object Picture : Show

        /** The last picture again, under the current text, framing and flash guard. */
        data object Redraw : Show

        /** The text on black, or nothing, after a clear. */
        data object Background : Show
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000
        val SUPPORTED = setOf(
            PlayerPixelFormat.Nv12,
            PlayerPixelFormat.Yuv420p,
            PlayerPixelFormat.Bgra,
        )
    }
}

private fun SubtitleOverlay?.hasText(): Boolean = this != null && images.isNotEmpty()

/**
 * Marks [sample] to show the moment it arrives, whatever time the layer's clock reads.
 *
 * The presentation times this renderer writes are host time. A layer with a control timebase at
 * the player's position would read them as far in the future and show nothing.
 */
internal fun markDisplayImmediately(sample: CMSampleBufferRef) {
    val attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary = true) ?: return
    val first: CFMutableDictionaryRef = CFArrayGetValueAtIndex(attachments, 0)?.reinterpret() ?: return
    CFDictionarySetValue(first, kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue)
}

/** Where the renderer's samples go. */
internal interface SampleSink {
    /** Shows [sample] as soon as possible. Takes over the caller's reference to it. */
    fun enqueue(sample: CMSampleBufferRef)

    /** Drops what is queued and takes the last picture off the layer. */
    fun flushAndRemoveImage()

    /**
     * Why the layer cannot render until it is flushed, or null when it can (#597). A layer fails
     * after an interruption or a media services reset, and then shows nothing more.
     */
    fun failure(): String? = null

    /** Drops what is queued and resets a failed layer, keeping the picture on screen. */
    fun flush() {}
}

/** The layer's own video renderer, which may be fed from any thread. */
internal class VideoRendererSink(private val renderer: AVSampleBufferVideoRenderer) : SampleSink {
    override fun enqueue(sample: CMSampleBufferRef) {
        renderer.enqueueSampleBuffer(sample)
        CFRelease(sample)
    }

    override fun flushAndRemoveImage() {
        renderer.flushWithRemovalOfDisplayedImage(true, null)
    }

    // The renderer also asks for a flush, with no failure, when its decoder lost its state, as
    // after the app went to the background (iOS 17, macOS 14).
    override fun failure(): String? = when {
        renderer.status == AVQueuedSampleBufferRenderingStatusFailed ->
            renderer.error?.localizedDescription ?: "no error given"
        renderer.requiresFlushToResumeDecoding -> "it needs a flush to decode again"
        else -> null
    }

    override fun flush() {
        renderer.flush()
    }
}

/** The layer's older calls, deprecated from macOS 15 and iOS 18, made on the main queue. */
internal class LayerSink(
    private val layer: AVSampleBufferDisplayLayer,
    private val onMain: (block: () -> Unit) -> Unit = { block -> dispatch_async(dispatch_get_main_queue()) { block() } },
) : SampleSink {
    override fun enqueue(sample: CMSampleBufferRef) {
        onMain {
            layer.enqueueSampleBuffer(sample)
            CFRelease(sample)
        }
    }

    override fun flushAndRemoveImage() {
        onMain { layer.flushAndRemoveImage() }
    }

    override fun failure(): String? =
        if (layer.status == AVQueuedSampleBufferRenderingStatusFailed) layer.error?.localizedDescription ?: "no error given" else null

    // On the main queue before the enqueue that follows it, which goes there too.
    override fun flush() {
        onMain { layer.flush() }
    }
}

/** The layer's video renderer where the system has one (macOS 14, iOS 17), and the layer before. */
internal fun sampleSinkFor(layer: AVSampleBufferDisplayLayer): SampleSink =
    if (layer.respondsToSelector(NSSelectorFromString("sampleBufferRenderer"))) {
        VideoRendererSink(layer.sampleBufferRenderer)
    } else {
        LayerSink(layer)
    }

/**
 * Copies decoded planes into a fresh pixel buffer, or null when the format is not one of the three.
 *
 * Planar 4:2:0 arrives as three planes and leaves as two: Core Video's 8-bit 4:2:0 is bi-planar,
 * so the two chroma planes are interleaved on the way in. That interleave is the whole reason a
 * software frame costs a pass here.
 *
 * The buffer carries the colour tags of [colorSpace] (#489), as a hardware frame carries its own,
 * so the layer that shows it does not have to guess the matrix or the primaries.
 */
internal fun copyIntoPixelBuffer(
    picture: MetalPicture.SoftwarePlanes,
    fullRange: Boolean,
    colorSpace: ColorSpaceInfo = ColorSpaceInfo(
        matrix = ColorMatrix.Unspecified,
        primaries = ColorPrimaries.Unspecified,
        transfer = ColorTransfer.Unspecified,
    ),
    /** Where the buffer comes from. Null makes a new one, as a test does. */
    pool: SoftwareBufferPool? = null,
): CVPixelBufferRef? {
    val type = when (picture.format) {
        PlayerPixelFormat.Nv12, PlayerPixelFormat.Yuv420p ->
            if (fullRange) kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
            else kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        PlayerPixelFormat.Bgra -> kCVPixelFormatType_32BGRA
        else -> return null
    }
    return memScoped {
        val buffer = if (pool != null) {
            pool.take(type, picture.width, picture.height)?.also { clearColorTags(it) }
        } else {
            val out = alloc<CVPixelBufferRefVar>()
            val attributes = pixelBufferAttributes(type = null, width = 0, height = 0)
            val created = CVPixelBufferCreate(
                allocator = null,
                width = picture.width.toULong(),
                height = picture.height.toULong(),
                pixelFormatType = type,
                pixelBufferAttributes = attributes,
                pixelBufferOut = out.ptr,
            )
            CFRelease(attributes)
            out.value.takeIf { created == kCVReturnSuccess }
        } ?: return@memScoped null
        CVPixelBufferLockBaseAddress(buffer, 0uL)
        val filled = runCatching {
            when (picture.format) {
                PlayerPixelFormat.Bgra -> {
                    copyRows(picture.planes[0], CVPixelBufferGetBaseAddress(buffer), CVPixelBufferGetBytesPerRow(buffer).toInt(), CVPixelBufferGetHeight(buffer).toInt())
                }
                PlayerPixelFormat.Nv12 -> {
                    copyRows(picture.planes[0], CVPixelBufferGetBaseAddressOfPlane(buffer, 0uL), CVPixelBufferGetBytesPerRowOfPlane(buffer, 0uL).toInt(), CVPixelBufferGetHeightOfPlane(buffer, 0uL).toInt())
                    copyRows(picture.planes[1], CVPixelBufferGetBaseAddressOfPlane(buffer, 1uL), CVPixelBufferGetBytesPerRowOfPlane(buffer, 1uL).toInt(), CVPixelBufferGetHeightOfPlane(buffer, 1uL).toInt())
                }
                else -> {
                    copyRows(picture.planes[0], CVPixelBufferGetBaseAddressOfPlane(buffer, 0uL), CVPixelBufferGetBytesPerRowOfPlane(buffer, 0uL).toInt(), CVPixelBufferGetHeightOfPlane(buffer, 0uL).toInt())
                    interleaveChroma(
                        u = picture.planes[1],
                        v = picture.planes[2],
                        into = CVPixelBufferGetBaseAddressOfPlane(buffer, 1uL),
                        destinationBytesPerRow = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1uL).toInt(),
                        destinationRows = CVPixelBufferGetHeightOfPlane(buffer, 1uL).toInt(),
                    )
                }
            }
        }.isSuccess
        CVPixelBufferUnlockBaseAddress(buffer, 0uL)
        if (filled) {
            tagPixelBuffer(
                buffer,
                colorTagsOf(colorSpace, picture.width, picture.height),
                withMatrix = picture.format != PlayerPixelFormat.Bgra,
            )
        }
        if (filled) buffer else { CVPixelBufferRelease(buffer); null }
    }
}

/**
 * Row by row, because the source and the destination almost never share a stride.
 *
 * Copies [plane] into a destination plane of [destinationRows] rows. A source with more rows is cut
 * to the buffer, and one with fewer is refused, so a custom resolver's inconsistent planes can
 * neither write past the native buffer nor pass a half-filled picture off as whole (#844).
 */
private fun copyRows(plane: MetalPicture.SoftwarePlanes.Plane, into: COpaquePointer?, destinationBytesPerRow: Int, destinationRows: Int) {
    val destination = into ?: error("the pixel buffer gave no base address")
    check(plane.rows >= destinationRows) { "a plane of ${plane.rows} rows cannot fill a picture plane of $destinationRows" }
    val width = minOf(plane.bytesPerRow, destinationBytesPerRow)
    plane.bytes.usePinned { pinned ->
        for (row in 0 until destinationRows) {
            memcpy(
                (destination.reinterpret<ByteVar>() + row.toLong() * destinationBytesPerRow),
                pinned.addressOf(row * plane.bytesPerRow),
                width.toULong(),
            )
        }
    }
}

/**
 * Two chroma planes in, one interleaved plane out, which is the layout Core Video wants.
 *
 * Each row is interleaved in a Kotlin array and then copied out whole (#842). A store through a
 * native pointer costs far more per byte than a store into an array.
 */
private fun interleaveChroma(
    u: MetalPicture.SoftwarePlanes.Plane,
    v: MetalPicture.SoftwarePlanes.Plane,
    into: COpaquePointer?,
    destinationBytesPerRow: Int,
    destinationRows: Int,
) {
    val destination = (into ?: error("the pixel buffer gave no chroma base address")).reinterpret<ByteVar>()
    // Bounded by the destination as copyRows is (#844).
    check(minOf(u.rows, v.rows) >= destinationRows) { "chroma planes of ${u.rows} and ${v.rows} rows cannot fill $destinationRows" }
    val samples = minOf(u.bytesPerRow, v.bytesPerRow, destinationBytesPerRow / 2)
    if (samples <= 0) return
    val row = ByteArray(samples * 2)
    row.usePinned { pinned ->
        for (index in 0 until destinationRows) {
            val uRow = index * u.bytesPerRow
            val vRow = index * v.bytesPerRow
            for (sample in 0 until samples) {
                row[sample * 2] = u.bytes[uRow + sample]
                row[sample * 2 + 1] = v.bytes[vRow + sample]
            }
            memcpy(destination + index.toLong() * destinationBytesPerRow, pinned.addressOf(0), row.size.toULong())
        }
    }
}

/**
 * The attributes of a pixel buffer for software frames. An IOSurface is what makes the buffer
 * presentable by a display layer at all, and Metal compatibility is what lets the subtitle pass
 * read it as a texture. A pool also needs the [type] and the size, which a single buffer takes as
 * arguments. The caller releases the dictionary.
 */
private fun pixelBufferAttributes(type: UInt?, width: Int, height: Int): CFMutableDictionaryRef? = memScoped {
    val surfaceProperties = CFDictionaryCreateMutable(
        null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    )
    val attributes = CFDictionaryCreateMutable(
        null, 5, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    )
    CFDictionarySetValue(attributes, kCVPixelBufferIOSurfacePropertiesKey, surfaceProperties)
    CFDictionarySetValue(attributes, kCVPixelBufferMetalCompatibilityKey, kCFBooleanTrue)
    CFRelease(surfaceProperties)
    if (type != null) {
        for ((key, number) in listOf(
            kCVPixelBufferPixelFormatTypeKey to type.toInt(),
            kCVPixelBufferWidthKey to width,
            kCVPixelBufferHeightKey to height,
        )) {
            val value = alloc<IntVar>().apply { value = number }
            val made = CFNumberCreate(null, kCFNumberSInt32Type, value.ptr)
            CFDictionarySetValue(attributes, key, made)
            CFRelease(made)
        }
    }
    attributes
}

/** Takes off the colour tags a reused buffer kept from its last picture, which may have had others. */
private fun clearColorTags(buffer: CVPixelBufferRef) {
    CVBufferRemoveAttachment(buffer, kCVImageBufferColorPrimariesKey)
    CVBufferRemoveAttachment(buffer, kCVImageBufferTransferFunctionKey)
    CVBufferRemoveAttachment(buffer, kCVImageBufferYCbCrMatrixKey)
    CVBufferRemoveAttachment(buffer, kCVImageBufferGammaLevelKey)
}

/**
 * One `CVPixelBufferPool` for software frames of one format and size (#842). Each software frame
 * then takes a buffer the layer has given back, instead of a new IOSurface. A frame of another
 * format or size replaces the pool. Safe to use from any thread.
 */
internal class SoftwareBufferPool {
    private val lock = SynchronizedObject()
    private var pool: CVPixelBufferPoolRef? = null
    private var key: Triple<UInt, Int, Int>? = null

    /** How many pools this one has made, for a test. */
    internal var poolsMade: Int = 0
        private set

    /** A buffer of [type] and size from the pool, or null when Core Video refuses one. The caller releases it. */
    fun take(type: UInt, width: Int, height: Int): CVPixelBufferRef? = synchronized(lock) {
        val wanted = Triple(type, width, height)
        if (key != wanted) {
            releasePool()
            pool = makePool(type, width, height)
            key = wanted
            poolsMade++
        }
        val current = pool ?: return@synchronized null
        memScoped {
            val out = alloc<CVPixelBufferRefVar>()
            if (CVPixelBufferPoolCreatePixelBuffer(null, current, out.ptr) != kCVReturnSuccess) null else out.value
        }
    }

    fun close(): Unit = synchronized(lock) { releasePool() }

    private fun releasePool() {
        pool?.let { CVPixelBufferPoolRelease(it) }
        pool = null
        key = null
    }

    private fun makePool(type: UInt, width: Int, height: Int): CVPixelBufferPoolRef? = memScoped {
        val attributes = pixelBufferAttributes(type, width, height)
        val out = alloc<CVPixelBufferPoolRefVar>()
        val status = CVPixelBufferPoolCreate(null, null, attributes, out.ptr)
        CFRelease(attributes)
        if (status != kCVReturnSuccess) null else out.value
    }
}
