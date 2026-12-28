package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.EqualizerFilterKind
import io.github.yuroyami.kiteplayer.EqualizerSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Ten peaking filters per channel, in series.
 *
 * Each band is one biquad from the standard cookbook: a peaking equaliser whose magnitude response
 * at its own centre frequency is exactly the gain it is given, and which tends to unity a couple of
 * octaves either side. A filter still has a part of its gain at the centres of its neighbours, so
 * the ten sliders are not the ten filter gains: [filterGains] works out the filters whose sum is the
 * curve the sliders draw (#1239). Ten of them in series is what a graphic equaliser IS, and the reason to
 * write it here rather than reach for a filter chain is that this runs on every buffer of every
 * platform, wasm included, and must cost nothing when it is switched off.
 *
 * [isFlat] is what makes that true: with every gain at zero the stage is skipped entirely rather
 * than running twenty multiply-accumulates per sample against coefficients that happen to be the
 * identity, so an ordinary file pays nothing at all.
 *
 * The filters of [EqualizerSettings.filters] run after the ten bands, each as it is written (#1672).
 *
 * State is per band per channel, which is what stops the left channel's history leaking into the
 * right one. The coefficients and the history are `Double`: the poles of a low band sit so close to
 * the unit circle, and closer the higher the rate, that a `Float` moved the 31 Hz band by up to
 * 1.3 dB at the 352.8 kHz of a DSD file (#1234). The samples stay `Float`.
 *
 * A change while sound flows runs the old filters and the new ones side by side for ten milliseconds
 * and crossfades from one output to the other, because a swap from one sample to the next clicks
 * (#1122). Flat is the sound as it came. A change that arrives during a crossfade waits for its end,
 * and only the last such change is played, so a dragged slider crossfades from value to value. A
 * stage that has played nothing since it was made or reset takes its settings at once.
 *
 * Not thread safe. The feeder owns it, and a settings change is applied by that same worker between
 * buffers.
 */
internal class EqualizerStage(private val channels: Int, private val sampleRate: Int) {

    init {
        require(channels >= 1) { "an equaliser needs at least one channel, was $channels" }
        require(sampleRate > 0) { "an equaliser needs a real sample rate, was $sampleRate" }
    }

    private val bandCount = EqualizerSettings.Bands.size

    /** One setting's filters and what they remember. */
    private inner class Filters {
        /** The ten bands, and after them the filters of the settings (#1672). */
        var count = bandCount
            private set

        /** Which of them run. The ten bands stand aside while they are level and there are other filters. */
        var active = BooleanArray(bandCount)
            private set

        /** Per band: b0, b1, b2, a1, a2, already normalised by a0. */
        var coefficients = DoubleArray(bandCount * 5)
            private set

        /** Per band per channel: x1, x2, y1, y2. */
        var history = DoubleArray(bandCount * channels * 4)
            private set

        /** Makes room for [next] bands. What the first of them remember stays. */
        fun size(next: Int) {
            if (next == count) return
            count = next
            active = active.copyOf(next)
            coefficients = coefficients.copyOf(next * 5)
            history = history.copyOf(next * channels * 4)
        }

        /**
         * Goes on from what [old] remembers. A band that did not run there starts from the sound that the last
         * band before it gave, as if it had been level until now.
         */
        fun follow(old: Filters) {
            if (old.flat) return history.fill(0.0)
            for (channel in 0 until channels) {
                var x1 = 0.0
                var x2 = 0.0
                for (band in 0 until count) {
                    if (!active[band]) continue
                    val h = (band * channels + channel) * 4
                    if (band < old.count && old.active[band]) {
                        old.history.copyInto(history, h, h, h + 4)
                    } else {
                        history[h] = x1
                        history[h + 1] = x2
                        history[h + 2] = x1
                        history[h + 3] = x2
                    }
                    x1 = history[h + 2]
                    x2 = history[h + 3]
                }
            }
        }

        var preamp = 1.0

        /** True when these leave the sound as it came. */
        var flat = true
    }

    /** The filters the stage plays, and those a crossfade leaves behind. */
    private var now = Filters()
    private var before = Filters()

    /** Frames of a crossfade from [before] to [now], and how many of them are left. */
    private val rampFrames = (sampleRate / 100).coerceAtLeast(1)
    private var rampLeft = 0

    private var settings = EqualizerSettings.Flat

    /** The last change that arrived during a crossfade, which starts when it ends. */
    private var waiting: EqualizerSettings? = null

    /** True once sound has passed, after which a change crossfades. */
    private var started = false

    /** True while the stage would do nothing, in which case [apply] does nothing. */
    val isFlat: Boolean get() = now.flat && rampLeft == 0

    /**
     * A band whose centre is at or above the Nyquist frequency is skipped.
     *
     * At 32 kHz the 16 kHz band sits exactly on it, where the cookbook's `cos(w0)` is -1 and the
     * filter degenerates. Leaving it out is honest: the material cannot carry that band.
     */
    private val bandActive = BooleanArray(bandCount)

    init {
        for (band in 0 until bandCount) bandActive[band] = EqualizerSettings.Bands[band] * 2f < sampleRate
    }

    fun set(next: EqualizerSettings) {
        if (rampLeft > 0) {
            waiting = next.takeIf { it != settings }
            return
        }
        if (next == settings) return
        settings = next
        if (!started) {
            configure(now, next)
            return
        }
        val old = now
        now = before
        before = old
        // The new filters go on from what the old ones remember, so they start in the sound.
        configure(now, next)
        now.follow(old)
        rampLeft = rampFrames
    }

    private fun configure(filters: Filters, settings: EqualizerSettings) {
        filters.preamp = 10.0.pow(settings.preampDb / 20.0)
        filters.flat = settings.isFlat
        if (filters.flat) {
            filters.history.fill(0.0)
            return
        }
        val extra = settings.filters
        filters.size(bandCount + extra.size)
        val banded = extra.isEmpty() || settings.gainsDb.any { it != 0f }
        for (band in 0 until bandCount) filters.active[band] = banded && bandActive[band]
        if (banded) {
            val gains = filterGains(settings.gainsDb)
            for (band in 0 until bandCount) {
                if (bandActive[band]) writeCoefficients(filters.coefficients, band, EqualizerFilterKind.Peak, EqualizerSettings.Bands[band].toDouble(), gains[band], Q)
            }
        }
        for ((index, filter) in extra.withIndex()) {
            val band = bandCount + index
            // What a low shelf or a low cut above the sound does, it does to all of it, and the other kinds nothing.
            val reaches = filter.frequencyHz * 2.0 < sampleRate
            val low = filter.kind == EqualizerFilterKind.LowShelf || filter.kind == EqualizerFilterKind.LowCut
            filters.active[band] = !filter.isFlat && (reaches || low)
            if (!filters.active[band]) continue
            val hertz = minOf(filter.frequencyHz.toDouble(), sampleRate * 0.49)
            writeCoefficients(filters.coefficients, band, filter.kind, hertz, filter.gainDb.toDouble(), filter.q.toDouble())
        }
    }

    /** The share of each active band's gain, in decibels, that lands at each active centre, inverted. */
    private var unmix: Array<DoubleArray>? = null

    /**
     * The filter gains, in decibels, whose sum at each active centre is the slider's own (#1239).
     *
     * In decibels the response of a filter grows almost in step with its gain, so ten equations
     * solved once are nearly right, and each pass solves them again for what is left. Every curve of
     * sliders within 12 dB either way is within [GAIN_TOLERANCE_DB] in five passes, and the steepest,
     * sliders that alternate between the two ends, needs filters of 20 dB.
     */
    private fun filterGains(sliders: List<Float>): DoubleArray {
        val active = (0 until bandCount).filter { bandActive[it] }
        val inverse = unmix ?: inverseOf(
            Array(active.size) { at ->
                DoubleArray(active.size) { responseDb(active[it], PROBE_DB, active[at]) / PROBE_DB }
            },
        ).also { unmix = it }
        val gains = DoubleArray(bandCount)
        for (pass in 0 until MAX_PASSES) {
            val left = DoubleArray(active.size) { at ->
                sliders[active[at]] - active.sumOf { responseDb(it, gains[it], active[at]) }
            }
            if (left.all { abs(it) < GAIN_TOLERANCE_DB }) break
            for (row in active.indices) {
                gains[active[row]] += active.indices.sumOf { inverse[row][it] * left[it] }
            }
        }
        return gains
    }

    /** The gain in decibels that band [band], set to [gainDb], has at the centre of band [at]. */
    private fun responseDb(band: Int, gainDb: Double, at: Int): Double =
        peakDb(EqualizerSettings.Bands[band].toDouble(), Q, gainDb, EqualizerSettings.Bands[at].toDouble(), sampleRate)

    /** The cookbook filter of [kind] at [hertz], normalised by its a0. A peak has exactly [gainDb] there. */
    private fun writeCoefficients(coefficients: DoubleArray, band: Int, kind: EqualizerFilterKind, hertz: Double, gainDb: Double, q: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * hertz / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val c = cos(w0)
        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double
        when (kind) {
            EqualizerFilterKind.Peak -> {
                b0 = 1.0 + alpha * a
                b1 = -2.0 * c
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * c
                a2 = 1.0 - alpha / a
            }
            EqualizerFilterKind.LowShelf, EqualizerFilterKind.HighShelf -> {
                // A high shelf is a low one with the frequencies mirrored, which turns the sign of the cosine.
                val side = if (kind == EqualizerFilterKind.LowShelf) 1.0 else -1.0
                val m = side * c
                val slope = 2.0 * sqrt(a) * alpha
                b0 = a * (a + 1 - (a - 1) * m + slope)
                b1 = side * 2.0 * a * (a - 1 - (a + 1) * m)
                b2 = a * (a + 1 - (a - 1) * m - slope)
                a0 = a + 1 + (a - 1) * m + slope
                a1 = side * -2.0 * (a - 1 + (a + 1) * m)
                a2 = a + 1 + (a - 1) * m - slope
            }
            EqualizerFilterKind.LowCut, EqualizerFilterKind.HighCut -> {
                val low = kind == EqualizerFilterKind.LowCut
                val edge = if (low) 1.0 + c else 1.0 - c
                b0 = edge / 2.0
                b1 = if (low) -edge else edge
                b2 = edge / 2.0
                a0 = 1.0 + alpha
                a1 = -2.0 * c
                a2 = 1.0 - alpha
            }
        }
        val at = band * 5
        coefficients[at] = b0 / a0
        coefficients[at + 1] = b1 / a0
        coefficients[at + 2] = b2 / a0
        coefficients[at + 3] = a1 / a0
        coefficients[at + 4] = a2 / a0
    }

    /**
     * Forgets every filter's history, and ends a crossfade where it was going. Called on a flush, so
     * a seek carries no tail across.
     */
    fun reset() {
        now.history.fill(0.0)
        before.history.fill(0.0)
        rampLeft = 0
        started = false
        takeWaiting()
    }

    /** Starts the change that waited for the crossfade before it. */
    private fun takeWaiting() {
        val next = waiting ?: return
        waiting = null
        set(next)
    }

    /**
     * Filters the first [frames] sample frames of interleaved [samples] in place.
     *
     * Only those frames: the pipeline reuses one buffer, and its tail holds audio from an earlier
     * and longer conversion that has already been handed on.
     */
    fun apply(samples: FloatArray, frames: Int) {
        if (frames <= 0) return
        started = true
        var from = 0
        while (from < frames && rampLeft > 0) {
            val until = minOf(frames, from + rampLeft)
            crossfade(samples, from, until)
            from = until
            if (rampLeft == 0) {
                settle(before)
                takeWaiting()
            }
        }
        if (now.flat) return
        while (from < frames) {
            val count = minOf(BLOCK_FRAMES, frames - from)
            filterBlock(now, samples, from * channels, count)
            from += count
        }
        settle(now)
    }

    /** One block of samples between two bands, interleaved. The bands need more than a Float holds. */
    private val block = DoubleArray(BLOCK_FRAMES * channels)

    /**
     * Runs [frames] frames of [samples], from the value at [start] on, through [filters], and makes
     * what [step] makes of them one by one.
     *
     * The bands are the outer loop, so what a band remembers stays in registers for the whole block,
     * and two channels pass a band side by side. Sample by sample, each of the ten bands waited for
     * the one before it, and wrote its memory back every time (#1512).
     */
    private fun filterBlock(filters: Filters, samples: FloatArray, start: Int, frames: Int) {
        val block = block
        val values = frames * channels
        val preamp = filters.preamp
        for (index in 0 until values) block[index] = samples[start + index] * preamp
        for (band in 0 until filters.count) {
            if (!filters.active[band]) continue
            var channel = 0
            while (channel + 1 < channels) {
                filterPair(filters, band, channel, values)
                channel += 2
            }
            if (channel < channels) filterOne(filters, band, channel, values)
        }
        for (index in 0 until values) samples[start + index] = block[index].toFloat()
    }

    /** Runs [channel] and the one after it in [block] through one [band]. */
    private fun filterPair(filters: Filters, band: Int, channel: Int, values: Int) {
        val block = block
        val history = filters.history
        val c = band * 5
        val b0 = filters.coefficients[c]
        val b1 = filters.coefficients[c + 1]
        val b2 = filters.coefficients[c + 2]
        val a1 = filters.coefficients[c + 3]
        val a2 = filters.coefficients[c + 4]
        val h = (band * channels + channel) * 4
        var leftX1 = history[h]
        var leftX2 = history[h + 1]
        var leftY1 = history[h + 2]
        var leftY2 = history[h + 3]
        var rightX1 = history[h + 4]
        var rightX2 = history[h + 5]
        var rightY1 = history[h + 6]
        var rightY2 = history[h + 7]
        var at = channel
        while (at < values) {
            val left = block[at]
            val right = block[at + 1]
            val leftOut = b0 * left + b1 * leftX1 + b2 * leftX2 - a2 * leftY2 - a1 * leftY1
            val rightOut = b0 * right + b1 * rightX1 + b2 * rightX2 - a2 * rightY2 - a1 * rightY1
            leftX2 = leftX1
            leftX1 = left
            leftY2 = leftY1
            leftY1 = leftOut
            rightX2 = rightX1
            rightX1 = right
            rightY2 = rightY1
            rightY1 = rightOut
            block[at] = leftOut
            block[at + 1] = rightOut
            at += channels
        }
        history[h] = leftX1
        history[h + 1] = leftX2
        history[h + 2] = leftY1
        history[h + 3] = leftY2
        history[h + 4] = rightX1
        history[h + 5] = rightX2
        history[h + 6] = rightY1
        history[h + 7] = rightY2
    }

    /** Runs [channel] in [block] through one [band]: mono, and the last of an odd count. */
    private fun filterOne(filters: Filters, band: Int, channel: Int, values: Int) {
        val block = block
        val history = filters.history
        val c = band * 5
        val b0 = filters.coefficients[c]
        val b1 = filters.coefficients[c + 1]
        val b2 = filters.coefficients[c + 2]
        val a1 = filters.coefficients[c + 3]
        val a2 = filters.coefficients[c + 4]
        val h = (band * channels + channel) * 4
        var x1 = history[h]
        var x2 = history[h + 1]
        var y1 = history[h + 2]
        var y2 = history[h + 3]
        var at = channel
        while (at < values) {
            val value = block[at]
            val out = b0 * value + b1 * x1 + b2 * x2 - a2 * y2 - a1 * y1
            x2 = x1
            x1 = value
            y2 = y1
            y1 = out
            block[at] = out
            at += channels
        }
        history[h] = x1
        history[h + 1] = x2
        history[h + 2] = y1
        history[h + 3] = y2
    }

    private fun crossfade(samples: FloatArray, from: Int, until: Int) {
        for (frame in from until until) {
            rampLeft--
            val weight = 1.0 - rampLeft.toDouble() / rampFrames
            for (channel in 0 until channels) {
                val at = frame * channels + channel
                val sample = samples[at].toDouble()
                val old = if (before.flat) sample else step(before, channel, sample)
                val new = if (now.flat) sample else step(now, channel, sample)
                samples[at] = (old + (new - old) * weight).toFloat()
            }
        }
    }

    /** Runs one sample of [channel] through [filters], for the crossfade, which mixes two settings. */
    private fun step(filters: Filters, channel: Int, sample: Double): Double {
        val coefficients = filters.coefficients
        val history = filters.history
        var value = sample * filters.preamp
        for (band in 0 until filters.count) {
            if (!filters.active[band]) continue
            val c = band * 5
            val h = (band * channels + channel) * 4
            val x1 = history[h]
            val x2 = history[h + 1]
            val y1 = history[h + 2]
            val y2 = history[h + 3]
            // y1 last: it is the newest value, so the next sample waits for one product and one
            // subtraction and not two. [filterPair] and [filterOne] add in the same order.
            val out = coefficients[c] * value +
                coefficients[c + 1] * x1 +
                coefficients[c + 2] * x2 -
                coefficients[c + 4] * y2 -
                coefficients[c + 3] * y1
            history[h + 1] = x1
            history[h] = value
            history[h + 3] = y1
            history[h + 2] = out
            value = out
        }
        return value
    }

    /**
     * After sound turns to digital silence the history decays towards zero, and the samples it
     * gives would pass through the subnormal floats, which x86 multiplies slowly. A value this
     * small is far below any output's resolution, so it is snapped to zero once a block (#824).
     */
    private fun settle(filters: Filters) {
        val history = filters.history
        for (i in history.indices) {
            if (abs(history[i]) < DENORMAL_FLOOR) history[i] = 0.0
        }
    }

    private companion object {
        /** Frames that pass the bands together, few enough that a block of stereo stays in the first cache. */
        const val BLOCK_FRAMES = 512

        /** Below this a filter's history is silence; well above the subnormal floats, near 1.2e-38. */
        const val DENORMAL_FLOOR = 1e-15

        /**
         * The bandwidth of each filter.
         *
         * 1.41 puts the points of half the gain half an octave either side, so ten octave bands
         * overlap enough to be continuous and little enough that moving one is audible as that band
         * rather than as its neighbours.
         */
        const val Q = 1.41

        /** The gain at which the overlap of the bands is measured, in decibels. */
        const val PROBE_DB = 6.0

        /** How close to its slider the gain at a centre has to come, in decibels. */
        const val GAIN_TOLERANCE_DB = 0.01

        /** More passes than any curve of sliders needs. */
        const val MAX_PASSES = 8
    }
}
