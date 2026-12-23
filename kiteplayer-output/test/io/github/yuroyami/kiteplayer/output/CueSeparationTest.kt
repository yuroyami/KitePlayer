package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueStacking
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two cues on screen together never cover each other (#1489). Every cue is a box of 200 by 40 pixels. */
class CueSeparationTest {

    private fun draw(vararg layouts: CueLayout): List<OverlayImage> {
        val cues = layouts.map { SubtitleCue.Text(0, 1_000_000, listOf(StyledSpan("x")), it) }
        return rasterizeCues(cues, 1920, 1080) { cue, stackedBottom, budget ->
            if (!budget.take(200, 40)) return@rasterizeCues null
            val at = cueOrigin(cue.layout, 1920, 1080, 200, 40, 1f, stackedBottom, rowHeight = 48f)
            OverlayImage(at.x, at.y, RgbaBitmap(200, 40, ByteArray(200 * 40 * 4)))
        }
    }

    private fun assertApart(images: List<OverlayImage>, what: String) {
        for (a in images.indices) for (b in 0 until a) {
            val across = images[a].x < images[b].x + 200 && images[b].x < images[a].x + 200
            val down = images[a].y < images[b].y + 40 && images[b].y < images[a].y + 40
            assertTrue(!(across && down), "$what: ${images.map { it.x to it.y }}")
        }
    }

    @Test
    fun threeCuesOfOneAlignmentStandApart() {
        for (alignment in CueAlignment.entries) {
            for (stacking in CueStacking.entries) {
                val layout = CueLayout(alignment = alignment, stacking = stacking)
                assertApart(draw(layout, layout, layout), "$alignment $stacking")
            }
        }
    }

    @Test
    fun theTopRowGrowsDownwardAndTheMiddleOneStaysAroundTheMiddle() {
        val top = CueLayout(alignment = CueAlignment.TopCenter)
        assertEquals(listOf(54, 102, 150), draw(top, top, top).map { it.y })
        val middle = CueLayout(alignment = CueAlignment.MiddleCenter)
        assertEquals(listOf(520), draw(middle).map { it.y })
        assertEquals(listOf(496, 544), draw(middle, middle).map { it.y })
    }

    @Test
    fun aPlacedCueMovesAwayFromTheNearerEdge() {
        fun at(y: Float, x: Float? = null) = CueLayout(alignment = CueAlignment.TopCenter, positionX = x, positionY = y)
        assertEquals(listOf(0, 40), draw(at(0f), at(0f)).map { it.y })
        assertEquals(listOf(864, 824), draw(at(0.8f), at(0.8f)).map { it.y })
        assertEquals(listOf(864, 864), draw(at(0.8f, 0.2f), at(0.8f, 0.7f)).map { it.y }, "two speakers side by side")
        // It also leaves the bottom row alone, and a WebVTT row number is a place.
        assertApart(draw(CueLayout(), at(0.93f)), "over the bottom row")
        val third = CueLayout(alignment = CueAlignment.TopCenter, lineNumber = 2)
        assertApart(draw(third, third), "one line number twice")
    }

    /** Two ASS events at one point are one drawing, so an author's position holds. */
    @Test
    fun anAssPositionIsNeverMoved() {
        val sign = CueLayout(alignment = CueAlignment.TopCenter, positionX = 0.5f, positionY = 0.5f, authoredHeight = 288)
        assertEquals(listOf(540, 540), draw(sign, sign).map { it.y })
    }
}
