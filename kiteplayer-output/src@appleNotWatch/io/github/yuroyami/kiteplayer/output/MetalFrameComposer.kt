@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.toneMapPeakNits
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreVideo.CVMetalTextureCacheCreate
import platform.CoreVideo.CVMetalTextureCacheCreateTextureFromImage
import platform.CoreVideo.CVMetalTextureCacheFlush
import platform.CoreVideo.CVMetalTextureCacheRef
import platform.CoreVideo.CVMetalTextureCacheRefVar
import platform.CoreVideo.CVMetalTextureGetTexture
import platform.CoreVideo.CVMetalTextureRefVar
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetHeightOfPlane
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetPlaneCount
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferGetWidthOfPlane
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess
import platform.CoreFoundation.CFRelease
import platform.Metal.MTLCommandBufferProtocol
import platform.Metal.MTLCommandBufferStatusCompleted
import platform.Metal.MTLCommandBufferStatusError
import platform.Metal.MTLCommandQueueProtocol
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLLoadActionClear
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLPixelFormatR16Unorm
import platform.Metal.MTLPixelFormatR8Unorm
import platform.Metal.MTLPixelFormatRG16Unorm
import platform.Metal.MTLPixelFormatRG8Unorm
import platform.Metal.MTLPixelFormatRGBA8Unorm
import platform.Metal.MTLPrimitiveTypeTriangleStrip
import platform.Metal.MTLRenderPassDescriptor
import platform.Metal.MTLStoreActionStore
import platform.Metal.MTLTextureProtocol

/**
 * Everything between a resolved picture and a finished render target: pipeline states,
 * plane texture reuse, the CVMetalTextureCache for zero-copy hardware frames, and one encode
 * routine that draws the letterboxed picture and the overlay quads above it.
 *
 * This class touches NO layer and NO thread: the renderer owns those, and the colour instrument
 * drives this class offscreen on the macOS host, renders into a plain texture and reads the
 * pixels back. That split is the same testability law CanvasTarget gave the Android renderer.
 */
