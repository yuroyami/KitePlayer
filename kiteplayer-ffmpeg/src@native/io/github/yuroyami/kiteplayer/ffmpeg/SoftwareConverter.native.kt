@file:OptIn(KiteFFmpegLowLevelApi::class, ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.toneMapPeakNits
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.withPlanes
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get

/**
 * Turns a decoded frame into RGBA, on the CPU.
 *
 * This is the tier 0 renderer path, and it ships rather than being a
 * placeholder. It is the reference every GPU renderer is checked against, and it is the fallback when
 * a GPU path fails. At 1080p it costs a few milliseconds of CPU per frame, which is too much for
 * comfortable playback and fine for a screenshot, a thumbnail strip or a correctness test.
 *
 * ### What it has to get right
 *
 * Four things, and each one is visible when wrong:
 *
 * - **The row pitch.** A plane's rows are almost never exactly `width` bytes apart. Assuming they are
 *   produces an image that skews diagonally, and it is the most common first bug in a video pipeline.
 *   The pitch comes from the frame rather than being computed.
 * - **The matrix.** BT.601 and BT.709 differ enough that using one for the other shifts every hue,
 *   worst on saturated reds.
 * - **The range.** Video is usually studio range, where 16 is black and 235 is white. Treating it as
 *   full range turns blacks grey and clips whites.
 * - **The bit alignment.** A ten bit component sits either in the low ten bits of its word or in the
 *   high ten, and the two are sixteen times apart. Guessing produces a picture that is entirely white
 *   or entirely black.
 *
 * Chroma upsampling here is nearest neighbour, which is tier 0's deliberate limit. The Metal renderer
 * samples chroma bilinearly, offset by the declared siting, so a comparison of the two pictures needs
 * a tolerance at every chroma edge. Bilinear chroma is a tier 1 improvement here, and it is the point
 * at which the declared chroma location starts to change the picture; see [YuvRow] for why nearest
 * neighbour does not care.
 */
public object SoftwareConverter {

    /**
     * Converts [frame] to tightly packed RGBA, one byte per component, no row padding.
     *
     * @return `width * height * 4` bytes.
     * @throws IllegalArgumentException when the pixel format is not one this converter handles.
     * @throws IllegalStateException when the frame lives in hardware memory.
     */
    public fun toRgba(frame: KiteFFmpegVideoFrame): ByteArray = toRgba(frame, reuse = null)

    /**
     * [toRgba] into [reuse] when it is exactly `width * height * 4` bytes, and into a new array
     * otherwise (#840). The bytes are overwritten in place, so the caller must be done with them.
     */
    public fun toRgba(frame: KiteFFmpegVideoFrame, reuse: ByteArray?): ByteArray {
        val width = frame.size.width
        val height = frame.size.height
        require(width > 0 && height > 0) { "frame has no dimensions: ${width}x$height" }

        // A VideoToolbox frame converts through its downloaded software twin: the twin
        // carries the REAL pixel format (nv12) where the wrapper honestly says Opaque, and
        // av_frame_copy_props preserved the colour metadata, so the wrapper's colorSpace holds.
        // Hardware kinds that cannot be read back refuse inside readableFrame.
        val format = if (frame.hardwareSurface == null) {
            frame.pixelFormat
        } else {
            frame.readableFrame().info.pixelFormat.toPlayerFormat()
        }

        val out = reuse?.takeIf { it.size == width * height * 4 } ?: ByteArray(width * height * 4)
        // A 10-bit source is tone mapped inside the conversion, before any cut to 8 bits (#731).
        val toneMap = displayLawOrNull(frame.colorSpace, frame.toneMapPeakNits)
        var mappedDeep = false
        when (format) {
            PlayerPixelFormat.Yuv420p ->
                frame.convertPlanarYuv(out, subsampleX = 1, subsampleY = 1, layout = SampleLayout.Eight)
            PlayerPixelFormat.Yuv422p ->
                frame.convertPlanarYuv(out, subsampleX = 1, subsampleY = 0, layout = SampleLayout.Eight)
            PlayerPixelFormat.Yuv444p ->
                frame.convertPlanarYuv(out, subsampleX = 0, subsampleY = 0, layout = SampleLayout.Eight)
            PlayerPixelFormat.Yuv420p10le -> frame.convertPlanarYuv(
                out, subsampleX = 1, subsampleY = 1, layout = SampleLayout.TenLowAligned, toneMap = toneMap,
            ).also { mappedDeep = true }
            PlayerPixelFormat.Yuv422p10le -> frame.convertPlanarYuv(
                out, subsampleX = 1, subsampleY = 0, layout = SampleLayout.TenLowAligned, toneMap = toneMap,
            ).also { mappedDeep = true }
            PlayerPixelFormat.Nv12 -> frame.convertNv12(out, layout = SampleLayout.Eight)
            PlayerPixelFormat.P010le -> frame.convertNv12(out, layout = SampleLayout.TenHighAligned, toneMap = toneMap)
                .also { mappedDeep = true }
            PlayerPixelFormat.Rgba -> frame.copyPacked(out, sourceComponents = 4, redFirst = true)
            PlayerPixelFormat.Bgra -> frame.copyPacked(out, sourceComponents = 4, redFirst = false)
            PlayerPixelFormat.Rgb24 -> frame.copyPacked(out, sourceComponents = 3, redFirst = true)
            else -> throw IllegalArgumentException(
                "tier 0 cannot convert $format. A hardware frame needs its matching " +
                    "renderer, and an unusual software format needs a filter graph first.",
            )
        }
        // The software half of the HDR-to-SDR law, the same hook the packed common
        // path runs: this converter used to skip it, so the same public API
        // returned washed-out pixels here and tone-mapped ones on the JVM. SDR frames answer
        // null and stay bit-exact.
        if (!mappedDeep) toneMap?.mapInPlace(out)
        return out
    }

    /**
     * Whether [toRgba] will roll a frame with this colour off to SDR.
     *
     * A renderer publishes `RendererEvent.ToneMapEngaged` on the strength of THIS, never on the
     * strength of the stream's metadata: a renderer that shows HDR as HDR must stay quiet, and
     * asking the converter is the only way to tell the two apart.
     */
    public fun toneMapsHdr(colorSpace: ColorSpaceInfo): Boolean = toneMapsHdrColor(colorSpace)


    private fun KiteFFmpegVideoFrame.convertPlanarYuv(
        out: ByteArray,
        subsampleX: Int,
        subsampleY: Int,
        layout: SampleLayout,
        toneMap: DisplayLaw? = null,
    ) {
        val width = size.width
        val height = size.height
        val tables = YuvTables.of(colorSpace, forLaw = toneMap != null)
        val cut = WordCut(layout.dropBits, tables)

        readableFrame().withPlanes { planes, strides, _ ->
            require(planes.size >= 3) { "a planar YUV frame needs three planes, got ${planes.size}" }
            val y = planes[0]
            val u = planes[1]
            val v = planes[2]
            val yStride = strides[0]
            val uStride = strides[1]
            val vStride = strides[2]

            // Rows are independent, so the slices write disjoint parts of out, and the lease keeps
            // the planes alive until the last slice returns (#247).
            parallelRowSlices(width, height) { startRow, endRow ->
                tables.withRow(width, subsampleX) { pixels ->
                    for (row in startRow until endRow) {
                        // The last row of chroma still holds for an odd row of a subsampled picture.
                        if (row == startRow || subsampleY == 0 || row and 1 == 0) {
                            val uRow = (row shr subsampleY) * uStride
                            val vRow = (row shr subsampleY) * vStride
                            if (layout == SampleLayout.Eight) pixels.chroma({ u[uRow + it].toInt() }, { v[vRow + it].toInt() })
                            else pixels.chroma({ wordAt(u, uRow + it * 2, cut) }, { wordAt(v, vRow + it * 2, cut) })
                        }
                        luma(pixels, y, row * yStride, layout, cut)
                        pixels.write(out, row * width * 4, toneMap)
                    }
                }
            }
        }
    }

    private fun KiteFFmpegVideoFrame.convertNv12(out: ByteArray, layout: SampleLayout, toneMap: DisplayLaw? = null) {
        val width = size.width
        val height = size.height
        val tables = YuvTables.of(colorSpace, forLaw = toneMap != null)
        val cut = WordCut(layout.dropBits, tables)

        readableFrame().withPlanes { planes, strides, _ ->
            require(planes.size >= 2) { "an NV12 frame needs two planes, got ${planes.size}" }
            val y = planes[0]
            val uv = planes[1]
            val yStride = strides[0]
            val uvStride = strides[1]

            parallelRowSlices(width, height) { startRow, endRow ->
                tables.withRow(width, subsampleX = 1) { pixels ->
                    for (row in startRow until endRow) {
                        if (row == startRow || row and 1 == 0) {
                            val uvRow = (row shr 1) * uvStride
                            if (layout == SampleLayout.Eight) {
                                pixels.chroma({ uv[uvRow + it * 2].toInt() }, { uv[uvRow + it * 2 + 1].toInt() })
                            } else {
                                pixels.chroma({ wordAt(uv, uvRow + it * 4, cut) }, { wordAt(uv, uvRow + it * 4 + 2, cut) })
                            }
                        }
                        luma(pixels, y, row * yStride, layout, cut)
                        pixels.write(out, row * width * 4, toneMap)
                    }
                }
            }
        }
    }

    private fun KiteFFmpegVideoFrame.copyPacked(out: ByteArray, sourceComponents: Int, redFirst: Boolean) {
        val width = size.width
        val height = size.height
        readableFrame().withPlanes { planes, strides, _ ->
            require(planes.isNotEmpty()) { "a packed frame needs one plane" }
            val source = planes[0]
            val stride = strides[0]
            parallelRowSlices(width, height) { startRow, endRow ->
                for (row in startRow until endRow) {
                    val sourceRow = row * stride
                    var outIndex = row * width * 4
                    for (column in 0 until width) {
                        val at = sourceRow + column * sourceComponents
                        val first = source[at].toInt() and 0xFF
                        val green = source[at + 1].toInt() and 0xFF
                        val third = source[at + 2].toInt() and 0xFF
                        val alpha = if (sourceComponents == 4) source[at + 3].toInt() and 0xFF else 255
                        out[outIndex++] = (if (redFirst) first else third).toByte()
                        out[outIndex++] = green.toByte()
                        out[outIndex++] = (if (redFirst) third else first).toByte()
                        out[outIndex++] = alpha.toByte()
                    }
                }
            }
        }
    }

    /**
     * How one component sits in memory, which is not decided by its bit depth alone.
     *
     * Ten bit formats come in two shapes and they are not interchangeable. `yuv420p10le` is
     * low aligned: the ten bits sit in the low ten of a 16-bit little endian word and the top six are
     * zero. `p010le` is high aligned: the ten bits sit in the TOP ten and the low six are zero, which
     * is what the hardware decoders that produce it want. Reading one as the other is not a rounding
     * difference. A high aligned word read as low aligned comes out sixteen times too large and
     * clamps to white almost everywhere; a low aligned word read as high aligned comes out sixteen
     * times too small and the picture goes black.
     */
    private enum class SampleLayout(val dropBits: Int) {
        /** One byte per component, nothing to shift. */
        Eight(0),

        /** Ten bits in the low ten of a 16-bit word: keep the top eight of the ten, drop two. */
        TenLowAligned(2),

        /** Ten bits in the high ten of a 16-bit word: the high byte already is the top eight. */
        TenHighAligned(8),
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun wordAt(plane: CPointer<UByteVar>, at: Int, cut: WordCut): Int =
        cut.of(plane[at].toInt(), plane[at + 1].toInt())

    /** One row of luma from [at] on. */
    private fun luma(row: YuvRow, plane: CPointer<UByteVar>, at: Int, layout: SampleLayout, cut: WordCut) {
        if (layout == SampleLayout.Eight) row.luma { plane[at + it].toInt() } else row.luma { wordAt(plane, at + it * 2, cut) }
    }
}
