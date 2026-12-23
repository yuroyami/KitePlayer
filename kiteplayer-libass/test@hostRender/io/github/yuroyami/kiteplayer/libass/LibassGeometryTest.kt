package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The shape and the place of what libass draws, for the outputs and the videos a player meets. */
class LibassGeometryTest {

    private val square = "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\an7\\pos(270,130)\\bord0\\shad0\\p1}m 0 0 l 100 0 100 100 0 100"
    private val text = "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,HHHH"

    private fun draw(line: String, frame: TypesetFrame): List<OverlayImage> = LibassTypesetter().use { typesetter ->
        typesetter.openDocument((TypesetCorpus.header + line + "\n").encodeToByteArray())
        assertNotNull(typesetter.render(2_000, frame)).also { assertTrue(it.isNotEmpty(), "nothing was drawn") }
    }

    private fun width(images: List<OverlayImage>) = images.maxOf { it.x + it.bitmap.width } - images.minOf { it.x }

    private fun height(images: List<OverlayImage>) = images.maxOf { it.y + it.bitmap.height } - images.minOf { it.y }

    /** A 16:9 picture that fills a 20:9 surface is cropped by 135 lines at the top and the bottom (#1343). */
    @Test
    fun aSquareStaysASquareWhenThePictureFillsAWiderScreen() {
        val filled = TypesetFrame(2400, 1080, 1920, 1080, marginTop = -135, marginBottom = -135)
        val sign = draw(square, filled)
        assertTrue(abs(width(sign) - height(sign)) <= 2, "the square is ${width(sign)} by ${height(sign)}")
        val line = draw(text, filled)
        assertTrue(line.maxOf { it.y + it.bitmap.height } <= 1080, "the dialogue left the part that shows")
    }

    /** A DVD stores 720 by 576 pixels and shows them 1024 wide, so its text is 64/45 as wide (#1344). */
    @Test
    fun theTextOfAnAnamorphicVideoIsAsWideAsItsPicture() {
        val shown = TypesetFrame(1920, 1080, 1024, 576)
        val square = width(draw(text, shown))
        val stored = width(draw(text, shown.copy(storageWidth = 720, storageHeight = 576)))
        assertTrue(abs(stored - square * 64 / 45f) <= 6, "$square px with square pixels, $stored px stored narrow")
    }
}
