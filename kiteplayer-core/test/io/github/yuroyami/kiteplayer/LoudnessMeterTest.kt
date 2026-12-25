package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.audio.LoudnessMeter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The loudness meter, against the standard's own reference values.
 *
 * ITU-R BS.1770 is testable in a way most DSP is not: it states what specific signals must measure.
 * A full-scale 997 Hz sine reads -3.01 LUFS, and the same sine 20 dB down reads 20 LU lower. Those
 * are not values taken from this implementation and pinned; they are the numbers the standard
 * exists to produce, so a filter designed wrongly cannot pass them by agreeing with itself.
 *
 * 997 Hz rather than 1000 is the standard's own choice, and it is not fussiness: 1000 divides
 * evenly into common sample rates, so a 1 kHz tone lands on the same few phases over and over and
 * measures something slightly other than a real signal would.
 */
class LoudnessMeterTest {

    private fun sine(hz: Double, seconds: Double, rate: Int, amplitude: Float, channels: Int = 1): FloatArray {
        val frames = (rate * seconds).toInt()
        return FloatArray(frames * channels) { i ->
            val frame = i / channels
            amplitude * sin(2.0 * PI * hz * frame / rate).toFloat()
        }
    }

    private fun measure(samples: FloatArray, rate: Int, channels: Int = 1): Double {
        val meter = LoudnessMeter(rate, channels)
        meter.feed(samples, samples.size / channels)
        return meter.result().integratedLufs
    }

    @Test
    fun `a full-scale tone reads what the standard says it must`() {
        // The reference: a 997 Hz sine at full scale on one channel is -3.01 LUFS.
        val measured = measure(sine(997.0, 5.0, 48_000, 1f), 48_000)
        assertTrue(
            abs(measured - (-3.01)) < 0.15,
            "a full-scale 997 Hz tone must read about -3.01 LUFS, measured $measured",
        )
    }

    @Test
    fun `twenty decibels down reads twenty units lower`() {
        // Loudness is a ratio, so halving the amplitude ten times must move the answer by exactly
        // 20 LU. This is the arm that catches a filter with the right shape and the wrong gain.
        val loud = measure(sine(997.0, 5.0, 48_000, 1f), 48_000)
        val quiet = measure(sine(997.0, 5.0, 48_000, 0.1f), 48_000)
        assertTrue(
            abs((loud - quiet) - 20.0) < 0.1,
            "a 20 dB drop must move the reading by 20 LU, moved ${loud - quiet}",
        )
    }

    @Test
    fun `the answer does not depend on the sample rate`() {
        // The filter coefficients are derived from the rate. A table of 48 kHz numbers used at
        // 44.1 would pass every other case here and fail this one.
        val at48 = measure(sine(997.0, 5.0, 48_000, 0.5f), 48_000)
        val at44 = measure(sine(997.0, 5.0, 44_100, 0.5f), 44_100)
        val at96 = measure(sine(997.0, 5.0, 96_000, 0.5f), 96_000)
        assertTrue(abs(at48 - at44) < 0.15, "44.1 kHz measured $at44 against 48 kHz's $at48")
        assertTrue(abs(at48 - at96) < 0.15, "96 kHz measured $at96 against 48 kHz's $at48")
    }

    @Test
    fun `two identical channels are three units louder than one`() {
        // Sum of power, not of amplitude: two channels carrying the same signal double the power,
        // which is +3.01 LU. Averaging the channels instead would report no change at all.
        val mono = measure(sine(997.0, 5.0, 48_000, 0.5f), 48_000)
        val stereo = measure(sine(997.0, 5.0, 48_000, 0.5f, channels = 2), 48_000, channels = 2)
        assertTrue(
            abs((stereo - mono) - 3.01) < 0.1,
            "two channels must read about 3 LU louder than one, difference was ${stereo - mono}",
        )
    }

    @Test
    fun `silence measures nothing rather than zero`() {
        // Zero LUFS is full scale. Reporting it for silence would be the loudest possible answer
        // for the quietest possible signal.
        val meter = LoudnessMeter(48_000, 2)
        val silence = FloatArray(48_000 * 2)
        meter.feed(silence, 48_000)
        val result = meter.result()
        assertEquals(Double.NEGATIVE_INFINITY, result.integratedLufs)
        assertEquals(0, result.blocksMeasured)
        assertEquals(0f, result.samplePeak)
    }

