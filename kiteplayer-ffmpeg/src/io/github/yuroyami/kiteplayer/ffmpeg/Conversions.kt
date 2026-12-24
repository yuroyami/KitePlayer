package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ChromaLocation
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteffmpeg.ChromaLocation as KiteChromaLocation
import io.github.yuroyami.kiteffmpeg.ColorInfo
import io.github.yuroyami.kiteffmpeg.ColorMatrix as KiteColorMatrix
import io.github.yuroyami.kiteffmpeg.ColorPrimaries as KiteColorPrimaries
import io.github.yuroyami.kiteffmpeg.ColorTransfer as KiteColorTransfer
import io.github.yuroyami.kiteffmpeg.Frame as KiteFrame
import io.github.yuroyami.kiteffmpeg.FrameInfo
import io.github.yuroyami.kiteffmpeg.PixelFormat
import io.github.yuroyami.kiteffmpeg.SampleFormat as KiteSampleFormat
import kotlinx.atomicfu.atomic

/**
 * Translation between KiteFFmpeg's vocabulary and the engine's.
 *
 * Two vocabularies exist on purpose. The engine must not name FFmpeg types anywhere, or a second
 * backend becomes impossible. The cost is this file, and it is a small and honest cost.
 */

internal fun PixelFormat.toPlayerFormat(): PlayerPixelFormat = when (name) {
    // The deprecated JPEG twins are the same plane layout; FFmpeg still reports them for
    // full-range streams, and the range itself arrives through ColorInfo, not the format name.
    "yuv420p", "yuvj420p" -> PlayerPixelFormat.Yuv420p
    "yuv422p", "yuvj422p" -> PlayerPixelFormat.Yuv422p
    // Planar GBR is the Identity layout: G, B and R in the three planes where 4:4:4 keeps Y, Cb and
    // Cr. It is what the H.264, HEVC and VP9 decoders hand over for video coded as RGB, and
    // toPlayerColorSpace(PixelFormat) gives it the Identity matrix.
    "yuv444p", "yuvj444p", "gbrp" -> PlayerPixelFormat.Yuv444p
    "yuv420p10le" -> PlayerPixelFormat.Yuv420p10le
    "yuv422p10le" -> PlayerPixelFormat.Yuv422p10le
    "nv12" -> PlayerPixelFormat.Nv12
    "p010le" -> PlayerPixelFormat.P010le
    "rgba" -> PlayerPixelFormat.Rgba
    "bgra" -> PlayerPixelFormat.Bgra
    "rgb24" -> PlayerPixelFormat.Rgb24
    // Everything else, including every hardware format, is opaque to the engine. Only a renderer
    // matched to the decoder that produced it can draw it, and the engine does not need to know more.
    // The software decoder converts the YUV, palette, grey and RGB layouts it knows first (#740).
    else -> PlayerPixelFormat.Opaque
}

/**
 * The layout that a software frame in [pixelFormatName] is converted to before a renderer sees it,
 * or null when the frame passes as it is (#740).
 *
 * A YUV layout goes to the nearest one the engine models with the same chroma: 4:2:0 and 4:1:0 to
 * `yuv420p`, 4:2:2 and 4:1:1 to `yuv422p`, and 4:4:4 and 4:4:0 to `yuv444p`. A 4:2:0 or 4:2:2
 * layout deeper than 8 bits goes to its 10-bit twin. The engine models no deep 4:4:4, so that keeps
 * its chroma at 8 bits. Palette, grey and RGB layouts go to RGBA. The graph declares each frame's
 * own matrix and range on its input, so a conversion between two YUV layouts keeps the colour.
 */
internal fun convertedLayoutFor(pixelFormatName: String): String? {
    if (pixelFormatName in MODELLED_LAYOUTS) return null
    yuvShapeOf(pixelFormatName)?.let { (chroma, bits) ->
        return when (chroma) {
            "420", "410" -> if (bits > 8) "yuv420p10le" else "yuv420p"
            "422", "411" -> if (bits > 8) "yuv422p10le" else "yuv422p"
            else -> "yuv444p"
        }
    }
    return when {
        pixelFormatName == "pal8" -> "rgba"
        pixelFormatName == "monowhite" || pixelFormatName == "monoblack" -> "rgba"
        pixelFormatName.startsWith("gray") || pixelFormatName.startsWith("ya") -> "rgba"
        RGB_LAYOUT.matches(pixelFormatName) -> "rgba"
        else -> null
    }
}

/**
 * [convertedLayoutFor] where FFmpeg builds a filter graph, and null on the web, which builds none
 * and whose painter converts every layout itself (#740).
 */
internal expect fun platformConvertedLayoutFor(pixelFormatName: String): String?

/** The layouts the engine models, which pass as they are: see [toPlayerFormat]. */
private val MODELLED_LAYOUTS = setOf(
    "yuv420p", "yuvj420p", "yuv422p", "yuvj422p", "yuv444p", "yuvj444p", "gbrp",
    "yuv420p10le", "yuv422p10le", "nv12", "p010le", "rgba", "bgra", "rgb24",
)

/** Planar YUV, with or without alpha and in the JPEG range: `yuv444p10le`, `yuvj440p`, `yuva420p`. */
private val PLANAR_YUV = Regex("""yuva?j?(4[1-4][0-4])p(\d+)?(?:le|be)?""")

