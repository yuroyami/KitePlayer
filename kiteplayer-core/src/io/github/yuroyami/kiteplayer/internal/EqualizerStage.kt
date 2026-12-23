package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.EqualizerSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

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
 * State is per band per channel, which is what stops the left channel's history leaking into the
 * right one. The coefficients and the history are `Double`: the poles of a low band sit so close to
 * the unit circle, and closer the higher the rate, that a `Float` moved the 31 Hz band by up to
 * 1.3 dB at the 352.8 kHz of a DSD file (#1234). The samples stay `Float`.
 *
 * Not thread safe. The feeder owns it, and a settings change is applied by that same worker between
 * buffers, which is also why a change is a coefficient swap rather than an interpolation: the
 * transient of a swap is one buffer and inaudible, and interpolating twenty coefficients per sample
 * to avoid it would cost more than the filter.
 */
internal class EqualizerStage(private val channels: Int, private val sampleRate: Int) {

    init {
        require(channels >= 1) { "an equaliser needs at least one channel, was $channels" }
        require(sampleRate > 0) { "an equaliser needs a real sample rate, was $sampleRate" }
    }

    private val bandCount = EqualizerSettings.Bands.size

    /** Per band: b0, b1, b2, a1, a2, already normalised by a0. */
    private val coefficients = DoubleArray(bandCount * 5)

    /** Per band per channel: x1, x2, y1, y2. */
    private val history = DoubleArray(bandCount * channels * 4)

    private var preamp = 1.0

    /** True while the stage would do nothing, in which case [apply] does nothing. */
    var isFlat: Boolean = true
        private set

    /**
     * A band whose centre is at or above the Nyquist frequency is skipped.
     *
     * At 32 kHz the 16 kHz band sits exactly on it, where the cookbook's `cos(w0)` is -1 and the
     * filter degenerates. Leaving it out is honest: the material cannot carry that band.
     */
    private val bandActive = BooleanArray(bandCount)

    fun set(settings: EqualizerSettings) {
        preamp = 10.0.pow(settings.preampDb / 20.0)
        isFlat = settings.isFlat
        if (isFlat) {
            reset()
            return
        }
        for (band in 0 until bandCount) {
            val centre = EqualizerSettings.Bands[band]
            val active = centre * 2f < sampleRate
            bandActive[band] = active
        }
        val gains = filterGains(settings.gainsDb)
        for (band in 0 until bandCount) {
            if (bandActive[band]) writeCoefficients(band, EqualizerSettings.Bands[band], gains[band])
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
        val inverse = unmix ?: invert(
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
    private fun responseDb(band: Int, gainDb: Double, at: Int): Double {
        val a = 10.0.pow(gainDb / 40.0)
        // The frequency as the analogue filter behind the cookbook's sees it, in units of its centre.
        val w = tan(PI * EqualizerSettings.Bands[at] / sampleRate) / tan(PI * EqualizerSettings.Bands[band] / sampleRate)
        val off = (1.0 - w * w).pow(2)
        return 10.0 * log10((off + (a * w / Q).pow(2)) / (off + (w / (a * Q)).pow(2)))
    }

    /** The inverse of [matrix], by elimination. The largest share of every band is at its own centre. */
    private fun invert(matrix: Array<DoubleArray>): Array<DoubleArray> {
        val size = matrix.size
        val rows = Array(size) { row -> DoubleArray(2 * size) { if (it < size) matrix[row][it] else if (it - size == row) 1.0 else 0.0 } }
        for (pivot in 0 until size) {
            val scale = rows[pivot][pivot]
            for (at in rows[pivot].indices) rows[pivot][at] /= scale
            for (row in 0 until size) {
                if (row == pivot) continue
                val factor = rows[row][pivot]
                for (at in rows[row].indices) rows[row][at] -= factor * rows[pivot][at]
            }
        }
        return Array(size) { rows[it].copyOfRange(size, 2 * size) }
    }

    /** The cookbook peaking filter. At [centre] its magnitude is exactly [gainDb]. */
    private fun writeCoefficients(band: Int, centre: Float, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * centre / sampleRate
        val alpha = sin(w0) / (2.0 * Q)
        val a0 = 1.0 + alpha / a
        val at = band * 5
        coefficients[at] = (1.0 + alpha * a) / a0
        coefficients[at + 1] = (-2.0 * cos(w0)) / a0
        coefficients[at + 2] = (1.0 - alpha * a) / a0
        coefficients[at + 3] = (-2.0 * cos(w0)) / a0
        coefficients[at + 4] = (1.0 - alpha / a) / a0
    }

    /** Forgets every filter's history. Called on a flush, so a seek carries no tail across. */
    fun reset() {
        history.fill(0.0)
    }

    /**
     * Filters the first [frames] sample frames of interleaved [samples] in place.
     *
     * Only those frames: the pipeline reuses one buffer, and its tail holds audio from an earlier
     * and longer conversion that has already been handed on.
     */
    fun apply(samples: FloatArray, frames: Int) {
        if (isFlat || frames <= 0) return
        var base = 0
        for (frame in 0 until frames) {
            for (channel in 0 until channels) {
                var value = samples[base + channel] * preamp
                for (band in 0 until bandCount) {
                    if (!bandActive[band]) continue
                    val c = band * 5
                    val h = (band * channels + channel) * 4
                    val x1 = history[h]
                    val x2 = history[h + 1]
                    val y1 = history[h + 2]
                    val y2 = history[h + 3]
                    val out = coefficients[c] * value +
                        coefficients[c + 1] * x1 +
                        coefficients[c + 2] * x2 -
                        coefficients[c + 3] * y1 -
                        coefficients[c + 4] * y2
                    history[h + 1] = x1
                    history[h] = value
                    history[h + 3] = y1
                    history[h + 2] = out
                    value = out
                }
                samples[base + channel] = value.toFloat()
            }
            base += channels
        }
        // After sound turns to digital silence the history decays towards zero, and the samples it
        // gives would pass through the subnormal floats, which x86 multiplies slowly. A value this
        // small is far below any output's resolution, so it is snapped to zero once a block (#824).
        for (i in history.indices) {
            if (abs(history[i]) < DENORMAL_FLOOR) history[i] = 0.0
        }
    }

    private companion object {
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
