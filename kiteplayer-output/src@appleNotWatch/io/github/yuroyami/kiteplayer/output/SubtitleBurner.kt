@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HdrStaticMetadata
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFNumberRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFNumberSInt64Type
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreVideo.CVMetalTextureCacheCreate
import platform.CoreVideo.CVMetalTextureCacheCreateTextureFromImage
import platform.CoreVideo.CVMetalTextureCacheFlush
import platform.CoreVideo.CVMetalTextureCacheRef
import platform.CoreVideo.CVMetalTextureCacheRefVar
import platform.CoreVideo.CVMetalTextureGetTexture
import platform.CoreVideo.CVMetalTextureRefVar
import platform.CoreVideo.CVPixelBufferPoolCreate
import platform.CoreVideo.CVPixelBufferPoolCreatePixelBuffer
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.CVPixelBufferPoolRefVar
import platform.CoreVideo.CVPixelBufferPoolRelease
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.kCVMetalTextureUsage
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferMetalCompatibilityKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_ARGB2101010LEPacked
import platform.CoreVideo.kCVReturnSuccess
import platform.Metal.MTLCommandBufferProtocol
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLPixelFormatBGR10A2Unorm
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLTextureProtocol
import platform.Metal.MTLTextureUsageRenderTarget
import platform.Metal.MTLTextureUsageShaderRead
import kotlin.math.roundToInt

/**
 * Draws a picture and its subtitles into one new pixel buffer, for a layer that shows nothing but
 * pixel buffers. It also draws a turned or mirrored picture the way it is meant to be seen, because
 * the layer shows a buffer as it is stored.
 *
 * The buffer is IOSurface backed, so a display layer can show it: BGRA for a standard range
 * picture, and 10-bit RGB in the picture's own signal and tags for PQ or HLG (#733). It comes from a pool
 * sized to the picture, so text that stays up for a whole scene does not allocate a buffer per
 * frame. The picture fills the buffer mirrored and turned as its frame says, and stretched only to
 * its pixel aspect, so a quarter turn gives a buffer with its sides exchanged. The text lands where
 * the engine laid it out.
 *
 * Not thread safe. The sample buffer renderer calls it from its worker thread only.
 */
