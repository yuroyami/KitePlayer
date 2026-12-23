package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Standard range BT.2020 comes out in the colours of the file and not washed out (#1404). */
class StandardGamutTest {

    private val wide = ColorSpaceInfo(
        matrix = ColorMatrix.Bt2020Ncl, primaries = ColorPrimaries.Bt2020, transfer = ColorTransfer.Bt709, fullRange = true,
    )

    private fun rgba(vararg rgb: Int) = ByteArray(4) { if (it == 3) -1 else rgb[it].toByte() }

    private fun converted(
        bytes: ByteArray,
        colorSpace: ColorSpaceInfo = wide,
        format: PlayerPixelFormat = PlayerPixelFormat.Rgba,
        width: Int = 1,
        height: Int = 1,
    ): List<Int> = tightlyPackedToRgba(bytes, width, height, format, colorSpace).take(4).map { it.toInt() and 0xFF }

    private fun assertNear(expected: List<Int>, actual: List<Int>, tolerance: Int = 2) {
        assertTrue(expected.indices.all { abs(expected[it] - actual[it]) <= tolerance }, "expected $expected, got $actual")
    }

    /** The BT.2020 numbers of a BT.709 red, green and grass become those colours again. */
    @Test
    fun theColoursOfTheFileComeBack() {
        assertNear(listOf(255, 0, 0, 255), converted(rgba(202, 59, 19)), tolerance = 6)
        assertNear(listOf(0, 255, 0, 255), converted(rgba(145, 245, 69)), tolerance = 8)
        assertNear(listOf(76, 140, 51, 255), converted(rgba(101, 136, 64)))
    }

    @Test
    fun aGreyKeepsItsValue() {
        for (level in 0..255) assertEquals(listOf(level, level, level, 255), converted(rgba(level, level, level)))
    }

    /** A deep source changes before it is cut to 8 bits, and lands where the 8-bit one does. */
    @Test
    fun aTenBitPictureLandsWhereAnEightBitOneDoes() {
        val eight = byteArrayOf(120, 124, 118, 121, 96, 110)
        val ten = ByteArray(12) { if (it % 2 == 0) ((eight[it / 2].toInt() shl 2) and 0xFF).toByte() else (eight[it / 2].toInt() shr 6).toByte() }
        assertNear(
            converted(eight, format = PlayerPixelFormat.Yuv420p, width = 2, height = 2),
            converted(ten, format = PlayerPixelFormat.Yuv420p10le, width = 2, height = 2),
        )
    }

    @Test
    fun otherPicturesAreLeftBitExact() {
        val colour = rgba(202, 59, 19)
        assertEquals(listOf(202, 59, 19, 255), converted(colour, wide.copy(primaries = ColorPrimaries.Bt709)))
        // No HDR was rolled off, so nothing says so.
        assertFalse(toneMapsHdrColor(wide))
    }
}
