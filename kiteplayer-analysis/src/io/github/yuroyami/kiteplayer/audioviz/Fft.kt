package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A decimation-in-time FFT built once for one size and reused.
 *
 * Every table it needs is built in the constructor, so [forward] allocates nothing on the
 * analysis worker. The size must be a power of two.
 *
 * It takes four points at a time, which is two radix-2 stages in one pass over the arrays. That
 * needs a quarter fewer multiplications and half the loads and stores. The first pass has no
 * multiplications at all.
 */
internal class Fft(public val size: Int) {

    init {
        require(size >= 2 && size and (size - 1) == 0) {
            "an FFT size must be a power of two and at least 2, was $size"
        }
    }

    private val bits: Int = run {
        var count = 0
        while (1 shl count < size) count++
        count
    }

    /** The index pairs that trade places before the butterflies run, one after the other. */
    private val swaps: IntArray = run {
        val pairs = IntArray(size)
        var count = 0
        for (index in 0 until size) {
            var reversed = 0
            for (bit in 0 until bits) {
                if (index shr bit and 1 == 1) reversed = reversed or (1 shl (bits - 1 - bit))
            }
            if (reversed > index) {
                pairs[count++] = index
                pairs[count++] = reversed
            }
        }
        pairs.copyOf(count)
    }

    /** How many points each group already covers when the four-point stages start. */
    private val firstQuarter = if (size < 4) size else if (bits % 2 == 1) 8 else 4

    /**
     * One table for each four-point stage. For each butterfly it holds the cosine and sine of one,
     * two and three times its angle, in the order the stage reads them.
     */
    private val twiddles: Array<FloatArray> = Array((bits - firstQuarter.countTrailingZeroBits()) / 2) { stage ->
        val quarter = firstQuarter shl 2 * stage
        FloatArray(quarter * 6) { at ->
            val angle = -2.0 * PI * (at / 6) * (at % 6 / 2 + 1) / (quarter * 4.0)
            (if (at % 2 == 0) cos(angle) else sin(angle)).toFloat()
        }
    }

    /**
     * Transforms in place. Both arrays must be [size] long. An imaginary input of zero describes
     * one real signal; the spectral-power path also packs a second real channel into that input.
     */
    public fun forward(real: FloatArray, imaginary: FloatArray) {
        require(real.size == size && imaginary.size == size) {
            "both halves must be $size long, got ${real.size} and ${imaginary.size}"
        }

        var pair = 0
        while (pair < swaps.size) {
            val index = swaps[pair]
            val target = swaps[pair + 1]
            var swap = real[index]
            real[index] = real[target]
            real[target] = swap
            swap = imaginary[index]
            imaginary[index] = imaginary[target]
            imaginary[target] = swap
            pair += 2
        }

        if (size == 2) {
            butterfly(real, imaginary, 0, 1, real[1], imaginary[1])
            return
        }
        pointsByFour(real, imaginary)
        if (firstQuarter == 8) pointsByEight(real, imaginary)
        var quarter = firstQuarter
        for (table in twiddles) {
            stage(real, imaginary, quarter, table)
            quarter *= 4
        }
    }

    /** The first two radix-2 stages. Their angles are quarter turns, so nothing is multiplied. */
    private fun pointsByFour(real: FloatArray, imaginary: FloatArray) {
        var at = 0
        while (at < size) {
            val evenReal = real[at] + real[at + 1]
            val evenImaginary = imaginary[at] + imaginary[at + 1]
            val evenRealLess = real[at] - real[at + 1]
            val evenImaginaryLess = imaginary[at] - imaginary[at + 1]
            val oddReal = real[at + 2] + real[at + 3]
            val oddImaginary = imaginary[at + 2] + imaginary[at + 3]
            val oddRealLess = real[at + 2] - real[at + 3]
            val oddImaginaryLess = imaginary[at + 2] - imaginary[at + 3]
            real[at] = evenReal + oddReal
            imaginary[at] = evenImaginary + oddImaginary
            real[at + 1] = evenRealLess + oddImaginaryLess
            imaginary[at + 1] = evenImaginaryLess - oddRealLess
            real[at + 2] = evenReal - oddReal
            imaginary[at + 2] = evenImaginary - oddImaginary
            real[at + 3] = evenRealLess - oddImaginaryLess
            imaginary[at + 3] = evenImaginaryLess + oddRealLess
            at += 4
        }
    }