/** The other YUV layouts FFmpeg's decoders give, by chroma and bits a sample. */
private val OTHER_YUV: Map<String, Pair<String, Int>> = mapOf(
    "nv21" to ("420" to 8), "nv16" to ("422" to 8), "nv20le" to ("422" to 10), "nv20be" to ("422" to 10),
    "nv24" to ("444" to 8), "nv42" to ("444" to 8),
    "yuyv422" to ("422" to 8), "uyvy422" to ("422" to 8), "yvyu422" to ("422" to 8), "uyyvyy411" to ("411" to 8),
    "vuya" to ("444" to 8), "vuyx" to ("444" to 8), "ayuv" to ("444" to 8),
    "xv30le" to ("444" to 10), "xv30be" to ("444" to 10), "v30xle" to ("444" to 10), "v30xbe" to ("444" to 10),
    "xv36le" to ("444" to 12), "xv36be" to ("444" to 12), "xv48le" to ("444" to 16), "xv48be" to ("444" to 16),
    "ayuv64le" to ("444" to 16), "ayuv64be" to ("444" to 16),
)

/** The semi-planar and packed deep layouts named by chroma and depth: `p012le`, `p216le`, `y210le`. */
private val DEEP_YUV = Regex("""([py])([024])(1[0-6])(?:le|be)""")

/** The chroma, such as `420`, and the bits a sample of a YUV layout, or null for another layout. */
internal fun yuvShapeOf(pixelFormatName: String): Pair<String, Int>? {
    PLANAR_YUV.matchEntire(pixelFormatName)?.let { match ->
        return match.groupValues[1] to (match.groupValues[2].toIntOrNull() ?: 8)
    }
    OTHER_YUV[pixelFormatName]?.let { return it }
    val deep = DEEP_YUV.matchEntire(pixelFormatName) ?: return null
    val chroma = when (deep.groupValues[2]) {
        "0" -> "420"
        "2" -> "422"
        else -> if (deep.groupValues[1] == "y") return null else "444"
    }
    return chroma to deep.groupValues[3].toInt()
}

/** The RGB layouts the engine does not model: `bgr24`, `argb`, `rgb0`, `gbrp10le`, `rgb48le` and the like. */
private val RGB_LAYOUT = Regex("""(?:a|0|x2)?(?:rgb|bgr)\w*|gbra?p\w*""")

/** Whether a frame in [pixelFormatName] keeps more than 8 bits a channel, which a cut to RGBA loses. */
internal fun deeperThanEightBits(pixelFormatName: String): Boolean =
    (pixelFormatName.startsWith("gray") && pixelFormatName != "gray") || pixelFormatName.startsWith("ya16") ||
        (RGB_LAYOUT.matches(pixelFormatName) && DEEP_RGB.containsMatchIn(pixelFormatName)) ||
        (yuvShapeOf(pixelFormatName)?.second ?: 8) > 8

/** The part of an RGB layout's name that says it keeps more than 8 bits a channel. */
private val DEEP_RGB = Regex("""(?:p9|p1[0-6]|48|64|f16|f32|x2(?:rgb|bgr)10)""")

/** The bits a channel of [layout], one of the layouts [convertedLayoutFor] gives. */
internal fun bitsOf(layout: String): Int = if (layout.endsWith("10le")) 10 else 8

/** Whether converting [pixelFormatName] to [layout] keeps fewer bits a channel than it had. */
internal fun conversionLosesBits(pixelFormatName: String, layout: String): Boolean {
    val bits = yuvShapeOf(pixelFormatName)?.second ?: return deeperThanEightBits(pixelFormatName)
    return bits > bitsOf(layout)
}

/**
 * The colour of a frame or stream in [pixelFormat].
 *
 * Planar GBR takes the Identity matrix whatever its tag says, because the format itself says the
 * planes are G, B and R. With no declared range it is full range, which is how RGB video is coded;
 * read as studio range, black and white would each lose 16 levels.
 */
internal fun ColorInfo.toPlayerColorSpace(pixelFormat: PixelFormat): ColorSpaceInfo {
    val declared = toPlayerColorSpace()
    if (pixelFormat.name != "gbrp") return declared
    return declared.copy(
        matrix = ColorMatrix.Identity,
        matrixSpecified = true,
        fullRange = declared.fullRange || !declared.rangeSpecified,
    )
}

