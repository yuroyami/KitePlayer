package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which parts of an overlay a renderer makes again, and which it gives back (#1378). */
class OverlayPartsTest {
    private val built = mutableListOf<Int>()
    private val released = mutableListOf<Int>()
    private val parts = OverlayParts<Int>(release = { released += it }) { bitmap ->
        if (bitmap.width == 1) null else built.size.also { built += it }
    }

    private fun bitmap(width: Int = 2) = RgbaBitmap(width, 1, ByteArray(width * 4))

    private fun show(vararg bitmaps: RgbaBitmap) = parts.update(bitmaps.map { OverlayImage(0, 0, it) })

    @Test
    fun onlyTheBitmapsThatChangedAreBuiltAgain() {
        val (a, b, c) = List(3) { bitmap() }
        assertEquals(listOf<Int?>(0, 1), show(a, b))
        assertEquals(listOf<Int?>(2, 1), show(c, b))
        assertEquals(listOf(0), released)
        assertEquals(listOf<Int?>(1, 2), show(b, c), "a change of order builds nothing")
        parts.clear()
        assertEquals(listOf(0, 1, 2), released)
    }

    @Test
    fun oneBitmapInTwoPlacesHasAPartForEach() {
        val a = bitmap()
        assertEquals(listOf<Int?>(0, 1), show(a, a))
        assertEquals(listOf<Int?>(0), show(a))
        assertEquals(listOf(1), released)
    }

    @Test
    fun aBitmapThatCannotBeDrawnHasNoPart() {
        assertEquals(listOf(null, 0), show(bitmap(width = 1), bitmap()))
        parts.clear()
        assertEquals(listOf(0), released)
    }
}