internal class MetalFrameComposer(
    internal val device: MTLDeviceProtocol,
    /** The render target's pixel format: BGRA for a CAMetalLayer, RGBA for an offscreen read. */
    private val targetFormat: ULong = MTLPixelFormatBGRA8Unorm,
    /** Tests can hold real GPU work before its first pass or refuse command allocation. */
    private val makeCommands: (MTLCommandQueueProtocol) -> MTLCommandBufferProtocol? = { it.commandBuffer() },
) {
    // Shared per device and target format. Compiling the library and both pipelines
    // per composer made every renderer pay for the same immutable, device-owned objects again.
    private val pipelines = MetalPipelines.of(device, targetFormat)
    private val picturePipeline = pipelines.picture
    private val overlayPipeline = pipelines.overlay

    /** The picture as light, at its own size, between the two linear-light passes. Reused. */
    private var lightTexture: MTLTextureProtocol? = null

    /** The animation upscaler's textures while a picture needs them. Reused, and let go when none does. */
    private var upscale: AnimationUpscaleMetal? = null

    /** Networks this device refused once. They are not tried again. */
    private val refusedUpscalers = mutableSetOf<Anime4kNetwork>()

    internal val queue: MTLCommandQueueProtocol =
        checkNotNull(device.newCommandQueue()) { "Metal refused a command queue" }

    /**
     * Oldest use first. The bound includes every format and size: changing geometry must not
     * allocate a fresh pool while the GPU still reads the old one. Only the owner thread
     * mutates these slots; each slot's exact command buffer fences its next CPU upload.
     */
    private val planeSets = mutableListOf<SoftwarePlaneSet>()

    /** Submitted buffers whose completion handlers have not yet been fenced by this owner. */
    private val submittedCommands = ArrayDeque<MTLCommandBufferProtocol>()

    private var closed = false

    /** The retained source storage, including obsolete geometry still in flight. */
    internal val softwarePlaneSetCount: Int get() = planeSets.size

    /** The zero-copy wrap cache for VideoToolbox frames, retained. Created on first hardware frame. */
    private var textureCache: CVMetalTextureCacheRef? = null

    /** The texture caches this composer holds: 1 after the first hardware frame, 0 once closed. */
    internal val heldTextureCaches: Int get() = if (textureCache == null) 0 else 1

    /** The CoreVideo texture wrappers handed to a command and not yet released by its completion. */
    private val heldWrappers = atomic(0)
    internal val heldTextureWrappers: Int get() = heldWrappers.value

    /** Overlay textures keyed by the overlay's contentHash; rebuilt only when the hash moves. */
    private var overlayTextures: List<Pair<FloatArray, MTLTextureProtocol>> = emptyList()
    private var overlayKey: Long = Long.MIN_VALUE
    private var overlayViewport: Pair<Int, Int> = 0 to 0

    /**
     * Renders [picture] letterboxed into [target] and [overlay] above it.
     *
     * @return the command buffer, already committed. The caller decides whether to wait (tests)
     *         or to let a drawable present it (the renderer).
     */
    fun encode(
        target: MTLTextureProtocol,
        frame: VideoFrame,
        picture: MetalPicture,
        overlay: SubtitleOverlay?,
        viewportWidth: Int,
        viewportHeight: Int,
        presentDrawable: platform.QuartzCore.CAMetalDrawableProtocol? = null,
        /** The host time in seconds to show `presentDrawable` at, as `CACurrentMediaTime` reads, or null for at once. */
        presentAtSeconds: Double? = null,
        /**
         * Overrides the letterbox-and-rotation quad. The offscreen frame reader passes the
         * identity quad to get the STORED picture back raw; a renderer leaves this null.
         */
        quadOverride: FloatArray? = null,
        /** How the picture occupies the target when no [quadOverride] is given. */
        scaleMode: io.github.yuroyami.kiteplayer.VideoScale = io.github.yuroyami.kiteplayer.VideoScale.Fit,
        /** The framing controls, folded into the quad when no [quadOverride] is given. */
        videoTransform: io.github.yuroyami.kiteplayer.VideoTransform = io.github.yuroyami.kiteplayer.VideoTransform.Identity,
        /**
         * The picture controls as [packAdjustUniforms] packs them. The default is DISABLED, so
         * the offscreen reader and the instrument keep reading the stored picture untouched.
         */
        adjustUniforms: FloatArray = DISABLED_ADJUST_UNIFORMS,
        /**
         * True applies the HDR-to-SDR law when the frame declares a PQ or HLG transfer. False
         * (the default) keeps the stored picture raw, which is what the offscreen reader and
         * the colour instrument compare against the CPU converter. SDR frames are bit-exact
         * either way: the packed mode is 0 and the shader skips the whole block.
         */
        toneMapped: Boolean = false,
        /**
         * True, with [toneMapped], also converts standard range BT.2020 primaries to BT.709 (#732).
         * The Metal renderer sets it where its layer gets no colour matching, which is iOS.
         */
        convertsStandardGamut: Boolean = false,
        /**
         * The render-quality passes as [packQualityUniforms] packs them. The default is DISABLED,
         * so the offscreen reader and the colour instrument keep comparing an untouched picture.
         */
        qualityUniforms: FloatArray = DISABLED_QUALITY_UNIFORMS,
        /**
         * Set for an extended-range target, a half-float texture whose texels hold linear light
         * with 1.0 at reference white. HDR then rolls off at this many times reference white, the
         * display's headroom, rather than at reference white itself. Null draws standard range.
         */
        extendedRangeHeadroom: Float? = null,
        /**
         * Set by a renderer with the flash guard on (#500): the same commands also draw the whole
         * stored picture into this small `BGRA8Unorm` texture, tone mapped to standard range when
         * [toneMapped], with no picture controls and no quality pass. Null draws nothing extra.
         */
        measureTarget: MTLTextureProtocol? = null,
        /**
         * The animation upscaler's network (#421), or null for none, which draws exactly as before.
         * It runs only where the picture is drawn past [Anime4kNetwork.runsAt]: the picture is drawn
         * at its own size, the network doubles it, and the passes below take the doubled picture.
         */
        upscaler: Anime4kNetwork? = null,
        /**
         * The view into a 360 degree picture as [packSphereUniforms] packs it (#586), or null to draw
         * the picture flat. The view covers the whole target, so the quad, the scale mode and the
         * framing do not apply, and neither do linear-light scaling and the animation upscaler.
         */
        sphere: FloatArray? = null,
        /**
         * Set to keep a PQ or HLG picture's own signal (#733), for a target that is tagged with the
         * picture's transfer and primaries: no tone map, the picture dimmed in light by this
         * factor, and the overlay written at the HDR reference white. Ignored for any other picture.
         */
        hdrSignalDim: Float? = null,
    ): MTLCommandBufferProtocol {
        check(!closed) { "the Metal frame composer is closed" }
        retireCompletedCommands()
        // Refuse before acquiring inputs: no software slot or CoreVideo wrapper belongs to a
        // command buffer the queue could not create.
        val commands = checkNotNull(makeCommands(queue)) { "Metal refused a command buffer" }
        pictureColor = frame.colorSpace
        val dstPeak = SDR_WHITE_NITS * (extendedRangeHeadroom?.coerceAtLeast(1f) ?: 1f)
        val hdrSignal = hdrSignalDim?.let { packHdrSignalUniforms(frame.colorSpace, it) }
        val toneUniforms = if (hdrSignal != null) {
            hdrSignal
        } else if (toneMapped) {
            packToneUniforms(frame.colorSpace, dstPeak, frame.toneMapPeakNits, convertsStandardGamut)
        } else {
            DISABLED_TONE_UNIFORMS
        }
        val qualityUniforms = if (extendedRangeHeadroom == null && sphere == null) {
            qualityUniforms
        } else {
            qualityUniforms.copyOf().also {
                var flags = it[0].toRawBits()
                if (extendedRangeHeadroom != null) flags = flags or EXTENDED_RANGE_FLAG
                // The view reads the picture at each pixel's own point, so there is no picture-sized pass.
                if (sphere != null) flags = flags and LINEAR_LIGHT_FLAG.inv()
                it[0] = Float.fromBits(flags)
            }
        }
        val inputs = when (picture) {
            is MetalPicture.SoftwarePlanes -> softwareInputs(picture)
            is MetalPicture.CorePixelBuffer -> hardwareInputs(picture, frame)
        }
        inputs.dolbyVision = dolbyVisionUniforms(frame, picture)
        // The reader takes the stored picture as it is, hidden rows and all.
        if (quadOverride == null) inputs.visible = packVisible(frame)

        // Until the completed handler owns it, this function owns the wrapped textures' release:
        // a throw anywhere between wrapping and commit (an encoder refusal, a bad overlay bitmap)
        // must not orphan CVMetalTextureRefs the GPU will never read.
        var releaseHandedOff = false
        try {
            val quad = quadOverride
                ?: if (sphere != null) FULL_TARGET_QUAD else quadUniformsFor(frame, viewportWidth, viewportHeight, scaleMode, videoTransform)
            if (measureTarget != null) {
                // The guard counts standard range light, whatever the target's own range is.
                val measureTone = when {
                    extendedRangeHeadroom == null -> toneUniforms
                    toneMapped -> packToneUniforms(frame.colorSpace, SDR_WHITE_NITS, frame.toneMapPeakNits, convertsStandardGamut)
                    else -> DISABLED_TONE_UNIFORMS
                }
                encodeMeasurePass(commands, inputs, measureTone, measureTarget)
            }
            // With the animation upscaler, everything below draws the doubled picture, which is
            // already RGB, in place of the planes.
            val doubled = upscaler?.takeIf { sphere == null }?.let { encodeUpscale(commands, it, inputs, quad, target, toneUniforms, qualityUniforms) }
            val drawn = doubled?.first ?: inputs
            val drawnTone = if (doubled == null) toneUniforms else DISABLED_TONE_UNIFORMS
            val drawnQuality = doubled?.second ?: qualityUniforms
            val flags = drawnQuality[0].toRawBits()
            // Linear light: first the picture as light, at its own size, into a half-float
            // texture, and then that texture scaled onto the target by the second pass.
            // Under half the picture's size the sampler would skip texels, and fine lines would come
            // and go in a pan. The light then goes in at half size, which averages each four texels
            // exactly, and the second pass reads from its smaller levels (#1441).
            val plane = drawn.textures.first()
            val small = quadOverride == null && sphere == null && texelsPerPixel(
                quad, plane.width.toInt(), plane.height.toInt(), target.width.toInt(), target.height.toInt(),
            ) > 2f
            val light = if (small || (flags and LINEAR_LIGHT_FLAG) != 0) {
                encodeLightPass(commands, drawn, drawnTone, adjustUniforms, drawnQuality, flags or LINEAR_LIGHT_FLAG, small)
            } else {
                null
            }

            val pass = MTLRenderPassDescriptor()
            val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
            attachment.texture = target
            attachment.loadAction = MTLLoadActionClear
            attachment.storeAction = MTLStoreActionStore
            val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
                "Metal refused a render encoder"
            }
            try {
                quad.usePinned { pinned ->
                    encoder.setVertexBytes(pinned.addressOf(0), (quad.size * 4).toULong(), atIndex = 0u)
                }
                if (light != null) {
                    encoder.setRenderPipelineState(pipelines.lightScale)
                    // The kernel enlarges, and at a small size it would skip texels as well.
                    val scaling = if (small) drawnQuality.copyOf().also { it[0] = Float.fromBits(flags and KERNEL_FLAG.inv()) } else drawnQuality
                    scaling.usePinned { pinned ->
                        encoder.setFragmentBytes(pinned.addressOf(0), (scaling.size * 4).toULong(), atIndex = 3u)
                    }
                    bindVisible(encoder, drawn.visible)
                    encoder.setFragmentTexture(light, atIndex = 0u)
                } else {
                    encoder.setRenderPipelineState(picturePipeline)
                    bindPicture(encoder, drawn, drawnTone, adjustUniforms, drawnQuality, sphere ?: DISABLED_SPHERE_UNIFORMS)
                }
                encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)

                drawOverlay(encoder, overlay, viewportWidth, viewportHeight, extendedRangeHeadroom, hdrSignal?.get(0)?.toRawBits())
            } finally {
                encoder.endEncoding()
            }
            if (presentDrawable != null) {
                if (presentAtSeconds != null) commands.presentDrawable(presentDrawable, atTime = presentAtSeconds)
                else commands.presentDrawable(presentDrawable)
            }
            // The wrapped CVMetalTextures must outlive the GPU's read of them: releasing on commit
            // was a use-after-free the first offscreen run crashed on. The completed handler is the
            // moment the GPU is provably done.
            // Capture only the release action. Capturing inputs would also retain the software
            // slot, which keeps this buffer as its fence and would form a native/managed cycle.
            val releaseInputs = inputs.release
            commands.addCompletedHandler { releaseInputs() }
            commands.commit()
            releaseHandedOff = true
            inputs.softwareSet?.commands = commands
            submittedCommands.addLast(commands)
        } finally {
            if (!releaseHandedOff) inputs.release()
        }
        return commands
    }

    /**
     * Draws only the flash guard's copy of [picture] into [measureTarget], tone mapped to standard
     * range, for a renderer that shows the picture itself without drawing it (#562).
     *
     * @return the command buffer, already committed.
     */
    fun encodeMeasure(frame: VideoFrame, picture: MetalPicture, measureTarget: MTLTextureProtocol): MTLCommandBufferProtocol {
        check(!closed) { "the Metal frame composer is closed" }
        retireCompletedCommands()
        val commands = checkNotNull(makeCommands(queue)) { "Metal refused a command buffer" }
        pictureColor = frame.colorSpace
        val toneUniforms = packToneUniforms(frame.colorSpace, SDR_WHITE_NITS, frame.toneMapPeakNits)
        val inputs = when (picture) {
            is MetalPicture.SoftwarePlanes -> softwareInputs(picture)
            is MetalPicture.CorePixelBuffer -> hardwareInputs(picture, frame)
        }
        inputs.dolbyVision = dolbyVisionUniforms(frame, picture)
        var releaseHandedOff = false
        try {
            encodeMeasurePass(commands, inputs, toneUniforms, measureTarget)
            // As in [encode]: the wrapped textures must outlive the GPU's read of them.
            val releaseInputs = inputs.release
            commands.addCompletedHandler { releaseInputs() }
            commands.commit()
            releaseHandedOff = true
            inputs.softwareSet?.commands = commands
            submittedCommands.addLast(commands)
        } finally {
            if (!releaseHandedOff) inputs.release()
        }
        return commands
    }

    /**
     * Clears [target] to the black the bars are drawn in and draws [overlay] over it, with no
     * picture: what a renderer shows while no picture plays. The arguments mean what they mean
     * to [encode].
     *
     * @return the command buffer, already committed.
     */
    fun encodeBackground(
        target: MTLTextureProtocol,
        overlay: SubtitleOverlay?,
        viewportWidth: Int,
        viewportHeight: Int,
        presentDrawable: platform.QuartzCore.CAMetalDrawableProtocol? = null,
        extendedRangeHeadroom: Float? = null,
    ): MTLCommandBufferProtocol {
        check(!closed) { "the Metal frame composer is closed" }
        retireCompletedCommands()
        val commands = checkNotNull(makeCommands(queue)) { "Metal refused a command buffer" }
        val pass = MTLRenderPassDescriptor()
        val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
        attachment.texture = target
        attachment.loadAction = MTLLoadActionClear
        attachment.storeAction = MTLStoreActionStore
        val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
            "Metal refused a render encoder"
        }
        try {
            drawOverlay(encoder, overlay, viewportWidth, viewportHeight, extendedRangeHeadroom)
        } finally {
            encoder.endEncoding()
        }
        if (presentDrawable != null) commands.presentDrawable(presentDrawable)
        commands.commit()
        submittedCommands.addLast(commands)
        return commands
    }

    /**
     * Mixes two finished pictures into [target] for smooth motion (#696), and draws [overlay] above
     * the mix. [shown] and [next] are pictures that [encode] drew with no overlay into textures of
     * [target]'s size and format. The mix is `shown * (1 - nextWeight) + next * nextWeight`, in
     * linear light.
     *
     * @return the command buffer, already committed.
     */
    fun encodeMix(
        target: MTLTextureProtocol,
        shown: MTLTextureProtocol,
        next: MTLTextureProtocol,
        nextWeight: Float,
        overlay: SubtitleOverlay?,
        viewportWidth: Int,
        viewportHeight: Int,
        presentDrawable: platform.QuartzCore.CAMetalDrawableProtocol? = null,
        extendedRangeHeadroom: Float? = null,
    ): MTLCommandBufferProtocol {
        check(!closed) { "the Metal frame composer is closed" }
        retireCompletedCommands()
        val commands = checkNotNull(makeCommands(queue)) { "Metal refused a command buffer" }
        val pass = MTLRenderPassDescriptor()
        val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
        attachment.texture = target
        attachment.loadAction = MTLLoadActionClear
        attachment.storeAction = MTLStoreActionStore
        val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
            "Metal refused a render encoder"
        }
        try {
            encoder.setRenderPipelineState(pipelines.mix)
            FULL_TARGET_QUAD.usePinned { pinned ->
                encoder.setVertexBytes(pinned.addressOf(0), (FULL_TARGET_QUAD.size * 4).toULong(), atIndex = 0u)
            }
            val blend = floatArrayOf(nextWeight.coerceIn(0f, 1f), if (extendedRangeHeadroom != null) 1f else 0f, 0f, 0f)
            blend.usePinned { pinned ->
                encoder.setFragmentBytes(pinned.addressOf(0), (blend.size * 4).toULong(), atIndex = 4u)
            }
            encoder.setFragmentTexture(shown, atIndex = 0u)
            encoder.setFragmentTexture(next, atIndex = 1u)
            encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)
            drawOverlay(encoder, overlay, viewportWidth, viewportHeight, extendedRangeHeadroom)
        } finally {
            encoder.endEncoding()
        }
        if (presentDrawable != null) commands.presentDrawable(presentDrawable)
        commands.commit()
        submittedCommands.addLast(commands)
        return commands
    }

    /** Draws [overlay]'s quads into the pass [encoder] belongs to, above whatever it drew before. */
    private fun drawOverlay(
        encoder: platform.Metal.MTLRenderCommandEncoderProtocol,
        overlay: SubtitleOverlay?,
        viewportWidth: Int,
        viewportHeight: Int,
        extendedRangeHeadroom: Float?,
        /** The tone mode of a picture that keeps its HDR signal, 4 for PQ and 5 for HLG, or null. */
        hdrSignalMode: Int? = null,
    ) {
        if (overlay == null || overlay.images.isEmpty()) return
        refreshOverlayTextures(overlay, viewportWidth, viewportHeight)
        when {
            hdrSignalMode != null -> {
                encoder.setRenderPipelineState(pipelines.overlayHdr)
                intArrayOf(hdrSignalMode).usePinned { pinned ->
                    encoder.setFragmentBytes(pinned.addressOf(0), 4uL, atIndex = 0u)
                }
            }
            extendedRangeHeadroom == null -> encoder.setRenderPipelineState(overlayPipeline)
            else -> encoder.setRenderPipelineState(pipelines.overlayLinear)
        }
        overlayTextures.forEach { (quadUniforms, texture) ->
            quadUniforms.usePinned { pinned ->
                encoder.setVertexBytes(pinned.addressOf(0), (quadUniforms.size * 4).toULong(), atIndex = 0u)
            }
            encoder.setFragmentTexture(texture, atIndex = 0u)
            encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)
        }
    }

    private fun bindVisible(encoder: platform.Metal.MTLRenderCommandEncoderProtocol, visible: FloatArray) {
        visible.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (visible.size * 4).toULong(), atIndex = 6u)
        }
    }

    /** Binds the picture's planes and the six uniform blocks that [picturePipeline] reads. */
    private fun bindPicture(
        encoder: platform.Metal.MTLRenderCommandEncoderProtocol,
        inputs: PictureInputs,
        toneUniforms: FloatArray,
        adjustUniforms: FloatArray,
        qualityUniforms: FloatArray,
        sphereUniforms: FloatArray = DISABLED_SPHERE_UNIFORMS,
    ) {
        sphereUniforms.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (sphereUniforms.size * 4).toULong(), atIndex = 4u)
        }
        bindVisible(encoder, inputs.visible)
        val colors = inputs.uniforms
        colors.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (colors.size * 4).toULong(), atIndex = 0u)
        }
        val dolbyVision = inputs.dolbyVision
        dolbyVision.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (dolbyVision.size * 4).toULong(), atIndex = 5u)
        }
        // Always bound, disabled or not: an unbound constant buffer is undefined
        // behaviour on some GPUs, and the disabled flag costs the shader one compare.
        adjustUniforms.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (adjustUniforms.size * 4).toULong(), atIndex = 1u)
        }
        qualityUniforms.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (qualityUniforms.size * 4).toULong(), atIndex = 3u)
        }
        toneUniforms.usePinned { pinned ->
            encoder.setFragmentBytes(pinned.addressOf(0), (toneUniforms.size * 4).toULong(), atIndex = 2u)
        }
        inputs.textures.forEachIndexed { index, texture ->
            encoder.setFragmentTexture(texture, atIndex = index.toULong())
        }
        // Unused plane slots still need a bound texture on some GPUs; bind the first again.
        for (index in inputs.textures.size until 3) {
            encoder.setFragmentTexture(inputs.textures.first(), atIndex = index.toULong())
        }
    }

    /**
     * The first linear-light pass: the whole picture, upright as stored, at the size of its first
     * plane, converted as usual and written as light into [lightTexture]. The dither and the kernel
     * wait for the second pass, so their bits are cleared here. With [halved] it is half that size,
     * with every smaller level under it. Returns the texture.
     */
    private fun encodeLightPass(
        commands: MTLCommandBufferProtocol,
        inputs: PictureInputs,
        toneUniforms: FloatArray,
        adjustUniforms: FloatArray,
        qualityUniforms: FloatArray,
        flags: Int,
        halved: Boolean,
    ): MTLTextureProtocol {
        val plane = inputs.textures.first()
        val width = if (halved) (plane.width.toInt() + 1) / 2 else plane.width.toInt()
        val height = if (halved) (plane.height.toInt() + 1) / 2 else plane.height.toInt()
        val texture = lightTexture?.takeIf {
            it.width.toInt() == width && it.height.toInt() == height && (it.mipmapLevelCount > 1uL) == (halved && maxOf(width, height) > 1)
        } ?: device.makeLightTexture(width, height, levels = halved).also { lightTexture = it }
        val pass = MTLRenderPassDescriptor()
        val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
        attachment.texture = texture
        // The quad covers every texel, so nothing needs loading.
        attachment.loadAction = platform.Metal.MTLLoadActionDontCare
        attachment.storeAction = MTLStoreActionStore
        val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
            "Metal refused a render encoder for the light pass"
        }
        try {
            encoder.setRenderPipelineState(pipelines.lightPicture)
            WHOLE_PICTURE_QUAD.usePinned { pinned ->
                encoder.setVertexBytes(pinned.addressOf(0), (WHOLE_PICTURE_QUAD.size * 4).toULong(), atIndex = 0u)
            }
            val firstPass = qualityUniforms.copyOf()
            firstPass[0] = Float.fromBits(flags and (DITHER_FLAG or KERNEL_FLAG).inv())
            bindPicture(encoder, inputs, toneUniforms, adjustUniforms, firstPass)
            encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)
        } finally {
            encoder.endEncoding()
        }
        if (texture.mipmapLevelCount > 1uL) {
            val levels = checkNotNull(commands.blitCommandEncoder()) { "Metal refused a blit encoder for the smaller levels" }
            levels.generateMipmapsForTexture(texture)
            levels.endEncoding()
        }
        return texture
    }

    /**
     * The animation upscaler's passes: the whole stored picture at the size of its first plane into
     * the network's source, converted and tone mapped as usual and debanded if asked, and then the
     * network. The colour controls, the kernel, linear light and the dither wait for the passes that
     * draw the doubled picture.
     *
     * Returns the doubled picture as a packed RGB input and the quality block to draw it with, or
     * null when this picture is drawn without the network.
     */
    private fun encodeUpscale(
        commands: MTLCommandBufferProtocol,
        network: Anime4kNetwork,
        inputs: PictureInputs,
        quad: FloatArray,
        target: MTLTextureProtocol,
        toneUniforms: FloatArray,
        qualityUniforms: FloatArray,
    ): Pair<PictureInputs, FloatArray>? {
        val plane = inputs.textures.first()
        val width = plane.width.toInt()
        val height = plane.height.toInt()
        val flags = qualityUniforms[0].toRawBits()
        // An HDR picture on an extended-range target is light past standard white. The networks
        // were trained on standard range code values, so that picture is scaled without them.
        val hdrLight = (flags and EXTENDED_RANGE_FLAG) != 0 && toneUniforms[0].toRawBits() != 0
        val runs = network !in refusedUpscalers && !hdrLight &&
            upscaleRunsAt(quad, width, height, target.width.toInt(), target.height.toInt())
        if (!runs) {
            upscale = null
            return null
        }
        val passes = try {
            upscale?.takeIf { it.pipelines.network === network && it.width == width && it.height == height }
                ?: AnimationUpscaleMetal(device, pipelines.upscale(network), width, height).also { upscale = it }
        } catch (failure: Exception) {
            refusedUpscalers += network
            upscale = null
            KiteLog.log("KiteMetal", "the animation upscaler's ${network.name} is off on this GPU: ${failure.message}")
            return null
        }
        val pass = MTLRenderPassDescriptor()
        val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
        attachment.texture = passes.source
        attachment.loadAction = platform.Metal.MTLLoadActionDontCare
        attachment.storeAction = MTLStoreActionStore
        val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
            "Metal refused a render encoder for the animation upscaler's source"
        }
        try {
            encoder.setRenderPipelineState(pipelines.lightPicture)
            WHOLE_PICTURE_QUAD.usePinned { pinned ->
                encoder.setVertexBytes(pinned.addressOf(0), (WHOLE_PICTURE_QUAD.size * 4).toULong(), atIndex = 0u)
            }
            val sourcePass = qualityUniforms.copyOf()
            sourcePass[0] = Float.fromBits(flags and DEBAND_FLAG)
            bindPicture(encoder, inputs, toneUniforms, DISABLED_ADJUST_UNIFORMS, sourcePass)
            encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)
        } finally {
            encoder.endEncoding()
        }
        passes.encode(commands)
        // Debanding ran on the source, so the kernel is free to run on the doubled picture, whose
        // texel is what it steps by.
        val doubledPass = qualityUniforms.copyOf()
        doubledPass[0] = Float.fromBits(flags and DEBAND_FLAG.inv())
        doubledPass[6] = 1f / (width * 2)
        doubledPass[7] = 1f / (height * 2)
        return PictureInputs(listOf(passes.output), DOUBLED_PICTURE_UNIFORMS).also { it.visible = inputs.visible } to doubledPass
    }

    /** Draws the whole stored picture, upright as stored and unadjusted, over all of [target]. */
    private fun encodeMeasurePass(
        commands: MTLCommandBufferProtocol,
        inputs: PictureInputs,
        toneUniforms: FloatArray,
        target: MTLTextureProtocol,
    ) {
        val pass = MTLRenderPassDescriptor()
        val attachment = pass.colorAttachments.objectAtIndexedSubscript(0u)
        attachment.texture = target
        attachment.loadAction = platform.Metal.MTLLoadActionDontCare
        attachment.storeAction = MTLStoreActionStore
        val encoder = checkNotNull(commands.renderCommandEncoderWithDescriptor(pass)) {
            "Metal refused a render encoder for the flash guard's pass"
        }
        try {
            encoder.setRenderPipelineState(pipelines.measure)
            WHOLE_PICTURE_QUAD.usePinned { pinned ->
                encoder.setVertexBytes(pinned.addressOf(0), (WHOLE_PICTURE_QUAD.size * 4).toULong(), atIndex = 0u)
            }
            bindPicture(encoder, inputs, toneUniforms, DISABLED_ADJUST_UNIFORMS, DISABLED_QUALITY_UNIFORMS)
            encoder.drawPrimitives(MTLPrimitiveTypeTriangleStrip, vertexStart = 0u, vertexCount = 4u)
        } finally {
            encoder.endEncoding()
        }
    }

    /**
     * Releases what the composer owns natively: the retained CVMetalTextureCache. Waiting on each
     * submitted buffer fences both its GPU reads and its own completed handlers before dropping
     * source storage. Idempotent; a closed composer refuses new work.
     */
    fun close() {
        if (closed) return
        closed = true
        submittedCommands.forEach { it.waitUntilCompleted() }
        submittedCommands.clear()
        planeSets.forEach { it.commands = null }
        planeSets.clear()
        overlayTextures = emptyList()
        lightTexture = null
        upscale = null
        textureCache?.let { cache ->
            CVMetalTextureCacheFlush(cache, 0uL)
            CFRelease(cache)
        }
        textureCache = null
    }

    /** Only completed GPU work is retired here; CPU/GPU overlap is never stopped by this sweep. */
    private fun retireCompletedCommands() {
        while (submittedCommands.firstOrNull()?.hasFinished() == true) {
            // A terminal status proves the GPU stopped. This additional fence proves the buffer's
            // CPU handlers finished too, including the release of its CoreVideo wrappers.
            submittedCommands.removeFirst().waitUntilCompleted()
        }
    }

    private class SoftwarePlaneKey(
        val format: io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat,
        val width: Int,
        val height: Int,
    ) {
        fun matches(picture: MetalPicture.SoftwarePlanes): Boolean =
            format == picture.format && width == picture.width && height == picture.height
    }

    private class SoftwarePlaneSet(
        var key: SoftwarePlaneKey,
        var textures: List<MTLTextureProtocol>,
        var commands: MTLCommandBufferProtocol? = null,
    ) {
        val available: Boolean get() = commands?.hasFinished() != false
    }

    private class PictureInputs(
        val textures: List<MTLTextureProtocol>,
        val uniforms: FloatArray,
        val release: () -> Unit = {},
        val softwareSet: SoftwarePlaneSet? = null,
    ) {
        /** The shader's buffer 5: an uncomposed Dolby Vision frame's reshaping, or the disabled block (#459). */
        var dolbyVision: FloatArray = DISABLED_DOLBY_VISION

        /** The shader's buffer 6: the part of the picture that its crop leaves (#1440). */
        var visible: FloatArray = WHOLE_PICTURE_VISIBLE
    }

    /** The last reshaping packed, so a run of frames under one RPU packs it once (#459). */
    private var packedReshaping: io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping? = null
    private var packedFormat: io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat? = null
    private var packedDolbyVision: FloatArray = DISABLED_DOLBY_VISION

    /** Read from the planes, because a retained frame redrawn under a pause reports no format of its own. */
    private fun dolbyVisionUniforms(frame: VideoFrame, picture: MetalPicture): FloatArray {
        val reshaping = frame.dolbyVision ?: return DISABLED_DOLBY_VISION
        val format = (picture as? MetalPicture.SoftwarePlanes)?.format ?: return DISABLED_DOLBY_VISION
        if (reshaping != packedReshaping || format != packedFormat) {
            packedDolbyVision = packDolbyVision(reshaping, format) ?: DISABLED_DOLBY_VISION
            packedReshaping = reshaping
            packedFormat = format
        }
        return packedDolbyVision
    }

    private fun softwareInputs(picture: MetalPicture.SoftwarePlanes): PictureInputs {
        val recipe = requireNotNull(planeRecipeFor(picture.format)) {
            "the Metal renderer cannot draw ${picture.format}"
        }
        require(picture.planes.size >= recipe.formats.size) {
            "${picture.format} needs ${recipe.formats.size} planes, got ${picture.planes.size}"
        }
        // An idle matching set avoids allocation; otherwise recycle an idle set before growing.
        // Once all three are busy, only the oldest exact buffer can make its storage writable.
        var set = planeSets.firstOrNull { it.available && it.key.matches(picture) }
            ?: planeSets.firstOrNull { it.available }
        if (set == null && planeSets.size == MAX_SOFTWARE_PLANE_SETS) set = planeSets.first()
        set?.commands?.waitUntilCompleted()
        set?.commands = null
        if (set == null || !set.key.matches(picture)) {
            val textures = recipe.formats.mapIndexed { index, format ->
                // Chroma planes are ceil-divided, matching how decoders size them: a 1279x719
                // 4:2:0 picture carries 640x360 chroma, and a floor shift would drop the last
                // column and row of every odd-sized frame.
                val width = if (index == 0) picture.width
                    else (picture.width + (1 shl recipe.chromaShiftX) - 1) shr recipe.chromaShiftX
                val height = if (index == 0) picture.height
                    else (picture.height + (1 shl recipe.chromaShiftY) - 1) shr recipe.chromaShiftY
                device.makePlaneTexture(format, width.coerceAtLeast(1), height.coerceAtLeast(1))
            }
            val key = SoftwarePlaneKey(picture.format, picture.width, picture.height)
            if (set == null) {
                set = SoftwarePlaneSet(key, textures)
                planeSets += set
            } else {
                set.key = key
                set.textures = textures
            }
        }
        // Moving a free set is safe even if upload or encoding fails: without a submitted
        // command its partially written bytes remain private and the next upload replaces them.
        val acquired = checkNotNull(set)
        planeSets.remove(acquired)
        planeSets += acquired
        acquired.textures.forEachIndexed { index, texture -> texture.uploadPlane(picture.planes[index]) }
        val frameColor = MetalColorUniforms.of(pictureColor)
        val (offsetX, offsetY) = chromaSampleOffset(
            location = pictureColor.chromaLocation,
            chromaShiftX = recipe.chromaShiftX,
            chromaShiftY = recipe.chromaShiftY,
            width = picture.width,
            height = picture.height,
        )
        return PictureInputs(
            acquired.textures,
            frameColor.packWith(recipe.sampleScale, recipe.mode, offsetX, offsetY),
            softwareSet = acquired,
        )
    }

    /** The colour of the picture being encoded; set by [encode]'s caller through the frame. */
    private var pictureColor = io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo.Unspecified

    /**
     * True when [encode] can draw [picture]: the cheap format gate run BEFORE a drawable is
     * acquired. Refusing after nextDrawable left the drawable unpresented and
     * the command buffer uncommitted, and a layer only has about three drawables to starve.
     */
    fun canEncode(picture: MetalPicture): Boolean = !closed && when (picture) {
        is MetalPicture.SoftwarePlanes -> planeRecipeFor(picture.format) != null
        is MetalPicture.CorePixelBuffer -> {
            val buffer: CVPixelBufferRef? = interpretCPointer(picture.buffer.rawValue)
            when (CVPixelBufferGetPixelFormatType(buffer)) {
                kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange,
                kCVPixelFormatType_420YpCbCr10BiPlanarFullRange,
                kCVPixelFormatType_32BGRA,
                -> true
                else -> false
            }
        }
    }

    private fun hardwareInputs(picture: MetalPicture.CorePixelBuffer, frame: VideoFrame): PictureInputs {
        val cache = ensureTextureCache()
        val buffer: CVPixelBufferRef? = interpretCPointer(picture.buffer.rawValue)
        val cvFormat = CVPixelBufferGetPixelFormatType(buffer)
        val planes = CVPixelBufferGetPlaneCount(buffer).toInt()

        val (formats, sampleScale, mode) = when (cvFormat) {
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
            -> Triple(listOf(MTLPixelFormatR8Unorm, MTLPixelFormatRG8Unorm), 1f, 1)
            kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange,
            kCVPixelFormatType_420YpCbCr10BiPlanarFullRange,
            -> Triple(listOf(MTLPixelFormatR16Unorm, MTLPixelFormatRG16Unorm), TEN_BIT_HIGH_SCALE, 1)
            kCVPixelFormatType_32BGRA -> Triple(listOf(MTLPixelFormatBGRA8Unorm), 1f, 2)
            else -> error("the Metal renderer cannot wrap CVPixelBuffer format $cvFormat")
        }

        val wrapped = ArrayList<Pair<platform.CoreVideo.CVMetalTextureRef?, MTLTextureProtocol>>(formats.size)
        try {
            memScoped {
                formats.forEachIndexed { index, format ->
                    val planeIndex = if (planes == 0) 0 else index
                    // A non-planar buffer (packed BGRA) answers zero to the per-plane size
                    // functions, which sized its texture at nothing. The
                    // buffer-level functions are the documented non-planar reading.
                    val width = if (planes == 0) CVPixelBufferGetWidth(buffer)
                        else CVPixelBufferGetWidthOfPlane(buffer, planeIndex.toULong())
                    val height = if (planes == 0) CVPixelBufferGetHeight(buffer)
                        else CVPixelBufferGetHeightOfPlane(buffer, planeIndex.toULong())
                    val out = alloc<CVMetalTextureRefVar>()
                    val rc = CVMetalTextureCacheCreateTextureFromImage(
                        allocator = null,
                        textureCache = cache,
                        sourceImage = buffer,
                        textureAttributes = null,
                        pixelFormat = format,
                        width = width,
                        height = height,
                        planeIndex = planeIndex.toULong(),
                        textureOut = out.ptr,
                    )
                    check(rc == kCVReturnSuccess) { "CVMetalTextureCacheCreateTextureFromImage failed: $rc" }
                    val texture = CVMetalTextureGetTexture(out.value) as MTLTextureProtocol?
                    if (texture == null) {
                        // The wrapper exists but holds no texture: it is still ours to release.
                        out.value?.let { CFRelease(it) }
                        error("a wrapped CVMetalTexture carried no MTLTexture")
                    }
                    heldWrappers.incrementAndGet()
                    wrapped += out.value to texture
                }
            }
        } catch (failure: Throwable) {
            // A failure halfway through wrapping owns whatever it already wrapped.
            releaseWrappers(wrapped)
            throw failure
        }
        val frameColor = MetalColorUniforms.of(pictureColor)
        // Every planar buffer VideoToolbox hands back is 4:2:0; packed BGRA subsamples nothing.
        val subsampled = if (mode == 2) 0 else 1
        val (offsetX, offsetY) = chromaSampleOffset(
            location = pictureColor.chromaLocation,
            chromaShiftX = subsampled,
            chromaShiftY = subsampled,
            width = CVPixelBufferGetWidth(buffer).toInt(),
            height = CVPixelBufferGetHeight(buffer).toInt(),
        )
        return PictureInputs(
            textures = wrapped.map { it.second },
            uniforms = frameColor.packWith(sampleScale, mode, offsetX, offsetY),
            // No cache flush here: flushing after every frame defeated the cache's whole point
            // The cache is flushed once, at close, or by CoreVideo itself on
            // real invalidation.
            release = { releaseWrappers(wrapped) },
        )
    }

    private fun releaseWrappers(wrapped: List<Pair<platform.CoreVideo.CVMetalTextureRef?, MTLTextureProtocol>>) {
        wrapped.forEach { (cv, _) ->
            if (cv != null) CFRelease(cv)
            heldWrappers.decrementAndGet()
        }
    }

    private fun ensureTextureCache(): CVMetalTextureCacheRef {
        textureCache?.let { return it }
        return memScoped {
            val out = alloc<CVMetalTextureCacheRefVar>()
            val rc = CVMetalTextureCacheCreate(
                allocator = null,
                cacheAttributes = null,
                metalDevice = device as objcnames.protocols.MTLDeviceProtocol,
                textureAttributes = null,
                cacheOut = out.ptr,
            )
            val cache = out.value
            if (rc != kCVReturnSuccess || cache == null) {
                cache?.let { CFRelease(it) }
                error("CVMetalTextureCacheCreate failed: $rc")
            }
            cache.also { textureCache = it }
        }
    }

    private fun refreshOverlayTextures(overlay: SubtitleOverlay, viewportWidth: Int, viewportHeight: Int) {
        val viewport = viewportWidth to viewportHeight
        if (overlayKey == overlay.contentHash && overlayViewport == viewport) return
        overlayTextures = overlay.images.map { image ->
            val texture = device.makePlaneTexture(
                MTLPixelFormatRGBA8Unorm,
                image.bitmap.width.coerceAtLeast(1),
                image.bitmap.height.coerceAtLeast(1),
            )
            texture.uploadPlane(
                MetalPicture.SoftwarePlanes.Plane(
                    bytes = image.bitmap.pixels,
                    bytesPerRow = image.bitmap.width * 4,
                    rows = image.bitmap.height,
                ),
            )
            overlayQuadUniforms(image, overlay, viewportWidth, viewportHeight) to texture
        }
        overlayKey = overlay.contentHash
        overlayViewport = viewport
    }
}

/** Terminal GPU states permit reuse, including buffers the GPU stopped because of an error. */
private fun MTLCommandBufferProtocol.hasFinished(): Boolean =
    status == MTLCommandBufferStatusCompleted || status == MTLCommandBufferStatusError

/** Bounded across every format and geometry, with room for CPU upload and GPU work to overlap. */
private const val MAX_SOFTWARE_PLANE_SETS = 3

/** The quality flag bits the composer reads. The shader's `QualityUniforms` lists them all. */
private const val DITHER_FLAG = 1
private const val DEBAND_FLAG = 2
private const val KERNEL_FLAG = 4
private const val LINEAR_LIGHT_FLAG = 8

/** The colour block for a picture that is already RGB in one texture, as the doubled picture is. */
private val DOUBLED_PICTURE_UNIFORMS: FloatArray =
    MetalColorUniforms.of(io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo.Unspecified).packWith(sampleScale = 1f, mode = 2)
