package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The pictures of an external file stay packed until they are drawn, and unpack to the same bytes (#1094). */
class PackedPictureTest {

    private fun rgba(width: Int, height: Int, color: (Int) -> Int): ByteArray {
        val out = ByteArray(width * height * 4)
        for (pixel in 0 until width * height) for (byte in 0..3) out[pixel * 4 + byte] = (color(pixel) shr (byte * 8)).toByte()
        return out
    }

    @Test
    fun aPictureUnpacksToTheBytesItWasMadeOf() {
        val random = Random(1094)
        // Long runs, single pixels, a row of singles longer than one count holds, and all of them mixed.
        val pictures = listOf<(Int) -> Int>(
            { 0 },
            { it % 200 },
            { if (it % 7 < 3) it % 3 else 0x7FFF0000 },
            { if (it < 1_000) random.nextInt(4) else 5 },
            { it / 130 % 256 },
        )
        for (color in pictures) {
            val pixels = rgba(300, 9, color)
            val bitmap = packedBitmap(300, 9, pixels.copyOf(), UnpackedPictures())
            assertNotNull(bitmap.source, "the picture was not packed")
            assertContentEquals(pixels, bitmap.pixels)
            assertSame(bitmap.pixels, bitmap.pixels, "the picture on the screen is unpacked at every read")
        }
        assertContentEquals(rgba(1, 1) { -1 }, packedBitmap(1, 1, rgba(1, 1) { -1 }, UnpackedPictures()).pixels)
    }

    @Test
    fun onlyTheLastPicturesStayUnpacked() {
        val shared = UnpackedPictures()
        val bitmaps = List(6) { at -> packedBitmap(8, 8, rgba(8, 8) { at }, shared) }
        val first = bitmaps.first().pixels
        assertSame(first, bitmaps.first().pixels)
        bitmaps.drop(1).forEach { it.pixels }
        assertNull(shared.of(assertNotNull(bitmaps.first().source)), "an old picture stayed in memory")
        assertContentEquals(first, bitmaps.first().pixels)
    }

    @Test
    fun aPictureWithMoreColoursThanAPaletteHoldsStaysAsItIs() {
        val pixels = rgba(300, 1) { it }
        val bitmap = packedBitmap(300, 1, pixels, UnpackedPictures())
        assertNull(bitmap.source)
        assertSame(pixels, bitmap.pixels)
    }

    @Test
    fun aPictureShownAgainTakesNoMemoryOfItsOwn() {
        val unpacked = UnpackedPictures()
        val runs = ByteArray(1_000) { it.toByte() }
        val kept = unpacked.shared(runs)
        kotlin.test.assertSame(kept, unpacked.shared(runs.copyOf()))
        kotlin.test.assertNotSame(kept, unpacked.shared(ByteArray(1_000)))
        kotlin.test.assertFalse(isPicture(20_000, 20_000))
        kotlin.test.assertTrue(isPicture(8_192, 4_320))
    }
}