    @Test
    fun `quiet passages do not drag the answer down`() {
        // The gate, and the reason the standard has one. Three seconds of tone followed by three
        // of near-silence must measure as the tone: a film with long quiet stretches would
        // otherwise read far quieter than anyone hears it.
        val rate = 48_000
        val tone = sine(997.0, 3.0, rate, 0.5f)
        val nearSilence = sine(997.0, 3.0, rate, 0.00002f)
        val toneOnly = measure(tone, rate)

        val meter = LoudnessMeter(rate, 1)
        meter.feed(tone, tone.size)
        meter.feed(nearSilence, nearSilence.size)
        val gated = meter.result().integratedLufs

        assertTrue(
            abs(gated - toneOnly) < 0.5,
            "the quiet half dragged the answer from $toneOnly to $gated",
        )
    }

    /**
     * Sound measured by two meters in two formats, such as two stream runs, gates as one programme
     * (#706): the quiet stretch at another rate is still left out by the relative gate.
     */
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    @Test
    fun `meters in two formats gate together as one programme`() {
        val loud = sine(997.0, 4.0, 48_000, 0.5f)
        val loudOnly = measure(loud, 48_000)
        val first = LoudnessMeter(48_000, 1).apply { feed(loud, loud.size) }
        val quiet = sine(997.0, 4.0, 44_100, 0.05f, channels = 2)
        val second = LoudnessMeter(44_100, 2).apply { feed(quiet, quiet.size / 2) }
        val joined = first.resultWith(listOf(second))
        assertTrue(abs(joined.integratedLufs - loudOnly) < 0.5, "the quiet run was not gated out: ${joined.integratedLufs} against $loudOnly")
        assertTrue(joined.blocksMeasured in 30..40, "only the loud run's blocks count: ${joined.blocksMeasured}")
        assertEquals(0.5f, joined.samplePeak, 0.01f)
    }

    @Test
    fun `a passage well below the rest is left out of the answer`() {
        // The RELATIVE gate, which the absolute one cannot stand in for: this quiet half is far
        // above -70 LUFS, so only the 10 LU rule excludes it. Without that rule the answer is
        // dragged about 3 LU down by material nobody would say they were listening to.
        val rate = 48_000
        val loud = sine(997.0, 4.0, rate, 0.5f)
        val quiet = sine(997.0, 4.0, rate, 0.05f)
        val loudOnly = measure(loud, rate)

        val meter = LoudnessMeter(rate, 1)
        meter.feed(loud, loud.size)
        meter.feed(quiet, quiet.size)
        val gated = meter.result().integratedLufs

        assertTrue(
            abs(gated - loudOnly) < 0.5,
            "the relative gate did not exclude the quiet half: $gated against $loudOnly for the loud part alone",
        )
    }

    @Test
    fun `the peak is reported even when nothing is loud enough to measure`() {
        // A single click in an otherwise silent file has a peak and no measurable loudness, and
        // both facts are worth having.
        val meter = LoudnessMeter(48_000, 1)
        val samples = FloatArray(4_800)
        samples[10] = 0.8f
        meter.feed(samples, samples.size)
        val result = meter.result()
        // A tolerance, because on js the peak passes through a Float32Array and 0.8f is not
        // exactly representable there.
        assertEquals(0.8f, result.samplePeak, absoluteTolerance = 1e-6f)
        assertEquals(Double.NEGATIVE_INFINITY, result.integratedLufs)
    }

    @Test
    fun `material shorter than one block measures nothing`() {
        // 400 ms is the standard's block. There is no honest answer for less than one.
        val rate = 48_000
        val measured = measure(sine(997.0, 0.2, rate, 1f), rate)
        assertEquals(Double.NEGATIVE_INFINITY, measured)
    }

    @Test
    fun `the LFE channel is not counted`() {
        // The standard excludes it, because a subwoofer's contribution to perceived loudness is
        // already carried by the channels that feed it.
        val rate = 48_000
        val frames = rate * 5
        val quietFronts = FloatArray(frames * 6)
        val loudLfe = FloatArray(frames * 6)
        for (frame in 0 until frames) {
            val value = 0.5f * sin(2.0 * PI * 997.0 * frame / rate).toFloat()
            // A real signal in the LFE, not a constant. A constant is 0 Hz, and the meter's own
            // 38 Hz high pass removes it entirely, so a DC LFE would look excluded even if it were
            // being counted. The first version of this case made exactly that mistake and could
            // not fail.
            val lfe = sin(2.0 * PI * 997.0 * frame / rate).toFloat()
            for (channel in 0 until 6) {
                quietFronts[frame * 6 + channel] = if (channel == 3) 0f else value
                loudLfe[frame * 6 + channel] = if (channel == 3) lfe else value
            }
        }
        val without = measure(quietFronts, rate, channels = 6)
        val with = measure(loudLfe, rate, channels = 6)
        assertTrue(
            abs(without - with) < 0.01,
            "a full-scale LFE changed the reading from $without to $with",
        )
    }

