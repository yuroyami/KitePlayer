package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

/** The markup and the odd shapes of SubRip files that FFmpeg reads and this reader did not (#1362). */
class SubRipMarkupTest {

    private fun spans(body: String) = SubRipParser.parseCueBody(body)
    private fun text(body: String) = spans(body).joinToString("") { it.text }
    private fun style(body: String) = spans(body).single().style

    @Test
    fun aBreakTagBreaksTheLine() {
        assertEquals("One\nTwo", text("One<br>Two"))
        assertEquals("One\nTwo", text("One<br/>Two"))
        assertEquals("One\nTwo", text("One<BR />Two"))
        assertEquals("a <foo> b", text("a <foo> b"), "a tag nobody knows stays text")
    }

    @Test
    fun microDvdTagsAreDropped() {
        assertEquals("Text", text("{Y:i}Text"))
        assertEquals("Text", text("{C:\$0000FF}Text"))
        assertEquals("Text", text("{y:b}{s:20}{f:Arial}{o:1,2}{P:1}Text"))
        assertEquals("{Z:i}Text", text("{Z:i}Text"))
        assertEquals("{note}Text", text("{note}Text"))
        assertEquals("{Y:i Text", text("{Y:i Text"), "a run that never closes")
    }

    @Test
    fun aClosingTagClosesItsOwnTag() {
        val spans = spans("<b>one<i>two</b>three</i>four")
        assertEquals(listOf("one", "two", "three", "four"), spans.map { it.text })
        assertEquals(listOf(true, true, false, false), spans.map { it.style.bold })
        assertEquals(listOf(false, true, true, false), spans.map { it.style.italic })
        val fonts = spans("<font color=red>a<i>b</font>c</i>")
        assertEquals(listOf(0xFFFF0000.toInt(), 0xFFFF0000.toInt(), 0xFFFFFFFF.toInt()), fonts.map { it.style.primaryColor })
        assertEquals(listOf(false, true, true), fonts.map { it.style.italic })
    }

    /** FFmpeg takes the size against a picture 288 high, where its own text is 16 high. */
    @Test
    fun aFontTagSetsTheSizeTheFaceAndEveryColour() {
        assertEquals(1.5f, style("""<font size="24">x</font>""").relativeSize)
        assertEquals(1.5f, style("<font size=24>x</font>").relativeSize)
        assertEquals(1f, style("""<font size="0">x</font>""").relativeSize)
        assertEquals("Arial", style("""<font face="Arial">x</font>""").fontFamily)
        assertEquals("Comic Sans MS", style("""<font face='Comic Sans MS' color="gold">x</font>""").fontFamily)
        assertEquals(0xFFFFD700.toInt(), style("""<font face='Comic Sans MS' color="gold">x</font>""").primaryColor)
        assertEquals(0xFFF0E68C.toInt(), style("<font color=Khaki>x</font>").primaryColor)
        assertEquals(0xFF112233.toInt(), style("""<font color="&H332211&">x</font>""").primaryColor)
        assertEquals(0xFF112233.toInt(), style("""<font color="#112233">x</font>""").primaryColor)
        val after = spans("""<font size="24" face="Arial">x</font>y""").last().style
        assertEquals(CueStyle(), after)
    }

    @Test
    fun aLineOfDigitsAfterAnEmptyLineIsText() {
        val cues = SubRipParser.parse(
            "1\n00:00:01,000 --> 00:00:04,000\n\n1998\nA small town\n\n2\n00:00:05,000 --> 00:00:06,000\nNext\n",
        )
        assertEquals(listOf("1998\nA small town", "Next"), cues.map { it.plainText })
        assertEquals("1998", SubRipParser.parse("1\n00:00:01,000 --> 00:00:04,000\n\n1998\n").single().plainText, "at the end of the file")
        // The number of a cue, after an empty cue and after a text, is still a number.
        val numbered = SubRipParser.parse("1\n00:00:01,000 --> 00:00:02,000\n\n2\n00:00:03,000 --> 00:00:04,000\nTwo\n\n3\n\n00:00:05,000 --> 00:00:06,000\nThree\n\n4\n")
        assertEquals(listOf("Two", "Three"), numbered.map { it.plainText })
    }

    @Test
    fun aDoubledCarriageReturnIsOneLineEnd() {
        val cues = SubRipParser.parse("1\r\r\n00:00:01,000 --> 00:00:04,000\r\r\nOne\r\r\nTwo\r\r\n\r\r\n2\r\r\n00:00:05,000 --> 00:00:06,000\r\r\nThree\r\r\n")
        assertEquals(listOf("One\nTwo", "Three"), cues.map { it.plainText })
        assertEquals("One\nTwo", SubRipParser.parse("1\r00:00:01,000 --> 00:00:04,000\rOne\rTwo\r").single().plainText, "an old Mac file")
    }
}
