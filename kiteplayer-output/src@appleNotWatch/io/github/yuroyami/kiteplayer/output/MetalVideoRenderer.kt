@file:OptIn(ExperimentalForeignApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SmoothMotion
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CloseableCoroutineDispatcher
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
import kotlin.time.Duration.Companion.nanoseconds
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.QuartzCore.CAMetalLayer

/**
 * The GPU renderer: one Metal core for macOS and iOS, drawing into a caller-owned
 * [CAMetalLayer].
 *
 * The division of labour is exactly the CG renderers': the engine hands frames to [present],
 * which stores the newest in a single slot and returns at once; a dedicated render thread takes
 * the slot, resolves the frame through the caller's [MetalPictureResolver] (a CVPixelBuffer with
 * no copy, or planes with one memcpy each and no CPU colour conversion), and encodes through
 * [MetalFrameComposer] into the layer's next drawable. Newest wins; the displaced frame is
 * closed and counted, which at 4K is the difference between a smooth picture and a memory storm.
 *
 * Pacing (#738). Where the display reports its refresh, [vsyncIntervalNanos] answers it,
 * [vsyncAnchorNanos] answers the last time the display showed one of this renderer's drawables, and
 * [presentLeadNanos] is one refresh. The engine then aims each frame at a refresh edge and hands it
 * over one refresh early. The renderer draws it at once and asks the layer, through
 * `presentDrawable(atTime:)`, to show it at that edge. The engine's clock and `CACurrentMediaTime`
 * are both host time, but the offset between them is measured, not assumed. A frame whose target
 * has passed is shown at once.
 *
 * HDR. Under `HdrPolicy.Auto`, on a display that can go beyond standard range white, an HDR frame
 * is drawn into a half-float, extended-range layer as linear light, tone mapped only down to the
 * display's current headroom, and the renderer reports `RendererEvent.HdrShown`. Anywhere else HDR
 * is tone mapped to standard range, as before, and the renderer reports
 * `RendererEvent.ToneMapEngaged`. The layer goes back to its standard format for SDR frames.
 *
 * Colour on macOS (#489). A Metal layer with no colour space gets no colour matching there, and on
 * a P3 display BT.709 video then looks oversaturated. So for standard range the renderer names the
 * layer's colour space after the picture: the space Core Video makes for the picture's primaries
 * and transfer, which for BT.709 is the one QuickTime Player and AVFoundation show it in. That was
 * chosen over sRGB, mpv's look, so that this renderer, the sample buffer renderer and picture in
 * picture show one stream alike. What the stream states wins, and a field it leaves out follows
 * the picture's size. Tone mapped HDR is named as what the shader writes, gamma 2.2 on BT.709
 * primaries. Subtitles are blended in the picture's encoding without a conversion from sRGB. iOS
 * treats a layer with no colour space as sRGB, and the renderer leaves it so.
 *
 * Flashing (#500). With the flash guard on, or following the system's Dim Flashing Lights setting
 * while that is on, the renderer draws a small copy of each picture beside it, counts flashes on
 * the copy, and dims the picture while a flashing run lasts. The copy is read one frame later, so
 * the dimming starts one frame after the run does. Subtitles are not dimmed.
 *
 * Smooth motion (#696). With `RenderQuality.smoothMotion` on, the renderer asks for each frame one
 * refresh before its target, holds it, and draws on each refresh edge until it shows. A refresh that
 * the frame change falls inside shows the two frames mixed in linear light, by the weight that
 * [SmoothMotion] gives. Those draws show at once, because they already fall on the refresh edges,
 * and the frames are not aimed at the edges then. With smooth motion off, each frame is drawn when
 * it arrives and shown at its target.
 */
public class MetalVideoRenderer internal constructor(
    private val layer: CAMetalLayer,
    private val resolver: MetalPictureResolver,
    /** Reads the system's Dim Flashing Lights setting; a test passes its own. */
    private val dimFlashingLights: () -> Boolean = { AppleDimFlashingLights.enabled },
    /** Reads the refresh interval of the display under [layer] in nanoseconds; a test passes its own. */
    private val refreshSource: () -> Long? = LayerRefresh(layer),
    /** Makes the display's headroom reader; a test passes a fixed one. */
    headroomSource: ((onChange: () -> Unit) -> HeadroomSource)?,
) : VideoRenderer {

    /** Draws into [layer], whose display the renderer reads for its HDR headroom. */
    public constructor(layer: CAMetalLayer, resolver: MetalPictureResolver) : this(layer, resolver, headroomSource = null)

    // CAMetalLayer speaks the forward-declared protocol type; the casts bridge the two names of
    // the same ObjC protocol.
    private val device = (layer.device as? platform.Metal.MTLDeviceProtocol) ?: run {
        val created = MTLCreateSystemDefaultDevice() ?: error("this machine has no Metal device")
        layer.device = created as objcnames.protocols.MTLDeviceProtocol
        created
    }

    private val composer = MetalFrameComposer(device)

    /** The composers for layers of other formats, each made at its first use. Render thread only. */
    private val otherComposers = HashMap<ULong, MetalFrameComposer>()

    /**
     * Whether the renderer draws into the format the host gave the layer. It writes encoded values, so
     * an sRGB format, which encodes what it is given, would encode twice. Such a layer is
     * `BGRA8Unorm` while the renderer has it (#1434).
     */
    private val drawsHostFormat: Boolean = layer.pixelFormat in DRAWN_FORMATS

    private val awake = DisplayAwake()

    private val hdrPolicy = atomic(io.github.yuroyami.kiteplayer.HdrPolicy.Auto)

    /** A change of the display's headroom redraws a paused extended-range picture. */
    private val headroom: HeadroomSource =
        (headroomSource ?: { change -> displayHeadroom(layer, change) }) { if (layerExtended.value) requestRedraw() }

    /** True while the layer is set up for extended range. Changed by the render thread only. */
    private val layerExtended = atomic(false)

    /** The layer's own settings, kept at the first change so standard range restores them exactly. */
    private var hostSettingsKept = false
    private var standardPixelFormat: ULong = 0uL
    private var standardColorspace: platform.CoreGraphics.CGColorSpaceRef? = null

    /**
     * The colour spaces named on the layer for standard range, by the tags of the picture (#489),
     * and the tags the layer has now. Render thread only; released at close.
     */
    private val taggedColorspaces = HashMap<ColorTags, platform.CoreGraphics.CGColorSpaceRef?>()
    private var layerTags: ColorTags? = null

    /** Linear light in BT.709 primaries, with values above 1 for HDR. Made at the first use. */
    private var extendedColorspace: platform.CoreGraphics.CGColorSpaceRef? = null

    private val flashGuardMode = atomic(io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem)

    /** Set when the mode changes, so the next picture starts the guard afresh. */
    private val guardForgets = atomic(false)

    /** Made at the first picture drawn with the guard on. Render thread only. */
    private var flashGuard: MetalFlashGuard? = null
    private var guarding = false

    /** The factor the last picture was drawn with, for a reader on any thread. */
    private val shownFlashFactor = atomic(1f)

    /** The flash guard's factor for the picture on the layer: 1 outside a flashing run. */
    internal val flashFactor: Float get() = shownFlashFactor.value

    /** True when the mode, or the system setting it follows, asks for the guard now. */
    private fun guardWanted(): Boolean = when (flashGuardMode.value) {
        io.github.yuroyami.kiteplayer.FlashGuard.On -> true
        io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem -> dimFlashingLights()
        io.github.yuroyami.kiteplayer.FlashGuard.Off -> false
    }

    /**
     * The factor to draw the next new picture with, after the guard has read the copy of the last
     * one. Starts the guard afresh when it goes on or off or the mode changed. Render thread only.
     */
    private fun flashFactorForNext(): Float {
        val wanted = guardWanted()
        val forget = guardForgets.getAndSet(false)
        if (wanted != guarding || forget) flashGuard?.reset()
        guarding = wanted
        if (!wanted) return 1f
        val guard = flashGuard ?: MetalFlashGuard(device).also { flashGuard = it }
        return guard.factorForNext()
    }

    /** The factor a picture already shown is drawn again with. Render thread only. */
    private fun heldFlashFactor(): Float =
        if (guarding && !guardForgets.value && guardWanted()) flashGuard?.current ?: 1f else 1f

    /**
     * Whether a Mac's display stays awake while pictures are shown, and for two seconds after the last
     * one (#1429). Without it the display sleeps in the middle of a film. It does nothing on iOS and
     * tvOS, where the view that shows the player keeps the screen on.
     */
    public var keepDisplayAwake: Boolean
        get() = awake.wanted
        set(value) {
            awake.wanted = value
        }

    private val presented = atomic(0L)
    private val failed = atomic(0L)
    private val superseded = atomic(0L)

    /** A frame and the target the engine gave it. */
    private class Handed(val frame: VideoFrame, val targetNanos: Long)

    /** The single frame waiting to be drawn. Newest wins; the displaced one is closed here. */
    private val pending = atomic<Handed?>(null)

    /** Replaced wholesale by [setOverlay]; read by the render thread on every draw. */
    private val overlay = atomic<SubtitleOverlay?>(null)

    /** The ruling scale mode; written by the engine, read by the render thread per draw. */
    private val scaleMode = atomic(io.github.yuroyami.kiteplayer.VideoScale.Fit)

    /** The picture controls, pre-packed for the shader once per setting. Read per draw. */
    private val adjustUniforms = atomic(DISABLED_ADJUST_UNIFORMS)
    private val quality = atomic(io.github.yuroyami.kiteplayer.RenderQuality.Off)

    /**
     * Advances once per encode and seeds the debanding ring, so its taps and its grain differ from
     * frame to frame. A fixed seed would freeze the pattern into a visible texture on flat areas.
     */
    private val qualitySeed = atomic(0)

    /**
     * The quality block for THIS frame: the passes are the player's, but the ring is walked in the
     * SOURCE's texels, so the size has to come from the frame rather than from the setter.
     */
    private fun qualityUniformsFor(frame: VideoFrame): FloatArray = packQualityUniforms(
        quality.value,
        targetBits = 8,
        sourceWidth = frame.size.width,
        sourceHeight = frame.size.height,
        frameSeed = (qualitySeed.incrementAndGet() % 1024).toFloat(),
    )

    /** The ruling framing controls, under the same ownership as the scale mode. */
    private val videoTransform = atomic(io.github.yuroyami.kiteplayer.VideoTransform.Identity)

    private val viewportWidth = atomic(0)
    private val viewportHeight = atomic(0)

    private val closed = atomic(false)

    /** Set by [clearPicture] and consumed by the render thread, which owns the retained picture. */
    private val clearWanted = atomic(false)

    private val signal = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val eventFlow = MutableSharedFlow<RendererEvent>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<RendererEvent> = eventFlow.asSharedFlow()

    private val hdrAnnouncer = HdrAnnouncer { eventFlow.tryEmit(it) }

    /** Says that this renderer rolled HDR off to SDR, for a frame it really did roll off. */
    private fun announceToneMap(frame: VideoFrame) {
        if (frame.colorSpace.willToneMap()) hdrAnnouncer.announce(frame.colorSpace.transfer.name)
    }

    /**
     * True when [colorSpace] is HDR, the policy allows extended range, and the display can show
     * more than standard white. Decided with the potential headroom, because the current one stays
     * at 1 until a layer asks for extended range.
     */
    private fun wantsExtendedRange(colorSpace: io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo): Boolean {
        return colorSpace.willToneMap() && showsHdr
    }

    /**
     * Sets the layer up for extended range or back to standard range. Render thread only, inside an
     * explicit transaction, because this thread has no run loop to commit an implicit one. The next
     * drawable has the new format.
     */
    private fun configureLayer(extended: Boolean, tags: ColorTags? = null) {
        // A draw with no picture, the cleared background, keeps the tags the layer last had.
        val wanted = if (tagsStandardRangeLayer) tags ?: layerTags else null
        val prepared = drawsHostFormat || hostSettingsKept
        if (prepared && extended == layerExtended.value && (extended || wanted == layerTags)) return
        if (!hostSettingsKept) {
            hostSettingsKept = true
            standardPixelFormat = layer.pixelFormat
            // Retained: the switch to extended range drops the layer's reference, and the layer may
            // have held the only one, so restoring it later would hand back a freed space (#689).
            standardColorspace = layer.colorspace?.let { platform.CoreGraphics.CGColorSpaceRetain(it) }
        }
        if (extended && extendedColorspace == null) {
            extendedColorspace = platform.CoreGraphics.CGColorSpaceCreateWithName(
                platform.CoreGraphics.kCGColorSpaceExtendedLinearSRGB,
            )
        }
        val standard = if (wanted == null) standardColorspace else taggedColorspaces.getOrPut(wanted) { createColorSpace(wanted) }
        platform.QuartzCore.CATransaction.begin()
        platform.QuartzCore.CATransaction.setDisableActions(true)
        try {
            layer.pixelFormat = when {
                extended -> platform.Metal.MTLPixelFormatRGBA16Float
                drawsHostFormat -> standardPixelFormat
                else -> platform.Metal.MTLPixelFormatBGRA8Unorm
            }
            layer.colorspace = if (extended) extendedColorspace else standard
            setExtendedRangeContent(layer, extended)
        } finally {
            platform.QuartzCore.CATransaction.commit()
        }
        layerExtended.value = extended
        if (!extended) layerTags = wanted
    }

    /** Sets the layer up for [frame]: extended range for HDR it shows as HDR, else its own colour. */
    private fun configureLayerFor(frame: VideoFrame) {
        val extended = wantsExtendedRange(frame.colorSpace)
        val tags = when {
            extended -> null
            // HDR on a standard-range target is tone mapped, and the shader's output has its own tags.
            frame.colorSpace.willToneMap() -> toneMappedColorTags
            else -> colorTagsOf(frame.colorSpace, frame.size.width, frame.size.height)
        }
        configureLayer(extended, tags)
    }

    /** The composer whose pipelines match [target], which a drawable of either format may be. */
    private fun composerFor(target: platform.Metal.MTLTextureProtocol): MetalFrameComposer =
        if (target.pixelFormat == platform.Metal.MTLPixelFormatBGRA8Unorm) {
            composer
        } else {
            otherComposers.getOrPut(target.pixelFormat) { MetalFrameComposer(device, target.pixelFormat) }
        }

    /**
     * The headroom to tone map to on [target], or null for a standard-range target. Only while this
     * renderer asked for extended range: a half-float drawable it did not ask for, as one left by an
     * earlier renderer of the same layer, rolls HDR down to standard white (#689).
     */
    private fun headroomFor(target: platform.Metal.MTLTextureProtocol): Float? =
        if (target.pixelFormat == platform.Metal.MTLPixelFormatRGBA16Float && layerExtended.value) headroom.current else null

    /**
     * Says what this renderer did with an HDR frame on [target]: showed it, or tone mapped it. Says
     * nothing before the display's first reading, because a frame drawn then tone mapped only for
     * want of knowing the display.
     */
    private fun announceRange(frame: VideoFrame, target: platform.Metal.MTLTextureProtocol) {
        if (!frame.colorSpace.willToneMap() || !headroom.known) return
        if (headroomFor(target) != null) {
            hdrAnnouncer.announceShown(frame.colorSpace.transfer.name, headroom.current)
        } else {
            announceToneMap(frame)
        }
    }

    private val dispatcher: CloseableCoroutineDispatcher = newSingleThreadContext("kiteplayer-metal")
    private val worker = CoroutineScope(dispatcher + SupervisorJob())

    private val workerJob: Job = worker.launch {
        try {
            while (!closed.value) {
                // A frame held for smooth motion wakes the thread at the next refresh edge too.
                // So does a changed cue that no frame came to carry.
                val wait = listOfNotNull(
                    smoothWakeNanos?.let { it - AppleHostClock.nanos() },
                    redraws.nanosUntilDue(),
                    // The display's headroom rises only after the first extended-range picture asked
                    // for it, and a paused film draws nothing that would read it again (#1433).
                    HELD_HEADROOM_NANOS.takeIf { layerExtended.value && retainedPicture != null },
                ).minOrNull()
                if (wait == null) {
                    signal.receive()
                } else if (wait > 0) {
                    withTimeoutOrNull(wait.nanoseconds) { signal.receive() }
                }
                if (layerExtended.value) headroom.refresh()
                // The clear comes first, so a frame presented after it is drawn over the
                // background rather than under it.
                if (clearWanted.getAndSet(false)) takeOffPicture()
                drawPending()
                // Overlay and picture-control changes reach a PAUSED frame by
                // re-encoding the retained picture. A frame drawn above took the ones it carried,
                // and a frame waiting now carries the rest.
                if (pending.value == null && redraws.due()) drawRetained()
                stepSmoothMotion()
            }
        } catch (_: ClosedReceiveChannelException) {
            // close() closed the signal channel; the ordinary way out, not a fault.
        }
    }

    /** Frames whose picture reached the layer. */
    public val presentedFrames: Long get() = presented.value

    /** Frames replaced by a newer one before the render thread could draw them. */
    public val supersededFrames: Long get() = superseded.value

    /** Frames that reached no drawable: resolver refusal, encode failure, or a closed renderer. */
    public val failedFrames: Long get() = failed.value

    /** The zero-copy claim of this renderer, and the reason the download twin goes unused here. */
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = setOf(HwSurfaceKind.CoreVideoPixelBuffer)

    /** Opaque is drawable exactly when the frame carries a surface this renderer wraps. */
    override fun supports(format: PlayerPixelFormat): Boolean =
        format == PlayerPixelFormat.Opaque || planeRecipeFor(format) != null

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        if (closed.value) {
            frame.close()
            failed.incrementAndGet()
            return false
        }
        val displaced = pending.getAndSet(Handed(frame, targetNanos))
        if (displaced != null) {
            displaced.frame.close()
            superseded.incrementAndGet()
        }
        if (closed.value) {
            drainPending()
            return false
        }
        signal.trySend(Unit)
        return true
    }

    /** True from a frame that found no drawable until the layer gives one again. Render thread only. */
    private var layerLost = false

    /** The layer's next drawable, or null. Says once that the layer is back. Render thread only. */
    private fun takeDrawable(): platform.QuartzCore.CAMetalDrawableProtocol? {
        val drawable = layer.nextDrawable()
        if (drawable != null && layerLost) {
            layerLost = false
            eventFlow.tryEmit(RendererEvent.SurfaceAvailable)
        }
        return drawable
    }

    /** Says that the layer gives no drawable, once until it gives one again (#1434). */
    private fun sayLayerLost() {
        if (layerLost) return
        layerLost = true
        eventFlow.tryEmit(RendererEvent.SurfaceLost("CAMetalLayer produced no drawable"))
    }

    /** Draws whatever is in the slot, or holds it for smooth motion. Render thread only. */
    private fun drawPending() {
        // close() blocks its caller, which is the UI thread. A drawable wait
        // started after the close began is time that thread spends for nothing.
        if (closed.value) return
        val handed = pending.getAndSet(null) ?: return
        noteRefresh()
        if (smoothMotionInterval() != null) return hold(handed)
        dropUpcoming()
        mixOnScreen = false
        shownTargetNanos = handed.targetNanos
        shownGeneration = handed.frame.generation
        drawFrame(handed.frame, handed.targetNanos)
    }

    /**
     * Encodes [frame] at once, presents it at [targetNanos], and keeps its picture for redraws.
     * Render thread only.
     */
    private fun drawFrame(frame: VideoFrame, targetNanos: Long) {
        var resolved: MetalPicture? = null
        // Taken before the draw reads any of them, so a change that comes later asks for its own.
        var owed = redraws.take()
        try {
            val picture = resolver.resolve(frame)
            resolved = picture
            if (picture == null) {
                failed.incrementAndGet()
                return
            }
            // The format gate runs BEFORE a drawable is acquired: refusing after
            // nextDrawable left that drawable unpresented and its buffer uncommitted, and a
            // layer holds only about three, so a stream of unwrappable frames starved the pool.
            if (!composer.canEncode(picture)) {
                failed.incrementAndGet()
                eventFlow.tryEmit(
                    RendererEvent.FrameFailed("the Metal renderer cannot wrap this picture's pixel format"),
                )
                return
            }
            configureLayerFor(frame)
            val drawable = takeDrawable()
            if (drawable == null) {
                // The layer has no backing store right now (offscreen, zero size, teardown).
                // Surface loss is an event, not an exception; the schedule counts a drop. The picture
                // is kept, and drawn when the layer gets its size: it may be the only one of a player
                // opened paused (#1501).
                failed.incrementAndGet()
                pictureCleared = false
                retainForRedraw(frame, picture)
                sayLayerLost()
                return
            }
            // Registered before the encode commits the drawable, which is when Metal requires it.
            // The handler hears when the display really showed the drawable, so the event carries
            // the display's own time instead of an estimate taken after the blit.
            val pts = frame.pts
            io.github.yuroyami.kiteplayer.output.metal.kite_metal_on_presented(drawable) { seconds ->
                presentedNanos(seconds)?.let { atNanos ->
                    notePresented(atNanos)
                    eventFlow.tryEmit(RendererEvent.FramePresented(pts, atNanos = atNanos, exact = true))
                }
            }
            val width = viewportWidth.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { width }.toInt().coerceAtLeast(1)
            val height = viewportHeight.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { height }.toInt().coerceAtLeast(1)
            // Picked by the drawable's own format, not by the request: a drawable made before the
            // layer changed format still has the old one.
            val target = drawable.texture as platform.Metal.MTLTextureProtocol
            val extendedHeadroom = headroomFor(target)
            val factor = flashFactorForNext()
            val guard = flashGuard.takeIf { guarding }
            val presentAt = presentTimeFor(targetNanos, AppleHostClock.nanos(), pacedRefresh.value)
            presentTap?.invoke(targetNanos, presentAt)
            val commands = composerFor(target).encode(
                target = target,
                frame = frame,
                picture = picture,
                overlay = overlay.value,
                viewportWidth = width,
                viewportHeight = height,
                presentDrawable = drawable,
                presentAtSeconds = presentAt?.let { mediaTimeSeconds(it) },
                scaleMode = scaleMode.value,
                videoTransform = videoTransform.value,
                adjustUniforms = dimAdjustUniforms(adjustUniforms.value, factor),
                qualityUniforms = qualityUniformsFor(frame),
                toneMapped = true,
                // An untagged layer gets no colour matching, so the shader changes the primaries (#732).
                convertsStandardGamut = !tagsStandardRangeLayer,
                extendedRangeHeadroom = extendedHeadroom,
                measureTarget = guard?.target,
                upscaler = Anime4kNetwork.of(quality.value.animationUpscaler),
                sphere = sphereUniformsFor(frame, width, height),
            )
            guard?.submitted(commands, AppleHostClock.nanos())
            drawnTap?.invoke(target, commands, null)
            shownFlashFactor.value = factor
            announceRange(frame, target)
            presented.incrementAndGet()
            awake.pictureShown()
            redraws.frameDrawn()
            owed = false
            pictureCleared = false
            retainForRedraw(frame, picture)
        } catch (failure: Throwable) {
            failed.incrementAndGet()
            eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "Metal encode failed"))
        } finally {
            // A picture that did not become the retained one is read no more (#840).
            if (resolved !== retainedPicture) (resolved as? MetalPicture.SoftwarePlanes)?.release()
            redraws.putBack(owed)
            frame.close()
        }
    }

    /* ── Smooth motion (#696), render-thread confined unless said otherwise. ──────────────── */

    /** The refresh interval while smooth motion is on, or 0. Any thread. */
    private val refreshNanos = atomic(0L)

    /** The time the display last showed one of this renderer's drawables, or 0. Any thread. */
    private val lastPresentedNanos = atomic(0L)

    /** Records when the display showed a drawable, which is a refresh edge. Any thread; tests call it too. */
    internal fun notePresented(atNanos: Long) {
        lastPresentedNanos.value = atNanos
    }

    /** The display's refresh interval as last read, or 0 where the display reports none (#738). Any thread. */
    private val pacedRefresh = atomic(refreshSource() ?: 0L)

    /** The interval the engine knows, from [vsyncIntervalNanos] or an event. Any thread. */
    private val toldRefresh = atomic(pacedRefresh.value)

    /**
     * Follows the display under the layer: a window that went to another screen, or a screen that
     * changed its mode, gives another interval, and the engine hears it once (#1431).
     */
    private fun noteRefresh() {
        val refresh = refreshSource() ?: return
        if (refresh == toldRefresh.value) return
        toldRefresh.value = refresh
        pacedRefresh.value = refresh
        if (refreshNanos.value > 0) refreshNanos.value = refresh
        // The edges of the old screen say nothing about the new one.
        lastPresentedNanos.value = 0L
        eventFlow.tryEmit(RendererEvent.VsyncChanged(refresh))
    }

    /**
     * Hears the target of each frame drawn as it arrives and the engine-clock time its drawable was
     * asked to show at, or null for at once. Tests only.
     */
    internal var presentTap: ((targetNanos: Long, presentAtNanos: Long?) -> Unit)? = null

    /** Refreshes drawn as a mix of two frames. */
    private val mixed = atomic(0L)

    /** Refreshes drawn as a mix of two frames, for tests. */
    internal val mixedRefreshes: Long get() = mixed.value

    /**
     * Hears each drawable's target and commands after the encode, with the next frame's weight, or
     * null for a frame drawn when it arrived. Tests only.
     */
    internal var drawnTap: ((target: platform.Metal.MTLTextureProtocol, commands: platform.Metal.MTLCommandBufferProtocol, nextWeight: Float?) -> Unit)? = null

    /** The target and generation of the retained picture. */
    private var shownTargetNanos = 0L
    private var shownGeneration: io.github.yuroyami.kiteplayer.Generation? = null

    /** A frame's picture held until it shows, with what the mix reads of it. */
    private class Held(
        val picture: MetalPicture,
        val meta: RetainedFrameMeta,
        val pts: io.github.yuroyami.kiteplayer.Pts,
        val targetNanos: Long,
        val generation: io.github.yuroyami.kiteplayer.Generation,
    ) {
        /** True once a drawable carried the picture, mixed or not. */
        var drawn = false
    }

    /** The frame after the retained one, held until the refresh it shows on. */
    private var upcoming: Held? = null

    /** When the thread wakes to draw the next refresh for [upcoming], or null to wait for a signal. */
    private var smoothWakeNanos: Long? = null

    /** The refresh edge of the last mixed draw, so one refresh is mixed once. */
    private var lastMixedEdge = Long.MIN_VALUE

    /** True while the last drawable was a mix, so the shown picture is drawn alone again before it holds. */
    private var mixOnScreen = false

    /** A refresh edge to count the others from, when the display has shown no drawable yet. */
    private var drawnEdgeAnchor = 0L

    /** The two textures a mix reads, the size and format of the drawable. */
    private var mixTextures: Pair<platform.Metal.MTLTextureProtocol, platform.Metal.MTLTextureProtocol>? = null

    /** The refresh interval while smooth motion is on and the display reports one, else null. */
    private fun smoothMotionInterval(): Long? = refreshNanos.value.takeIf { it > 0 && quality.value.smoothMotion }

    /** Lets go of [picture], which a [Held] retained. */
    private fun releaseHeld(picture: MetalPicture) {
        when (picture) {
            is MetalPicture.CorePixelBuffer -> platform.CoreVideo.CVPixelBufferRelease(picture.buffer.reinterpret())
            is MetalPicture.SoftwarePlanes -> picture.release()
        }
    }

    private fun dropUpcoming() {
        val held = upcoming ?: return
        upcoming = null
        smoothWakeNanos = null
        releaseHeld(held.picture)
        if (!held.drawn) superseded.incrementAndGet()
    }

    /**
     * Resolves [handed] and holds its picture as the next frame. The frame held before it becomes
     * the shown one when its target has passed, and is let go when it has not. Render thread only.
     */
    private fun hold(handed: Handed) {
        val frame = handed.frame
        try {
            val picture = resolver.resolve(frame)
            if (picture == null) {
                failed.incrementAndGet()
                return
            }
            if (!composer.canEncode(picture)) {
                (picture as? MetalPicture.SoftwarePlanes)?.release()
                failed.incrementAndGet()
                eventFlow.tryEmit(RendererEvent.FrameFailed("the Metal renderer cannot wrap this picture's pixel format"))
                return
            }
            if (picture is MetalPicture.CorePixelBuffer) platform.CoreVideo.CVPixelBufferRetain(picture.buffer.reinterpret())
            val meta = RetainedFrameMeta(
                frame.size, frame.rotationDegrees, frame.colorSpace, frame.hdr, frame.mirrored, frame.sceneMaxNits, frame.crop,
                frame.dolbyVision,
            )
            val before = upcoming
            if (before != null && before.targetNanos <= AppleHostClock.nanos()) {
                // Already due, and mixed onto the screen or late: it is the shown picture now.
                upcoming = null
                promote(before)
            } else {
                dropUpcoming()
            }
            upcoming = Held(picture, meta, frame.pts, handed.targetNanos, frame.generation)
        } catch (failure: Throwable) {
            failed.incrementAndGet()
            eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "Metal hold failed"))
        } finally {
            frame.close()
        }
    }

    /** Makes [held] the retained picture, which redraws and the next mix read. */
    private fun promote(held: Held) {
        if (!held.drawn) superseded.incrementAndGet()
        releaseRetained()
        retainedPicture = held.picture
        retainedMeta = held.meta
        shownTargetNanos = held.targetNanos
        shownGeneration = held.generation
        pictureCleared = false
    }

    /**
     * Draws the refresh that has started for [upcoming]: the retained picture alone, the two mixed,
     * or [upcoming] alone once it is due. Then sets the wake for the next refresh. Render thread only.
     */
    private fun stepSmoothMotion() {
        smoothWakeNanos = null
        val held = upcoming ?: return
        if (closed.value) return
        val interval = smoothMotionInterval() ?: return showUpcoming(held)
        val now = AppleHostClock.nanos()
        val anchor = lastPresentedNanos.value.takeIf { it > 0 }
            ?: drawnEdgeAnchor.takeIf { it > 0 }
            ?: now.also { drawnEdgeAnchor = it }
        val edge = anchor + (now - anchor).floorDiv(interval) * interval
        val sameGeneration = retainedPicture != null && !pictureCleared && shownGeneration == held.generation
        val weight = SmoothMotion.nextFrameWeight(shownTargetNanos, held.targetNanos, edge, interval, sameGeneration)
        when {
            weight >= 1f -> return showUpcoming(held)
            weight > 0f && edge != lastMixedEdge -> {
                lastMixedEdge = edge
                drawMix(held, weight)
            }
            // The frame before was due before its mix ended, so the screen still shows that mix.
            weight <= 0f && mixOnScreen -> drawRetained()
        }
        smoothWakeNanos = edge + interval
    }

    /** Draws [held] alone, which also ends a mix it was part of, and makes it the shown picture. */
    private fun showUpcoming(held: Held) {
        upcoming = null
        drawHeld(held)
        promote(held)
    }

    /** Registers the presented-time handler on [drawable], which reports [pts] when given. */
    private fun hearPresented(drawable: platform.QuartzCore.CAMetalDrawableProtocol, pts: io.github.yuroyami.kiteplayer.Pts?) {
        io.github.yuroyami.kiteplayer.output.metal.kite_metal_on_presented(drawable) { seconds ->
            presentedNanos(seconds)?.let { atNanos ->
                notePresented(atNanos)
                if (pts != null) eventFlow.tryEmit(RendererEvent.FramePresented(pts, atNanos = atNanos, exact = true))
            }
        }
    }

    /** The drawable's size from the viewport, or from the layer when no viewport was given. */
    private fun drawSize(): Pair<Int, Int> {
        val width = viewportWidth.value.takeIf { it > 0 }
            ?: layer.drawableSize.useContents { width }.toInt().coerceAtLeast(1)
        val height = viewportHeight.value.takeIf { it > 0 }
            ?: layer.drawableSize.useContents { height }.toInt().coerceAtLeast(1)
        return width to height
    }

    /** [drawFrame]'s encode for a held picture. Render thread only. */
    private fun drawHeld(held: Held) {
        mixOnScreen = false
        var owed = redraws.take()
        try {
            configureLayerFor(held.meta)
            val drawable = takeDrawable()
            if (drawable == null) {
                failed.incrementAndGet()
                sayLayerLost()
                return
            }
            hearPresented(drawable, held.pts.takeUnless { held.drawn })
            val (width, height) = drawSize()
            val target = drawable.texture as platform.Metal.MTLTextureProtocol
            val extendedHeadroom = headroomFor(target)
            val factor = flashFactorForNext()
            val guard = flashGuard.takeIf { guarding }
            val commands = composerFor(target).encode(
                target = target,
                frame = held.meta,
                picture = held.picture,
                overlay = overlay.value,
                viewportWidth = width,
                viewportHeight = height,
                presentDrawable = drawable,
                scaleMode = scaleMode.value,
                videoTransform = videoTransform.value,
                adjustUniforms = dimAdjustUniforms(adjustUniforms.value, factor),
                qualityUniforms = qualityUniformsFor(held.meta),
                toneMapped = true,
                convertsStandardGamut = !tagsStandardRangeLayer,
                extendedRangeHeadroom = extendedHeadroom,
                measureTarget = guard?.target,
                upscaler = Anime4kNetwork.of(quality.value.animationUpscaler),
                sphere = sphereUniformsFor(held.meta, width, height),
            )
            guard?.submitted(commands, AppleHostClock.nanos())
            drawnTap?.invoke(target, commands, 1f)
            shownFlashFactor.value = factor
            announceRange(held.meta, target)
            awake.pictureShown()
            redraws.frameDrawn()
            owed = false
            if (!held.drawn) {
                held.drawn = true
                presented.incrementAndGet()
            }
        } catch (failure: Throwable) {
            failed.incrementAndGet()
            eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "Metal encode failed"))
        } finally {
            redraws.putBack(owed)
        }
    }

    /**
     * Draws the retained picture and [held] each into a texture of the drawable's size, and the two
     * mixed by [weight] into the drawable, with the cues above. Render thread only.
     */
    private fun drawMix(held: Held, weight: Float) {
        val shownPicture = retainedPicture ?: return
        val shownMeta = retainedMeta ?: return
        var owed = redraws.take()
        try {
            configureLayerFor(held.meta)
            val drawable = takeDrawable() ?: return
            hearPresented(drawable, held.pts.takeUnless { held.drawn })
            val (width, height) = drawSize()
            val target = drawable.texture as platform.Metal.MTLTextureProtocol
            val composer = composerFor(target)
            val extendedHeadroom = headroomFor(target)
            // A mixed refresh is not measured: both pictures keep the factor the screen has now.
            val adjust = dimAdjustUniforms(adjustUniforms.value, heldFlashFactor())
            val (shownTexture, nextTexture) = mixTexturesFor(target)
            fun drawInto(texture: platform.Metal.MTLTextureProtocol, meta: RetainedFrameMeta, picture: MetalPicture) {
                composer.encode(
                    target = texture,
                    frame = meta,
                    picture = picture,
                    overlay = null,
                    viewportWidth = width,
                    viewportHeight = height,
                    scaleMode = scaleMode.value,
                    videoTransform = videoTransform.value,
                    adjustUniforms = adjust,
                    qualityUniforms = qualityUniformsFor(meta),
                    toneMapped = true,
                    convertsStandardGamut = !tagsStandardRangeLayer,
                    extendedRangeHeadroom = extendedHeadroom,
                    upscaler = Anime4kNetwork.of(quality.value.animationUpscaler),
                    sphere = sphereUniformsFor(meta, width, height),
                )
            }
            drawInto(shownTexture, shownMeta, shownPicture)
            drawInto(nextTexture, held.meta, held.picture)
            val commands = composer.encodeMix(
                target = target,
                shown = shownTexture,
                next = nextTexture,
                nextWeight = weight,
                overlay = overlay.value,
                viewportWidth = width,
                viewportHeight = height,
                presentDrawable = drawable,
                extendedRangeHeadroom = extendedHeadroom,
            )
            drawnTap?.invoke(target, commands, weight)
            mixOnScreen = true
            mixed.incrementAndGet()
            redraws.frameDrawn()
            owed = false
            if (!held.drawn) {
                held.drawn = true
                presented.incrementAndGet()
            }
        } catch (failure: Throwable) {
            eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "Metal mix failed"))
        } finally {
            redraws.putBack(owed)
        }
    }

    /** The two mix textures for [target], made again when its size or format changes. */
    private fun mixTexturesFor(target: platform.Metal.MTLTextureProtocol): Pair<platform.Metal.MTLTextureProtocol, platform.Metal.MTLTextureProtocol> {
        val kept = mixTextures
        if (kept != null && kept.first.width == target.width && kept.first.height == target.height &&
            kept.first.pixelFormat == target.pixelFormat
        ) {
            return kept
        }
        val width = target.width.toInt()
        val height = target.height.toInt()
        val made = device.makeMixTexture(width, height, target.pixelFormat) to device.makeMixTexture(width, height, target.pixelFormat)
        mixTextures = made
        return made
    }

    /* ── The retained last picture, render-thread confined. ─────────────────────────────── */

    private var retainedPicture: MetalPicture? = null
    private var retainedMeta: RetainedFrameMeta? = null
    private val redraws = RedrawRequests(AppleHostClock::nanos)

    /** True from a clear until the next frame draws, so a redraw draws the background. */
    private var pictureCleared: Boolean = false

    /** The frame facts encode() reads, kept past the frame's close. Never closed itself. */
    private class RetainedFrameMeta(
        override val size: io.github.yuroyami.kiteplayer.VideoSize,
        override val rotationDegrees: Int,
        override val colorSpace: io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo,
        override val hdr: io.github.yuroyami.kiteplayer.spi.HdrStaticMetadata?,
        override val mirrored: Boolean,
        override val sceneMaxNits: Float?,
        override val crop: io.github.yuroyami.kiteplayer.PictureCrop?,
        override val dolbyVision: io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping?,
    ) : VideoFrame {
        override val pts: io.github.yuroyami.kiteplayer.Pts = io.github.yuroyami.kiteplayer.Pts.Zero
        override val duration: io.github.yuroyami.kiteplayer.Pts? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Opaque
        override val hardwareSurface: io.github.yuroyami.kiteplayer.spi.HwSurfaceKind? = null
        override val generation: io.github.yuroyami.kiteplayer.Generation =
            io.github.yuroyami.kiteplayer.Generation.Initial
        override fun close() = Unit
    }

    /** A hardware picture outlives its frame only through its own retain; software planes are
     *  plain arrays already owned by the resolved picture. */
    private fun retainForRedraw(frame: VideoFrame, picture: MetalPicture) {
        if (picture is MetalPicture.CorePixelBuffer) {
            platform.CoreVideo.CVPixelBufferRetain(picture.buffer.reinterpret())
        }
        releaseRetained()
        retainedPicture = picture
        retainedMeta = RetainedFrameMeta(
            frame.size, frame.rotationDegrees, frame.colorSpace, frame.hdr, frame.mirrored, frame.sceneMaxNits, frame.crop,
            frame.dolbyVision,
        )
    }

    /** True while there is a picture for a redraw to draw. Tests only. */
    internal val holdsPicture: Boolean get() = retainedPicture != null

    private fun releaseRetained() {
        (retainedPicture as? MetalPicture.CorePixelBuffer)?.let {
            platform.CoreVideo.CVPixelBufferRelease(it.buffer.reinterpret())
        }
        // Uploads copy the planes into textures as they encode, so nothing reads these arrays now.
        (retainedPicture as? MetalPicture.SoftwarePlanes)?.release()
        retainedPicture = null
        retainedMeta = null
    }

    /** drawPending's shape over the retained picture; render thread only. */
    private fun drawRetained() {
        // Nobody will ever see a picture drawn after the close began.
        if (closed.value) return
        mixOnScreen = false
        if (pictureCleared) return drawBackground()
        val picture = retainedPicture ?: return
        val meta = retainedMeta ?: return
        try {
            configureLayerFor(meta)
            val drawable = takeDrawable() ?: return
            val width = viewportWidth.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { width }.toInt().coerceAtLeast(1)
            val height = viewportHeight.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { height }.toInt().coerceAtLeast(1)
            val target = drawable.texture as platform.Metal.MTLTextureProtocol
            val extendedHeadroom = headroomFor(target)
            // A held picture is not measured again: it is drawn at the factor it was shown with.
            val factor = heldFlashFactor()
            composerFor(target).encode(
                target = target,
                frame = meta,
                picture = picture,
                overlay = overlay.value,
                viewportWidth = width,
                viewportHeight = height,
                presentDrawable = drawable,
                scaleMode = scaleMode.value,
                videoTransform = videoTransform.value,
                adjustUniforms = dimAdjustUniforms(adjustUniforms.value, factor),
                qualityUniforms = qualityUniformsFor(meta),
                toneMapped = true,
                // An untagged layer gets no colour matching, so the shader changes the primaries (#732).
                convertsStandardGamut = !tagsStandardRangeLayer,
                extendedRangeHeadroom = extendedHeadroom,
                upscaler = Anime4kNetwork.of(quality.value.animationUpscaler),
                sphere = sphereUniformsFor(meta, width, height),
            )
            shownFlashFactor.value = factor
        } catch (failure: Throwable) {
            eventFlow.tryEmit(RendererEvent.FrameFailed(failure.message ?: "Metal redraw failed"))
        }
    }

    /**
     * Gives back the retained picture and draws the background, with the cues still over it,
     * until the next frame draws. Render thread only.
     */
    private fun takeOffPicture() {
        dropUpcoming()
        mixOnScreen = false
        releaseRetained()
        pictureCleared = true
        redraws.pictureGone()
        // Taking the picture off starts the guard's history afresh.
        flashGuard?.reset()
        shownFlashFactor.value = 1f
        drawBackground()
    }

    /**
     * Clears the layer to the black the bars are drawn in and draws the cues over it, in standard
     * range because nothing on it is HDR. A failure here is not reported as the renderer failing:
     * the engine would detach a renderer that can still draw the next picture. Render thread only.
     */
    private fun drawBackground() {
        if (closed.value) return
        try {
            configureLayer(false)
            val drawable = takeDrawable() ?: return
            val width = viewportWidth.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { width }.toInt().coerceAtLeast(1)
            val height = viewportHeight.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { height }.toInt().coerceAtLeast(1)
            val target = drawable.texture as platform.Metal.MTLTextureProtocol
            composerFor(target).encodeBackground(
                target = target,
                overlay = overlay.value,
                viewportWidth = width,
                viewportHeight = height,
                presentDrawable = drawable,
                extendedRangeHeadroom = headroomFor(target),
            )
        } catch (_: Throwable) {
            // The layer keeps what it showed; the next picture draws over it.
        }
    }

    /**
     * Lets go of a frame waiting to draw, counted superseded, and has the render thread give back
     * the retained picture and draw the background with the cues over it.
     */
    override fun clearPicture() {
        if (closed.value) return
        pending.getAndSet(null)?.let { handed ->
            handed.frame.close()
            superseded.incrementAndGet()
        }
        clearWanted.value = true
        signal.trySend(Unit)
    }

    /** The shader composes Dolby Vision profile 5 from the base layer (#459). */
    override val composesDolbyVision: Boolean get() = true

    /**
     * The refresh of the display under the layer, as last read (#738). A change while frames come is
     * told with [RendererEvent.VsyncChanged] (#1431).
     */
    override fun vsyncIntervalNanos(): Long? {
        val refresh = refreshSource()
        pacedRefresh.value = refresh ?: 0L
        toldRefresh.value = refresh ?: 0L
        return refresh
    }

    /**
     * The last time the display showed one of this renderer's drawables, which is a refresh edge
     * (#738). Null while smooth motion is on: it mixes the refresh a frame change falls inside, and
     * targets put on refresh edges would leave no change inside a refresh.
     */
    override fun vsyncAnchorNanos(): Long? = lastPresentedNanos.value
        .takeIf { it > 0 && pacedRefresh.value > 0 && !quality.value.smoothMotion }

    /**
     * True where the display reports its refresh rate, which smooth motion needs (#696). A virtual
     * display with no rate gets each frame unmixed, and the engine warns.
     */
    override val blendsFrames: Boolean get() = refreshSource() != null

    /**
     * One refresh where the display reports one (#738). Without smooth motion the drawable is
     * presented at the frame's target, so the frame has to arrive before it. With smooth motion the
     * frame arrives before the refresh it changes in.
     */
    override val presentLeadNanos: Long get() = pacedRefresh.value

    override fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        scaleMode.value = mode
        requestRedraw()
    }

    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        videoTransform.value = transform
        // The old paused-picture limit is gone: the retained picture re-encodes now.
        requestRedraw()
    }

    /** The view into a 360 degree picture while one is projected, or null to draw flat (#586). */
    private val sphereLook = atomic<SphereLook?>(null)

    /** The whole sphere and a tile of it, which the shader draws a view into (#586). */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    override fun projects(kind: io.github.yuroyami.kiteplayer.ProjectionKind): Boolean =
        io.github.yuroyami.kiteplayer.spi.SphericalLens.draws(kind)

    /**
     * Draws the view into a 360 degree picture while [view] is projected, over the whole layer, as
     * the Compose canvas path does: the scale mode and the framing do not apply, because the view's
     * field of view is its zoom. A change redraws the retained picture, so a paused player turns too.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    override fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {
        val drawn = projection
            ?.takeIf { view.projected && io.github.yuroyami.kiteplayer.spi.SphericalLens.draws(it.kind) }
            ?.let { SphereLook(it, view) }
        if (sphereLook.getAndSet(drawn) != drawn) requestRedraw()
    }

    private fun sphereUniformsFor(frame: VideoFrame, width: Int, height: Int): FloatArray? =
        sphereLook.value?.let { packSphereUniforms(it, frame, width, height) }

    override fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {
        adjustUniforms.value = packAdjustUniforms(adjustments)
        requestRedraw()
    }

    /**
     * The flash guard's mode (#500). `On` guards every picture, and `FollowSystem`, the default,
     * guards while the system's Dim Flashing Lights setting is on. A paused picture re-encodes, so
     * turning the guard off undims it at once.
     */
    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        // A change of mode starts the history afresh, as taking the picture off does.
        if (flashGuardMode.getAndSet(mode) != mode) {
            guardForgets.value = true
            requestRedraw()
        }
    }

    /**
     * The render-quality passes. The target is `BGRA8Unorm`, so eight bits is what the
     * dither spreads a value across; a paused picture re-encodes so a change is visible at once.
     *
     * The animation upscaler runs ahead of the scaling pass, as on Android: the picture is drawn at
     * its own size, debanded there if asked, the network doubles it, and the scaling pass takes the
     * doubled picture to the layer with the kernel, linear light, the colour controls and the
     * dither. It runs only past the network's 1.2x rule. An HDR picture shown as HDR is scaled
     * without it, because the networks were trained on standard range.
     */
    override fun setRenderQuality(quality: io.github.yuroyami.kiteplayer.RenderQuality) {
        this.quality.value = quality
        val refresh = refreshSource() ?: 0L
        pacedRefresh.value = refresh
        refreshNanos.value = if (quality.smoothMotion) refresh else 0L
        // The old paused-picture limit is gone: the retained picture re-encodes now.
        requestRedraw()
    }

    /**
     * True when HDR shows as HDR here (#540): under `HdrPolicy.Auto`, on a display that can go
     * beyond standard range white. It is the test that puts an HDR frame on the extended-range
     * layer, so an adaptive stream's HDR version is chosen exactly where it will be shown as HDR.
     * Any thread; the answer follows the display the layer is on, read on the main thread.
     */
    override val showsHdr: Boolean
        get() {
            headroom.refresh()
            return hdrPolicy.value == io.github.yuroyami.kiteplayer.HdrPolicy.Auto &&
                headroom.potential > MIN_EXTENDED_HEADROOM
        }

    /** A paused HDR picture re-encodes at once, in the range the new policy asks for. */
    override fun setHdrPolicy(policy: io.github.yuroyami.kiteplayer.HdrPolicy) {
        hdrPolicy.value = policy
        requestRedraw()
    }

    override fun setViewport(width: Int, height: Int, scale: Float) {
        val pixelWidth = (width * scale).toInt()
        val pixelHeight = (height * scale).toInt()
        val moved = pixelWidth != viewportWidth.value || pixelHeight != viewportHeight.value
        viewportWidth.value = pixelWidth
        viewportHeight.value = pixelHeight
        // A paused picture is drawn again at the new size, or a rotation shows the old drawable
        // stretched to the new bounds until play (#735).
        if (moved) requestRedraw()
    }

    /**
     * The same two numbers the encode path already resolves: the reported viewport when a host
     * gave one, and the layer's own drawable size otherwise. Both are physical pixels, which is
     * what the engine needs to rasterise subtitles at 1:1 instead of stretching them.
     */
    override val outputSize: io.github.yuroyami.kiteplayer.VideoSize?
        get() {
            val width = viewportWidth.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { width }.toInt()
            val height = viewportHeight.value.takeIf { it > 0 }
                ?: layer.drawableSize.useContents { height }.toInt()
            if (width <= 0 || height <= 0) return null
            return io.github.yuroyami.kiteplayer.VideoSize(width, height)
        }

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        this.overlay.value = overlay
        // A paused picture shows the change too; the render worker re-encodes the
        // retained picture when no fresh frame is on its way.
        if (closed.value) return
        redraws.askWithPicture()
        signal.trySend(Unit)
    }

    private fun requestRedraw() {
        if (closed.value) return
        redraws.ask()
        signal.trySend(Unit)
    }

    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        signal.close()
        // Cancel BEFORE the join, as both CPU fallbacks already do. A worker
        // parked on a signal that was buffered before the close would otherwise wake and spend
        // the closing thread's time on one more drawable wait.
        worker.cancel()
        drainPending()
        runBlocking { workerJob.join() }
        // After the join the render thread is out; the retained picture's release cannot race
        // a redraw, which is the ownership half.
        upcoming?.let { releaseHeld(it.picture) }
        upcoming = null
        mixTextures = null
        releaseRetained()
        flashGuard = null
        // After the join no draw is in flight from this renderer, so the composer can fence the
        // GPU and give back its texture cache and native holder.
        composer.close()
        otherComposers.values.forEach { it.close() }
        otherComposers.clear()
        headroom.close()
        restoreHostSettings()
        extendedColorspace?.let { platform.CoreGraphics.CGColorSpaceRelease(it) }
        extendedColorspace = null
        taggedColorspaces.values.forEach { it?.let { space -> platform.CoreGraphics.CGColorSpaceRelease(space) } }
        taggedColorspaces.clear()
        dispatcher.close()
    }

    /**
     * Gives the layer back as this renderer found it. The layer outlives its renderers, as a view
     * keeps its own across a detach or a change of player, and the next renderer starts from what
     * it finds there: left in extended range, it kept the half-float format, and on iOS the EDR
     * flag, with no extended range asked for (#689). After the join, so no draw is in flight.
     */
    private fun restoreHostSettings() {
        if (!hostSettingsKept) return
        platform.QuartzCore.CATransaction.begin()
        platform.QuartzCore.CATransaction.setDisableActions(true)
        try {
            layer.pixelFormat = standardPixelFormat
            layer.colorspace = standardColorspace
            setExtendedRangeContent(layer, false)
        } finally {
            platform.QuartzCore.CATransaction.commit()
        }
        layerExtended.value = false
        standardColorspace?.let { platform.CoreGraphics.CGColorSpaceRelease(it) }
        standardColorspace = null
        hostSettingsKept = false
    }

    private fun drainPending() {
        val handed = pending.getAndSet(null)
        if (handed != null) {
            handed.frame.close()
            failed.incrementAndGet()
        }
    }
}