internal class SubtitleBurner private constructor(
    private val device: MTLDeviceProtocol,
    /** Waits for a composed picture's commands; a test passes its own to hold the GPU. */
    private val awaitCommands: (MTLCommandBufferProtocol) -> Unit,
) {

    private val composer = MetalFrameComposer(device)

    /** The composer for a PQ or HLG picture, which writes 10-bit RGB in the picture's own signal (#733). */
    private var hdrComposer: MetalFrameComposer? = null

    /** The flash guard's copy and detector, made when a picture is first measured (#562). */
    private var flashGuard: MetalFlashGuard? = null
    private val textureCache: CVMetalTextureCacheRef = createTargetCache(device)
    private var pool: CVPixelBufferPoolRef? = null
    private var poolWidth = 0
    private var poolHeight = 0
    private var poolFormat = kCVPixelFormatType_32BGRA

    /**
     * A new buffer showing [pixels] as [facts] say, with [overlay] above it when there is one. The
     * caller owns one reference to it.
     *
     * A [dim] below 1 is the flash guard's factor: the picture is drawn at that share of each
     * encoded value, and the text is not dimmed.
     *
     * Null when any step refuses, and the caller then shows the picture as it is stored.
     */
    fun burn(
        pixels: CVPixelBufferRef,
        facts: PictureFacts,
        overlay: SubtitleOverlay?,
        dim: Float = 1f,
        /** The viewer's forced aspect, zoom and pan. The turn and the mirrors are in [facts] already. */
        framing: VideoTransform = VideoTransform.Identity,
        /** True rolls an HDR picture down to standard range instead of keeping its signal (#1428). */
        toneMapped: Boolean = false,
    ): CVPixelBufferRef? {
        val picture = MetalPicture.CorePixelBuffer(pixels)
        if (!composer.canEncode(picture)) return null
        // The buffer takes the shape of what the crop leaves, and the composer reads only that.
        val shown = facts.size.cropped(facts.crop)
        val storedWidth = shown.displayWidth.coerceAtLeast(1)
        val storedHeight = shown.height.coerceAtLeast(1)
        val quarterTurned = normalizedQuarterTurn(facts.rotationDegrees).let { it == 90 || it == 270 }
        // The forced aspect is of the picture as presented, after the turn.
        val width = if (quarterTurned && framing.aspectOverride == null) storedHeight
            else framing.aspectOverride?.let { ((if (quarterTurned) storedWidth else storedHeight) * it).roundToInt().coerceAtLeast(1) } ?: storedWidth
        val height = if (quarterTurned) storedWidth else storedHeight
        // An HDR picture keeps its signal, format family and tags, so the system shows a composed
        // picture as it shows a plain one, and nothing switches range at a cue edge (#733).
        val hdr = !toneMapped && facts.colorSpace.transfer.let { it == ColorTransfer.Pq || it == ColorTransfer.Hlg }
        val format = if (hdr) kCVPixelFormatType_ARGB2101010LEPacked else kCVPixelFormatType_32BGRA
        val target = pooledBuffer(width, height, format) ?: return null
        val drawn = runCatching { draw(target, facts, picture, overlay, width, height, dim, hdr, framing) }.getOrDefault(false)
        if (!drawn) {
            CVPixelBufferRelease(target)
            return null
        }
        // The layer reads the colour from the buffer, so it says what the composer wrote (#489).
        if (hdr) {
            retagHdrComposedBuffer(target, pixels, colorTagsOf(facts.colorSpace, facts.size.width, facts.size.height))
        } else {
            retagComposedBuffer(target, composedColorTags(facts.colorSpace, facts.size.width, facts.size.height))
        }
        return target
    }

    /**
     * A new buffer the size of [overlay]'s viewport with [overlay] drawn on black, for a layer
     * whose picture was taken off while its text stays. The caller owns one reference to it.
     *
     * Null when any step refuses, and the caller then shows nothing.
     */
    fun burnBackground(overlay: SubtitleOverlay): CVPixelBufferRef? {
        val width = overlay.viewportWidth.coerceAtLeast(1)
        val height = overlay.viewportHeight.coerceAtLeast(1)
        val target = pooledBuffer(width, height, kCVPixelFormatType_32BGRA) ?: return null
        val drawn = runCatching {
            drawInto(target, width, height, MTLPixelFormatBGRA8Unorm) { texture ->
                composer.encodeBackground(texture, overlay, width, height)
            }
        }.getOrDefault(false)
        if (!drawn) {
            CVPixelBufferRelease(target)
            return null
        }
        retagComposedBuffer(target, OVERLAY_COLOR_TAGS)
        return target
    }

    /**
     * The flash guard's factor for [pixels], shown at [nanos]: 1 outside a flashing run. The copy of
     * the picture before is read, which the GPU finished a frame ago, and the copy of this one is
     * drawn for the next call, so the schedule never waits on the GPU here (#847). The picture that
     * completes a run is dimmed one frame late, as on the Metal renderer. A picture that cannot be
     * measured keeps the factor of the one before.
     */
    fun flashFactor(pixels: CVPixelBufferRef, facts: PictureFacts, nanos: Long): Float {
        val picture = MetalPicture.CorePixelBuffer(pixels)
        val guard = flashGuard ?: MetalFlashGuard(device).also { flashGuard = it }
        if (!composer.canEncode(picture)) return guard.current
        return runCatching {
            val factor = guard.factorForNext()
            guard.submitted(composer.encodeMeasure(facts, picture, guard.target), nanos)
            factor
        }.getOrDefault(guard.current)
    }

    /** Forgets every measured picture, as after a clear or a change of mode. */
    fun forgetFlashes() {
        flashGuard?.reset()
    }

    /** Gives back the GPU objects, the texture cache and the pool. */
    fun close() {
        flashGuard?.reset()
        flashGuard = null
        composer.close()
        hdrComposer?.close()
        hdrComposer = null
        CVMetalTextureCacheFlush(textureCache, 0uL)
        CFRelease(textureCache)
        pool?.let { CVPixelBufferPoolRelease(it) }
        pool = null
    }

    private fun draw(
        target: CVPixelBufferRef,
        facts: PictureFacts,
        picture: MetalPicture,
        overlay: SubtitleOverlay?,
        width: Int,
        height: Int,
        dim: Float,
        hdr: Boolean,
        framing: VideoTransform,
    ): Boolean {
        val drawer = if (hdr) {
            hdrComposer ?: MetalFrameComposer(device, MTLPixelFormatBGR10A2Unorm).also { hdrComposer = it }
        } else {
            composer
        }
        return drawInto(target, width, height, if (hdr) MTLPixelFormatBGR10A2Unorm else MTLPixelFormatBGRA8Unorm) { texture ->
            drawer.encode(
                target = texture,
                frame = facts,
                picture = picture,
                overlay = overlay,
                viewportWidth = width,
                viewportHeight = height,
                // Stretch fills the buffer edge to edge, and the buffer already has the turned shape.
                scaleMode = VideoScale.Stretch,
                videoTransform = VideoTransform(zoom = framing.zoom, panX = framing.panX, panY = framing.panY),
                // An HDR picture is dimmed in light by the shader, so its controls stay neutral.
                adjustUniforms = if (hdr) DISABLED_ADJUST_UNIFORMS else dimAdjustUniforms(DISABLED_ADJUST_UNIFORMS, dim),
                toneMapped = !hdr,
                hdrSignalDim = if (hdr) dim else null,
            )
        }
    }

    /**
     * Wraps [target] as a texture and lets [encode] draw into it. Waited for, because the layer
     * reads the buffer as soon as it has the sample.
     */
    private fun drawInto(
        target: CVPixelBufferRef,
        width: Int,
        height: Int,
        pixelFormat: ULong,
        encode: (MTLTextureProtocol) -> MTLCommandBufferProtocol,
    ): Boolean = memScoped {
        val wrapped = alloc<CVMetalTextureRefVar>()
        val status = CVMetalTextureCacheCreateTextureFromImage(
            allocator = null,
            textureCache = textureCache,
            sourceImage = target,
            textureAttributes = null,
            pixelFormat = pixelFormat,
            width = width.toULong(),
            height = height.toULong(),
            planeIndex = 0uL,
            textureOut = wrapped.ptr,
        )
        val textureRef = wrapped.value ?: return@memScoped false
        if (status != kCVReturnSuccess) {
            CFRelease(textureRef)
            return@memScoped false
        }
        try {
            val texture = CVMetalTextureGetTexture(textureRef) as? MTLTextureProtocol ?: return@memScoped false
            awaitCommands(encode(texture))
            true
        } finally {
            CFRelease(textureRef)
        }
    }

    private fun pooledBuffer(width: Int, height: Int, format: UInt): CVPixelBufferRef? {
        if (pool == null || poolWidth != width || poolHeight != height || poolFormat != format) {
            pool?.let { CVPixelBufferPoolRelease(it) }
            pool = createPool(width, height, format)
            poolWidth = width
            poolHeight = height
            poolFormat = format
        }
        val from = pool ?: return null
        return memScoped {
            val out = alloc<CVPixelBufferRefVar>()
            if (CVPixelBufferPoolCreatePixelBuffer(null, from, out.ptr) != kCVReturnSuccess) null else out.value
        }
    }

    companion object {
        /**
         * The tags of text drawn on black, which has no picture to take an encoding from: the
         * subtitle rasterizers draw sRGB, on BT.709 primaries.
         */
        private val OVERLAY_COLOR_TAGS = ColorTags(
            primaries = platform.CoreVideo.kCVImageBufferColorPrimaries_ITU_R_709_2,
            transfer = platform.CoreVideo.kCVImageBufferTransferFunction_sRGB,
            matrix = null,
        )

        /** Null on a machine with no Metal device, where subtitles are left out of the picture. */
        fun createOrNull(
            awaitCommands: (MTLCommandBufferProtocol) -> Unit = { it.waitUntilCompleted() },
        ): SubtitleBurner? {
            val device = MTLCreateSystemDefaultDevice() ?: return null
            return runCatching { SubtitleBurner(device, awaitCommands) }.getOrNull()
        }
    }
}