internal fun ColorInfo.toPlayerColorSpace(): ColorSpaceInfo = ColorSpaceInfo(
    matrix = when (matrix) {
        KiteColorMatrix.Unspecified -> ColorMatrix.Unspecified
        KiteColorMatrix.Bt709 -> ColorMatrix.Bt709
        KiteColorMatrix.Fcc -> ColorMatrix.Fcc
        KiteColorMatrix.Bt470bg -> ColorMatrix.Bt470bg
        KiteColorMatrix.Smpte170m -> ColorMatrix.Smpte170m
        KiteColorMatrix.Smpte240m -> ColorMatrix.Smpte240m
        KiteColorMatrix.YCgCo -> ColorMatrix.YCgCo
        KiteColorMatrix.Bt2020Ncl -> ColorMatrix.Bt2020Ncl
        KiteColorMatrix.Bt2020Cl -> ColorMatrix.Bt2020Cl
        KiteColorMatrix.ICtCp -> ColorMatrix.ICtCp
        KiteColorMatrix.Rgb -> ColorMatrix.Identity
    },
    primaries = when (primaries) {
        KiteColorPrimaries.Unspecified -> ColorPrimaries.Unspecified
        KiteColorPrimaries.Bt709 -> ColorPrimaries.Bt709
        KiteColorPrimaries.Bt470m -> ColorPrimaries.Bt470m
        KiteColorPrimaries.Bt470bg -> ColorPrimaries.Bt470bg
        KiteColorPrimaries.Smpte170m -> ColorPrimaries.Smpte170m
        KiteColorPrimaries.Smpte240m -> ColorPrimaries.Smpte240m
        KiteColorPrimaries.Film -> ColorPrimaries.Film
        KiteColorPrimaries.Bt2020 -> ColorPrimaries.Bt2020
        KiteColorPrimaries.SmpteSt428 -> ColorPrimaries.SmpteSt428
        KiteColorPrimaries.SmpteSt431 -> ColorPrimaries.DciP3
        KiteColorPrimaries.SmpteSt432 -> ColorPrimaries.DisplayP3
    },
    transfer = when (transfer) {
        KiteColorTransfer.Unspecified -> ColorTransfer.Unspecified
        KiteColorTransfer.Bt709 -> ColorTransfer.Bt709
        KiteColorTransfer.Smpte170m -> ColorTransfer.Bt601
        KiteColorTransfer.Iec6196621 -> ColorTransfer.Srgb
        KiteColorTransfer.Linear -> ColorTransfer.Linear
        KiteColorTransfer.Gamma22 -> ColorTransfer.Gamma22
        KiteColorTransfer.Gamma28 -> ColorTransfer.Gamma28
        KiteColorTransfer.Smpte240m -> ColorTransfer.Smpte240m
        KiteColorTransfer.Log -> ColorTransfer.Log
        KiteColorTransfer.LogSqrt -> ColorTransfer.LogSqrt
        KiteColorTransfer.Iec6196624 -> ColorTransfer.Iec6196624
        KiteColorTransfer.Bt1361Ecg -> ColorTransfer.Bt1361Ecg
        KiteColorTransfer.Bt2020Ten -> ColorTransfer.Bt2020Ten
        KiteColorTransfer.Bt2020Twelve -> ColorTransfer.Bt2020Twelve
        KiteColorTransfer.SmpteSt2084 -> ColorTransfer.Pq
        KiteColorTransfer.SmpteSt428 -> ColorTransfer.SmpteSt428
        KiteColorTransfer.AribStdB67 -> ColorTransfer.Hlg
    },
    fullRange = fullRange,
    chromaLocation = when (chromaLocation) {
        KiteChromaLocation.Center -> ChromaLocation.Center
        KiteChromaLocation.TopLeft -> ChromaLocation.TopLeft
        KiteChromaLocation.Top -> ChromaLocation.Top
        KiteChromaLocation.BottomLeft -> ChromaLocation.BottomLeft
        KiteChromaLocation.Bottom -> ChromaLocation.Bottom
        KiteChromaLocation.Left -> ChromaLocation.Left
        KiteChromaLocation.Unspecified -> ChromaLocation.Unspecified
    },
    rangeSpecified = rangeSpecified,
    matrixSpecified = matrixSpecified,
    primariesSpecified = primariesSpecified,
    transferSpecified = transferSpecified,
)

/** Whether this route's frames stay in GPU memory until a renderer reads their planes (#846, #695). */
internal fun io.github.yuroyami.kiteplayer.HwdecKind.downloadsLazily(): Boolean = when (this) {
    io.github.yuroyami.kiteplayer.HwdecKind.VideoToolbox, io.github.yuroyami.kiteplayer.HwdecKind.D3d11va,
    io.github.yuroyami.kiteplayer.HwdecKind.Nvdec, io.github.yuroyami.kiteplayer.HwdecKind.Vaapi -> true
    else -> false
}

/**
 * Whether this backend reads a frame of this kind through a downloaded copy in main memory, which
 * every renderer that reads planes can then draw. VideoToolbox, Direct3D 11, CUDA and VA-API
 * frames download through FFmpeg. The other kinds have no download path here and need their own
 * renderer.
 */
internal fun HwSurfaceKind.downloadsToMemory(): Boolean = when (this) {
    HwSurfaceKind.CoreVideoPixelBuffer, HwSurfaceKind.D3d11Texture,
    HwSurfaceKind.CudaDevicePointer, HwSurfaceKind.VaapiSurface -> true
    else -> false
}

internal fun hardwareKindFor(pixelFormatName: String): HwSurfaceKind? = when (pixelFormatName) {
    "videotoolbox_vld" -> HwSurfaceKind.CoreVideoPixelBuffer
    "mediacodec" -> HwSurfaceKind.MediaCodecBuffer
    "vaapi", "vaapi_vld" -> HwSurfaceKind.VaapiSurface
    "d3d11" -> HwSurfaceKind.D3d11Texture
    "cuda" -> HwSurfaceKind.CudaDevicePointer
    else -> null
}

