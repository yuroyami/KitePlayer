package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import kotlin.math.ln
import kotlin.math.pow

/**
 * The display height of each analyser band for Bars, on one fixed artistic map.
 *
 * Fixed bandwidth compensation: pink-noise power in an ERB cell is proportional to ln(high/low).
 * Balance can compensate that slope by up to 6 dB, referenced to the lowest cell. This depends
 * only on the published band edges, never a band's recent maximum or the loudest bar in a frame.
 * Sensitivity is a power gain in dB, applied to the inverse of the shared fourth-root height
 * curve. A zero input stays zero. The linear scale of each band is worked out once per change of
 * the band edges or the controls, and the height curve is applied once.
 */
internal class BarBank {
    /** The display height of each band, 0 to 1. */
    var heights: FloatArray = FloatArray(0)
        private set

    /** The analyser's peak of each band on the same map, never below its height. */
    var peaks: FloatArray = FloatArray(0)
        private set

    private var octaveBalance = FloatArray(0)
    private var scales = FloatArray(0)
    private var lowHz = Double.NaN
    private var highHz = Double.NaN
    private var scaledFor = Float.NaN
    private var balancedFor = Float.NaN

    fun update(frame: SpectrumFrame, sensitivityDb: Float, balance: Float, curve: Float) {
        val bands = frame.bands
        if (heights.size != bands.size) {
            heights = FloatArray(bands.size)
            peaks = FloatArray(bands.size)
            octaveBalance = FloatArray(bands.size) { 1f }
            scales = FloatArray(bands.size)
            lowHz = Double.NaN
            scaledFor = Float.NaN
        }
        if (bands.isEmpty()) return
        val power = frame.power?.takeIf { it.bandCount == bands.size }
        val low = power?.bandLowHz(0) ?: 0.0
        val high = power?.bandHighHz(bands.lastIndex) ?: 0.0
        if (low != lowHz || high != highHz) {
            lowHz = low
            highHz = high
            scaledFor = Float.NaN
            val reference = if (power != null && low > 0.0) ln(power.bandHighHz(0) / low) else 0.0
            for (index in bands.indices) {
                val bottom = power?.bandLowHz(index) ?: 0.0
                val top = power?.bandHighHz(index) ?: 0.0
                val octaves = if (bottom > 0.0 && top > bottom) ln(top / bottom) else 0.0
                octaveBalance[index] = if (octaves > 0.0 && reference > 0.0)
                    (reference / octaves).coerceIn(1.0, MAX_BALANCE_POWER).toFloat() else 1f
            }
        }
        if (sensitivityDb != scaledFor || balance != balancedFor) {
            scaledFor = sensitivityDb
            balancedFor = balance
            val gain = 10f.pow(sensitivityDb / 40f)
            for (index in bands.indices) scales[index] = gain * octaveBalance[index].pow(balance / 4f)
        }
        val analysed = frame.peaks
        for (index in bands.indices) {
            heights[index] = displayHeight(bands[index], scales[index], curve)
            val peak = if (index < analysed.size) analysed[index] else bands[index]
            peaks[index] = maxOf(heights[index], displayHeight(peak, scales[index], curve))
        }
    }

    fun clear() {
        heights.fill(0f)
        peaks.fill(0f)
    }

    private companion object {
        const val HEIGHT_FLOOR = 0.05623413f
        const val MAX_BALANCE_POWER = 3.9810717055349722

        fun displayHeight(value: Float, scale: Float, curve: Float): Float {
            if (!value.isFinite() || value <= 0f) return 0f
            val floorLift = HEIGHT_FLOOR * (scale - 1f) / (1f - HEIGHT_FLOOR)
            // Analysis has already clipped its noise floor. Fade in the lifted floor near zero so
            // amplification cannot turn a decaying, almost-zero tail into a visible plateau.
            val fade = if (floorLift > 0f) (value / 0.08f).coerceAtMost(1f) else 1f
            val raised = value.coerceAtMost(1f) * scale + floorLift * fade
            return raised.coerceIn(0f, 1f).pow(curve)
        }
    }
}