/**
 * The facts about a frame that the composer reads, kept after the frame is closed.
 *
 * The pixels live in a pixel buffer the renderer holds. These say how to read them and which way
 * round to show them.
 */
internal class PictureFacts(
    override val size: VideoSize,
    override val colorSpace: ColorSpaceInfo,
    override val rotationDegrees: Int = 0,
    override val mirrored: Boolean = false,
    override val crop: PictureCrop? = null,
    /** The title's and the scene's peaks, so a composed picture is tone mapped as a plain one is (#489). */
    override val hdr: HdrStaticMetadata? = null,
    override val sceneMaxNits: Float? = null,
) : VideoFrame {
    /**
     * True when the stored picture is not the way it is meant to be seen: it is turned, mirrored,
     * or has edges its container hides (#497).
     */
    val needsRedraw: Boolean get() =
        mirrored || normalizedQuarterTurn(rotationDegrees) != 0 ||
            crop?.let { !it.isEmpty && it.fits(size.width, size.height) } == true

    override val pts: Pts = Pts.Zero
    override val duration: Pts? = null
    override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Opaque
    override val hardwareSurface: HwSurfaceKind? = null
    override val generation: Generation = Generation.Initial
    override fun close() = Unit

    /** These facts with the viewer's turn and mirror folded into the frame's own (#428). */
    fun orientedBy(transform: VideoTransform): PictureFacts {
        if (!transform.turnsOrMirrors) return this
        val shown = transform.orient(rotationDegrees, mirrored)
        return PictureFacts(size, colorSpace, shown.rotationDegrees, shown.mirrored, crop, hdr, sceneMaxNits)
    }

    companion object {
        fun of(frame: VideoFrame): PictureFacts = PictureFacts(
            frame.size, frame.colorSpace, frame.rotationDegrees, frame.mirrored, frame.crop, frame.hdr, frame.sceneMaxNits,
        )
    }
}

