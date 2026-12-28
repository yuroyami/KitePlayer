@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The time of each word or syllable of a line, from every format that gives one (#1639). */
class WordTimesTest {

    private fun words(cue: SubtitleCue): List<Pair<String, Long?>> =
        (cue as SubtitleCue.Text).spans.map { it.text to it.wordOffsetMicros?.div(1000) }

    private fun unsung(cue: SubtitleCue): Set<Int?> = (cue as SubtitleCue.Text).spans.map { it.style.unsungColor }.toSet()

    @Test
    fun lrcWordsKeepTheirTimes() {
        val cues = LrcParser.parse("[offset:500]\n[00:10.00][00:20.00]<00:10.00>Every <00:10.50> word <00:11.20>timed <00:12.00>\n[00:30.00]Plain")
        val line = listOf("Every " to 0L, "word " to 500L, "timed" to 1200L)
        assertEquals(line, words(cues[0]))
        assertEquals(line, words(cues[1]), "a line that repeats is sung alike")
        assertEquals(setOf<Int?>(0xFF999999.toInt()), unsung(cues[0]))
        assertEquals(listOf(StyledSpan("Plain")), cues[2].spans, "a line with no word times is as it was")
    }

    @Test
    fun anLrcWordFromBeforeItsLineIsSungAtItsStart() {
        assertEquals(
            listOf("So " to 0L, "early " to 0L, "late" to 9000L),
            words(LrcParser.parse("[00:10.00]So <00:08.00>early <00:19.00>late\n[00:12.00]").single()),
        )
    }

    private val vtt = "00:00:10.000 --> 00:00:14.000\nHe<00:00:11.000><c.a>llo </c><00:00:12.500>you<00:00:20.000> there"

    @Test
    fun webVttWordsKeepTheirTimesAndTheColoursOfTheStylesheet() {
        val plain = WebVttParser.parse("WEBVTT\n\n$vtt").single()
        assertEquals(listOf("He" to null, "llo " to 1000L, "you there" to 2500L), words(plain), "a time outside of the cue is none")
        assertEquals(setOf<Int?>(null), unsung(plain), "a file that names no colour draws as it did")

        val style = "STYLE\n::cue(:past) { color: lime }\n::cue(:future) { color: #808080 }\n::cue(c.a:future) { color: red }\n\n"
        val spans = WebVttParser.parse("WEBVTT\n\n$style$vtt").single().spans
        assertEquals(listOf(null, 0xFFFF0000.toInt(), 0xFF808080.toInt()), spans.map { it.style.unsungColor })
        assertEquals(listOf(0xFFFFFFFF.toInt(), 0xFF00FF00.toInt(), 0xFF00FF00.toInt()), spans.map { it.style.primaryColor })
    }

    @Test
    fun webVttOfATrackCountsFromItsCueOrFromTheFile() {
        val track = WebVttParser.trackParser("WEBVTT")
        fun cue(body: String) = words(assertNotNull(track.parseCue(body, 10_000_000, 14_000_000)))
        val expected = listOf("la " to null, "li" to 1000L)
        assertEquals(expected, cue("la <00:00:11.000>li"))
        assertEquals(expected, cue("la <00:00:01.000>li"))
        assertEquals(listOf("la li" to null), cue("la <00:59:01.000>li"), "a clock of its own gives no time")
    }

    private fun ass(text: String) = AssParser.parse(
        "[Script Info]\nPlayResX: 1280\nPlayResY: 720\n[V4+ Styles]\nFormat: Name, Fontsize, PrimaryColour, SecondaryColour\n" +
            "Style: Default,40,&H0000FF00,&H000000FF\n[Events]\n" +
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:10.00,0:00:12.00,Default,,0,0,0,,$text",
    ).single()

    @Test
    fun assSyllablesKeepTheirTimesAndTheSecondaryColour() {
        val cue = ass("""{\k20}la{\kf30}li{\K50\2c&HFF0000&}lu {\k}le{\kt300\ko10}lo""")
        assertEquals(listOf("la" to 0L, "li" to 200L, "lu " to 500L, "le" to 1000L, "lo" to 3000L), words(cue))
        val spans = (cue as SubtitleCue.Text).spans
        assertEquals(listOf(0xFFFF0000.toInt(), 0xFFFF0000.toInt(), 0xFF0000FF.toInt()), spans.take(3).map { it.style.unsungColor })
        assertEquals(0xFF00FF00.toInt(), spans[0].style.primaryColor)
        assertEquals(listOf("plain" to null), words(ass("plain")))
        assertNull((ass("plain") as SubtitleCue.Text).spans.single().style.unsungColor)
    }

    private fun ttml(root: String, line: String) =
        TtmlParser.parse("""<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" $root><body><div>$line</div></body></tt>""")

    @Test
    fun ttmlLyricsShowTheWholeLineWithItsWords() {
        val expected = listOf("Every " to 0L, "word" to 700L)
        val apple = """<p begin="10.0" end="12.0"><span begin="10.0" end="10.5">Every</span> <span begin="10.7" end="11.5">word</span></p>"""
        val late = apple.replace("\"1", "\"2:1")
        assertEquals(expected to 130_000_000L, ttml("""itunes:timing="Word"""", late).single().let { words(it) to it.startMicros })
        assertEquals(expected, words(ttml("""itunes:timing="Word"""", apple).single()))
        assertEquals(expected, words(ttml("", apple.replace(Regex("(\\d)\""), "$1s\"")).single()), "a span for each word is lyrics with no mark too")
        val relative = """<p begin="10s" end="12s"><span begin="0s" end="0.5s">Every</span> <span begin="0.7s" end="1.5s">word</span></p>"""
        assertEquals(expected, words(ttml("", relative).single()))
        assertEquals(setOf<Int?>(0xFF999999.toInt()), unsung(ttml("", relative).single()))
    }

    @Test
    fun ttmlThatShowsItsTextInPartsStaysSo() {
        val rollUp = """<p begin="10s" end="14s"><span begin="0s">One line</span><br/><span begin="2s">and another</span></p>"""
        val cues = ttml("", rollUp)
        assertEquals(listOf("One line", "One line\nand another"), cues.map { it.plainText.trim() })
        assertEquals(setOf<Long?>(null), cues.flatMap { it.spans }.map { it.wordOffsetMicros }.toSet())
    }

    @Test
    fun aCueThatIsCarriedKeepsItsWords() {
        val cue = ttml("", """<p begin="10s" end="12s"><span begin="0s" end="0.5s">la</span> <span begin="0.7s" end="1.5s">li</span></p>""").single()
        val read = assertNotNull(CarriedCue.read(CarriedCue.write(cue), cue.startMicros, cue.endMicros))
        assertEquals(cue.spans, read.spans)
        // The place holds floats, which have more digits in JavaScript than in the word.
        assertEquals(CarriedCue.write(cue), CarriedCue.write(read))
    }
}