/**
 * Runs a row range on every core there is, or on this one when that would cost more.
 *
 * The conversion loop is load and store bound, so it scales with cores: measured on a 1080p frame,
 * one task takes 6.36 ms and four take 1.89 ms. Each slice writes a DISJOINT range of output rows
 * and reads a disjoint range of input rows, so there is no shared mutable state and no ordering
 * between slices; that is what makes this safe without a lock.
 *
 * Two rules the caller does not get to break. Slice boundaries are always EVEN rows, because a
 * subsampled layout's chroma row serves two luma rows and a slice that started on an odd row would
 * read the wrong one. And below [PARALLEL_PIXEL_THRESHOLD] pixels of work the whole thing runs inline,
 * because dispatching costs more than a small frame's conversion saves.
 *
 * EXPECT/ACTUAL since the web target arrived, and the note this replaced is worth keeping visible because it
 * was true when written and stopped being true: it said "no expect/actual: every target this module
 * compiles for has a multi-threaded `Dispatchers.Default`". Adding wasmJs falsified both halves at
 * once. The web has no `runBlocking` at all, and its `Dispatchers.Default` is one event loop, so the
 * web actual runs the body serially and the 3.36x this buys elsewhere is simply not available there.
 */
internal expect inline fun parallelRowSlices(
    width: Int,
    height: Int,
    crossinline body: (startRow: Int, endRowExclusive: Int) -> Unit,
)

/** How many slices this frame is worth. One means stay on this thread. */
internal fun parallelSliceCount(width: Int, height: Int): Int {
    if (width.toLong() * height < PARALLEL_PIXEL_THRESHOLD) return 1
    // Four is where the measured ladder flattens: 3.36x at four tasks, 3.68x at eight, so tasks
    // five to eight together buy less than a tenth of what the first three did.
    return 4
}

/**
 * Below this much WORK the conversion stays on one thread.
 *
 * On pixels rather than rows, and that is a correction the measurement forced: a 640x240 frame ran
 * FASTER in parallel than a 426x238 one ran sequentially despite having half again as many pixels,
 * so height alone was the wrong axis and a wide short frame would have been left on one core.
 *
 * MEASURED, not guessed. Mean milliseconds per frame on this machine, sequential against four
 * slices, which puts the crossover between 19k and 37k pixels:
 *
 *     64x64     4k px   0.013 seq   0.116 par   sequential wins by 9x
 *     160x120  19k px   0.068 seq   0.201 par   sequential wins by 3x
 *     256x144  37k px   0.134 seq   0.099 par   parallel wins
 *     320x180  58k px   0.210 seq   0.156 par   parallel wins
 *     640x360 230k px   0.765 seq   0.416 par   parallel wins by 1.8x
 *
 * 65536 sits above the crossover with margin, so nothing measured regresses, and every real video
 * frame is far above it: even 640x360 carries three and a half times this.
 */
internal const val PARALLEL_PIXEL_THRESHOLD: Long = 65_536L

/**
 * Converts [bytes] to tightly packed RGBA. [into] is used when it is exactly `width * height * 4`
 * bytes, because every path below writes all four bytes of every pixel; otherwise a new array is.
 */
internal fun tightlyPackedToRgba(
    bytes: ByteArray,
    width: Int,
    height: Int,
    pixelFormat: PlayerPixelFormat,
    colorSpace: ColorSpaceInfo,
    into: ByteArray? = null,
    /** The content's peak from its HDR metadata, for the tone map; null assumes 1000 nits. */
    hdrPeakNits: Float? = null,
): ByteArray {
    require(width > 0 && height > 0) { "frame has no dimensions: ${width}x$height" }
    val out = into?.takeIf { it.size == width * height * 4 } ?: ByteArray(width * height * 4)
    // The software half of the HDR-to-SDR law, and of the change from BT.2020 colours in standard
    // range. Every other frame returns null here, which keeps its pixels bit-exact. A 10-bit source runs it inside the conversion, before any cut
    // to 8 bits (#731); an 8-bit one after, on the bytes.
    val toneMap = displayLawOrNull(colorSpace, hdrPeakNits)
    var mappedDeep = false
    when (pixelFormat) {
        PlayerPixelFormat.Yuv420p -> bytes.convertPlanarYuv(
            out, width, height, colorSpace,
            subsampleX = 1, subsampleY = 1, layout = PackedSampleLayout.Eight,
        )
        PlayerPixelFormat.Yuv422p -> bytes.convertPlanarYuv(
            out, width, height, colorSpace,
            subsampleX = 1, subsampleY = 0, layout = PackedSampleLayout.Eight,
        )
        PlayerPixelFormat.Yuv444p -> bytes.convertPlanarYuv(
            out, width, height, colorSpace,
            subsampleX = 0, subsampleY = 0, layout = PackedSampleLayout.Eight,
        )
        PlayerPixelFormat.Yuv420p10le -> bytes.convertPlanarYuv(
            out, width, height, colorSpace,
            subsampleX = 1, subsampleY = 1, layout = PackedSampleLayout.TenLowAligned, toneMap = toneMap,
        ).also { mappedDeep = true }
        PlayerPixelFormat.Yuv422p10le -> bytes.convertPlanarYuv(
            out, width, height, colorSpace,
            subsampleX = 1, subsampleY = 0, layout = PackedSampleLayout.TenLowAligned, toneMap = toneMap,
        ).also { mappedDeep = true }
        PlayerPixelFormat.Nv12 -> bytes.convertNv12(
            out, width, height, colorSpace, layout = PackedSampleLayout.Eight,
        )
        PlayerPixelFormat.P010le -> bytes.convertNv12(
            out, width, height, colorSpace, layout = PackedSampleLayout.TenHighAligned, toneMap = toneMap,
        ).also { mappedDeep = true }
        PlayerPixelFormat.Rgba -> bytes.copyPackedRgba(out, width, height, components = 4, redFirst = true)
        PlayerPixelFormat.Bgra -> bytes.copyPackedRgba(out, width, height, components = 4, redFirst = false)
        PlayerPixelFormat.Rgb24 -> bytes.copyPackedRgba(out, width, height, components = 3, redFirst = true)
        else -> throw IllegalArgumentException(
            "tier 0 cannot convert $pixelFormat. A hardware frame needs its matching renderer, " +
                "and an unusual software format needs a filter graph first.",
        )
    }
    if (!mappedDeep) toneMap?.mapInPlace(out)
    return out
}