    /** The third radix-2 stage, for a size whose stages do not pair up. Its angles are eighth turns. */
    private fun pointsByEight(real: FloatArray, imaginary: FloatArray) {
        var at = 0
        while (at < size) {
            butterfly(real, imaginary, at, 4, real[at + 4], imaginary[at + 4])
            var x = real[at + 5]
            var y = imaginary[at + 5]
            butterfly(real, imaginary, at + 1, 4, (x + y) * HALF_ROOT, (y - x) * HALF_ROOT)
            butterfly(real, imaginary, at + 2, 4, imaginary[at + 6], -real[at + 6])
            x = real[at + 7]
            y = imaginary[at + 7]
            butterfly(real, imaginary, at + 3, 4, (y - x) * HALF_ROOT, -(x + y) * HALF_ROOT)
            at += 8
        }
    }

    /** Puts the sum of the point at [lower] and the turned point ([x], [y]) there, and the difference [half] further on. */
    private fun butterfly(real: FloatArray, imaginary: FloatArray, lower: Int, half: Int, x: Float, y: Float) {
        val lowerReal = real[lower]
        val lowerImaginary = imaginary[lower]
        real[lower + half] = lowerReal - x
        imaginary[lower + half] = lowerImaginary - y
        real[lower] = lowerReal + x
        imaginary[lower] = lowerImaginary + y
    }

    /** Joins groups of [quarter] points into groups of four times as many. */
    private fun stage(real: FloatArray, imaginary: FloatArray, quarter: Int, table: FloatArray) {
        var group = 0
        while (group < size) {
            var twiddle = 0
            for (first in group until group + quarter) {
                val second = first + quarter
                val third = second + quarter
                val fourth = third + quarter
                val cosine = table[twiddle]
                val sine = table[twiddle + 1]
                val cosineTwice = table[twiddle + 2]
                val sineTwice = table[twiddle + 3]
                val cosineThrice = table[twiddle + 4]
                val sineThrice = table[twiddle + 5]
                twiddle += 6

                // Bit reversal leaves the second and the third quarter swapped.
                var x = real[second]
                var y = imaginary[second]
                val secondReal = x * cosineTwice - y * sineTwice
                val secondImaginary = x * sineTwice + y * cosineTwice
                x = real[third]
                y = imaginary[third]
                val thirdReal = x * cosine - y * sine
                val thirdImaginary = x * sine + y * cosine
                x = real[fourth]
                y = imaginary[fourth]
                val fourthReal = x * cosineThrice - y * sineThrice
                val fourthImaginary = x * sineThrice + y * cosineThrice

                val evenReal = real[first] + secondReal
                val evenImaginary = imaginary[first] + secondImaginary
                val evenRealLess = real[first] - secondReal
                val evenImaginaryLess = imaginary[first] - secondImaginary
                val oddReal = thirdReal + fourthReal
                val oddImaginary = thirdImaginary + fourthImaginary
                val oddRealLess = thirdReal - fourthReal
                val oddImaginaryLess = thirdImaginary - fourthImaginary
                real[first] = evenReal + oddReal
                imaginary[first] = evenImaginary + oddImaginary
                real[second] = evenRealLess + oddImaginaryLess
                imaginary[second] = evenImaginaryLess - oddRealLess
                real[third] = evenReal - oddReal
                imaginary[third] = evenImaginary - oddImaginary
                real[fourth] = evenRealLess - oddImaginaryLess
                imaginary[fourth] = evenImaginaryLess + oddRealLess
            }
            group += quarter * 4
        }
    }

    public companion object {
        /** A Hann window of [size] points. Reduces the smearing a rectangular cut would leave. */
        public fun hannWindow(size: Int): FloatArray =
            FloatArray(size) { 0.5f * (1f - cos(2.0 * PI * it / (size - 1)).toFloat()) }

        /** How much a Hann window shrinks a steady tone, which the magnitudes divide back out. */
        public const val HANN_COHERENT_GAIN: Float = 0.5f

        /** The sine and the cosine of an eighth turn. */
        private const val HALF_ROOT = 0.70710677f
    }
}
