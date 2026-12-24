package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FftTest {

    @Test
    fun rejectsSizesThatAreNotPowersOfTwo() {
        assertFailsWith<IllegalArgumentException> { Fft(100) }
        assertFailsWith<IllegalArgumentException> { Fft(0) }
    }

    @Test
    fun constantInputPutsEverythingInTheFirstBin() {
        val size = 64
        val real = FloatArray(size) { 1f }
        val imaginary = FloatArray(size)

        Fft(size).forward(real, imaginary)

        assertEquals(size.toFloat(), real[0], 1e-3f, "a constant is all direct current")
        for (bin in 1 until size) {
            assertTrue(magnitude(real, imaginary, bin) < 1e-3f, "bin $bin should be empty")
        }
    }

    @Test
    fun aSineLandsInItsOwnBin() {
        val size = 64
        val bin = 8
        val real = FloatArray(size) { sin(2.0 * PI * bin * it / size).toFloat() }
        val imaginary = FloatArray(size)

        Fft(size).forward(real, imaginary)

        val loudest = (0 until size / 2).maxByOrNull { magnitude(real, imaginary, it) }
        assertEquals(bin, loudest, "a tone at bin $bin must peak at bin $bin")
        // Real input mirrors, so half the energy sits in each of the two matching bins.
        assertEquals(size / 2f, magnitude(real, imaginary, bin), 1e-2f)
    }

    /** Sizes whose stages pair up and sizes with one stage left over, down to the smallest. */
    @Test
    fun everySizeMatchesTheDirectTransform() {
        for (size in listOf(2, 4, 8, 16, 32, 64, 128, 256, 512, 1_024)) {
            val real = FloatArray(size) { sin(0.7 * it * it + 0.3).toFloat() }
            val imaginary = FloatArray(size) { sin(1.3 * it * it + 1.1).toFloat() }
            val inputReal = real.copyOf()
            val inputImaginary = imaginary.copyOf()
            Fft(size).forward(real, imaginary)
            for (bin in 0 until size) {
                var expectedReal = 0.0
                var expectedImaginary = 0.0
                for (index in 0 until size) {
                    val angle = -2.0 * PI * (bin * index % size) / size
                    expectedReal += inputReal[index] * cos(angle) - inputImaginary[index] * sin(angle)
                    expectedImaginary += inputReal[index] * sin(angle) + inputImaginary[index] * cos(angle)
                }
                assertEquals(expectedReal, real[bin].toDouble(), 2e-5, "real bin $bin of $size")
                assertEquals(expectedImaginary, imaginary[bin].toDouble(), 2e-5, "imaginary bin $bin of $size")
            }
        }
    }

    @Test
    fun energySurvivesTheTransform() {
        val size = 256
        val samples = FloatArray(size) { sin(0.31 * it).toFloat() + 0.4f * sin(2.7 * it).toFloat() }
        val timeEnergy = samples.fold(0.0) { sum, value -> sum + value.toDouble() * value }

        val real = samples.copyOf()
        val imaginary = FloatArray(size)
        Fft(size).forward(real, imaginary)

        var binEnergy = 0.0
        for (bin in 0 until size) {
            val value = magnitude(real, imaginary, bin).toDouble()
            binEnergy += value * value
        }

        // Parseval's theorem for this convention: the bins hold N times the samples' energy.
        assertEquals(timeEnergy * size, binEnergy, timeEnergy * size * 1e-4)
    }

    @Test
    fun theHannWindowStartsAndEndsAtZero() {
        val window = Fft.hannWindow(32)
        assertEquals(0f, window.first(), 1e-6f)
        assertEquals(0f, window.last(), 1e-6f)
        assertEquals(1f, window[window.size / 2], 5e-3f)
    }

    private fun magnitude(real: FloatArray, imaginary: FloatArray, bin: Int): Float =
        sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin])
}