private enum class PackedSampleLayout(val bytesPerSample: Int, val dropBits: Int) {
    Eight(1, 0),
    TenLowAligned(2, 2),
    TenHighAligned(2, 8),
}

private fun ByteArray.convertPlanarYuv(
    out: ByteArray,
    width: Int,
    height: Int,
    colorSpace: ColorSpaceInfo,
    subsampleX: Int,
    subsampleY: Int,
    layout: PackedSampleLayout,
    toneMap: DisplayLaw? = null,
) {
    val chromaWidth = packedChromaSize(width, subsampleX)
    val chromaHeight = packedChromaSize(height, subsampleY)
    val step = layout.bytesPerSample
    val yStride = width * step
    val chromaStride = chromaWidth * step
    val yOffset = 0
    val uOffset = yStride * height
    val vOffset = uOffset + chromaStride * chromaHeight
    require(size >= vOffset + chromaStride * chromaHeight) {
        "short planar frame: $size bytes for ${width}x$height"
    }
    val coefficients = PackedCoefficients.of(colorSpace)
    val chromaShift = packedChromaSampleShift(colorSpace.chromaLocation, subsampleX)
    if (toneMap == null) {
        val tables = YuvTables.of(colorSpace)
        parallelRowSlices(width, height) { startRow, endRow ->
            tables.withRow(width, subsampleX) { pixels ->
                for (row in startRow until endRow) {
                    // The last row of chroma still holds for an odd row of a subsampled picture.
                    if (row == startRow || subsampleY == 0 || row and 1 == 0) {
                        val u = uOffset + (row shr subsampleY) * chromaStride
                        val v = vOffset + (row shr subsampleY) * chromaStride
                        when (layout) {
                            PackedSampleLayout.Eight -> pixels.chroma({ this[u + it].toInt() and 0xFF }, { this[v + it].toInt() and 0xFF })
                            else -> pixels.chroma({ readPackedComponent(u + it * step, layout) }, { readPackedComponent(v + it * step, layout) })
                        }
                    }
                    lumaOf(pixels, yOffset + row * yStride, layout)
                    pixels.write(out, row * width * 4)
                }
            }
        }
        return
    }
    parallelRowSlices(width, height) { startRow, endRow ->
    for (row in startRow until endRow) {
        val chromaRow = row shr subsampleY
        var outIndex = row * width * 4
        for (column in 0 until width) {
            val chromaColumn = ((column + chromaShift) shr subsampleX).coerceIn(0, chromaWidth - 1)
            val luma = readDeepComponent(yOffset + row * yStride + column * step, layout)
            val chromaB = readDeepComponent(uOffset + chromaRow * chromaStride + chromaColumn * step, layout)
            val chromaR = readDeepComponent(vOffset + chromaRow * chromaStride + chromaColumn * step, layout)
            outIndex = writeToneMapped(out, outIndex, coefficients, toneMap, luma, chromaB, chromaR)
        }
    }
    }
}

private fun ByteArray.convertNv12(
    out: ByteArray,
    width: Int,
    height: Int,
    colorSpace: ColorSpaceInfo,
    layout: PackedSampleLayout,
    toneMap: DisplayLaw? = null,
) {
    val chromaWidth = packedChromaSize(width, subsampling = 1)
    val chromaHeight = packedChromaSize(height, subsampling = 1)
    val step = layout.bytesPerSample
    val yStride = width * step
    val uvStride = chromaWidth * 2 * step
    val uvOffset = yStride * height
    require(size >= uvOffset + uvStride * chromaHeight) {
        "short semiplanar frame: $size bytes for ${width}x$height"
    }
    val coefficients = PackedCoefficients.of(colorSpace)
    val chromaShift = packedChromaSampleShift(colorSpace.chromaLocation, subsampleX = 1)
    if (toneMap == null) {
        val tables = YuvTables.of(colorSpace)
        parallelRowSlices(width, height) { startRow, endRow ->
            tables.withRow(width, subsampleX = 1) { pixels ->
                for (row in startRow until endRow) {
                    if (row == startRow || row and 1 == 0) {
                        val uv = uvOffset + (row shr 1) * uvStride
                        when (layout) {
                            PackedSampleLayout.Eight ->
                                pixels.chroma({ this[uv + it * 2].toInt() and 0xFF }, { this[uv + it * 2 + 1].toInt() and 0xFF })
                            else -> pixels.chroma(
                                { readPackedComponent(uv + it * 2 * step, layout) },
                                { readPackedComponent(uv + (it * 2 + 1) * step, layout) },
                            )
                        }
                    }
                    lumaOf(pixels, row * yStride, layout)
                    pixels.write(out, row * width * 4)
                }
            }
        }
        return
    }
    parallelRowSlices(width, height) { startRow, endRow ->
    for (row in startRow until endRow) {
        var outIndex = row * width * 4
        for (column in 0 until width) {
            val chromaColumn = ((column + chromaShift) shr 1).coerceIn(0, chromaWidth - 1)
            val uv = uvOffset + (row shr 1) * uvStride + chromaColumn * 2 * step
            val luma = readDeepComponent(row * yStride + column * step, layout)
            outIndex = writeToneMapped(
                out, outIndex, coefficients, toneMap, luma, readDeepComponent(uv, layout), readDeepComponent(uv + step, layout),
            )
        }
    }
    }
}