    /** A 997 Hz tone at 0.1 alone in [channel] for ten seconds, measured with [mask] or none. */
    private fun toneIn(channel: Int, channels: Int, mask: Long?): Double {
        val rate = 48_000
        val frames = rate * 10
        val samples = FloatArray(frames * channels)
        for (frame in 0 until frames) {
            samples[frame * channels + channel] = 0.1f * sin(2.0 * PI * 997.0 * frame / rate).toFloat()
        }
        val meter = if (mask == null) LoudnessMeter(rate, channels) else LoudnessMeter(rate, channels, mask)
        meter.feed(samples, frames)
        return meter.result().integratedLufs
    }

    // Each channel is weighted by its speaker, the way ffmpeg 8.0's ebur128 read the same tones (#211).
    @Test
    fun `surrounds weigh 1point41 and the LFE nothing whatever the layout`() {
        val front = toneIn(0, 4, 0x33L)
        assertEquals(-23.0, front, 0.1, "a front channel is the reference level")
        assertEquals(-21.5, toneIn(2, 4, 0x33L), 0.1, "quad back left")
        assertEquals(-21.5, toneIn(3, 5, 0x37L), 0.1, "5.0 back left")
        assertEquals(-21.5, toneIn(5, 7, 0x70FL), 0.1, "6.1 side left")
        assertEquals(Double.NEGATIVE_INFINITY, toneIn(3, 7, 0x70FL), "the 6.1 LFE must not be measured")
        assertEquals(Double.NEGATIVE_INFINITY, toneIn(2, 3, 0xBL), "the 2.1 LFE must not be measured")
    }

    @Test
    fun `a source with no mask is weighted by the conventional layout for its count`() {
        // FFmpeg guesses four unmasked channels as 4.0 (#664): ffmpeg 6.1.1's ebur128 read this
        // tone, raw f32le on the third of four channels, at -23.0 LUFS, a front centre's weight.
        assertEquals(-23.0, toneIn(2, 4, null), 0.1, "four channels are 4.0, and the third is front centre")
        assertEquals(-21.5, toneIn(3, 4, null), 0.1, "four channels are 4.0, and the fourth is back centre")
        assertEquals(-21.5, toneIn(5, 7, null), 0.1, "seven channels are 6.1, and the sixth is side left")
        assertEquals(Double.NEGATIVE_INFINITY, toneIn(3, 7, null), "the 6.1 LFE must not be measured")
        // A mask that names another number of speakers than the stream has is not trusted.
        assertEquals(-23.0, toneIn(2, 4, 0x7L), 0.1, "a three speaker mask on four channels falls back to 4.0")
    }

    @Test
    fun `a meter refuses impossible construction and use after reading`() {
        assertFailsWith<IllegalArgumentException> { LoudnessMeter(0, 2) }
        assertFailsWith<IllegalArgumentException> { LoudnessMeter(48_000, 0) }
        assertFailsWith<IllegalArgumentException> { LoudnessMeter(48_000, 65) }
        val meter = LoudnessMeter(48_000, 1)
        meter.result()
        assertFailsWith<IllegalStateException> { meter.feed(FloatArray(10), 10) }
    }

    /** The issue's own check (#828): every sample of this sine sits at 0.707 and its peaks fall between them. */
    @Test
    fun `a peak between two samples counts as the true peak`() {
        val rate = 48_000
        val samples = FloatArray(rate) { n -> sin(PI / 2 * n + PI / 4).toFloat() }
        val meter = LoudnessMeter(rate, 1)
        meter.feed(samples, samples.size)
        val result = meter.result()
        assertEquals(0.7071, result.samplePeak.toDouble(), 0.001)
        val decibels = 20 * kotlin.math.log10(result.truePeak.toDouble())
        assertTrue(abs(decibels) < 0.1, "the true peak read ${result.truePeak}, $decibels dB from full scale")
    }

    @Test
    fun `the true peak is never below the sample peak`() {
        // A lone full-scale click, which the interpolation filter smears below its own height.
        val samples = FloatArray(48_000).also { it[24_000] = 1f }
        val meter = LoudnessMeter(48_000, 1)
        meter.feed(samples, samples.size)
        val result = meter.result()
        assertEquals(1f, result.samplePeak)
        assertTrue(result.truePeak >= result.samplePeak, "${result.truePeak}")
    }

