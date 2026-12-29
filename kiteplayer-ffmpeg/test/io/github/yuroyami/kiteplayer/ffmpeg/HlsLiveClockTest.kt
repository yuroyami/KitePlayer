package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals

/** Every open of a live stream gives one moment of it the same time, whatever clock its parts count on (#1935). */
class HlsLiveClockTest {
    private var nowMicros = 0L

    /** An open that reads [count] segments of two seconds from [first] on and starts [behind] segments from the end. */
    private fun open(first: Long, count: Int, parts: Set<Long> = emptySet(), behind: Int = 3, list: String = "video", lowLatency: Boolean = false): HlsLiveWindow {
        val began = nowMicros
        val window = HlsLiveWindow { nowMicros - began }
        if (lowLatency) window.holdBack(1_000_000)
        window.read("https://cdn.test/$list.m3u8", text(first, count, parts))
        window.opened("https://cdn.test/s-${first + count - behind}.ts")
        return window
    }

    private fun text(first: Long, count: Int, parts: Set<Long>) = buildString {
        append("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        for (sequence in first until first + count) {
            if (sequence in parts) append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:2.000,\ns-$sequence.ts\n")
        }
    }

    /** The time of the first segment an open reads, on its own clock. */
    private fun at(micros: Long) = micros

    @Test
    fun aStreamOnOneClockIsNotMoved() {
        val clock = HlsLiveClock()
        assertEquals(0L, clock.moveFor(open(10, 10), at(34_000_000)))
        nowMicros += 4_000_000
        // The lengths in the list are a little off the media's own times, and those are the ones that count.
        assertEquals(0L, clock.moveFor(open(12, 10), at(38_100_000)))
    }

    @Test
    fun aPartWithAnotherClockIsPutWhereItBelongs() {
        for (own in listOf(5_000_000L, 9_000_000_000L)) {
            nowMicros = 0
            val clock = HlsLiveClock()
            val first = open(10, 10)
            clock.moveFor(first, at(1_034_000_000))
            nowMicros += 6_000_000
            first.read("https://cdn.test/video.m3u8", text(13, 10, setOf(19)))
            // Segment 20 starts at 1040 s of the first clock.
            assertEquals(1_040_000_000 - own, clock.moveFor(open(13, 10, setOf(19)), at(own)), "to the second part")
            assertEquals(0L, clock.moveFor(open(13, 10, setOf(19), behind = 7), at(1_032_000_000)), "back to the first")
            assertEquals(1_040_000_000 - own, clock.moveFor(open(14, 10, setOf(19)), at(own + 2_000_000)), "and again to the second")
        }
    }

    @Test
    fun anEncoderThatStartedAgainGoesOnByTheClockOnTheWall() {
        val clock = HlsLiveClock()
        clock.moveFor(open(500, 10), at(1_014_000_000))
        nowMicros += 20_000_000
        // The edge was at 1020 s, and it is at 1040 s now.
        val moved = clock.moveFor(open(0, 5), at(4_000_000))
        assertEquals(1_034_000_000L, 4_000_000 + moved)
        nowMicros += 2_000_000
        assertEquals(moved, clock.moveFor(open(1, 5), at(6_000_000)))
    }

    @Test
    fun aQualityThatNumbersItsSegmentsApartIsNotTakenAtItsNumbers() {
        val clock = HlsLiveClock()
        clock.moveFor(open(500, 10), at(1_014_000_000))
        nowMicros += 2_000_000
        assertEquals(0L, clock.moveFor(open(401, 100, list = "other"), at(1_016_000_000)))
    }

    @Test
    fun aLowLatencyStreamCountsByTheClockOnTheWall() {
        val clock = HlsLiveClock()
        clock.moveFor(open(0, 10, lowLatency = true), at(1_014_000_000))
        nowMicros += 10_000_000
        assertEquals(0L, clock.moveFor(open(0, 10, lowLatency = true), at(1_024_000_000)), "one clock")
        assertEquals(1_024_000_000L - 7_000_000, clock.moveFor(open(0, 10, lowLatency = true), at(7_000_000)), "another clock")
    }
}