/** One row of luma from [at] on. The eight-bit case has a loop of its own, which the compilers do better with. */
private fun ByteArray.lumaOf(row: YuvRow, at: Int, layout: PackedSampleLayout) = when (layout) {
    PackedSampleLayout.Eight -> row.luma { this[at + it].toInt() and 0xFF }
    PackedSampleLayout.TenLowAligned -> row.luma { readPackedComponent(at + it * 2, PackedSampleLayout.TenLowAligned) }
    PackedSampleLayout.TenHighAligned -> row.luma { readPackedComponent(at + it * 2, PackedSampleLayout.TenHighAligned) }
}

private fun ByteArray.copyPackedRgba(
    out: ByteArray,
    width: Int,
    height: Int,
    components: Int,
    redFirst: Boolean,
) {
    val stride = width * components
    require(size >= stride * height) { "short packed frame: $size bytes for ${width}x$height" }
    if (components == 4 && redFirst) {
        copyInto(out, endIndex = stride * height)
        return
    }
    parallelRowSlices(width, height) { startRow, endRow ->
    for (row in startRow until endRow) {
        var outIndex = row * width * 4
        for (column in 0 until width) {
            val at = row * stride + column * components
            val first = this[at].toInt() and 0xFF
            val green = this[at + 1].toInt() and 0xFF
            val third = this[at + 2].toInt() and 0xFF
            val alpha = if (components == 4) this[at + 3].toInt() and 0xFF else 255
            out[outIndex++] = (if (redFirst) first else third).toByte()
            out[outIndex++] = green.toByte()
            out[outIndex++] = (if (redFirst) third else first).toByte()
            out[outIndex++] = alpha.toByte()
        }
    }
    }
}

/** The top eight bits of a sample. A low-aligned sample with stray bits above its ten reads as the largest code. */
private fun ByteArray.readPackedComponent(offset: Int, layout: PackedSampleLayout): Int =
    if (layout.bytesPerSample == 1) {
        this[offset].toInt() and 0xFF
    } else {
        minOf(((this[offset + 1].toInt() and 0xFF) shl 8 or (this[offset].toInt() and 0xFF)) shr layout.dropBits, 255)
    }

/** A sample on the 8-bit scale with the bits [readPackedComponent] drops kept as a fraction (#731). */
private fun ByteArray.readDeepComponent(offset: Int, layout: PackedSampleLayout): Double =
    if (layout.bytesPerSample == 1) {
        (this[offset].toInt() and 0xFF).toDouble()
    } else {
        ((this[offset + 1].toInt() and 0xFF) shl 8 or (this[offset].toInt() and 0xFF)) / (1 shl layout.dropBits).toDouble()
    }

/** One pixel of an HDR source, with no step cut to a byte before [toneMap] runs. */
private fun writeToneMapped(
    out: ByteArray,
    index: Int,
    coefficients: PackedCoefficients,
    toneMap: DisplayLaw,
    luma: Double,
    chromaB: Double,
    chromaR: Double,
): Int {
    val y = (luma - coefficients.lumaOffset) * coefficients.lumaScale
    val cb = (chromaB - coefficients.chromaZero) * coefficients.chromaScale
    val cr = (chromaR - coefficients.chromaZero) * coefficients.chromaScale
    return toneMap.mapElectrical(
        coefficients.rY * y + coefficients.rCb * cb + coefficients.rCr * cr,
        coefficients.gY * y + coefficients.gCb * cb + coefficients.gCr * cr,
        coefficients.bY * y + coefficients.bCb * cb + coefficients.bCr * cr,
        out,
        index,
    )
}

private fun packedChromaSize(value: Int, subsampling: Int): Int =
    (value + (1 shl subsampling) - 1) shr subsampling

/* Every siting maps to zero ON PURPOSE, mirroring the native converter's rule: nearest-neighbour
 * chroma lookup samples texel x >> subsample whatever the siting metadata says, exactly like the
 * nearest-filtered GPU texture this converter exists to be comparable with. The table names every
 * case rather than collapsing to a bare zero so a NEW siting has to be decided here, not silently
 * inherited; the full reasoning lives beside the native original in SoftwareConverter.native.kt. */
