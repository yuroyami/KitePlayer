package io.github.yuroyami.kiteplayer.audioviz.viz

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Projects N band heights onto a drawing's own J columns or zones.
 *
 * With fewer outputs than inputs, output j covers the bands in [jN / J, (j + 1) N / J). Its value
 * is the square root of the overlap-weighted mean of the squared heights, so one loud band in a
 * group still shows. With more outputs than inputs, each output reads the bands at its centre,
 * interpolated linearly. Equal counts copy the input exactly.
 *
 * The overlaps are worked out when either count changes. A steady run allocates nothing. Traces use
 * [WaveformResampler] instead.
 */
internal class BandProjector {
    private var inputs = -1
    private var outputs = -1

    // Fewer outputs: for output j, its bands start at first[j] and its weights sit at offset[j] onward.
    private var first = IntArray(0)
    private var offset = IntArray(0)
    private var weights = FloatArray(0)
    private var totals = FloatArray(0)

    // More outputs: the band below each output's centre, and how far towards the next one it sits.
    private var below = IntArray(0)
    private var toward = FloatArray(0)

    /** Writes [into].size outputs projected from [from]. Empty input gives zeros. */
    fun project(from: FloatArray, into: FloatArray) {
        val n = from.size
        val j = into.size
        if (j == 0) return
        if (n == 0) {
            into.fill(0f)
            return
        }
        if (n == j) {
            from.copyInto(into)
            return
        }
        if (n != inputs || j != outputs) plan(n, j)
        if (j < n) {
            for (out in 0 until j) {
                val start = first[out]
                val at = offset[out]
                val end = if (out + 1 < j) offset[out + 1] else weights.size
                var sum = 0f
                for (k in 0 until end - at) {
                    val value = from[start + k]
                    sum += weights[at + k] * value * value
                }
                into[out] = sqrt(sum / totals[out])
            }
        } else {
            for (out in 0 until j) {
                val lower = below[out]
                val upper = min(lower + 1, n - 1)
                into[out] = from[lower] + (from[upper] - from[lower]) * toward[out]
            }
        }
    }

    private fun plan(n: Int, j: Int) {
        inputs = n
        outputs = j
        if (j < n) {
            first = IntArray(j)
            offset = IntArray(j)
            totals = FloatArray(j)
            // Count the weights first, so they fit one array.
            var count = 0
            for (out in 0 until j) {
                val a = out.toDouble() * n / j
                val b = (out + 1).toDouble() * n / j
                count += ceil(b).toInt().coerceAtMost(n) - floor(a).toInt()
            }
            weights = FloatArray(count)
            var at = 0
            for (out in 0 until j) {
                val a = out.toDouble() * n / j
                val b = (out + 1).toDouble() * n / j
                val start = floor(a).toInt()
                val end = ceil(b).toInt().coerceAtMost(n)
                first[out] = start
                offset[out] = at
                var total = 0.0
                for (band in start until end) {
                    val overlap = min(b, band + 1.0) - max(a, band.toDouble())
                    weights[at++] = overlap.toFloat()
                    total += overlap
                }
                totals[out] = total.toFloat()
            }
        } else {
            below = IntArray(j)
            toward = FloatArray(j)
            for (out in 0 until j) {
                val centre = ((out + 0.5) * n / j - 0.5).coerceIn(0.0, (n - 1).toDouble())
                val lower = floor(centre).toInt().coerceIn(0, n - 1)
                below[out] = lower
                toward[out] = (centre - lower).toFloat()
            }
        }
    }
}
