package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.RawLines
import io.github.yuroyami.kiteplayer.internal.closedRawLines
import io.github.yuroyami.kiteplayer.internal.formatToWrite
import io.github.yuroyami.kiteplayer.internal.rawLine
import io.github.yuroyami.kiteplayer.internal.timedForFile
import io.github.yuroyami.kiteplayer.internal.writeAssScript
import io.github.yuroyami.kiteplayer.internal.writeSubtitleText
import io.github.yuroyami.kiteplayer.internal.writeSup
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The parts of a written subtitle file that a real film does not show (#1635). */
class SubtitleFileWritingTest {

    private fun line(fromUs: Long, toUs: Long, vararg spans: StyledSpan) = SubtitleCue.Text(fromUs, toUs, spans.toList())

    @Test
    fun anEmptyRowDoesNotEndALineAndASignIsNoTag() {
        val lines = listOf(line(1_000_000, 2_000_000, StyledSpan("a\n\n<b and 1 < 2 & c")), line(3_000_000, 4_000_000, StyledSpan(" \n")))
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\na\n&lt;b and 1 < 2 & c\n\n", writeSubtitleText(lines, SubtitleFileFormat.SubRip))
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\na\n&lt;b and 1 &lt; 2 &amp; c\n\n", writeSubtitleText(lines, SubtitleFileFormat.WebVtt))
    }

    @Test
    fun webVttKeepsTheTimeOfEachWordAndTheColors() {
        val red = CueStyle(primaryColor = 0xFFFF0000.toInt())
        val lines = listOf(line(1_000_000, 3_000_000, StyledSpan("one ", red, 0L), StyledSpan("two", red.copy(bold = true), 500_000L)))
        assertEquals(
            "WEBVTT\n\nSTYLE\n::cue(.cff0000) { color: #ff0000 }\n\n00:00:01.000 --> 00:00:03.000\n" +
                "<c.cff0000>one </c><00:00:01.500><c.cff0000><b>two</b></c>\n\n",
            writeSubtitleText(lines, SubtitleFileFormat.WebVtt),
        )
    }

    @Test
    fun aLastLineWithNoEndGetsOne() {
        val lines = timedForFile(listOf(line(1_000_000, SubtitleCue.OPEN_END, StyledSpan("a"))), SubtitleTiming(), 0)
        assertEquals(listOf(1_000_000L to 4_000_000L), lines.map { it.startMicros to it.endMicros })
    }

    @Test
    fun anAssHeaderWithNoEventsGetsTheirPartAndTheOrderOfTheScriptComesBack() {
        val events = listOf("1,0,Default,,0,0,0,,second, with a comma", "0,2,Default,,0,0,0,,first").map { it.encodeToByteArray() }
        val raw = RawLines(listOf(rawLine(1_000_000, 2_000_000, 0), rawLine(3_661_230_000, 3_662_000_000, 1)), events)
        assertEquals(
            "[Script Info]\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 2,1:01:01.23,1:01:02.00,Default,,0,0,0,,first\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,second, with a comma\n",
            writeAssScript("[Script Info]\r\n\u0000", raw),
        )
    }

    @Test
    fun eachSegmentOfAPictureGetsItsTimeAndACutOneIsLeftOut() {
        val packet = byteArrayOf(0x16, 0, 2, 5, 6, 0x80.toByte(), 0, 0, 0x15, 0, 9, 1)
        val sup = writeSup(RawLines(listOf(rawLine(1_000_000, 2_000_000, 0)), listOf(packet)))
        val head = byteArrayOf('P'.code.toByte(), 'G'.code.toByte(), 0, 1, 0x5F, 0x90.toByte(), 0, 0, 0, 0)
        assertContentEquals(head + byteArrayOf(0x16, 0, 2, 5, 6) + head + byteArrayOf(0x80.toByte(), 0, 0), sup)
    }

    @Test
    fun thePartsOfOnePictureEndTogether() {
        val open = SubtitleCue.OPEN_END
        val lines = closedRawLines(listOf(rawLine(5, open, 0), rawLine(5, open, 1), rawLine(9, open, 2)))
        assertEquals(listOf(9L, 9L, open), lines.map { it.endMicros })
    }

    @Test
    fun picturesAreNotText() {
        assertEquals(SubtitleFileFormat.SubRip, formatToWrite("mov_text", null))
        val _ = assertFailsWith<UnsupportedOperationException> { formatToWrite("dvd_subtitle", null) }
        val _ = assertFailsWith<UnsupportedOperationException> { formatToWrite("subrip", SubtitleFileFormat.Sup) }
        val _ = assertFailsWith<UnsupportedOperationException> { formatToWrite("hdmv_pgs_subtitle", SubtitleFileFormat.Ass) }
    }
}