private fun packedChromaSampleShift(location: ChromaLocation, subsampleX: Int): Int {
    val shift = when (location) {
        ChromaLocation.Unspecified,
        ChromaLocation.Left, ChromaLocation.TopLeft, ChromaLocation.BottomLeft -> 0
        ChromaLocation.Center, ChromaLocation.Top, ChromaLocation.Bottom -> 0
    }
    return shift * subsampleX
}

/**
 * The matrix, as the numbers a software conversion uses. The common converter and the native one
 * both read this table, so the two cannot disagree about a matrix.
 */
internal class PackedCoefficients(
    val lumaOffset: Int,
    val lumaScale: Double,
    val chromaScale: Double,
    /**
     * The chroma half of the inverse matrix, all six terms.
     *
     * Four were enough while every matrix was a YCbCr one, where red never reads Cb and blue never
     * reads Cr. YCgCo needs both in both, so it could not be written as four constants at all and
     * silently came out as BT.709.
     */
    val rCb: Double,
    val rCr: Double,
    val gCb: Double,
    val gCr: Double,
    val bCb: Double,
    val bCr: Double,
    /**
     * The luma column and the value that stands for zero on the second and third planes.
     *
     * Every YCbCr matrix adds all of luma to each colour and centres chroma on 128, which is what
     * the defaults say. Identity has no luma and no chroma: its planes hold G, B and R, each one a
     * colour with its own black level, so it needs other values here.
     */
    val rY: Double = 1.0,
    val gY: Double = 1.0,
    val bY: Double = 1.0,
    val chromaZero: Int = 128,
) {
    companion object {
        /**
         * The coefficients below are the full-range ones from each specification. The two range
         * scales convert them to studio range, which is what almost all video uses: luma spans 16 to
         * 235, so it scales by 255/219, and chroma spans 16 to 240, so it scales by 255/224. For
         * BT.709, 1.5748 times 1.138 is 1.793, the studio-range red-from-Cr figure.
         */
        fun of(colorSpace: ColorSpaceInfo): PackedCoefficients {
            val offset = if (colorSpace.fullRange) 0 else 16
            val lumaScale = if (colorSpace.fullRange) 1.0 else 255.0 / 219.0
            val chromaScale = if (colorSpace.fullRange) 1.0 else 255.0 / 224.0
            return when (colorSpace.matrix) {
                ColorMatrix.Bt601, ColorMatrix.Bt470bg, ColorMatrix.Smpte170m -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = 0.0, rCr = 1.402, gCb = -0.344136, gCr = -0.714136, bCb = 1.772, bCr = 0.0,
                )
                ColorMatrix.Smpte240m -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = 0.0, rCr = 1.576, gCb = -0.2266, gCr = -0.4769, bCb = 1.826, bCr = 0.0,
                )
                ColorMatrix.Bt2020Ncl, ColorMatrix.Bt2020Cl -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = 0.0, rCr = 1.4746, gCb = -0.164553, gCr = -0.571353, bCb = 1.8814, bCr = 0.0,
                )
                // R = Y - Cg + Co, G = Y + Cg, B = Y - Cg - Co, with Cg in the Cb slot and Co in
                // the Cr slot. Only reachable at all because red and blue may read Cb and Cr both.
                ColorMatrix.YCgCo -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = -1.0, rCr = 1.0, gCb = 1.0, gCr = 0.0, bCb = -1.0, bCr = -1.0,
                )
                // The planes are G, B and R, in the slots Y, Cb and Cr use. No matrix, only a plane
                // reorder, and studio range scales all three the way it scales luma.
                ColorMatrix.Identity -> PackedCoefficients(
                    offset, lumaScale, chromaScale = lumaScale,
                    rCb = 0.0, rCr = 1.0, gCb = 0.0, gCr = 0.0, bCb = 1.0, bCr = 0.0,
                    rY = 0.0, gY = 1.0, bY = 0.0, chromaZero = offset,
                )
                // ITU-T H.273, MatrixCoefficients 4: KR 0.30 and KB 0.11, close to BT.601 and far
                // from BT.709. Some old NTSC material is tagged this way.
                ColorMatrix.Fcc -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = 0.0, rCr = 1.4, gCb = -0.331864, gCr = -0.711864, bCb = 1.78, bCr = 0.0,
                )
                // BT.709, and the right default for anything unspecified above standard definition;
                // ColorInfo.guessFor in KiteFFmpeg applies that guess before this. Listed rather than
                // caught by an else, so a new entry in the enum is a compile error here instead of
                // silently becoming BT.709. ICtCp is NOT this transform: its inverse needs the PQ
                // curve between two matrices, so it is approximated here and the source warns once.
                ColorMatrix.Bt709, ColorMatrix.Unspecified, ColorMatrix.ICtCp,
                -> PackedCoefficients(
                    offset, lumaScale, chromaScale,
                    rCb = 0.0, rCr = 1.5748, gCb = -0.187324, gCr = -0.468124, bCb = 1.8556, bCr = 0.0,
                )
            }
        }
    }
}

/**
 * Turns whatever the audio decoder produced into interleaved float.
 *
 * The layout depends on the sample format. A planar format holds every sample of channel 0, then
 * every sample of channel 1, and so on. A packed format interleaves them already. Both arrive
 * tightly packed with no padding, which is what KiteFFmpeg's copy guarantees.
 *
 * An integer is divided by 2 to the power of its bits minus 1, as FFmpeg's own conversion does, so
 * its most negative value reads -1.0 and its most positive value reads just under 1.0. That scale
 * is what lets the desktop sink write 16-bit audio back out bit for bit (#260).
 *
 * Audio is copied and video is not. That is not an inconsistency: one second of 48 kHz stereo float
 * is 384 KB, against 187 MB for one second of 1080p60 video, and the engine has to touch every audio
 * sample anyway to resample and mix.
 */
