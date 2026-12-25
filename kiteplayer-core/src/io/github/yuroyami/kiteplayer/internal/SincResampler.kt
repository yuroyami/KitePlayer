package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.spi.AudioResampler
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.min
import kotlin.math.sin

/**
 * Rate conversion by a windowed-sinc polyphase filter.
 *
 * ### Why this and not interpolation
 *
 * This replaced a two-tap linear interpolator whose own documentation said no
 * document may present it as production rate conversion. Linear interpolation is a weak low-pass on
 * the way down and leaves images of the signal on the way up: on music it dulls the top end and adds
 * a haze of aliasing that a listener hears as "not quite right" without being able to name it.
 *
 * A sinc kernel is the exact answer to the question "what was the signal between these samples", and
 * a windowed one is the practical version of it. Every output frame is a weighted sum of [taps]
 * input frames around its position. The weights depend only on where the output falls BETWEEN two
 * input frames, so all of them are computed once at construction into a table of [phases] rows, and
 * the hot loop is a dot product with no trigonometry in it. Two ordinary rates meet in so few
 * positions that the table has a row for each of them; see [exact].
 *
 * ### The one decision that matters
 *
 * The kernel's cutoff is the LOWER of the two Nyquist frequencies. Going up that is the source's, so
 * the filter is transparent. Going DOWN it is the target's, and that is the whole point: everything
 * above the new Nyquist is removed before it can fold back into the audible band. Interpolation
 * cannot do this, and folded content is the audible defect this class exists to remove.
 *
 * ### Why it holds state
 *
 * A buffer boundary is not a signal boundary. An output frame near the end of a buffer needs input
 * frames from the next one, and one near the start needs input from the previous one, so the input
 * is kept in one running buffer and only the frames no tap can still reach are dropped. Restarting
 * at every buffer instead is a discontinuity per buffer, which at 21 ms per buffer is a 47 Hz buzz
 * laid over the audio: the single most common way a hand-written resampler sounds broken.
 *
 * The read position is an integer frame index plus an exact fraction, never a
 * floating-point accumulator, so it cannot drift over a long session. The stream stays sample-locked
 * to the source for as long as it lasts. The index is 64-bit, because one step of a large
 * downsampling ratio can be most of the range of an Int.
 *
 * A step can also pass every frame that is held. The frames it jumps over are then dropped as they
 * arrive, counted in [skip], rather than kept in the buffer only to be thrown away.
 *
 * ### Timing
 *
 * There is no timing error to compensate. Output frame `k` is defined at input position
 * `k * source / target` and the kernel is centred on it, so the output is aligned with the input
 * exactly; what the lookahead delays is when a frame can be PRODUCED, not where it sits in time. The
 * stream does start with [taps] / 2 input frames of implied silence before it, which fades the first
 * 0.36 ms in at 44.1 kHz, and ends holding the same amount until [flush] pushes it out.
 *
 * One instance per format pair, held by [AudioPipeline]. Not thread safe: it belongs to the audio
 * feeder, and [reset] belongs to the seek path, which runs with the feeder quiescent.
 */
