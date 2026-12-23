package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Percentages divided by a hundred do not land on exact binary fractions. */
private const val TOLERANCE = 1e-5f

/**
 * Where a WebVTT cue asked to be put.
 *
 * The parser read the settings after the timing line and kept only the alignment, so a cue
 * authored at a quarter of the way across and a tenth of the way down was drawn bottom centre
 * like every other one. Captions that point at a speaker were the visible loss.
 */
class WebVttCueSettingsTest {

    private fun parse(settings: String, text: String = "A speaker"): SubtitleCue.Text {
        val source = "WEBVTT\n\n00:00:00.000 --> 00:00:02.000 $settings\n$text\n"
        val cues = WebVttParser.parse(source)
        assertEquals(1, cues.size, "expected exactly one cue from: $settings")
        return cues.first()
    }

    @Test
    fun `position and line become the cue's own place`() {
        val layout = parse("line:10% position:25% size:40%").layout
        assertEquals(0.25f, layout.positionX)
        assertEquals(0.1f, layout.positionY)
    }

    // The specification's line alignment is start by default, which is the top of a horizontal cue.
    @Test
    fun `a percentage line anchors the top of the cue unless it names another edge`() {
        val top = parse("line:0%").layout
        assertEquals(CueAlignment.TopCenter, top.alignment)
        assertEquals(0f, top.positionY)
        assertEquals(CueAlignment.TopLeft, parse("line:10% align:start").layout.alignment)
        assertEquals(CueAlignment.TopCenter, parse("line:10%,start").layout.alignment)
        assertEquals(CueAlignment.MiddleCenter, parse("line:50%,center").layout.alignment)
        val bottom = parse("line:90%,end align:end").layout
        assertEquals(CueAlignment.BottomRight, bottom.alignment)
        assertEquals(0.9f, assertNotNull(bottom.positionY), TOLERANCE)
    }

    @Test
    fun `a cue that says nothing keeps the default place`() {
        val layout = parse("").layout
        assertNull(layout.positionX)
        assertNull(layout.positionY)
        assertEquals(CueAlignment.BottomCenter, layout.alignment)
    }

    @Test
    fun `size becomes the space left clear on each side`() {
        // A box 40 per cent wide centred at 25 per cent starts at 5 per cent and ends at 45.
        val layout = parse("position:25% size:40%").layout
        assertEquals(0.05f, layout.marginLeft, TOLERANCE)
        assertEquals(0.55f, layout.marginRight, TOLERANCE)
    }

    @Test
    fun `the alignment says which edge the position anchors`() {
        val fromLeft = parse("align:start position:25% size:40%").layout
        assertEquals(0.25f, fromLeft.marginLeft, TOLERANCE)
        assertEquals(0.35f, fromLeft.marginRight, TOLERANCE)

        val fromRight = parse("align:end position:60% size:40%").layout
        assertEquals(0.2f, fromRight.marginLeft, TOLERANCE)
        assertEquals(0.4f, fromRight.marginRight, TOLERANCE)
    }

    @Test
    fun `a box wider than the picture is not pushed off it`() {
        val layout = parse("position:10% size:100%").layout
        assertEquals(0f, layout.marginLeft, TOLERANCE)
        assertEquals(0f, layout.marginRight, TOLERANCE)
    }

    @Test
    fun `a size with no position centres the box`() {
        val layout = parse("size:50%").layout
        assertEquals(0.25f, layout.marginLeft, TOLERANCE)
        assertEquals(0.25f, layout.marginRight, TOLERANCE)
    }

    @Test
    fun `the alignment still works on its own`() {
        assertEquals(CueAlignment.BottomLeft, parse("align:start").layout.alignment)
        assertEquals(CueAlignment.BottomRight, parse("align:right").layout.alignment)
        assertEquals(CueAlignment.BottomCenter, parse("align:middle").layout.alignment)
    }

    /** The first row is 0 and the last is -1, and a number is never a fraction of the picture (#1488). */
    @Test
    fun `a line number counts rows from the top or from the bottom`() {
        for ((settings, alignment, number) in listOf(
            Triple("line:0", CueAlignment.TopCenter, 0),
            Triple("line:5", CueAlignment.TopCenter, 5),
            Triple("line:-1", CueAlignment.BottomCenter, -1),
            Triple("line:-3 align:left", CueAlignment.BottomLeft, -3),
        )) {
            val layout = parse(settings).layout
            assertEquals(alignment, layout.alignment, settings)
            assertEquals(number, layout.lineNumber, settings)
            assertNull(layout.positionY, settings)
        }
        assertNull(parse("line:10%").layout.lineNumber)
        val inContainer = WebVttParser.trackParser("WEBVTT").parseCue("x", 0, 1_000_000, "line:0")
        assertEquals(CueAlignment.TopCenter, inContainer?.layout?.alignment)
    }

    @Test
    fun `a position can name the edge of the box it holds`() {
        // Centred text in a box that starts a tenth of the way across and reaches the right edge.
        val fromLeft = parse("position:10%,line-left").layout
        assertNull(fromLeft.positionX)
        assertEquals(0.1f, fromLeft.marginLeft, TOLERANCE)
        assertEquals(0f, fromLeft.marginRight, TOLERANCE)

        val fromRight = parse("position:60%,line-right align:left size:40%").layout
        assertEquals(0.2f, fromRight.marginLeft, TOLERANCE)
        assertEquals(0.4f, fromRight.marginRight, TOLERANCE)

        val centred = parse("position:25%,center align:left").layout
        assertEquals(0f, centred.marginLeft, TOLERANCE)
        assertEquals(0.5f, centred.marginRight, TOLERANCE)
    }

    @Test
    fun `the start of right to left text is its right side`() {
        assertEquals(CueAlignment.BottomRight, parse("align:start", "\u05E9\u05DC\u05D5\u05DD").layout.alignment)
        assertEquals(CueAlignment.BottomLeft, parse("align:end", "- \u0645\u0631\u062D\u0628\u0627").layout.alignment)
        assertEquals(CueAlignment.BottomLeft, parse("align:left", "\u05E9\u05DC\u05D5\u05DD").layout.alignment)
    }

    @Test
    fun `a vertical cue keeps the default place`() {
        assertEquals(CueLayout(), parse("vertical:rl line:10% position:20% align:start").layout)
    }

    @Test
    fun `a line given as a row number is not read as a fraction`() {
        // A line number counts text rows, so turning it into a fraction of the picture would put the
        // cue somewhere nobody asked for.
        assertNull(parse("line:5").layout.positionY)
    }

    @Test
    fun `a percentage outside the picture is ignored rather than clamped`() {
        assertNull(parse("position:150%").layout.positionX)
        assertNull(parse("line:-20%").layout.positionY)
    }
}