/** A texture cache whose textures can be drawn into, which is what the composer does to them. */
private fun createTargetCache(device: MTLDeviceProtocol): CVMetalTextureCacheRef = memScoped {
    val usage = cfNumber((MTLTextureUsageRenderTarget or MTLTextureUsageShaderRead).toLong())
    val attributes = CFDictionaryCreateMutable(
        null, 1, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    )
    CFDictionarySetValue(attributes, kCVMetalTextureUsage, usage)
    val out = alloc<CVMetalTextureCacheRefVar>()
    val status = CVMetalTextureCacheCreate(
        allocator = null,
        cacheAttributes = null,
        metalDevice = device as objcnames.protocols.MTLDeviceProtocol,
        textureAttributes = attributes,
        cacheOut = out.ptr,
    )
    CFRelease(attributes)
    usage?.let { CFRelease(it) }
    val cache = out.value
    check(status == kCVReturnSuccess && cache != null) { "CVMetalTextureCacheCreate failed: $status" }
    cache
}

/** [pixelFormat], IOSurface backed and Metal compatible: what both the composer and the layer need. */
private fun createPool(width: Int, height: Int, pixelFormat: UInt): CVPixelBufferPoolRef? = memScoped {
    val format = cfNumber(pixelFormat.toLong())
    val widthValue = cfNumber(width.toLong())
    val heightValue = cfNumber(height.toLong())
    val surfaceProperties = CFDictionaryCreateMutable(
        null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    )
    val attributes = CFDictionaryCreateMutable(
        null, 5, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
    )
    CFDictionarySetValue(attributes, kCVPixelBufferPixelFormatTypeKey, format)
    CFDictionarySetValue(attributes, kCVPixelBufferWidthKey, widthValue)
    CFDictionarySetValue(attributes, kCVPixelBufferHeightKey, heightValue)
    CFDictionarySetValue(attributes, kCVPixelBufferIOSurfacePropertiesKey, surfaceProperties)
    CFDictionarySetValue(attributes, kCVPixelBufferMetalCompatibilityKey, kCFBooleanTrue)
    val out = alloc<CVPixelBufferPoolRefVar>()
    val status = CVPixelBufferPoolCreate(null, null, attributes, out.ptr)
    CFRelease(attributes)
    CFRelease(surfaceProperties)
    listOf(format, widthValue, heightValue).forEach { value -> value?.let { CFRelease(it) } }
    if (status == kCVReturnSuccess) out.value else null
}

private fun cfNumber(value: Long): CFNumberRef? = memScoped {
    val holder = alloc<LongVar>()
    holder.value = value
    CFNumberCreate(null, kCFNumberSInt64Type, holder.ptr)
}
