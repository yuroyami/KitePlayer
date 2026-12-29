package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.subtitle.CarriedCue
import io.github.yuroyami.kiteplayer.subtitle.TtmlParser
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TTML documents read as cues, and cues written as WebVTT (#402). The reader itself is
 * kiteplayer-subtitles' TtmlParser since #492, and its cost tests moved there with it.
 */
class TtmlTest {

    private fun tt(body: String, parameters: String = "", head: String = "") =
        """<?xml version="1.0" encoding="utf-8"?>
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:tts="http://www.w3.org/ns/ttml#styling"
            xmlns:ttp="http://www.w3.org/ns/ttml#parameter" $parameters><head>$head</head><body>$body</body></tt>"""

    private fun cues(xml: String, offsetMicros: Long = 0) = Ttml.cues(xml, offsetMicros).map { Triple(it.startMicros, it.endMicros, it.text) }

    @Test
    fun clockTimesLineBreaksAndWhitespace() {
        val xml = tt(
            """<div>
                <p begin="00:00:01.500" end="00:00:03.000">Hello
                   world<br/>second   line </p>
                <p begin="00:00:00.250" end="00:00:01">First</p>
            </div>""",
        )
        assertEquals(
            listOf(Triple(250_000L, 1_000_000L, "First"), Triple(1_500_000L, 3_000_000L, "Hello world\nsecond line")),
            cues(xml),
        )
    }

    @Test
    fun offsetTimesInEveryUnit() {
        val xml = tt(
            """<div>
                <p begin="2s" end="2500ms">a</p>
                <p begin="0.001h" dur="0.05m">b</p>
                <p begin="50f" end="00:00:02:12">c</p>
                <p begin="30000000t" end="35000000t">d</p>
            </div>""",
            parameters = """ttp:frameRate="25" ttp:tickRate="10000000"""",
        )
        assertEquals(
            listOf(
                Triple(2_000_000L, 2_500_000L, "a"),
                Triple(2_000_000L, 2_480_000L, "c"),
                Triple(3_000_000L, 3_500_000L, "d"),
                Triple(3_600_000L, 6_600_000L, "b"),
            ),
            cues(xml),
        )
    }

    @Test
    fun aDropFrameRateCountsFramesAtItsTrueRate() {
        val xml = tt("""<div><p begin="00:00:00:00" end="00:00:01:00">x</p></div>""", """ttp:frameRate="30" ttp:frameRateMultiplier="1000 1001"""")
        assertEquals(listOf(Triple(0L, 1_000_000L, "x")), cues(xml), "a whole second is a second whatever the frame rate")
        val frames = tt("""<div><p begin="0f" end="30f">x</p></div>""", """ttp:frameRate="30" ttp:frameRateMultiplier="1000 1001"""")
        assertEquals(1_001_000L, cues(frames).single().second)
    }

    @Test
    fun aParagraphsTimeNestsInItsParentsAndEndsWithThem() {
        val xml = tt(
            """<div begin="10s"><p begin="1s" end="2s">inside</p></div>
               <div begin="20s" end="25s"><p begin="4s" end="9s">clipped</p><p begin="1s">until the div ends</p></div>""",
        )
        assertEquals(
            listOf(
                Triple(11_000_000L, 12_000_000L, "inside"),
                Triple(21_000_000L, 25_000_000L, "until the div ends"),
                Triple(24_000_000L, 25_000_000L, "clipped"),
            ),
            cues(xml),
        )
    }

    /** Kept since #759: open until the next cue, or for SubRip's default when none follows. */
    @Test
    fun aParagraphWithNoEndAnywhereShowsForTheOpenCueDefault() {
        assertEquals(
            listOf(Triple(1_000_000L, 1_000_000L + io.github.yuroyami.kiteplayer.subtitle.SubRipParser.OPEN_CUE_DEFAULT_MICROS, "for ever")),
            cues(tt("""<div><p begin="1s">for ever</p></div>""")),
        )
    }

    @Test
    fun italicBoldAndUnderlineComeFromAttributesAndNamedStyles() {
        val xml = tt(
            """<div>
                <p begin="0s" end="1s">a <span style="it">b</span> <span tts:fontWeight="bold" tts:textDecoration="underline">c</span></p>
                <p begin="1s" end="2s" style="both">whole <span tts:fontStyle="normal">plain</span></p>
            </div>""",
            head = """<styling>
                <style xml:id="it" tts:fontStyle="italic"/>
                <style xml:id="bd" tts:fontWeight="bold"/>
                <style xml:id="both" style="it bd"/>
            </styling>""",
        )
        // WebVTT cannot turn italic off inside <i>, so each run of text carries its own tags. The
        // span turns only italic off, so its text stays bold.
        assertEquals(listOf("a <i>b</i> <b><u>c</u></b>", "<i><b>whole </b></i><b>plain</b>"), cues(xml).map { it.third })
    }

    @Test
    fun textThatLooksLikeMarkupIsEscaped() {
        val xml = tt("""<div><p begin="0s" end="1s">a &lt; b &amp; c &gt; d</p></div>""")
        assertEquals("a &lt; b &amp; c &gt; d", cues(xml).single().third)
    }

    @Test
    fun anOffsetMovesEveryCue() {
        val xml = tt("""<div><p begin="1s" end="2s">x</p></div>""")
        assertEquals(listOf(Triple(61_000_000L, 62_000_000L, "x")), cues(xml, offsetMicros = 60_000_000L))
    }

    @Test
    fun aDocumentThatIsNotTtmlIsRefused() {
        assertFailsWith<IllegalArgumentException> { Ttml.cues("<MPD/>") }
        assertFailsWith<IllegalArgumentException> { Ttml.cues(tt("""<div><p begin="soon" end="1s">x</p></div>""")) }
    }

    @Test
    fun cuesAreWrittenAsOneWebVttDocument() {
        val vtt = webVtt(listOf(TimedCue(0, 1_500_000, "one"), TimedCue(3_723_004_000, 3_724_000_000, "two\n<i>three</i>")))
        assertEquals(
            "WEBVTT\n\n00:00:00.000 --> 00:00:01.500\none\n\n01:02:03.004 --> 01:02:04.000\ntwo\n<i>three</i>\n\n",
            vtt,
        )
    }

    /** An empty line inside one paragraph ended the cue block, and FFmpeg dropped every later cue (#620). */
    @Test
    fun anEmptyLineInAParagraphNeverReachesTheWebVttDocument() {
        val xml = tt(
            """<p begin="1s" end="2s">one</p>
               <p begin="3s" end="4s">Wait.<br/><br/>Listen.</p>
               <p begin="5s" end="6s">three</p>""",
        )
        val vtt = webVtt(Ttml.cues(xml))
        val lastTiming = vtt.indexOf("00:00:05.000 -->")
        assertFalse(vtt.substring(vtt.indexOf("00:00:03.000 -->"), lastTiming).trimEnd().contains("\n\n"), vtt)
        val parsed = WebVttParser.parse(vtt)
        assertEquals(listOf("one", "Wait.\nListen.", "three"), parsed.map { it.plainText })
    }

    @Test
    fun aCueOfOnlyBlankLinesIsLeftOut() {
        assertEquals(
            "WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nkept\n\n",
            webVtt(listOf(TimedCue(0, 1_000_000, "kept"), TimedCue(1_000_000, 2_000_000, "\n \n"))),
        )
    }

    private val regions = """
        <layout>
          <region xml:id="top" tts:origin="10% 5%" tts:extent="80% 20%" tts:displayAlign="before" tts:textAlign="center"/>
          <region xml:id="bottom" tts:origin="10% 75%" tts:extent="80% 20%" tts:displayAlign="after" tts:textAlign="left"/>
        </layout>
    """

    /** A region's place crosses the WebVTT conversion as cue settings (#705). */
    @Test
    fun aRegionBecomesWebVttCueSettings() {
        val xml = tt(
            """<div>
                <p region="top" begin="1s" end="2s">Up here</p>
                <p region="bottom" begin="1s" end="2s">Down here</p>
                <p begin="3s" end="4s">No region</p>
            </div>""",
            head = regions,
        )
        val vtt = webVtt(Ttml.cues(xml))
        assertTrue("00:00:01.000 --> 00:00:02.000 line:5%,start position:50% size:80% align:center\nUp here" in plainVtt(vtt), vtt)
        assertTrue("00:00:01.000 --> 00:00:02.000 line:95%,end position:10% size:80% align:left\nDown here" in plainVtt(vtt), vtt)
        assertTrue("00:00:03.000 --> 00:00:04.000\nNo region" in plainVtt(vtt), vtt)
        // The WebVTT reader, which the decoder shares (#890), puts them back at the top and the bottom.
        val placed = WebVttParser.parse(vtt).associate { it.plainText to it.layout }
        assertEquals(CueAlignment.TopCenter, placed.getValue("Up here").alignment)
        assertEquals(0.05f, placed.getValue("Up here").positionY!!, 1e-4f)
        assertEquals(CueAlignment.BottomLeft, placed.getValue("Down here").alignment)
        assertEquals(0.95f, placed.getValue("Down here").positionY!!, 1e-4f)
        assertEquals(0.1f, placed.getValue("Down here").marginLeft, 1e-4f)
        assertEquals(CueAlignment.BottomCenter, placed.getValue("No region").alignment)
        assertEquals(null, placed.getValue("No region").positionY)
    }

    /** Two paragraphs of one region at the same time stay two, in the order that the region stacks them. */
    @Test
    fun paragraphsOfOneRegionAtOneTimeKeepTheirOrder() {
        val xml = tt(
            """<div>
                <p region="top" begin="1s" end="2s">first</p>
                <p region="top" begin="1s" end="2s">second</p>
            </div>""",
            head = regions,
        )
        val cues = Ttml.cues(xml)
        assertEquals(listOf("first", "second"), cues.map { it.text })
        assertEquals(listOf("line:5%,start position:50% size:80% align:center"), cues.map { it.settings }.distinct())
        val drawn = cues.map { checkNotNull(it.whole).layout }
        assertEquals(1, drawn.map { it.region }.distinct().size)
        assertTrue(drawn[0].regionOrder < drawn[1].regionOrder)
    }

    /** What a cue of a file has, a cue of a stream has too (#1704). */
    @Test
    fun aDocumentInAStreamKeepsTheLookItHasAsAFile() {
        val xml = tt(
            """<div>
                <p region="box" begin="1s" end="2s"><span tts:color="#ffff00" tts:backgroundColor="#000000c0">Anna:</span> <span tts:color="cyan" tts:fontSize="150%" tts:fontFamily="serif">wait; what_now?</span></p>
                <p begin="3s" end="4s"><span tts:fontWeight="bold" tts:textOutline="red 2px">\u00c9t\u00e9 \ud83d\ude00</span></p>
            </div>""",
            head = """<layout><region xml:id="box" tts:origin="10% 70%" tts:extent="80% 20%" tts:displayAlign="after" tts:backgroundColor="#202020"/></layout>""",
        )
        val file = TtmlParser.read(xml)
        assertTrue(file.any { cue -> cue.spans.any { it.style.primaryColor == 0xFFFFFF00.toInt() } }, "the document has colours: $file")
        val stream = webVtt(Ttml.cues(xml)).lines().filter { "-->" in it }.mapNotNull { line ->
            val start = line.substring(0, 12).takeLast(6).toDouble() * 1e6
            val end = line.substring(17, 29).takeLast(6).toDouble() * 1e6
            CarriedCue.read(line.substring(29), start.toLong(), end.toLong())
        }
        // The parser gives the region's background a cue of its own from time zero, with no end, which a segment leaves out.
        val (shown, carried) = listOf(file, stream).map { cues -> cues.filter { cue -> cue.spans.any { it.text.isNotEmpty() } } }
        assertEquals(shown.map { it.spans }, carried.map { it.spans })
        // The place holds floats, which have more digits in JavaScript than in the written form.
        assertEquals(shown.map { Triple(it.startMicros, it.endMicros, CarriedCue.write(it)) }, carried.map { Triple(it.startMicros, it.endMicros, CarriedCue.write(it)) })
    }
}
