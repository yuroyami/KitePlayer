package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.HeardRows
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rows of a history written on heard time (#1054). */
class HeardRowsTest {

    /** A ramp whose value is the heard time, so every row must read its own timestamp. */
    private fun ramp(rows: HeardRows, hertz: Int, seconds: Double): Double {
        val sample = FloatArray(1)
        var time = 0.0
        rows.push(sample, 0.0)
        if (hertz == 0) return 0.0
        val dt = 1.0 / hertz
        repeat((seconds * hertz).toInt()) {
            time += dt
            sample[0] = time.toFloat()
            rows.push(sample, dt)
        }
        return time
    }

    @Test
    fun everyDisplayRateWritesThirtyRowsAHeardSecond() {
        for (hertz in listOf(30, 60, 90, 120)) {
            val rows = HeardRows(1, 30f, 120)
            val now = ramp(rows, hertz, 2.0)
            assertEquals(61, rows.count, "two seconds at $hertz Hz: the first row and 60 more")
            // Row k was written k thirtieths before the newest, which sits carry seconds back.
            for (k in 0 until 60) {
                val expected = now - rows.carry - k / 30.0
                assertEquals(expected.toFloat(), rows.row(k, 0), 1e-4f, "row $k at $hertz Hz")
            }
            val live = floatArrayOf(now.toFloat())
            for (age in listOf(0.0, 0.01, 0.4, 1.0, 1.9)) {
                assertEquals((now - age).toFloat(), rows.read(age, 0, live), 1e-4f, "age $age at $hertz Hz")
            }
        }
    }

    @Test
    fun noDisplayStepWritesNothing() {
        val rows = HeardRows(1, 30f, 40)
        ramp(rows, 0, 2.0)
        repeat(100) { rows.push(floatArrayOf(5f), 0.0) }
        assertEquals(1, rows.count, "only the first sample is a row")
    }

    @Test
    fun aPauseWritesNothing() {
        val rows = HeardRows(1, 30f, 40)
        ramp(rows, 60, 0.5)
        val before = rows.count
        val carry = rows.carry
        val newest = rows.row(0, 0)
        repeat(600) { rows.push(floatArrayOf(rows.row(0, 0)), 0.0) }
        assertEquals(before, rows.count)
        assertEquals(carry, rows.carry)
        assertEquals(newest, rows.row(0, 0))
    }

    @Test
    fun aNewEventAtTheSameInstantShowsOnlyAtAgeZero() {
        val rows = HeardRows(1, 30f, 40)
        ramp(rows, 60, 0.5)
        val count = rows.count
        val newest = rows.row(0, 0)
        val live = floatArrayOf(9f)
        rows.push(live, 0.0)
        assertEquals(count, rows.count, "no time passed, so no row")
        assertEquals(newest, rows.row(0, 0))
        assertEquals(9f, rows.read(0.0, 0, live))
    }

    @Test
    fun ageZeroIsTheLiveInputWhenTheCarryIsZero() {
        val rows = HeardRows(1, 30f, 40)
        rows.push(floatArrayOf(0f), 0.0)
        rows.push(floatArrayOf(1f), 1.0 / 30.0)
        assertEquals(0.0, rows.carry, 1e-9)
        assertEquals(1f, rows.row(0, 0))
        val live = floatArrayOf(3f)
        assertEquals(3f, rows.read(0.0, 0, live), "age 0 reads the live input, not the newest row")
        assertEquals(1f, rows.read(1e-9, 0, live), 1e-4f)
    }

    @Test
    fun aLongGapStartsTheHistoryAgain() {
        val rows = HeardRows(1, 30f, 40)
        ramp(rows, 60, 1.0)
        assertTrue(rows.count > 20)
        rows.push(floatArrayOf(7f), 10.0)
        assertEquals(1, rows.count, "a gap longer than the history clears it")
        assertEquals(0.0, rows.carry)
        assertEquals(7f, rows.row(0, 0))
        assertEquals(0f, rows.row(1, 0), "a row not written yet is silence")
        assertEquals(0f, rows.read(1.0, 0, floatArrayOf(7f)), "an age past the rows written reads silence")
    }

    @Test
    fun anImpulseAtTheEndOfAStepLandsOnlyOnItsOwnRow() {
        // Channel 0 is blended, channel 1 is held.
        val rows = HeardRows(2, 30f, 40, heldFrom = 1)
        rows.push(floatArrayOf(0f, 0f), 0.0)
        rows.push(floatArrayOf(1f, 1f), 3.0 / 30.0)
        assertEquals(4, rows.count)
        assertEquals(1f, rows.row(0, 1), "the row at the impulse's time holds it")
        assertEquals(0f, rows.row(1, 1), "a row before the impulse keeps the old value")
        assertEquals(0f, rows.row(2, 1))
        assertEquals(2f / 3f, rows.row(1, 0), 1e-5f, "a blended channel moves smoothly")
    }

    @Test
    fun aSteadyRunAllocatesNothing() {
        val rows = HeardRows(61, 30f, HeardRows.capacityFor(3.2, 30f), heldFrom = 58)
        val live = FloatArray(61) { it / 61f }
        val into = FloatArray(61)
        rows.push(live, 0.0)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        repeat(10_000) {
            rows.push(live, 1.0 / 120.0)
            rows.readRow(it % 96 / 30.0, live, into)
        }
        val allocated = threads.getThreadAllocatedBytes(id) - before
        assertTrue(allocated < 2_048, "10,000 steps allocated $allocated bytes")
    }
}
