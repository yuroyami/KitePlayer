package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import kotlin.test.Test
import kotlin.test.assertEquals

/** The placement rule every built-in rasterizer uses, on a 640 by 360 viewport and a 100 by 40 text box. */
class CuePlacementTest {
    private fun origin(
        alignment: CueAlignment,
        x: Float? = null,
        y: Float? = null,
        position: Float = 1f,
        stacked: Int = 0,
    ): Pair<Int, Int> = cueOrigin(
        CueLayout(alignment = alignment, positionX = x, positionY = y),
        viewportWidth = 640,
        viewportHeight = 360,
        width = 100,
        height = 40,
        position = position,
        stackedBottom = stacked,
    ).let { it.x to it.y }

    @Test
    fun anAuthoredPositionIsTheAnchorTheAlignmentNames() {
        val expected = mapOf(
            CueAlignment.TopLeft to (320 to 180),
            CueAlignment.TopCenter to (270 to 180),
            CueAlignment.TopRight to (220 to 180),
            CueAlignment.MiddleLeft to (320 to 160),
            CueAlignment.MiddleCenter to (270 to 160),
            CueAlignment.MiddleRight to (220 to 160),
            CueAlignment.BottomLeft to (320 to 140),
            CueAlignment.BottomCenter to (270 to 140),
            CueAlignment.BottomRight to (220 to 140),
        )
        for ((alignment, corner) in expected) assertEquals(corner, origin(alignment, 0.5f, 0.5f), "$alignment")
    }

    @Test
    fun aPositionedBoxStaysInsideTheViewport() {
        // A top-anchored box on the bottom edge, and a bottom-anchored one on the top edge.
        assertEquals(270 to 320, origin(CueAlignment.TopCenter, 0.5f, 1f))
        assertEquals(270 to 0, origin(CueAlignment.BottomCenter, 0.5f, 0f))
        // Boxes that would hang off the left and the right edges.
        assertEquals(0 to 140, origin(CueAlignment.BottomCenter, 0f, 0.5f))
        assertEquals(0 to 140, origin(CueAlignment.BottomRight, 0f, 0.5f))
        assertEquals(540 to 140, origin(CueAlignment.BottomLeft, 1f, 0.5f))
    }

    @Test
    fun withoutAPositionTheAlignmentPicksAMarginAndTheBottomRowStacks() {
        // The default margins are 5 percent: 32 pixels across and 18 down.
        assertEquals(32 to 302, origin(CueAlignment.BottomLeft))
        assertEquals(508 to 302, origin(CueAlignment.BottomRight))
        assertEquals(270 to 18, origin(CueAlignment.TopCenter))
        assertEquals(270 to 160, origin(CueAlignment.MiddleCenter))
        assertEquals(270 to 252, origin(CueAlignment.BottomCenter, stacked = 50))
        assertEquals(270 to (360 * 0.9f).toInt() - 58, origin(CueAlignment.BottomCenter, position = 0.9f))
    }

    /** A WebVTT line number counts rows of text from the top margin, or from the bottom one below zero (#1488). */
    @Test
    fun aLineNumberCountsRowsOfText() {
        fun y(number: Int, height: Int = 24) = cueOrigin(
            CueLayout(alignment = if (number >= 0) CueAlignment.TopCenter else CueAlignment.BottomCenter, lineNumber = number),
            viewportWidth = 640, viewportHeight = 360, width = 100, height = height, position = 1f, stackedBottom = 0, rowHeight = 20f,
        ).y
        assertEquals(18, y(0))
        assertEquals(18 + 40, y(2))
        assertEquals(360 - 18 - 24, y(-1))
        assertEquals(360 - 18 - 60, y(-3))
        assertEquals(360 - 18 - 80, y(-2, height = 80), "a cue taller than its rows ends on the bottom margin")
        assertEquals(360 - 24, y(500), "a row below the picture is its last place")
        assertEquals(0, y(-500))
    }

    /** Text that is centred between two unequal margins stands in the middle of what they leave. */
    @Test
    fun aCentredCueStandsBetweenItsMargins() {
        val layout = CueLayout(marginLeft = 0.5f, marginRight = 0f)
        assertEquals(320 + (320 - 100) / 2, cueOrigin(layout, 640, 360, 100, 40, 1f, 0).x)
        assertEquals(540, cueOrigin(layout.copy(alignment = CueAlignment.BottomRight), 640, 360, 100, 40, 1f, 0).x)
    }
}
