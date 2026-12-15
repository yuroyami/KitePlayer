package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import java.lang.management.ManagementFactory
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The band projection onto a drawing's own columns (#1054). */
class BandProjectorTest {

    @Test
    fun equalCountsGiveTheInputExactly() {
        val input = FloatArray(48) { (it * 37 % 11) / 10f }
        val output = FloatArray(48)
        BandProjector().project(input, output)
        assertContentEquals(input, output)
    }

    @Test
    fun oneBandFillsEveryOutput() {
        val output = FloatArray(32) { -1f }
        BandProjector().project(floatArrayOf(0.6f), output)
        for (value in output) assertEquals(0.6f, value, 1e-6f)
    }

    @Test
    fun emptyInputGivesZeros() {
        val output = FloatArray(22) { 1f }
        BandProjector().project(FloatArray(0), output)
        assertTrue(output.all { it == 0f })
    }

    @Test
    fun aHandComputedOverlap() {
        // Five bands onto two outputs: [0, 2.5) and [2.5, 5).
        val input = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f)
        val output = FloatArray(2)
        BandProjector().project(input, output)
        val left = sqrt((0.01f + 0.04f + 0.5f * 0.09f) / 2.5f)
        val right = sqrt((0.5f * 0.09f + 0.16f + 0.25f) / 2.5f)
        assertEquals(left, output[0], 1e-6f)
        assertEquals(right, output[1], 1e-6f)
    }

    @Test
    fun moreOutputsThanInputsInterpolateAtTheBandCentres() {
        val output = FloatArray(8)
        BandProjector().project(floatArrayOf(0f, 1f), output)
        // Band centres sit at outputs 1.5 and 5.5; the ends hold the nearest band.
        assertEquals(0f, output[0], 1e-6f)
        assertEquals(0f, output[1], 1e-6f)
        assertEquals(1f, output[6], 1e-6f)
        assertEquals(1f, output[7], 1e-6f)
        for (index in 1 until 8) assertTrue(output[index] >= output[index - 1], "the ramp rises: ${output.toList()}")
    }

    @Test
    fun aHighToneNeverLeaksIntoTheFirstOutput() {
        for (columns in listOf(1, 2, 7, 22, 32, 47, 64, 96)) {
            val input = FloatArray(48)
            input[47] = 1f
            val output = FloatArray(columns)
            BandProjector().project(input, output)
            if (columns > 1) assertEquals(0f, output[0], 0f, "$columns columns")
            assertTrue(output.last() > 0f, "the tone shows in the last of $columns columns")
        }
    }

    @Test
    fun aSteadyRunAllocatesNothing() {
        val projector = BandProjector()
        val input = FloatArray(48) { it / 48f }
        val narrow = FloatArray(22)
        val wide = FloatArray(96)
        projector.project(input, narrow)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        repeat(10_000) { projector.project(input, narrow) }
        val allocated = threads.getThreadAllocatedBytes(id) - before
        assertTrue(allocated < 2_048, "10,000 projections allocated $allocated bytes")
        // A change of count plans again, and then is steady again.
        projector.project(input, wide)
        val again = threads.getThreadAllocatedBytes(id)
        repeat(10_000) { projector.project(input, wide) }
        assertTrue(threads.getThreadAllocatedBytes(id) - again < 2_048, "the new plan allocates nothing per frame")
    }
}
