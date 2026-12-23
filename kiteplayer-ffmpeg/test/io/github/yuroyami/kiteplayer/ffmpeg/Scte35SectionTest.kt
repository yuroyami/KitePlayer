package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals

class Scte35SectionTest {

    /** Each copy of a section names one splice time, whenever it arrives (#1171). */
    @Test
    fun aSectionSentAgainKeepsThePositionOfItsSplice() {
        val positions = (0 until 9).map { tick ->
            val arrivalMicros = ((450_000L + tick) * 100 / 9.0).roundToLong()
            Scte35Section.micros(spliceTicks = 900_000L, arrivalMicros = arrivalMicros)
        }
        assertEquals(setOf(10_000_000L), positions.toSet())
    }

    @Test
    fun aSpliceAcrossTheWrapOfTheClockStaysNearItsArrival() {
        val wrap = 1L shl 33
        assertEquals(1_000_000L, Scte35Section.micros(spliceTicks = 90_000L, arrivalMicros = 0L))
        assertEquals(-1_000_000L, Scte35Section.micros(spliceTicks = wrap - 90_000L, arrivalMicros = 0L))
    }
}