internal class SincResampler(
    private val sourceRate: Int,
    private val targetRate: Int,
    private val channels: Int,
) : AudioResampler {
    init {
        require(sourceRate > 0) { "a source rate of $sourceRate is not a rate" }
        require(targetRate > 0) { "a target rate of $targetRate is not a rate" }
        require(channels > 0) { "$channels channels cannot be resampled" }
    }

    /** True when the rates match, in which case the caller should not spend a copy on this stage. */
    val isPassThrough: Boolean get() = sourceRate == targetRate

    /**
     * Input frames under the kernel. [TAPS] going up. Going down, more by the ratio of the rates, up
     * to [MAX_TAPS]: how fast the filter falls depends on how long it is in time, and [TAPS] frames
     * of 352.8 kHz are a seventh of what they are at 48, so a tone above the new Nyquist folded back
     * only 25 dB down (#1129).
     */
    private val taps: Int =
        if (sourceRate <= targetRate) TAPS else minOf((TAPS.toLong() * sourceRate / targetRate + 1) / 2 * 2, MAX_TAPS.toLong()).toInt()

    /**
     * How many positions between two input frames an output can fall at: the target rate over the
     * largest whole number that divides both rates. 160 from 44.1 to 48 kHz, 147 the other way, and
     * one from 96 to 48. The read position counts in these, so its fraction names the row of an
     * [exact] table with no division.
     */
    private val positions: Int = targetRate / greatestCommonDivisor(sourceRate, targetRate)

    /** Rows enough to interpolate between: fewer for a longer kernel, which changes less from one input frame to the next. */
    private val interpolatedPhases: Int = maxOf(PHASES * TAPS / taps, MIN_PHASES)

    /**
     * True when the table has one row for each position that occurs, so no weight is interpolated and
     * none is rounded to a neighbour. Only a pair of rates with little in common, such as 47,999 and
     * 48,000 Hz, meets in more positions than a table is worth (#1510).
     */
    private val exact: Boolean = positions <= EXACT_TABLE_FACTOR * interpolatedPhases

    /** Rows of the table between two input frames. */
    private val phases: Int = if (exact) positions else interpolatedPhases

    private val half = taps / 2

    /**
     * [phases] rows of [taps] weights, one row per position between two input frames. When rows are
     * interpolated there is a last one more, the first moved one tap later, so the row after any row
     * exists to interpolate towards.
     */
    private val kernel: Array<FloatArray> = buildKernel()

    /** The weights between two rows, for the frame under construction. Unused when [exact]. */
    private val between = FloatArray(if (exact) 0 else taps)

    /**
     * Input frames not yet dropped: the taps a future output still needs, plus everything that has
     * arrived and not been reached. Seeded with [half] frames of silence so the first real frame
     * sits where the kernel can be centred on it without reading before the start.
     */
    private var pending: FloatArray = FloatArray(half * channels)
    private var pendingFrames: Int = half

    /**
     * Integer frame position of the next output inside [pending]. Past [pendingFrames] while a
     * long step waits for its input.
     */
    private var readIndex: Long = half.toLong()

    /** Fractional part of that position, over [positions]. Always in `0 until positions`. */
    private var remainder: Int = 0

    /** Input frames still to drop as they arrive: the part of a step that went past [pending]. */
    private var skip: Long = 0

    /** One output's step through the input: [step] whole frames and [stepRemainder] over [positions]. */
    private val step: Long = sourceRate.toLong() / targetRate
    private val stepRemainder: Int = (sourceRate.toLong() % targetRate * positions / targetRate).toInt()

    /**
     * Converts [frames] sample frames of interleaved [input] into interleaved [output].
     *
     * @return frames written to [output]. Never more than [outputCapacity] of [frames].
     */
    override fun process(input: FloatArray, frames: Int, output: FloatArray): Int {
        if (frames <= 0) return 0
        require(input.size >= frames.toLong() * channels) {
            "$frames frames of $channels channels need ${frames.toLong() * channels} values, got ${input.size}"
        }
        val capacity = outputCapacity(frames)
        require(output.size >= capacity.toLong() * channels) {
            "$frames input frames can produce $capacity output frames, which need " +
                "${capacity.toLong() * channels} values, got ${output.size}"
        }
        append(input, frames)
        val produced = produce(output)
        dropConsumed()
        return produced
    }

    /**
     * Pushes out what the kernel is still holding, by running [half] frames of silence through it.
     *
     * The end of a stream is the one place the lookahead would otherwise cost real audio: without
     * this the last 0.36 ms at 44.1 kHz never leaves the filter. Silence is the correct thing to
     * feed, because silence is what follows the end of the media.
     *
     * @return frames written to [output]. Call once, at end of stream.
     */
    override fun flush(output: FloatArray): Int {
        if (isPassThrough) return 0
        append(FloatArray(half * channels), half)
        val produced = produce(output)
        dropConsumed()
        return produced
    }

    private fun append(input: FloatArray, frames: Int) {
        // The frames a long step jumped over never enter the buffer.
        val skipped = minOf(skip, frames.toLong()).toInt()
        skip -= skipped
        val kept = frames - skipped
        if (kept == 0) return
        val needed = (pendingFrames.toLong() + kept) * channels
        require(needed <= Int.MAX_VALUE) { "$needed values do not fit in one array" }
        if (pending.size < needed) {
            pending = pending.copyOf(maxOf(needed, minOf(pending.size * 2L, Int.MAX_VALUE.toLong())).toInt())
        }
        input.copyInto(pending, pendingFrames * channels, skipped * channels, frames * channels)
        pendingFrames += kept
    }

    /**
     * Produces every output whose whole tap window has arrived.
     *
     * The window around position `p` spans `p - half + 1` to `p + half`, so the last output this
     * call can serve sits at `pendingFrames - 1 - half`. Everything past that waits for the next
     * buffer, which is what makes a buffer boundary invisible in the result.
     */
    private fun produce(output: FloatArray): Int {
        var produced = 0
        val last = pendingFrames - 1L - half
        while (readIndex <= last) {
            val weights = if (exact) kernel[remainder] else weightsBetweenRows()
            val from = (readIndex - half + 1).toInt() * channels
            val outBase = produced * channels
            for (channel in 0 until channels) {
                output[outBase + channel] = weightedSum(weights, 0, pending, from + channel, channels, taps)
            }
            produced++

            // Integers only: this is the step that would drift if the position were a double. The
            // whole frames and the fraction are added separately, so neither sum can overflow.
            readIndex += step
            // Counted down from the top, because the sum of the two can pass the range of an Int.
            if (remainder >= positions - stepRemainder) {
                remainder -= positions - stepRemainder
                readIndex++
            } else {
                remainder += stepRemainder
            }
        }
        return produced
    }

    /**
     * The weights at the position [remainder] names, between the two rows around it and not those of
     * the one below: snapped to a row, the timing error of up to 1/phases of a frame changed from
     * frame to frame, which is phase noise that grows with frequency, 62 dB under a 10 kHz tone where
     * the filter allows 94 (#661). libswresample interpolates the same way by default.
     */
    private fun weightsBetweenRows(): FloatArray {
        val scaled = remainder.toLong() * phases
        val phase = (scaled / positions).toInt().coerceIn(0, phases - 1)
        val fraction = (scaled - phase.toLong() * positions).toFloat() / positions
        val below = kernel[phase]
        val above = kernel[phase + 1]
        val weights = between
        for (tap in weights.indices) weights[tap] = below[tap] + (above[tap] - below[tap]) * fraction
        return weights
    }

    /**
     * Drops the frames no future tap can reach, and moves the read position with them. When that
     * is more than [pending] holds, the rest is dropped from the input still to come.
     */
    private fun dropConsumed() {
        val keep = readIndex - half + 1
        if (keep <= 0) return
        if (keep >= pendingFrames) {
            skip += keep - pendingFrames
            pendingFrames = 0
        } else {
            val kept = keep.toInt()
            pending.copyInto(pending, 0, kept * channels, pendingFrames * channels)
            pendingFrames -= kept
        }
        readIndex -= keep
    }

    /**
     * How many output frames [inputFrames] input frames can produce, at most.
     *
     * Counted against the backlog as well as the input, because a call that arrives after several
     * short ones releases what they left behind as well as its own. Zero input sizes a [flush],
     * which feeds [half] frames of silence. An answer past the range of an Int is [Int.MAX_VALUE],
     * never a wrapped number.
     */
    override fun outputCapacity(inputFrames: Int): Int {
        val frames = if (inputFrames <= 0) half else inputFrames
        val capacity = (frames.toLong() + taps) * targetRate / sourceRate + 2
        return if (capacity > Int.MAX_VALUE) Int.MAX_VALUE else capacity.toInt()
    }

    /**
     * Forgets everything held and the read position. The seek path.
     *
     * Filtering across a seek would mix the old position into the new one, and carrying the
     * fractional position would offset the new position by a fraction of a frame.
     */
    override fun reset() {
        pending.fill(0f, 0, min(pending.size, half * channels))
        pendingFrames = half
        readIndex = half.toLong()
        remainder = 0
        skip = 0
    }

    /** Nothing to release: the kernel and the backlog are ordinary arrays. */
    override fun close() = Unit

    /**
     * The weights, once, for every position an output can fall at between two input frames.
     *
     * Each row is normalised to sum to one. Without that the output amplitude ripples from row to
     * row, which is heard as a whine at the beat frequency between the two rates: a resampler can
     * be perfectly aliasing-free and still sound wrong for exactly this reason.
     */
    private fun buildKernel(): Array<FloatArray> {
        // The lower of the two Nyquists, with a little transition room. Going down, this is what
        // removes the content that would otherwise fold back into the audible band.
        val cutoff = min(1.0, targetRate.toDouble() / sourceRate) * ROLLOFF
        return Array(if (exact) phases else phases + 1) { phase ->
            val fraction = phase.toDouble() / phases
            var sum = 0.0
            val row = FloatArray(taps) { tap ->
                // Distance from this tap to the output position, in input frames.
                val distance = (tap - half + 1).toDouble() - fraction
                val value = cutoff * sinc(cutoff * distance) * window(distance)
                sum += value
                value.toFloat()
            }
            if (abs(sum) > 1e-9) {
                val scale = (1.0 / sum).toFloat()
                for (tap in row.indices) row[tap] *= scale
            }
            row
        }
    }

    private fun sinc(x: Double): Double {
        if (x == 0.0) return 1.0
        val piX = PI * x
        return sin(piX) / piX
    }

    /**
     * Kaiser, with [KAISER_BETA]. A Blackman window over 32 taps left a transition band a third of
     * the Nyquist wide, so going from 48 to 44.1 kHz a 23 kHz tone came through only 32 dB down,
     * folded to 21.1 kHz, and 19 kHz was already 1.5 dB down (#826).
     */
    private fun window(distance: Double): Double {
        val ratio = distance / half
        if (ratio <= -1.0 || ratio >= 1.0) return 0.0
        return besselI0(KAISER_BETA * sqrt(1.0 - ratio * ratio)) / KAISER_NORM
    }

    internal companion object {
        /**
         * Taps per output frame, where the rate goes up; [taps] says how it grows going down.
         *
         * Sixty-four, with the Kaiser window and the corner at [ROLLOFF], computed from the kernel
         * over every phase (#826): from 48 to 44.1 kHz a 23 kHz tone is 76 dB down before it
         * folds, 19 kHz loses nothing measurable and 20 kHz 0.6 dB. Thirty-two
         * taps with a Blackman window gave 32 dB, 1.5 dB and 4.3 dB.
         * The cost is 64 multiply-adds per channel per output frame, about 6 million a second at
         * 48 kHz stereo, still small next to the decode.
         */
        const val TAPS: Int = 64

        /** The most taps a large step down takes, which covers a ratio of 16. */
        const val MAX_TAPS: Int = 1024

        /** The fewest rows a table has when its rows are interpolated. */
        const val MIN_PHASES: Int = 32

        /** The Kaiser window's shape: 7 trades transition width and stopband depth best at [TAPS]. */
        const val KAISER_BETA: Double = 7.0

        private val KAISER_NORM: Double = besselI0(KAISER_BETA)

        /** The modified Bessel function of the first kind, order zero, by its power series. */
        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            val quarter = x * x / 4.0
            while (true) {
                term *= quarter / (k.toDouble() * k)
                sum += term
                if (term < 1e-17 * sum) return sum
                k++
            }
        }

        /**
         * Positions between two input frames that get their own row of weights, for a kernel of [TAPS],
         * when the two rates meet in too many positions for each to have one.
         *
         * An output between two rows takes the weights interpolated between them. Snapped to the
         * row below, the error of up to one part in [PHASES] of a frame was phase noise of -62 dB
         * at 10 kHz, far above what the filter itself leaves (#661).
         */
        const val PHASES: Int = 512

        /** How many times the rows of an interpolated table an exact one may have. 640 rows take 11.025 to 48 kHz. */
        const val EXACT_TABLE_FACTOR: Int = 2

        private fun greatestCommonDivisor(first: Int, second: Int): Int {
            var a = first
            var b = second
            while (b != 0) {
                val rest = a % b
                a = b
                b = rest
            }
            return a
        }

        /**
         * Where the passband ends, as a fraction of the Nyquist it is protecting.
         *
         * Not 1.0: a brick wall at exactly Nyquist needs infinite taps, so the last few percent are
         * given up as transition band. At 44.1 kHz this puts the corner near 20.9 kHz, above
         * anything most listeners can hear, with the stopband deep from just past the Nyquist.
         */
        const val ROLLOFF: Double = 0.95
    }
}
