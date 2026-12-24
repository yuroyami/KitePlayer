package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** The laws with their tables against the same laws worked out in doubles for each pixel (#1739). */
class DisplayLawExactTest {
    private val random = Random(1739)

    @Test
    fun pqGivesTheExactLawsBytes() {
        for (peak in listOf(null, 400f, 4000f)) {
            check(ColorTransfer.Pq, peak) { e -> tone(e.map { HdrToneMap.pqDecode(it) * 10_000.0 }, peak?.toDouble() ?: 1000.0) }
        }
    }

    @Test
    fun hlgGivesTheExactLawsBytes() = check(ColorTransfer.Hlg, null) { e ->
        val scene = e.map { if (it <= 0.5) it * it / 3.0 else (exp((it - 0.55991073) / 0.17883277) + 0.28466892) / 12.0 }
        val factor = 1000.0 * (0.2627 * scene[0] + 0.6780 * scene[1] + 0.0593 * scene[2]).pow(0.2)
        tone(scene.map { it * factor }, 1000.0)
    }

    @Test
    fun wideStandardRangeGivesTheExactLawsBytes() = check(ColorTransfer.Bt709, null) { e ->
        val light = toBt709(e.map { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) })
        Shown(light) { if (it <= 0.0031308) it * 12.92 else 1.055 * it.pow(1.0 / 2.4) - 0.055 }
    }

    @Test
    fun aGreyOfStandardRangeKeepsItsByte() {
        val greys = ByteArray(256 * 4) { (it / 4).toByte() }
        val expected = greys.copyOf()
        StandardGamut.mapInPlace(greys)
        assertContentEquals(expected, greys)
    }

    @Test
    fun theLawOverBytesLeavesAlphaAlone() {
        val rgba = random.nextBytes(5000 * 4)
        val alpha = ByteArray(5000) { rgba[it * 4 + 3] }
        HdrToneMap.forColorSpaceOrNull(ColorSpaceInfo(transfer = ColorTransfer.Pq))!!.mapInPlace(rgba)
        assertContentEquals(alpha, ByteArray(5000) { rgba[it * 4 + 3] })
    }

    /** Linear light for the screen, and its curve. */
    private class Shown(val light: List<Double>, val curve: (Double) -> Double)

    private fun toBt709(c: List<Double>) = listOf(
        1.6605 * c[0] - 0.5876 * c[1] - 0.0728 * c[2],
        -0.1246 * c[0] + 1.1329 * c[1] - 0.0083 * c[2],
        -0.0182 * c[0] - 0.1006 * c[1] + 1.1187 * c[2],
    ).map { it.coerceAtLeast(0.0) }

    private fun tone(nits: List<Double>, peak: Double): Shown {
        val c = toBt709(nits)
        val luma = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
        val ratio = if (luma > 1e-4) HdrToneMap.eetfNits(minOf(luma, peak), peak) / luma else 1.0
        return Shown(c.map { it * ratio / 203.0 }) { it.pow(1.0 / 2.2) }
    }

    /** Converts a noisy 10-bit picture, and holds each byte against [law], which takes electrical values from 0 to 1. */
    private fun check(transfer: ColorTransfer, peak: Float?, law: (List<Double>) -> Shown) {
        val width = 256
        val height = 64
        val space = ColorSpaceInfo(
            matrix = ColorMatrix.Bt2020Ncl, primaries = ColorPrimaries.Bt2020, transfer = transfer, fullRange = false,
        )
        val y = IntArray(width * height) { random.nextInt(1024) }
        // Half of the picture near grey, as most of a real one is, and half of any colour.
        val chroma = IntArray(width * height) { if (it % 2 == 0) random.nextInt(462, 562) else random.nextInt(1024) }
        val codes = y + chroma
        val bytes = ByteArray(codes.size * 2) { (if (it % 2 == 0) codes[it / 2] else codes[it / 2] shr 8).toByte() }
        val out = tightlyPackedToRgba(bytes, width, height, PlayerPixelFormat.Yuv422p10le, space, hdrPeakNits = peak)
        val c = PackedCoefficients.of(space)
        for (pixel in 0 until width * height) {
            val sample = pixel / 2
            val luma = (y[pixel] / 4.0 - c.lumaOffset) * c.lumaScale
            val cb = (chroma[sample] / 4.0 - c.chromaZero) * c.chromaScale
            val cr = (chroma[width * height / 2 + sample] / 4.0 - c.chromaZero) * c.chromaScale
            val shown = law(
                listOf(
                    c.rY * luma + c.rCb * cb + c.rCr * cr,
                    c.gY * luma + c.gCb * cb + c.gCr * cr,
                    c.bY * luma + c.bCb * cb + c.bCr * cr,
                ).map { (it / 255.0).coerceIn(0.0, 1.0) },
            )
            for (channel in 0 until 3) {
                val light = shown.light[channel].coerceIn(0.0, 1.0)
                val byte = out[pixel * 4 + channel].toInt() and 0xFF
                // Near black one byte is less light than the rounding of a bright channel beside it.
                val near = abs(byte - shown.curve(light) * 255.0) <= 0.75 ||
                    abs(byte / 255.0 - shown.curve(light + LEAST)) <= abs(shown.curve(light + LEAST) - shown.curve(maxOf(light - LEAST, 0.0)))
                assertTrue(near, "$transfer peak $peak: channel $channel is $byte, not ${shown.curve(light) * 255.0}")
            }
            assertTrue(out[pixel * 4 + 3] == (-1).toByte(), "opaque")
        }
    }

    private companion object {
        /** Light that no one sees beside a bright channel: a two thousandth of white. */
        const val LEAST = 0.0005
    }
}
