package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The caption files of YouTube (#1835). */
class YouTubeCaptionParserTest {

    private fun lines(text: String): List<String> {
        assertTrue(YouTubeCaptionParser.isYouTube(text))
        val cues = SubtitleText.parse(text, vttHint = false).map { it as SubtitleCue.Text }
        return cues.map { "${it.startMicros / 1000}-${it.endMicros / 1000} ${it.plainText}" }
    }

    @Test
    fun srv3LoadsWithItsParts() = assertEquals(listOf("1000-3000 Hello there", "4000-5500 two\nrows & more"), lines(SRV3))

    @Test
    fun srv1LoadsAndItsTextIsDecodedTwice() =
        assertEquals(listOf("1200-3200 it's <3 here", "4000-5000 red"), lines(SRV1)).also {
            val red = YouTubeCaptionParser.parse(SRV1)[1].spans.single().style
            assertEquals(0xFFFF0000.toInt(), red.primaryColor)
        }

    @Test
    fun srv2Loads() = assertEquals(
        listOf("1000-3000 one", "4000-7000 two"),
        lines("""<?xml version="1.0"?><timedtext><window id="1"/><text t="1000" d="2000">one</text><text t="4000">two</text></timedtext>"""),
    )

    @Test
    fun json3Loads() = assertEquals(listOf("1000-3000 Hello there", "4000-5500 two\nrows"), lines(JSON3))

    @Test
    fun rollingCaptionsShowTwoRowsAndTheirLineBreaksMakeNoCue() {
        val expected = listOf("0-4000 one two", "2000-6000 three", "4000-8000 four")
        for (text in listOf(ROLLING_XML, ROLLING_JSON)) {
            assertEquals(expected, lines(text))
            for (cue in YouTubeCaptionParser.parse(text)) {
                assertEquals(CueStacking.LastAtBottom, cue.layout.stacking)
                assertEquals(CueAlignment.BottomLeft, cue.layout.alignment)
                assertEquals(0.212f, cue.layout.marginLeft, 0.0001f)
                assertEquals(null, cue.layout.positionY)
            }
        }
    }

    @Test
    fun aPenGivesColourSizeAndBox() {
        val pen = """<pen id="3" b="1" i="1" u="1" fc="#00FF00" fo="254" bc="#102030" bo="128" sz="200" et="3" ec="#0000FF"/>"""
        val cue = YouTubeCaptionParser.parse(
            """<timedtext format="3"><head>$pen</head><body><p t="0" d="1000" p="3">all<s p="9">plain</s></p></body></timedtext>""",
        ).single()
        assertEquals(
            CueStyle(
                bold = true, italic = true, underline = true, primaryColor = 0xFF00FF00.toInt(),
                backgroundColor = 0x80102030.toInt(), outlineColor = 0xFF0000FF.toInt(), relativeSize = 1.25f,
            ),
            cue.spans[0].style,
        )
        assertEquals(CueStyle(), cue.spans[1].style)
    }

    @Test
    fun aWindowAtTheTopIsPlacedThere() {
        fun layout(place: String) = YouTubeCaptionParser.parse(
            """<timedtext format="3"><head><wp id="1" $place/></head><body><p t="0" d="1000" wp="1">x</p></body></timedtext>""",
        ).single().layout
        val top = layout("""ap="1" ah="50" av="0"""")
        assertEquals(CueAlignment.TopCenter, top.alignment)
        assertEquals(0.5f, top.positionX!!, 0.0001f)
        assertEquals(0.02f, top.positionY!!, 0.0001f)
        assertEquals(CueLayout(), layout("""ap="7" ah="50" av="100""""), "the usual place is the player's own")
        assertEquals(CueLayout(), layout(""), "and so is a window that names none")
    }

    @Test
    fun aBrokenTimeCostsOnlyItsOwnLine() {
        val broken = """<timedtext format="3"><body><p t="x" d="1">a</p><p d="1">b</p><p t="-5" d="1">c</p>
            <p t="99999999999999999999" d="1">d</p><p t="1000" d="x">e</p><p t="2000" d="-9">f</p><p>g</p></body></timedtext>"""
        assertEquals(listOf("1000-2000 e", "2000-5000 f"), lines(broken))
        val json = """{"events":[{"tStartMs":"x","segs":[{"utf8":"a"}]},{"segs":[{"utf8":"b"}]},{"tStartMs":1e300,"segs":[{"utf8":"c"}]},
            {"tStartMs":1000,"segs":[{"utf8":"d"},7,{"utf8":3}]},null,{"tStartMs":2000,"segs":9}]}"""
        assertEquals(listOf("1000-4000 d"), lines(json))
        assertEquals(listOf("1000-4000 b"), lines("""<transcript><text start="NaN">a</text><text start="1" dur="?">b</text></transcript>"""))
    }

    @Test
    fun otherFilesAreNotTaken() {
        for (text in listOf("", "{", "{\\an8}hello", "{\"events\":[]}", "<transcript/>", "<tt/>", "<!-- ", "1\n00:00:01,000 --> 00:00:02,000\n<timedtext>")) {
            assertFalse(YouTubeCaptionParser.isYouTube(text), text)
        }
        assertEquals(emptyList(), YouTubeCaptionParser.parse("<timedtext format=\"3\"><body><p t=\"0\">x</body>"))
    }

    internal companion object {
        const val SRV3 = "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\" ?><timedtext format=\"3\">\n<body>\n" +
            "<p t=\"1000\" d=\"2000\"><s>Hello</s><s t=\"500\" ac=\"240\"> there</s></p>\n<p t=\"4000\" d=\"1500\">two\nrows &amp; more</p>\n</body>\n</timedtext>"
        const val SRV1 = "<?xml version=\"1.0\" encoding=\"utf-8\" ?><transcript><text start=\"1.2\" dur=\"2\">it&amp;#39;s &amp;lt;3 here</text>" +
            "<text start=\"4\" dur=\"1\">&lt;font color=&quot;#FF0000&quot;&gt;red&lt;/font&gt;</text></transcript>"
        const val JSON3 = """{"wireMagic":"pb3","pens":[{}],"wsWinStyles":[{}],"wpWinPositions":[{}],"events":[
            {"tStartMs":1000,"dDurationMs":2000,"segs":[{"utf8":"Hello"},{"utf8":" there","tOffsetMs":500}]},
            {"tStartMs":4000,"dDurationMs":1500,"segs":[{"utf8":"two\nrows"}]}]}"""
        const val ROLLING_XML = "<timedtext format=\"3\"><head><ws id=\"0\"/><ws id=\"1\" mh=\"2\" ju=\"0\" sd=\"3\"/><wp id=\"0\"/>" +
            "<wp id=\"1\" ap=\"6\" ah=\"20\" av=\"100\" rc=\"2\" cc=\"40\"/></head><body><w t=\"0\" id=\"1\" wp=\"1\" ws=\"1\"/>" +
            "<p t=\"0\" d=\"5000\" w=\"1\"><s>one</s><s t=\"400\"> two</s></p><p t=\"1990\" d=\"3010\" w=\"1\" a=\"1\">\n</p>" +
            "<p t=\"2000\" d=\"4000\" w=\"1\"><s>three</s></p><p t=\"3990\" d=\"2010\" w=\"1\" a=\"1\">\n</p><p t=\"4000\" d=\"4000\" w=\"1\">four</p></body></timedtext>"
        const val ROLLING_JSON = """{"wireMagic":"pb3","pens":[{}],"wsWinStyles":[{},{"mhModeHint":2,"juJustifCode":0,"sdScrollDir":3}],
            "wpWinPositions":[{},{"apPoint":6,"ahHorPos":20,"avVerPos":100,"rcRows":2,"ccCols":40}],
            "events":[{"tStartMs":0,"dDurationMs":9000,"id":1,"wpWinPosId":1,"wsWinStyleId":1},
            {"tStartMs":0,"dDurationMs":5000,"wWinId":1,"segs":[{"utf8":"one"},{"utf8":" two","tOffsetMs":400}]},
            {"tStartMs":1990,"dDurationMs":3010,"wWinId":1,"aAppend":1,"segs":[{"utf8":"\n"}]},
            {"tStartMs":2000,"dDurationMs":4000,"wWinId":1,"segs":[{"utf8":"three"}]},
            {"tStartMs":4000,"dDurationMs":4000,"wWinId":1,"segs":[{"utf8":"four"}]}]}"""
    }
}
