package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The range of an answer whose `Content-Range` a browser hides, told by its length (#1782). */
class RangeByLengthTest {

    @Test
    fun anAnswerToTheEndGivesThePlaceAndTheSize() {
        assertEquals(ContentRange(0, 999, 1000), rangeByLength(1000, from = 0, until = null))
        assertEquals(ContentRange(600, 999, 1000), rangeByLength(400, from = 600, until = null))
    }

    @Test
    fun aClosedRangeSaysTheSizeOnlyWhenItMetTheEnd() {
        assertEquals(ContentRange(100, 199, null), rangeByLength(100, from = 100, until = 199))
        assertEquals(ContentRange(900, 999, 1000), rangeByLength(100, from = 900, until = 1899))
    }

    @Test
    fun aLengthThatIsMissingOrTooLongTellsNothing() {
        assertNull(rangeByLength(null, from = 0, until = null))
        assertNull(rangeByLength(0, from = 0, until = null))
        assertNull(rangeByLength(101, from = 100, until = 199))
    }

    /** A server limits an answer to a round number of bytes, and some count the last one twice. */
    @Test
    fun aRoundLengthMayBeALimit() {
        for (limit in listOf(500_000L, 1_000_000L, 1_000_001L, 65_536L, 1_048_576L, 1_048_577L)) assertTrue(isRound(limit), "$limit")
        for (size in listOf(1L, 999L, 1_048_575L, 7_340_123L)) assertFalse(isRound(size), "$size")
    }
}