    @Test
    fun `a result made the old way reads its sample peak as the true peak`() {
        val result = io.github.yuroyami.kiteplayer.audio.LoudnessResult(-23.0, 0.5f, 10)
        assertEquals(0.5f, result.truePeak)
    }

    /** One sample that is not a number counts as one of silence, not as the end of the measurement (#1243). */
    @Test
    fun oneBadSampleCostsOneSampleOfTheMeasurement() {
        fun measured(bad: Float) = LoudnessMeter(48_000, 1).run {
            val samples = sine(997.0, 5.0, 48_000, 0.5f)
            samples[20_000] = bad
            feed(samples, samples.size)
            result()
        }
        val expected = measured(0f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) assertEquals(expected, measured(bad), "$bad")
    }

    /** A block that cannot hold a new true peak is skipped, and the peak is the same as with no skip (#1270). */
    @Test
    fun theTruePeakIsTheSameWithAndWithoutTheSkip() {
        val random = kotlin.random.Random(1270)
        for (channels in listOf(1, 2, 6)) {
            // Loud and quiet stretches, so the largest peak moves and most blocks cannot reach it.
            var level = 0.1f
            val samples = FloatArray(48_000 * channels) {
                if (it % 700 == 0) level = random.nextFloat() * 0.9f
                (random.nextFloat() * 2f - 1f) * level
            }
            fun peak(skips: Boolean): Pair<Float, Long> {
                val meter = LoudnessMeter(48_000, channels)
                meter.skipsQuietBlocks = skips
                var at = 0
                // Uneven buffers, so a block's history crosses them.
                while (at < 48_000) {
                    val frames = minOf(1 + random.nextInt(777), 48_000 - at)
                    meter.feed(samples.copyOfRange(at * channels, (at + frames) * channels), frames)
                    at += frames
                }
                return meter.result().truePeak to meter.oversampledFrames
            }
            val (full, all) = peak(false)
            val (skipped, some) = peak(true)
            assertEquals(full, skipped, "$channels channels")
            assertEquals(48_000L * channels, all)
            assertTrue(some < all / 2, "$some of $all frames were still filtered")
        }
    }

    /** 7.1.4 has twelve channels, and its film is measured like any other (#1270). */
    @Test
    fun aBufferOfTwelveChannelsIsMeasured() {
        assertEquals(-23.0, toneIn(0, 12, 0x2D63FL), 0.1, "front left")
        assertEquals(-21.5, toneIn(6, 12, 0x2D63FL), 0.1, "side left")
        assertEquals(Double.NEGATIVE_INFINITY, toneIn(3, 12, 0x2D63FL), "the LFE")
    }

    /** The meter pairs the taps of mirrored phases, so it is held to the standard's filter as printed (#1876). */
    @Test
    fun theTruePeakIsThatOfTheStandardsOwnFilter() {
        val first = doubleArrayOf(
            0.0017089843750, 0.0109863281250, -0.0196533203125, 0.0332031250000, -0.0594482421875, 0.1373291015625,
            0.9721679687500, -0.1022949218750, 0.0476074218750, -0.0266113281250, 0.0148925781250, -0.0083007812500,
        )
        val second = doubleArrayOf(
            -0.0291748046875, 0.0292968750000, -0.0517578125000, 0.0891113281250, -0.1665039062500, 0.4650878906250,
            0.7797851562500, -0.2003173828125, 0.1015625000000, -0.0582275390625, 0.0330810546875, -0.0189208984375,
        )
        val phases = listOf(first, second, second.reversedArray(), first.reversedArray())
        for (seed in 1..40) {
            // Short bursts, so that a different phase and place wins each time.
            val random = kotlin.random.Random(seed)
            val sound = FloatArray(200) { if (it in 20 until 180) random.nextFloat() * 2 - 1 else 0f }
            var expected = 0.0
            for (newest in 11 until sound.size) for (taps in phases) {
                var sum = 0.0
                for (k in 0 until 12) sum += taps[k] * sound[newest - k]
                expected = maxOf(expected, abs(sum))
            }
            val meter = LoudnessMeter(48_000, 1)
            meter.feed(sound, sound.size)
            assertEquals(expected.toFloat(), meter.result().truePeak, 1e-6f, "seed $seed")
        }
    }
}
