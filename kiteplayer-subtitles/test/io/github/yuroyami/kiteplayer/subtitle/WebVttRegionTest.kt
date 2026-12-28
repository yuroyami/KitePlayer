@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `REGION` blocks of WebVTT (#1641), on the example of the W3C text, 1.4, and its rules, 6.2 and 6.3. */
class WebVttRegionTest {
    private val example = """
        WEBVTT

        REGION
        id:fred
        width:40%
        lines:3
        regionanchor:0%,100%
        viewportanchor:10%,90%
        scroll:up

        REGION
        id:bill
        width:40%
        lines:3
        regionanchor:100%,100%
        viewportanchor:90%,90%
        scroll:up

        00:00:00.000 --> 00:00:20.000 region:fred align:left
        <v Fred>Hi, my name is Fred

        00:00:02.500 --> 00:00:22.500 region:bill align:right
        <v Bill>Hi, I'm Bill

        00:00:05.000 --> 00:00:25.000 region:fred align:left
        <v Fred>Would you like to get a coffee?
    """.trimIndent()

    private fun regionOf(settings: String): CueRegion =
        assertNotNull(WebVttParser.parse("WEBVTT\n\nREGION\nid:a\n$settings\n\n00:00.000 --> 00:01.000 region:a\nx\n").single().layout.region)

    private fun assertBox(region: CueRegion, left: Float, top: Float, width: Float, height: Float) {
        val expected = listOf(left, top, width, height)
        val read = listOf(region.left, region.top, region.width, region.height)
        assertTrue(expected.zip(read).all { (a, b) -> kotlin.math.abs(a - b) < 1e-5f }, "expected $expected, read $read")
    }

    @Test
    fun theExampleOfTheSpecificationReads() {
        val (first, second, third) = WebVttParser.parse(example)
        val fred = assertNotNull(first.layout.region)
        val bill = assertNotNull(second.layout.region)
        assertBox(fred, 0.1f, 0.72f, 0.4f, 0.18f)
        assertBox(bill, 0.5f, 0.72f, 0.4f, 0.18f)
        for (region in listOf(fred, bill)) {
            assertEquals(3, region.lines)
            assertEquals(1f, region.anchorY)
            assertTrue(region.scrollsUp && region.clip)
            assertEquals(CueDisplayAlign.After, region.displayAlign)
        }
        assertEquals(CueAlignment.BottomLeft, first.layout.alignment)
        assertEquals(CueAlignment.BottomRight, second.layout.alignment)
        assertEquals(fred, third.layout.region)
        assertEquals("Fred", first.voice)
    }

    @Test
    fun aRegionHasTheDefaultsOfTheSpecification() {
        val region = regionOf("")
        assertBox(region, 0f, 0.82f, 1f, 0.18f)
        assertEquals(3, region.lines)
        assertEquals(false, region.scrollsUp)
    }

    @Test
    fun settingsShareALineAndABadOneIsLeftOut() {
        val region = regionOf("width:50% lines:2\tscroll:up\nviewportanchor:25%,50% regionanchor:50%,0%")
        assertBox(region, 0f, 0.5f, 0.5f, 0.12f)
        assertEquals(0f, region.anchorY)
        for (bad in listOf("width:101%", "width:40", "lines:-1", "lines:2.5", "scroll:down", "regionanchor:50%", "viewportanchor:x%,1%", "width:", ":40%", "width")) {
            assertEquals(regionOf(""), regionOf(bad), bad)
        }
        assertEquals(100, regionOf("lines:99999999999999").lines)
    }

    @Test
    fun aCueWithAPlaceOfItsOwnLeavesItsRegion() {
        fun region(settings: String) =
            WebVttParser.parse("WEBVTT\n\nREGION\nid:a\n\n00:00.000 --> 00:01.000 $settings\nx\n").single().layout.region
        assertNotNull(region("region:a"))
        assertNotNull(region("region:a size:100% align:start"))
        for (settings in listOf("region:a line:0", "line:10% region:a", "region:a size:50%", "region:a vertical:rl", "region:b", "")) {
            assertNull(region(settings), settings)
        }
    }

    @Test
    fun theLastRegionOfAnIdentifierWins() {
        val cue = WebVttParser.parse("WEBVTT\n\nREGION\nid:a\nlines:1\n\nREGION\nid:a\nlines:2\n\n00:00.000 --> 00:01.000 region:a\nx\n").single()
        assertEquals(2, cue.layout.region?.lines)
    }

    @Test
    fun aContainerTrackPlacesItsCues() {
        val track = WebVttParser.trackParser(example.substringBefore("00:00:00.000"))
        val cue = assertNotNull(track.parseCue("Hi", 0, 1_000_000, "region:bill"))
        assertEquals("bill", cue.layout.region?.id)
    }

    /** FFmpeg drops the blocks of a file and keeps the settings of a cue, so each cue carries what the blocks say. */
    @Test
    fun aFileCarriesItsBlocksInItsCues() {
        val live = "\uFEFFWEBVTT\r\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\r\n\r\n" +
            example.substringAfter("WEBVTT\n\n").replace("\n", "\r\n") + "\r\n\r\n7\r\n00:00:09.000 --> 00:00:10.000\r\nplain\r\n"
        val carried = assertNotNull(WebVttParser.carrying(live))
        assertTrue(carried.startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n"))
        val plain = WebVttParser.parse(live)
        assertEquals(plain, WebVttParser.parse(carried), "a reader that skips the word reads what it read")
        val timings = carried.split('\n').filter { "-->" in it }
        // Compared as words, because a float of JavaScript holds more digits than the word does.
        val read = timings.dropLast(1).zip(plain) { line, cue -> assertNotNull(CarriedCue.read(line, cue.startMicros, cue.endMicros)) }
        assertEquals(plain.dropLast(1).map(CarriedCue::write), read.map(CarriedCue::write))
        assertEquals("00:00:09.000 --> 00:00:10.000", timings.last(), "a cue that no block changes stays")
    }

    @Test
    fun aStyleIsCarriedAndAFileWithNoBlocksIsLeftAlone() {
        val styled = "WEBVTT\n\nSTYLE\n::cue { color: red }\n\n00:00.000 --> 00:01.000\nx\n"
        val line = assertNotNull(WebVttParser.carrying(styled)).split('\n').single { "-->" in it }
        assertEquals(WebVttParser.parse(styled).single().spans, CarriedCue.read(line, 0, 1_000_000)?.spans)
        assertNull(WebVttParser.carrying("WEBVTT\n\n00:00.000 --> 00:01.000\nREGION and STYLE\n"))
        assertNull(WebVttParser.carrying("WEBVTT\n\nREGION\nid:a\n\n00:00.000 --> 00:01.000\nx\n"))
    }
}
