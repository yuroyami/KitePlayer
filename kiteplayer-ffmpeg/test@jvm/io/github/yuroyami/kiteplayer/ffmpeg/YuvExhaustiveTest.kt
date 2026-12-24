package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.test.Test
import kotlin.test.fail

/** All 16,777,216 codes of a pixel, for every matrix and range. It takes a few seconds, so it runs on the JVM alone. */
class YuvExhaustiveTest {
    @Test
    fun theFixedPointTablesRoundEveryCodeToItsNearestByte() {
        // One picture for each luma code, with every pair of chroma codes in it.
        val planes = ByteArray(256 * 256 * 3)
        for (at in 0 until 256 * 256) {
            planes[256 * 256 + at] = (at shr 8).toByte()
            planes[256 * 256 * 2 + at] = at.toByte()
        }
        val out = ByteArray(256 * 256 * 4)
        for (space in ColorMatrix.entries.flatMap { listOf(ColorSpaceInfo(matrix = it, fullRange = false), ColorSpaceInfo(matrix = it, fullRange = true)) }) {
            val c = PackedCoefficients.of(space)
            for (luma in 0..255) {
                planes.fill(luma.toByte(), 0, 256 * 256)
                tightlyPackedToRgba(planes, 256, 256, PlayerPixelFormat.Yuv444p, space, into = out)
                for (at in 0 until 256 * 256) {
                    if (!holdsPixel(c, luma, at shr 8, at and 0xFF, out, at * 4)) fail("codes $luma, ${at shr 8}, ${at and 0xFF} of $space")
                }
            }
        }
    }
}
