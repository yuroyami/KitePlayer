package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
}
