package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals

class TimbreTest {
    /** The two readings by their definitions, one logarithm for each bin, over spectra from silent to loud. */
    @Test
    fun theReadingsAreTheWeightedMeanOctaveAndTheRatioOfTheTwoMeans() {
        for ((rate, size) in listOf(48_000 to 2_048, 44_100 to 2_048, 96_000 to 4_096, 8_000 to 256)) {
            val timbre = Timbre(size / 2, rate, size)
            val hzPerBin = rate.toDouble() / size
            val lowest = (60.0 / hzPerBin).toInt().coerceAtLeast(1)
            val highest = (10_000.0 / hzPerBin).toInt().coerceAtMost(size / 2 - 1)
            for (scale in listOf(1e-8, 1e-3, 1.0, 16.0)) {
                val magnitudes = FloatArray(size / 2) { bin ->
                    if (bin % 5 == 0) 0f else (scale * (1 + sin(0.37 * bin * bin)) / 2).toFloat()
                }
                var weighted = 0.0
                var total = 0.0
                var logs = 0.0
                for (bin in lowest..highest) {
                    weighted += magnitudes[bin] * log2(bin * hzPerBin / 60.0)
                    total += magnitudes[bin]
                    logs += ln(magnitudes[bin] + 1e-9)
                }
                val count = highest - lowest + 1
                timbre.feed(magnitudes)
                assertEquals(weighted / total / log2(10_000.0 / 60.0), timbre.centroid.toDouble(), 2e-5, "$rate Hz at $scale")
                assertEquals(exp(logs / count) / (total / count + 1e-9), timbre.flatness.toDouble(), 2e-5, "$rate Hz at $scale")
            }
            timbre.feed(FloatArray(size / 2))
            assertEquals(0f, timbre.centroid)
            assertEquals(0f, timbre.flatness)
        }
    }
}
