package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteffmpeg.Timecode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Numbers and timecodes of pictures from their times (#1788). */
class FrameCountsTest {
    private val ntsc = Rational(60000, 1001)

    @Test
    fun aTimeRoundedToAMillisecondHasItsNumber() {
        val frames = SteadyFrames(83_000L, ntsc, 6_000_000, null)
        for (number in listOf(0L, 1L, 2L, 999L, 1_000L, 5_184_001L)) {
            val at = checkNotNull(frames.microsOf(number))
            for (rounded in listOf(at, at / 1_000 * 1_000, (at + 999) / 1_000 * 1_000)) assertEquals(number, frames.numberAt(rounded))
            // Halfway to the next one it still shows.
            assertEquals(number, frames.numberAt(at + 8_000))
        }
        assertEquals(0, frames.numberAt(0))
        assertNull(frames.microsOf(6_000_000))
        assertNull(frames.microsOf(-1))
        assertNull(frames.timecodeOf(3))
        assertNull(frames.numberOf("00:00:00:00"))
    }

    @Test
    fun theTimecodeSkipsNumbersAndGoesPastMidnight() {
        val start = checkNotNull(Timecode.parse("23:59:59;58", ntsc))
        val frames = SteadyFrames(0, ntsc, 10_000, start)
        assertEquals("23:59:59;59", frames.timecodeOf(1))
        assertEquals("00:00:00;00", frames.timecodeOf(2))
        assertEquals("00:00:59;59", frames.timecodeOf(3_601))
        assertEquals("00:01:00;04", frames.timecodeOf(3_602))
        for (number in listOf(0L, 1L, 2L, 3_601L, 3_602L, 9_999L)) assertEquals(number, frames.numberOf(checkNotNull(frames.timecodeOf(number))))
        assertEquals(3_602, frames.numberOf("00:01:00:04"))
        for (wrong in listOf("00:01:00;01", "23:59:59;57", "12:00:00;00", "", "1520", "aa:bb")) assertNull(frames.numberOf(wrong), wrong)
    }

    @Test
    fun aListIsSteadyOnlyWhenEveryPictureStandsAtItsStep() {
        val rounded = LongArray(500) { it * 1_001_000L / 24_000 * 1_000 }
        assertEquals(499, SteadyFrames.of(rounded, Rational(24000, 1001), null)?.numberAt(rounded[499]))
        assertNull(SteadyFrames.of(LongArray(500) { rounded[it] + if (it > 300) 41_000 else 0 }, Rational(24000, 1001), null))
        val list = ListedFrames(longArrayOf(0, 40_000, 41_000, 900_000))
        assertEquals(listOf(0L, 0L, 1L, 2L, 3L), listOf(0L, 39_999L, 40_000L, 41_000L, 5_000_000L).map(list::numberAt))
        assertEquals(listOf(900_000L, null), listOf(list.microsOf(3), list.microsOf(4)))
    }
}