/** The layer formats that hold the encoded values this renderer writes. */
private val DRAWN_FORMATS: Set<ULong> = setOf(
    platform.Metal.MTLPixelFormatBGRA8Unorm,
    platform.Metal.MTLPixelFormatBGR10A2Unorm,
    platform.Metal.MTLPixelFormatRGB10A2Unorm,
    platform.Metal.MTLPixelFormatRGBA16Float,
)

/** How often the headroom is read while an HDR picture is held and nothing else draws (#1433). */
private const val HELD_HEADROOM_NANOS = 250_000_000L

/** Below this headroom a display shows nothing beyond standard range worth a half-float layer. */
internal const val MIN_EXTENDED_HEADROOM = 1.05f

/**
 * A drawable's presented time as [AppleHostClock] nanoseconds, or null when the drawable was never
 * shown. Metal reports the time in seconds of the same host clock that `CACurrentMediaTime` reads,
 * and zero for a drawable that the display dropped.
 */
internal fun presentedNanos(seconds: Double): Long? =
    if (seconds > 0.0 && seconds.isFinite()) (seconds * 1e9).toLong() else null

/**
 * The engine-clock time to ask a drawable for a frame aimed at [targetNanos] to show at, with
 * [nowNanos] the time now and [refreshNanos] the display's refresh, or 0 where unknown (#738).
 *
 * Core Animation shows a drawable at the first refresh at or after the time asked. The time asked
 * is half a refresh before the target, so a target on a refresh edge shows at that edge even when
 * the measured edge is a little late, and a target off the edges shows at the nearest edge.
 * Null means at once: the time asked has passed, or no refresh is known. A time more than one lead
 * and half a refresh ahead is clamped to that, because a layer holds only three drawables.
 */
internal fun presentTimeFor(targetNanos: Long, nowNanos: Long, refreshNanos: Long): Long? {
    if (refreshNanos <= 0) return null
    val asked = targetNanos - refreshNanos / 2
    if (asked <= nowNanos) return null
    return minOf(asked, nowNanos + refreshNanos + refreshNanos / 2)
}

/**
 * The `CACurrentMediaTime` seconds of [engineNanos], a time on [AppleHostClock] (#738). The offset
 * between the two clocks is measured on each call, between two readings of the host clock, and not
 * assumed to be zero.
 */
internal fun mediaTimeSeconds(engineNanos: Long): Double = (engineNanos + mediaTimeOffsetNanos()) / 1e9

/** `CACurrentMediaTime` less [AppleHostClock], in nanoseconds, read between two host clock readings. */
internal fun mediaTimeOffsetNanos(): Long {
    val before = AppleHostClock.nanos()
    val media = platform.QuartzCore.CACurrentMediaTime()
    val after = AppleHostClock.nanos()
    return (media * 1e9).toLong() - (before + (after - before) / 2)
}
