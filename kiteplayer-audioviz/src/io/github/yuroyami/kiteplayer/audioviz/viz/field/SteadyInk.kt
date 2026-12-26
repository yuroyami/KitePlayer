package io.github.yuroyami.kiteplayer.audioviz.viz.field

import kotlin.math.max
import kotlin.math.min

/**
 * The ink of a [MemoryField] as its picture shows it, with a limit on how often a cell goes dark.
 *
 * A layer that streams past makes a cell bright and then dark, and close layers would make it flash.
 * A rise always shows at once. A cell falls freely at most once in [APART] seconds. Until it may fall
 * again it sinks at [SINK], which is slower than the change that counts as a flash.
 */
internal class SteadyInk(private val ink: FloatArray, val age: FloatArray, private val columns: Int) {
    /** What the picture shows: the ink, and what is held above it, smoothed so that neighbours agree. */
    val shown = ink.copyOf()
    private val spare = FloatArray(ink.size)

    private val high = ink.copyOf()
    private val low = ink.copyOf()
    private val falling = BooleanArray(ink.size)

    // Seconds until each cell may fall again.
    private val wait = FloatArray(ink.size)

    fun follow(target: FloatArray, targetAge: FloatArray, seconds: Float) {
        for (cell in ink.indices) {
            wait[cell] = max(0f, wait[cell] - seconds)
            val wanted = target[cell]
            val now = ink[cell]
            // Only a real rise shows new ink at once. Otherwise the age drifts, because age is colour too.
            if (wanted > now + SMALL) {
                age[cell] = targetAge[cell]
            } else {
                val drift = AGEING * seconds
                age[cell] += (targetAge[cell] - age[cell]).coerceIn(-drift, drift)
            }
            if (wanted >= now) {
                ink[cell] = wanted
                if (falling[cell] && wanted > low[cell] + SMALL) falling[cell] = false
                if (!falling[cell]) high[cell] = max(high[cell], wanted)
                continue
            }
            if (!falling[cell] && high[cell] - wanted > SMALL && wait[cell] <= 0f) {
                wait[cell] = APART
                falling[cell] = true
            }
            if (falling[cell]) {
                ink[cell] = wanted
                low[cell] = wanted
                high[cell] = wanted
            } else if (high[cell] - wanted <= SMALL) {
                ink[cell] = wanted
            } else {
                ink[cell] = max(wanted, now - SINK * seconds)
                high[cell] = ink[cell]
            }
        }
        for (cell in ink.indices) shown[cell] = ink[cell] - target[cell]
        repeat(PASSES) {
            smooth(shown, spare, 1)
            smooth(spare, shown, columns)
        }
        // Never under what a cell holds, or the smoothing would let it fall after all.
        for (cell in ink.indices) shown[cell] = max(ink[cell], target[cell] + shown[cell])
    }

    /** One pass of a 1 2 1 mean over neighbours [apart] cells from each other. */
    private fun smooth(from: FloatArray, into: FloatArray, apart: Int) {
        val last = from.size - 1
        for (cell in from.indices) {
            into[cell] = 0.25f * from[max(cell - apart, 0)] + 0.5f * from[cell] + 0.25f * from[min(cell + apart, last)]
        }
    }

    private companion object {
        /** A change of ink too small to read as a flash. */
        const val SMALL = 0.05f

        /** How many times the held ink is smoothed. */
        const val PASSES = 5

        /** How fast the age of a cell may change without a rise, in seconds a second. */
        const val AGEING = 1.5f

        /** The least time between two falls of a cell, in seconds. */
        const val APART = 1.9f

        /** How fast a cell goes dark until it may fall again, in ink a second. */
        const val SINK = 0.15f
    }
}
