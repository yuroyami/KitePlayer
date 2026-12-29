package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PictureOrientation
import io.github.yuroyami.kiteplayer.spi.PictureArea
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlackBarsTest {
    private val bars = BlackBars()

    /** Shows [times] pictures of 192 by 108, whose light at a point is what [light] says. */
    private fun show(times: Int, light: (x: Int, y: Int) -> Int) {
        val lines = ByteArray(BlackBars.POINTS * 108 * 4)
        val stacks = ByteArray(192 * BlackBars.POINTS * 4)
        for (y in 0 until 108) for (at in 0 until BlackBars.POINTS) lines.fill(light(at * 12 + 6, y).toByte(), (y * 16 + at) * 4, (y * 16 + at) * 4 + 4)
        for (at in 0 until BlackBars.POINTS) for (x in 0 until 192) {
            stacks.fill(light(x, at * 108 / 16 + 3).toByte(), (at * 192 + x) * 4, (at * 192 + x) * 4 + 4)
        }
        repeat(times) { bars.look(lines, 108, stacks, 192) }
    }

    private fun film(left: Int, top: Int, right: Int, bottom: Int, light: Int = 150) =
        { x: Int, y: Int -> if (x in left until 192 - right && y in top until 108 - bottom) light else 16 }

    private fun cut() = PictureCutPixels(bars.bars)

    private data class PictureCutPixels(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        constructor(shares: BarShares) : this(
            (shares.left * 192 + 0.5f).toInt(), (shares.top * 108 + 0.5f).toInt(),
            (shares.right * 192 + 0.5f).toInt(), (shares.bottom * 108 + 0.5f).toInt(),
        )
    }

    @Test
    fun barsAreCutOnceFourPicturesAgree() {
        show(3, film(0, 14, 0, 14))
        assertTrue(bars.bars.isEmpty)
        show(1, film(0, 14, 0, 14))
        assertEquals(PictureCutPixels(0, 14, 0, 14), cut())
    }

    @Test
    fun barsAtTheSidesAndAtAllFourAreFound() {
        show(4, film(24, 0, 24, 0))
        assertEquals(PictureCutPixels(24, 0, 24, 0), cut())
        bars.reset()
        show(14, film(24, 14, 24, 14))
        assertTrue(bars.bars.isEmpty)
        show(1, film(24, 14, 24, 14))
        assertEquals(PictureCutPixels(24, 14, 24, 14), cut())
    }

    @Test
    fun aBarOnOneSideTakesLonger() {
        show(24, film(0, 20, 0, 0))
        assertTrue(bars.bars.isEmpty)
        show(1, film(0, 20, 0, 0))
        assertEquals(PictureCutPixels(0, 20, 0, 0), cut())
    }

    @Test
    fun aNightSceneIsNeverCut() {
        // A lit house in the dark, a street lamp, and a title on black.
        show(200) { x, y -> if (x in 60..110 && y in 50..80 && (x + y) % 3 == 0) 180 else 16 }
        assertTrue(bars.bars.isEmpty)
        show(200) { x, y -> if (x == 90 && y in 20..30) 220 else 10 }
        assertTrue(bars.bars.isEmpty)
        show(200) { x, y -> if (y in 48..60 && x in 40..150 && x % 5 < 2) 235 else 16 }
        assertTrue(bars.bars.isEmpty)
        // A hill below a dark sky, whose edge is not straight.
        show(200) { x, y -> if (y > 90 - x / 4) 120 else 14 }
        assertTrue(bars.bars.isEmpty)
        show(50) { _, _ -> 0 }
        assertTrue(bars.bars.isEmpty)
    }

    @Test
    fun aChangeOfShapeShowsAtOnceAndIsCutAgainWithinASecond() {
        show(4, film(0, 14, 0, 14))
        show(1, film(0, 0, 0, 0))
        assertTrue(bars.bars.isEmpty)
        show(4, film(0, 14, 0, 14))
        assertEquals(PictureCutPixels(0, 14, 0, 14), cut())
        // Wider bars than before.
        show(4, film(0, 20, 0, 20))
        assertEquals(PictureCutPixels(0, 20, 0, 20), cut())
    }

    @Test
    fun wordsInABarKeepItForHalfAMinute() {
        val scene = film(0, 14, 0, 14)
        show(4, scene)
        show(1) { x, y -> if (y in 98..102 && x in 60..130 && x % 24 < 12) 235 else scene(x, y) }
        // As much of the bar as the words need.
        assertEquals(5, cut().bottom)
        assertEquals(14, cut().top)
        show(145, scene)
        assertEquals(5, cut().bottom)
        show(30, scene)
        assertEquals(PictureCutPixels(0, 14, 0, 14), cut())
    }

    @Test
    fun aDarkPictureKeepsTheCut() {
        show(4, film(0, 14, 0, 14))
        show(20, film(0, 40, 0, 40, light = 60))
        show(20) { _, _ -> 0 }
        assertTrue(cut().top >= 14)
        bars.reset()
        show(4, film(0, 14, 0, 14))
        show(20, film(80, 40, 80, 40, light = 60))
        assertEquals(PictureCutPixels(0, 14, 0, 14), cut())
    }

    @Test
    fun aCopyAsShownGoesBackToHowItIsStored() {
        // Two columns and three rows: 1 2 / 3 4 / 5 6.
        fun points(vararg values: Int) = ByteArray(values.size * 4) { values[it / 4].toByte() }
        val stored = points(1, 2, 3, 4, 5, 6)
        assertContentEquals(stored, asStored(points(5, 3, 1, 6, 4, 2), 2, 3, PictureOrientation(90, false)))
        assertContentEquals(stored, asStored(points(6, 5, 4, 3, 2, 1), 2, 3, PictureOrientation(180, false)))
        assertContentEquals(stored, asStored(points(2, 4, 6, 1, 3, 5), 2, 3, PictureOrientation(270, false)))
        assertContentEquals(stored, asStored(points(2, 1, 4, 3, 6, 5), 2, 3, PictureOrientation(0, true)))
        assertContentEquals(stored, asStored(points(6, 4, 2, 5, 3, 1), 2, 3, PictureOrientation(90, true)))
    }

    @Test
    fun theSidesOfACutTurnWithThePicture() {
        val cut = PictureCrop(top = 1, bottom = 2, left = 3, right = 4)
        assertEquals(PictureCrop(top = 3, bottom = 4, left = 2, right = 1), shownSidesOf(cut, PictureOrientation(90, false)))
        assertEquals(PictureCrop(top = 2, bottom = 1, left = 4, right = 3), shownSidesOf(cut, PictureOrientation(180, false)))
        assertEquals(PictureCrop(top = 1, bottom = 2, left = 4, right = 3), shownSidesOf(cut, PictureOrientation(0, true)))
    }

    /** A film of 1920 by 800 in a stored picture of 1920 by 1080, in an output of 1280 by 600: bars of 33 stay on the screen. */
    @Test
    fun theWholePictureReachesPastItsCut() {
        val margins = intArrayOf(33, 34, 0, 0)
        addCutTo(margins, PictureCrop(top = 140, bottom = 140), 1280, 600, 1920, 800)
        assertContentEquals(intArrayOf(33 - 93, 34 - 93, 0, 0), margins)
    }

    @Test
    fun aPictureSubtitleInABarMovesIntoThePicture() {
        fun line(y: Int, height: Int = 50) =
            BitmapRegion(100, y, 400, height, 1920, 1080, RgbaBitmap(1, 1, ByteArray(4)))
        val cue = SubtitleCue.Bitmap(0, 1, listOf(line(960), line(1015)))
        // 140 lines are cut above and below, in an output of half the size.
        val area = PictureArea(0, -70, 960, 540)
        val moved = intoView(listOf(cue), area, 960, 400).single() as SubtitleCue.Bitmap
        assertEquals(listOf(835, 890), moved.regions.map { it.y })
        val inside = SubtitleCue.Bitmap(0, 1, listOf(line(800)))
        assertEquals(inside, intoView(listOf(inside), area, 960, 400).single())
        val tall = SubtitleCue.Bitmap(0, 1, listOf(line(0, 1080)))
        assertEquals(tall, intoView(listOf(tall), area, 960, 400).single())
    }
}
