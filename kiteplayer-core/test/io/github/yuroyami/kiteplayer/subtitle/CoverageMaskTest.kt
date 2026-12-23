package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** An overlay image of one colour, which a renderer reads as coverage or as plain pixels (#1378). */
class CoverageMaskTest {
    /** Every coverage in every one of these colours, against the four divisions that the driver did. */
    @Test
    fun thePixelsAreTheColourAtEachCoverage() {
        for (color in intArrayOf(0x80FF6633.toInt(), 0xFFFFFFFF.toInt(), 0x01204080, 0x00FFFFFF, 0xC8010203.toInt())) {
            val mask = CoverageMask(ByteArray(256) { it.toByte() }, color)
            val expected = ByteArray(256 * 4) { at ->
                val alpha = (at / 4) * (color ushr 24) / 255
                when (at % 4) {
                    0 -> (color ushr 16 and 0xFF) * alpha / 255
                    1 -> (color ushr 8 and 0xFF) * alpha / 255
                    2 -> (color and 0xFF) * alpha / 255
                    else -> alpha
                }.toByte()
            }
            val bitmap = RgbaBitmap(16, 16, mask)
            assertSame(mask, bitmap.coverage)
            assertContentEquals(expected, bitmap.pixels)
            assertSame(bitmap.pixels, bitmap.pixels, "a second read built the array again")
        }
    }

    @Test
    fun aBitmapOfPixelsHasNoCoverage() {
        assertNull(RgbaBitmap(1, 1, ByteArray(4)).coverage)
    }

    /** A longer array is allowed, as it is for pixels. */
    @Test
    fun onlyTheRowsOfTheBitmapAreRead() {
        assertEquals(2 * 1 * 4, RgbaBitmap(2, 1, CoverageMask(ByteArray(9), -1)).pixels.size)
        assertFailsWith<IllegalArgumentException> { RgbaBitmap(2, 2, CoverageMask(ByteArray(3), -1)) }
        assertFailsWith<IllegalArgumentException> { RgbaBitmap(0, 2, CoverageMask(ByteArray(3), -1)) }
    }
}
