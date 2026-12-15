package io.github.yuroyami.kiteplayer.audioviz.viz

import kotlin.math.ceil
import kotlin.math.floor

/**
 * A history of rows written on heard time, at a fixed number of rows per heard second.
 *
 * A drawing pushes its live sample once per step with the heard seconds the step adds. The rows
 * land on a clock of their own: row k of the history is the sample as it was k periods before the
 * newest row, whatever the display rate. A pause or a silence adds no heard time and writes nothing.
 *
 * Each row holds [width] channels. Channels below [heldFrom] are blended between the previous and
 * the new sample at the row's own time. Channels from [heldFrom] on are held: a row written before
 * the new sample's time keeps the previous value, so an impulse delivered at the end of a step never
 * lands on rows dated earlier than that step.
 *
 * Age 0 is the live sample. Between it and the newest row the reading blends the two. Rows not
 * written yet read as silence. One steady run allocates nothing.
 */
internal class HeardRows(
    val width: Int,
    val rowsPerSecond: Float,
    val capacity: Int,
    private val heldFrom: Int = width,
) {
    /** Seconds between two rows. */
    val period: Double = 1.0 / rowsPerSecond

    private val data = FloatArray(width * capacity)
    private val previous = FloatArray(width)

    /** The slot of the newest row, -1 while empty. */
    private var head = -1

    /** Rows written and still kept, at most [capacity]. */
    var count: Int = 0
        private set

    /** Seconds of heard time since the newest row, from 0 up to just under [period]. */
    var carry: Double = 0.0
        private set

    /** True once the first sample has started the clock. */
    var started: Boolean = false
        private set

    /**
     * Adds [now], the live sample, [heardSeconds] after the last one. The first sample is written
     * at once and starts the clock. A gap longer than the whole history starts it again.
     */
    fun push(now: FloatArray, heardSeconds: Double) {
        val dt = if (heardSeconds.isFinite()) heardSeconds else 0.0
        if (!started || dt > capacity * period || dt < 0.0) {
            clear()
            started = true
            write(now, now, 1.0, true)
            now.copyInto(previous, 0, 0, width)
            return
        }
        if (dt > 0.0) {
            var at = period - carry
            var written = 0
            while (at <= dt + TOLERANCE) {
                write(previous, now, (at / dt).coerceIn(0.0, 1.0), at >= dt - TOLERANCE)
                written++
                at += period
            }
            carry = (carry + dt - written * period).coerceIn(0.0, period - TOLERANCE)
        }
        now.copyInto(previous, 0, 0, width)
    }

    /** Channel [channel] at [ageSeconds] back, with [live] as the reading at age 0. */
    fun read(ageSeconds: Double, channel: Int, live: FloatArray): Float {
        if (ageSeconds <= 0.0) return live[channel]
        if (ageSeconds < carry) {
            val share = (ageSeconds / carry).toFloat()
            return live[channel] + (row(0, channel) - live[channel]) * share
        }
        val q = (ageSeconds - carry) / period
        val index = floor(q).toInt()
        val share = (q - index).toFloat()
        val a = row(index, channel)
        return a + (row(index + 1, channel) - a) * share
    }

    /** Every channel at [ageSeconds] back into [into], as [read] gives them. */
    fun readRow(ageSeconds: Double, live: FloatArray, into: FloatArray) {
        if (ageSeconds <= 0.0) {
            live.copyInto(into, 0, 0, width)
            return
        }
        if (ageSeconds < carry) {
            val share = (ageSeconds / carry).toFloat()
            for (channel in 0 until width) into[channel] = live[channel] + (row(0, channel) - live[channel]) * share
            return
        }
        val q = (ageSeconds - carry) / period
        val index = floor(q).toInt()
        val share = (q - index).toFloat()
        for (channel in 0 until width) {
            val a = row(index, channel)
            into[channel] = a + (row(index + 1, channel) - a) * share
        }
    }

    /** Channel [channel] of row [index], 0 the newest. A row not written yet reads 0. */
    fun row(index: Int, channel: Int): Float {
        if (index < 0 || index >= count) return 0f
        val slot = (head - index + capacity) % capacity
        return data[slot * width + channel]
    }

    /** Forgets every row and the clock, for a seek or a new song. */
    fun clear() {
        head = -1
        count = 0
        carry = 0.0
        started = false
        previous.fill(0f)
    }

    private fun write(from: FloatArray, to: FloatArray, share: Double, reached: Boolean) {
        head = (head + 1) % capacity
        if (count < capacity) count++
        val base = head * width
        val t = share.toFloat()
        for (channel in 0 until heldFrom) data[base + channel] = from[channel] + (to[channel] - from[channel]) * t
        for (channel in heldFrom until width) data[base + channel] = if (reached) to[channel] else from[channel]
    }

    companion object {
        /** A thousandth of a millisecond, so float steps that add up a hair past a row boundary still write it. */
        const val TOLERANCE: Double = 1e-6

        /** The rows that cover [oldestSeconds] at [rowsPerSecond], plus the neighbour an age between two rows reads. */
        fun capacityFor(oldestSeconds: Double, rowsPerSecond: Float): Int = ceil(oldestSeconds * rowsPerSecond).toInt() + 2
    }
}
