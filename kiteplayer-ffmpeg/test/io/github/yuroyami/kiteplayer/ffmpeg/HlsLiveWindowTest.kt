package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a live playlist says about its length (#677, #1453). */
class HlsLiveWindowTest {

    private val base = "https://cdn.test/live/video.m3u8"

    private fun playlist(first: Long, count: Int, type: String? = null, ended: Boolean = false) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        if (type != null) append("#EXT-X-PLAYLIST-TYPE:$type\n")
        for (sequence in first until first + count) append("#EXTINF:2.000,\nsegment-$sequence.ts\n")
        if (ended) append("#EXT-X-ENDLIST\n")
    }

    private fun address(sequence: Long) = "https://cdn.test/live/segment-$sequence.ts"

    @Test
    fun theLengthOfAnEventGrowsUntilItEnds() {
        val window = HlsLiveWindow()
        window.read(base, playlist(0, 10, "EVENT"))
        assertNull(window.eventLength(), "nothing is known before a segment opens")
        window.opened(address(7))
        assertEquals(14_000_000L, window.joined())
        assertEquals(20_000_000L, window.eventLength())
        assertTrue(window.eventGrows())
        assertNull(window.window(), "an event has no window")

        window.read(base, playlist(0, 13, "EVENT"))
        assertEquals(26_000_000L, window.eventLength())
        window.read(base, playlist(0, 14, "EVENT", ended = true))
        assertEquals(28_000_000L, window.eventLength())
        assertFalse(window.eventGrows())
    }

    @Test
    fun aFinishedPlaylistHasNoLengthOfItsOwnHere() {
        for (type in listOf("EVENT", "VOD", null)) {
            val window = HlsLiveWindow()
            window.read(base, playlist(0, 10, type, ended = true))
            window.opened(address(0))
            assertNull(window.eventLength(), "$type")
            assertEquals(0L, window.joined(), "$type")
        }
    }

    @Test
    fun aPlaylistThatSlidesHasAWindowAndNoLength() {
        val window = HlsLiveWindow()
        window.read(base, playlist(10, 5))
        window.opened(address(12))
        assertEquals(-4_000_000L..6_000_000L, window.window())
        assertEquals(4_000_000L, window.joined())
        assertNull(window.eventLength())
        assertFalse(window.eventGrows())
    }

    /** What a stream that ran dry gathers: its own `HOLD-BACK`, or three target durations (#1891). */
    @Test
    fun theReserveIsTheDistanceThePlaylistAsksFor() {
        val window = HlsLiveWindow { 0L }
        val text = playlist(10, 5)
        val target = text.substringAfter("#EXT-X-TARGETDURATION:").substringBefore('\n').toLong()
        window.read(base, text)
        assertNull(window.reserve())
        window.opened(address(12))
        assertEquals(target * 3_000_000L, window.reserve())
        window.read(base, playlist(11, 5).replace("#EXTINF", "#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,HOLD-BACK=7.5\n#EXTINF"))
        assertEquals(7_500_000L, window.reserve())
    }

    /** A low-latency DASH list ends past the time of day, and its delay counts from the time of day (#1406). */
    @Test
    fun theEdgeOfALowLatencyDashListIsTheTimeOfDay() {
        var now = 0L
        val window = HlsLiveWindow { now }
        fun listed(first: Long, count: Int, said: String?) =
            playlist(first, count).replace("#EXTINF", "${said?.let { "#EXT-X-KITEPLAYER-LATENCY:$it\n" }.orEmpty()}#EXTINF")
        window.read(base, listed(10, 5, "HOLD=3000000,AHEAD=2500000,ARRIVING=YES"))
        window.opened(address(12))
        assertTrue(window.arriving)
        assertEquals(3_000_000L, window.holdBack())
        assertEquals(-4_000_000L..3_500_000L, window.window())
        now += 1_000_000L
        assertEquals(-4_000_000L..4_500_000L, window.window())
        // The next reading ends two seconds later, and one second has passed since the last.
        window.read(base, listed(11, 5, "HOLD=3000000,AHEAD=3500000,ARRIVING=YES"))
        assertEquals(4_500_000L, window.window()?.last)
        // Two seconds behind the clock is four and a half from the end, in the third segment from it.
        assertEquals(-4, HlsLiveWindow.startIndex(listed(10, 5, "AHEAD=2500000,ARRIVING=YES"), 2_000_000L))
        assertEquals(-3, HlsLiveWindow.startIndex(listed(10, 5, null), 2_000_000L))
        window.read(base, listed(12, 5, null))
        assertFalse(window.arriving)
        assertNull(window.holdBack())
    }
}
