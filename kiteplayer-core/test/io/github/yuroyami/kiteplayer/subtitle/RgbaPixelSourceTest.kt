@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** A bitmap whose pixels live outside the Kotlin heap builds them only when read (#898). */
class RgbaPixelSourceTest {

    private class CountingSource(private val bytes: ByteArray) : RgbaPixelSource {
        var copies = 0
        override fun copyInto(destination: ByteArray, destinationOffset: Int) {
            copies++
            bytes.copyInto(destination, destinationOffset)
        }
    }

    @Test
    fun `a bitmap from a source copies nothing until its pixels are read`() {
        val ramp = ByteArray(2 * 2 * 4) { (it * 17).toByte() }
        val source = CountingSource(ramp)
        val bitmap = rgbaBitmapFromSource(2, 2, source)
        assertSame(source, bitmap.source)
        assertEquals(0, source.copies, "making the bitmap built its pixels")
        assertContentEquals(ramp, bitmap.pixels)
        assertSame(bitmap.pixels, bitmap.pixels, "a second read built the array again")
        assertEquals(1, source.copies)
    }

    @Test
    fun `a bitmap from an array has no source`() {
        val pixels = ByteArray(4)
        val bitmap = RgbaBitmap(1, 1, pixels)
        assertNull(bitmap.source)
        assertSame(pixels, bitmap.pixels)
    }

    @Test
    fun `a source bitmap still refuses an empty size`() {
        assertFailsWith<IllegalArgumentException> { rgbaBitmapFromSource(0, 4, CountingSource(ByteArray(0))) }
    }
}
