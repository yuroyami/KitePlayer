package io.github.yuroyami.kiteplayer.audioviz.viz.motion

/**
 * Keeps values that a picture follows from swinging more than a few times in a second (#1456).
 *
 * The flash guard limits the light a drawing is told to give. It does not see a shape that covers and
 * uncovers a bright ground, or a colour that follows a band, and a chord that a gate cuts five times a
 * second moves those as often. A value here rises at once, so every hit still lands. It also falls at
 * once, until it has fallen [most] times in the last second. It then stays within less than a step of
 * its top, and that top comes down slowly, until the oldest fall is a second old.
 *
 * A [step] is the fall that a viewer sees as a change of the picture, in the value's own unit.
 */
internal class SwingHold(private val step: Float, private val most: Int = MOST) {
    private var seconds = 0.0
    private var top = FloatArray(0)
    private var low = FloatArray(0)
    private var fallen = BooleanArray(0)

    /** The last [most] falls of each value, written round. */
    private var falls = DoubleArray(0)
    private var fallCount = IntArray(0)
    private var passed = 0f

    /** Starts a frame of [count] values, [deltaSeconds] after the last. A new count forgets the past. */
    fun begin(count: Int, deltaSeconds: Float) {
        passed = if (deltaSeconds.isFinite() && deltaSeconds > 0f) deltaSeconds else 0f
        seconds += passed
        if (count == top.size) return
        top = FloatArray(count)
        low = FloatArray(count)
        fallen = BooleanArray(count)
        falls = DoubleArray(count * most)
        fallCount = IntArray(count)
    }

    /** What value [index] may show this frame when it asks for [wanted]. */
    fun of(index: Int, wanted: Float): Float {
        if (fallen[index]) {
            if (wanted < low[index]) low[index] = wanted
            if (wanted < low[index] + step) return wanted
            fallen[index] = false
            top[index] = wanted
            return wanted
        }
        if (wanted >= top[index]) {
            top[index] = wanted
            return wanted
        }
        if (wanted > top[index] - step) return wanted
        val oldest = index * most + fallCount[index] % most
        if (fallCount[index] >= most && seconds - falls[oldest] < WINDOW) {
            top[index] = maxOf(wanted, top[index] - step * SINK * passed)
            return maxOf(wanted, top[index] - step * HOLD)
        }
        falls[oldest] = seconds
        fallCount[index]++
        fallen[index] = true
        low[index] = wanted
        return wanted
    }

    /** One value alone, [begin] included. */
    fun of(wanted: Float, deltaSeconds: Float): Float {
        begin(1, deltaSeconds)
        return of(0, wanted)
    }

    fun reset() = begin(0, 0f)

    private companion object {
        const val MOST = 3

        /** A little over the second that the policy counts in. */
        const val WINDOW = 1.05

        /** The share of a step that a held value may still move. */
        const val HOLD = 0.8f

        /** Steps a second that a held top comes down, slow enough to be no fall of its own. */
        const val SINK = 0.5f
    }
}
