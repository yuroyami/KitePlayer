package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

/** TTML times under `ttp:timeBase="smpte"` count frames, as the appendix on time expressions says (#1358). */
class TtmlSmpteTimeTest {

    private fun startOf(time: String, parameters: String): Long {
        val document = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttp="http://www.w3.org/ns/ttml#parameter" $parameters>
            <body><div><p begin="$time" dur="1s">x</p></div></body></tt>"""
        return TtmlParser.read(document).single().startMicros
    }

    private val film = """ttp:frameRate="24" ttp:frameRateMultiplier="1000 1001""""

    @Test
    fun anHourOfFramesLastsAsLongAsTheFramesDo() {
        assertEquals(3_603_600_000L, startOf("01:00:00:00", """ttp:timeBase="smpte" ttp:dropMode="nonDrop" $film"""))
        assertEquals(3_603_600_000L, startOf("01:00:00:00", """ttp:timeBase="smpte" $film"""), "no dropMode drops nothing")
        assertEquals(3_600_000_000L, startOf("01:00:00:00", """ttp:timeBase="media" $film"""))
        assertEquals(3_600_000_000L, startOf("01:00:00:00", film), "media is the default")
    }

    @Test
    fun droppedFramesAreTakenOff() {
        val ntsc = """ttp:timeBase="smpte" ttp:frameRate="30" ttp:frameRateMultiplier="1000 1001""""
        assertEquals(3_599_996_400L, startOf("01:00:00:00", """$ntsc ttp:dropMode="dropNTSC""""))
        // Two frames go at each minute but every tenth: 18,000 - 18 frames in ten minutes.
        assertEquals(599_999_400L, startOf("00:10:00:00", """$ntsc ttp:dropMode="dropNTSC""""))
        // PAL-M drops four at every second minute but every twentieth: 108 in an hour.
        assertEquals(3_599_996_400L, startOf("01:00:00:00", """$ntsc ttp:dropMode="dropPAL""""))
    }

    @Test
    fun framesAndSubFramesCountInsideTheSecond() {
        val base = """ttp:timeBase="smpte" ttp:frameRate="25" ttp:subFrameRate="2""""
        assertEquals(1_500_000L, startOf("00:00:01:12.1", base))
    }

    /** The first edition of TTML 1 writes the multiplier with a colon in a note. */
    @Test
    fun aMultiplierWithAColonIsRead() {
        assertEquals(1_001_000L, startOf("00:00:01:00", """ttp:timeBase="smpte" ttp:frameRate="24" ttp:frameRateMultiplier="1000:1001""""))
    }
}