internal fun decodeToFloat(
    bytes: ByteArray,
    info: FrameInfo,
    outChannels: Int = info.channelCount,
    byteCount: Int = bytes.size,
): FloatArray {
    val frames = info.sampleCount
    if (frames <= 0) return FloatArray(0)
    return FloatArray(frames * outChannels.coerceAtLeast(1)).also { decodeToFloatInto(bytes, info, outChannels, it, 0, byteCount) }
}

/**
 * [decodeToFloat] into [into] from [offset], for a caller that reuses one array across buffers.
 *
 * The sample format is looked at once, and each format has a loop of its own (#1313).
 *
 * @param byteCount how much of [bytes] the frame filled, for an array that is larger than the frame.
 */
internal fun decodeToFloatInto(
    bytes: ByteArray,
    info: FrameInfo,
    outChannels: Int,
    into: FloatArray,
    offset: Int,
    byteCount: Int = bytes.size,
) {
    if (info.sampleCount <= 0) return
    when (val format = info.sampleFormat) {
        KiteSampleFormat.U8, KiteSampleFormat.U8p -> eachSample(info, outChannels, into, offset, byteCount, 1) { at ->
            ((bytes[at].toInt() and 0xFF) - 128) / 128f
        }
        KiteSampleFormat.S16, KiteSampleFormat.S16p -> eachSample(info, outChannels, into, offset, byteCount, 2) { at ->
            bytes.leShort(at) / 32_768f
        }
        KiteSampleFormat.S32, KiteSampleFormat.S32p -> eachSample(info, outChannels, into, offset, byteCount, 4) { at ->
            bytes.leInt(at) / 2_147_483_648f
        }
        KiteSampleFormat.Flt, KiteSampleFormat.FltP -> eachSample(info, outChannels, into, offset, byteCount, 4) { at ->
            finiteSample(Float.fromBits(bytes.leInt(at)))
        }
        KiteSampleFormat.Dbl, KiteSampleFormat.DblP -> eachSample(info, outChannels, into, offset, byteCount, 8) { at ->
            finiteSample(Double.fromBits(bytes.leLong(at)).toFloat())
        }
        KiteSampleFormat.S64, KiteSampleFormat.S64p -> eachSample(info, outChannels, into, offset, byteCount, 8) { at ->
            (bytes.leLong(at).toDouble() / 9.223372036854776E18).toFloat()
        }
        else -> error("unsupported sample format ${format.name}")
    }
}

/** Writes each sample that [read] finds, [width] bytes apart, in interleaved order. Inline, so [read] is no call. */
private inline fun eachSample(
    info: FrameInfo,
    outChannels: Int,
    into: FloatArray,
    offset: Int,
    byteCount: Int,
    width: Int,
    read: (at: Int) -> Float,
) {
    val frames = info.sampleCount
    val channels = outChannels.coerceAtLeast(1)
    val sourceChannels = info.channelCount.coerceAtLeast(1)
    val planar = info.sampleFormat.isPlanar
    for (channel in 0 until channels) {
        // A mono source feeding a stereo device plays in both channels rather than leaving one silent.
        val sourceChannel = if (channel < sourceChannels) channel else 0
        var at = (if (planar) sourceChannel * frames else sourceChannel) * width
        val step = (if (planar) 1 else sourceChannels) * width
        for (frame in 0 until frames) {
            if (at + width > byteCount) break
            into[offset + frame * channels + channel] = read(at)
            at += step
        }
    }
}

/**
 * One array for the bytes of a decoder's frames, filled again for each (#1313). A reader that finds it
 * taken, because another thread reads a frame at the same moment, uses an array of its own.
 */
internal class PlaneBytes {
    private val kept = atomic<ByteArray?>(null)

    /** Copies the samples of [frame] and gives [read] the array and how much of it they fill. */
    inline fun <T> of(frame: KiteFrame, read: (bytes: ByteArray, count: Int) -> T): T {
        val bytes = take(frame.planesByteCount())
        try {
            return read(bytes, frame.copyPlanesInto(bytes))
        } finally {
            put(bytes)
        }
    }

    fun take(size: Int): ByteArray = kept.getAndSet(null)?.takeIf { it.size >= size } ?: ByteArray(size)

    fun put(bytes: ByteArray) {
        kept.value = bytes
    }
}

private fun ByteArray.leShort(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) or (this[offset + 1].toInt() shl 8)).toShort().toInt()

private fun ByteArray.leInt(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)

private fun ByteArray.leLong(offset: Int): Long =
    (leInt(offset).toLong() and 0xFFFFFFFFL) or (leInt(offset + 4).toLong() shl 32)

/**
 * [value], or silence when it is not finite. A float file can carry NaN or an infinity, damaged or
 * on purpose, and one of them stopped the desktop sound outright, so the engine takes no nonfinite
 * sample from a decoder (#716). An integer format cannot hold one.
 */
internal fun finiteSample(value: Float): Float = if (value.isFinite()) value else 0f
