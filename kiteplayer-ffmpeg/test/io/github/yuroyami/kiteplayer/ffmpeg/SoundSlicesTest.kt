package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The slices a waveform is gathered in while the length of the sound is still unknown (#1208). */
class SoundSlicesTest {

    /** A sound of [seconds] that is loud in its second half only. */
    private fun drawn(seconds: Int, buckets: Int): Waveform {
        val slices = SoundSlices(buckets)
        val rate = 8_000
        val samples = seconds * rate
        for (n in 0 until samples) {
            val level = if (n < samples / 2) 0.1f else 0.5f
            slices.add(0L, n.toLong(), rate, floatArrayOf(if (n % 2 == 0) level else -level), channels = 1, count = 1)
        }
        return slices.waveform(seconds * 1_000_000L)
    }

    @Test
    fun theBucketsCoverASoundOfAnyLength() {
        for ((seconds, buckets) in listOf(1 to 100, 60 to 1000, 61 to 7, 300 to 1)) {
            val waveform = drawn(seconds, buckets)
            assertTrue((waveform.bucketDuration * buckets - seconds.seconds).absoluteValue < 1.microseconds, "$seconds s")
            // The bucket the change falls into may hold both levels.
            for (bucket in 0 until buckets) {
                if (abs(bucket + 0.5 - buckets / 2.0) < 1) continue
                val level = if (bucket < buckets / 2) 0.1f else 0.5f
                assertTrue(abs(waveform.peaks[bucket] - level) < 0.001f, "bucket $bucket of $buckets peaks at ${waveform.peaks[bucket]}")
                assertTrue(abs(waveform.rms[bucket] - level) < 0.001f, "bucket $bucket of $buckets has rms ${waveform.rms[bucket]}")
            }
        }
    }

    /** A buffer taken whole gives each sample the slice it has alone (#1875). */
    @Test
    fun aBufferOfAnySizeFallsIntoTheSameSlices() {
        for (rate in listOf(8_000, 44_100, 48_000)) {
            val sound = FloatArray(rate * 3 * 2) { ((it * 7919L) % 2_001 - 1_000) / 1_000f }
            fun drawnIn(size: Int): Waveform {
                val slices = SoundSlices(50)
                var first = 0
                while (first < sound.size / 2) {
                    val count = minOf(size, sound.size / 2 - first)
                    slices.add(1_234_567L, first.toLong(), rate, sound.copyOfRange(first * 2, (first + count) * 2), channels = 2, count = count)
                    first += count
                }
                return slices.waveform(4_234_567L)
            }
            val alone = drawnIn(1)
            for (size in listOf(3, 1_024, 7_777)) assertEquals(alone, drawnIn(size), "$size frames at $rate Hz")
        }
    }

    @Test
    fun oneBucketHoldsTheWholeSound() {
        val waveform = drawn(4, 1)
        assertEquals(4_000.milliseconds, waveform.bucketDuration)
        assertEquals(0.5f, waveform.peaks[0])
        assertTrue(abs(waveform.rms[0] - sqrt((0.01 + 0.25) / 2).toFloat()) < 0.001f)
    }
}
