package io.github.yuroyami.kiteplayer.internal

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp

/**
 * Crossfeed for headphones (#1674): a little of the low tones of each side goes to the other ear, as
 * the sound of a speaker does in a room.
 *
 * With `d` the other side less this one, and `low` a one-pole low-pass at [CORNER_HZ], each side is
 *
 *     out = in + feed * low(d)
 *
 * A low tone on one side only is then heard at `feed` in the other ear and at `1 - feed` in its own. The
 * low-pass holds back what crosses by about 0.2 ms, the time that sound needs around a head. A high
 * tone stays on its side. What both sides share has no `d`, so a mono sound passes sample for sample,
 * and the sum of the two sides never changes.
 *
 * A change glides in 50 ms, so it does not click. Not thread safe: the feeder owns it.
 */
internal class CrossfeedStage(private val channels: Int, sampleRate: Int) {
    private val keep = exp(-2.0 * PI * CORNER_HZ / sampleRate).toFloat()
    private val step = MOST_FEED / (sampleRate / 20).coerceAtLeast(1)

    private var feed = 0f
    private var wanted = 0f
    private var low = 0f
    private var started = false

    /** True while the stage would leave every sample as it is. */
    val isIdentity: Boolean get() = channels != 2 || feed == 0f && wanted == 0f

    /** Moves to [strength], from 0 for none to 1 for the most. */
    fun set(strength: Float) {
        wanted = MOST_FEED * strength.coerceIn(0f, 1f)
        if (!started) feed = wanted
    }

    /** Mixes the first [frames] frames of interleaved [samples] in place. */
    fun apply(samples: FloatArray, frames: Int) {
        if (frames > 0) started = true
        if (isIdentity) {
            low = 0f
            return
        }
        for (frame in 0 until frames) {
            if (feed != wanted) feed = if (abs(wanted - feed) <= step) wanted else if (wanted > feed) feed + step else feed - step
            val left = samples[frame * 2]
            val right = samples[frame * 2 + 1]
            low = low * keep + (right - left) * (1f - keep)
            samples[frame * 2] = left + feed * low
            samples[frame * 2 + 1] = right - feed * low
        }
        // A silent tail would run into numbers so small that some processors take them slowly.
        if (abs(low) < 1e-15f) low = 0f
    }

    /** Forgets the sound of the place before a seek. */
    fun reset() {
        low = 0f
        feed = wanted
    }

    companion object {
        const val CORNER_HZ: Double = 700.0

        /** At full strength, a low tone in the other ear is 3.5 dB under the one in its own. */
        const val MOST_FEED: Float = 0.4f
    }
}
