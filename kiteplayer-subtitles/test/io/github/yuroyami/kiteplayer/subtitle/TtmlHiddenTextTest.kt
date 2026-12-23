package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Lengths with no leading digit, hidden text, and the spaces that are no white space (#1359). */
class TtmlHiddenTextTest {

    private fun cues(body: String, head: String = "") = TtmlParser.read(
        """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:tts="http://www.w3.org/ns/ttml#styling"><head>$head</head><body>$body</body></tt>""",
    )

    private fun texts(body: String, head: String = "") = cues(body, head).map { it.plainText }.filter { it.isNotEmpty() }

    @Test
    fun aLengthMayStartWithAFullStop() {
        val region = assertNotNull(
            cues(
                """<div><p begin="0s" end="1s" region="r">x</p></div>""",
                """<layout><region xml:id="r" tts:origin=".5c .8%" tts:extent="50% +.5c"/></layout>""",
            ).single().layout.region,
            "the region could not be placed",
        )
        assertEquals(0.5f / 32f, region.left, 0.00001f)
        assertEquals(0.008f, region.top, 0.00001f)
        assertEquals(0.5f / 15f, region.height, 0.00001f)
    }

    @Test
    fun hiddenTextIsNotShown() {
        assertEquals(listOf("seen"), texts("""<div><p begin="0s" end="1s" tts:visibility="hidden">held</p><p begin="1s" end="2s">seen</p></div>"""))
        assertEquals(listOf("seen"), texts("""<div><p begin="0s" end="1s" tts:display="none">held</p><p begin="1s" end="2s">seen</p></div>"""))
        assertEquals(listOf("seen"), texts("""<div><p begin="0s" end="1s">seen<span tts:visibility="hidden"> held<br/></span></p></div>"""))
        // Visibility is inherited, and a part inside can turn it back on. Display cannot.
        assertEquals(listOf("seen"), texts("""<div tts:visibility="hidden"><p begin="0s" end="1s">held <span tts:visibility="visible">seen</span></p></div>"""))
        assertEquals(emptyList(), texts("""<div tts:display="none"><p begin="0s" end="1s"><span tts:display="auto">held</span></p></div>"""))
        val styled = """<styling><style xml:id="off" tts:visibility="hidden"/></styling>"""
        assertEquals(emptyList(), texts("""<div><p begin="0s" end="1s" style="off">held</p></div>""", styled))
    }

    @Test
    fun aHiddenRegionShowsNeitherItsTextNorItsBackground() {
        for (hiding in listOf("""tts:visibility="hidden"""", """tts:display="none"""")) {
            val head = """<layout><region xml:id="r" $hiding tts:backgroundColor="red" tts:origin="0% 0%" tts:extent="50% 50%"/></layout>"""
            assertEquals(emptyList(), cues("""<div><p begin="0s" end="1s" region="r">held</p></div>""", head), hiding)
        }
    }

    @Test
    fun hiddenTextStillTakesItsTimeInASequence() {
        val cues = cues("""<div timeContainer="seq"><p dur="1s" tts:display="none">held</p><p dur="1s">seen</p></div>""")
        assertEquals(1_000_000L, cues.single().startMicros)
    }

    /** U+3000 and U+00A0 are characters of the line. Only space, tab, CR and LF are white space in XML. */
    @Test
    fun anIdeographicSpaceIsKept() {
        assertEquals(listOf("\u3000一\u3000二\u3000"), texts("<div><p begin=\"0s\" end=\"1s\"> \n\u3000一\u3000二\u3000\t</p></div>"))
        assertEquals(listOf("\u00A0a b\u00A0"), texts("<div><p begin=\"0s\" end=\"1s\">\u00A0a \r\n b\u00A0</p></div>"))
        assertEquals("\u3000一", SubRipParser.parse("1\n00:00:01,000 --> 00:00:02,000\n\u3000一\n").single().plainText)
        assertEquals("\u3000一", SubRipParser.parseCueBody(" \u3000一\n").single().text)
        assertEquals("\u3000一\u3000", WebVttParser.parse("WEBVTT\n\n00:01.000 --> 00:02.000\n\u3000一\u3000\n").single().plainText)
        assertEquals("\u3000一", WebVttParser.parseCueBody(" \u3000一\n").single().text)
    }
}
