package io.github.yuroyami.kiteplayer.libass

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/** The buffer that the driver packs a picture into, read without a libass (#1378). */
class PackedOverlayTest {
    private fun packed(vararg header: Int, blob: ByteArray = ByteArray(0)): ByteArray =
        ByteArray(header.size * 4) { (header[it / 4] shr (it % 4 * 8)).toByte() } + blob

    /** Two pixels of a half transparent orange, one full and one at a third. */
    private val orange = byteArrayOf(0xF0.toByte(), 0x80.toByte(), 0x20, 0x80.toByte(), 0xFF.toByte(), 85)

    @Test
    fun aRegionIsOneColourAndItsCoverage() {
        val image = unpackOverlay(packed(1, 7, 9, 2, 1, 6, blob = orange)).single()
        assertEquals(7 to 9, image.x to image.y)
        val coverage = assertNotNull(image.bitmap.coverage)
        assertEquals(0x80F08020.toInt(), coverage.color)
        assertContentEquals(byteArrayOf(-1, 85), coverage.bytes)
        // The alpha is 85 * 128 / 255 = 42, and each colour is multiplied by it.
        assertContentEquals(byteArrayOf(120, 64, 16, 0x80.toByte(), 39, 21, 5, 42), image.bitmap.pixels)
    }

    @Test
    fun aKeptRegionIsTheBitmapOfThePictureBefore() {
        val before = unpackOverlay(packed(1, 7, 9, 2, 1, 6, blob = orange))
        val after = unpackOverlay(packed(1, 8, 9, 2, 1, -1), before).single()
        assertSame(before.single().bitmap, after.bitmap)
        assertEquals(8, after.x)
    }

    /** The driver gives one blended region for a picture whose regions would take too much memory. */
    @Test
    fun aRegionOfFourBytesForEachPixelIsRgba() {
        val rgba = ByteArray(8) { it.toByte() }
        val bitmap = unpackOverlay(packed(1, 0, 0, 2, 1, 8, blob = rgba)).single().bitmap
        assertContentEquals(rgba, bitmap.pixels)
        assertEquals(null, bitmap.coverage)
    }

    @Test
    fun aRegionOfAnotherSizeIsRefused() {
        assertFailsWith<IllegalArgumentException> { unpackOverlay(packed(1, 0, 0, 2, 1, 7, blob = ByteArray(7))) }
        assertFailsWith<IllegalArgumentException> { unpackOverlay(packed(1, 0, 0, 2, 1, 6, blob = ByteArray(5))) }
    }
}
