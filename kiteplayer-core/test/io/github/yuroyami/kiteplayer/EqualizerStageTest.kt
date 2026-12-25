package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.EqualizerStage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The equaliser's filters, measured rather than inspected.
 *
 * A biquad is easy to write and easy to write wrongly: a sign flipped in the feedback taps still
 * produces plausible-looking audio, and a coefficient normalised by the wrong term produces a
 * filter that is simply a different filter. So nothing here reads the coefficients. Every case
 * feeds a real sine at a real frequency and measures what comes out, which is the only thing that
 * distinguishes the intended filter from a nearby one.
 *
 * The measurement is the steady-state amplitude: a biquad takes a few dozen samples to settle, so
 * the first chunk of every run is discarded before anything is measured.
 */
class EqualizerStageTest {

    private val rate = 48_000

    /** A mono sine at [hz], amplitude 0.5, long enough to settle and then be measured. */
    private fun sine(hz: Float, frames: Int = 8192): FloatArray =
        FloatArray(frames) { 0.5f * sin(2.0 * PI * hz * it / rate).toFloat() }

    /** The largest magnitude after the filter has settled. */
    private fun steadyPeak(samples: FloatArray, settleFrames: Int = 4096): Float {
        var peak = 0f
        for (i in settleFrames until samples.size) {
            val magnitude = abs(samples[i])
            if (magnitude > peak) peak = magnitude
        }
        return peak
    }

    private fun gainAt(hz: Float, settings: EqualizerSettings): Float {
        val stage = EqualizerStage(channels = 1, sampleRate = rate)
        stage.set(settings)
        val samples = sine(hz)
        stage.apply(samples, samples.size)
        return steadyPeak(samples) / 0.5f
    }

    private fun bandGains(vararg pairs: Pair<Int, Float>): EqualizerSettings {
        val gains = MutableList(10) { 0f }
        pairs.forEach { (band, db) -> gains[band] = db }
        return EqualizerSettings(gains)
    }

    @Test
    fun `a flat equaliser leaves every sample exactly as it was`() {
        val stage = EqualizerStage(channels = 2, sampleRate = rate)
        stage.set(EqualizerSettings.Flat)
        val samples = floatArrayOf(0.1f, -0.2f, 0.3f, -0.4f)
        val original = samples.copyOf()
        stage.apply(samples, frames = 2)
        assertContentEquals(original, samples, "a flat equaliser filtered anyway")
        assertTrue(stage.isFlat)
    }

    @Test
    fun `a band boosts its own centre frequency by what it was asked for`() {
        // +6 dB is a factor of two, which is why it is the number to test with: the assertion reads
        // as a fact about the sound rather than about a logarithm.
        val gain = gainAt(1000f, bandGains(5 to 6f))
        assertTrue(abs(gain - 2f) < 0.1f, "expected about twice the amplitude at 1 kHz, measured $gain")
    }

    @Test
    fun `a band cuts its own centre frequency too`() {
        val gain = gainAt(1000f, bandGains(5 to -6f))
        assertTrue(abs(gain - 0.5f) < 0.05f, "expected about half the amplitude at 1 kHz, measured $gain")
    }

    @Test
    fun `a band leaves distant frequencies where they are`() {
        // The whole point of a peaking filter over a shelf: moving 1 kHz must not move the bass.
        val settings = bandGains(5 to 12f)
        val atBass = gainAt(125f, settings)
        val atTreble = gainAt(8000f, settings)
        assertTrue(abs(atBass - 1f) < 0.2f, "the 1 kHz band moved 125 Hz by a factor of $atBass")
        assertTrue(abs(atTreble - 1f) < 0.2f, "the 1 kHz band moved 8 kHz by a factor of $atTreble")
    }

    @Test
    fun `every band affects its own centre`() {
        // A coefficient table indexed wrongly still boosts SOMETHING, so each band is checked at
        // its own frequency. The lowest and highest are the ones a wrong index would expose.
        for (band in EqualizerSettings.Bands.indices) {
            val centre = EqualizerSettings.Bands[band]
            if (centre * 2 >= rate) continue
            val gain = gainAt(centre, bandGains(band to 6f))
            assertTrue(
                gain > 1.5f,
                "band $band at ${centre}Hz was asked for +6 dB and measured a factor of $gain",
            )
        }
    }

    @Test
    fun `the preamp scales everything`() {
        val gain = gainAt(1000f, EqualizerSettings(List(10) { 0f }, preampDb = -6f))
        assertTrue(abs(gain - 0.5f) < 0.02f, "the preamp did not halve the level, measured $gain")
    }

    @Test
    fun `channels are filtered independently`() {
        // One shared history would let the left channel's samples drive the right channel's
        // filters, which sounds like a phasing artefact rather than an equaliser.
        val stage = EqualizerStage(channels = 2, sampleRate = rate)
        stage.set(bandGains(5 to 6f))
        val frames = 8192
        val interleaved = FloatArray(frames * 2)
        val mono = sine(1000f, frames)
        for (i in 0 until frames) {
            interleaved[i * 2] = mono[i]
            interleaved[i * 2 + 1] = 0f
        }
        stage.apply(interleaved, frames)
        var rightPeak = 0f
        for (i in 4096 until frames) {
            val magnitude = abs(interleaved[i * 2 + 1])
            if (magnitude > rightPeak) rightPeak = magnitude
        }
        assertEquals(0f, rightPeak, absoluteTolerance = 1e-6f, message = "a silent channel picked up the other one")
    }

    @Test
    fun `a band above the Nyquist frequency is skipped rather than degenerate`() {
        // At 32 kHz the 16 kHz band sits exactly on the Nyquist frequency, where the cookbook's
        // arithmetic falls apart. Skipping it is honest; producing NaN is not.
        val stage = EqualizerStage(channels = 1, sampleRate = 32_000)
        stage.set(bandGains(9 to 12f))
        val samples = FloatArray(2048) { 0.5f * sin(2.0 * PI * 1000f * it / 32_000).toFloat() }
        stage.apply(samples, samples.size)
        assertTrue(samples.all { it.isFinite() }, "a band at the Nyquist frequency produced NaN")
    }

    @Test
    fun `a reset clears the tail so a seek carries nothing across`() {
        val stage = EqualizerStage(channels = 1, sampleRate = rate)
        stage.set(bandGains(5 to 12f))
        val loud = sine(1000f, 4096)
        stage.apply(loud, loud.size)
        stage.reset()
        val silence = FloatArray(512)
        stage.apply(silence, silence.size)
        assertTrue(
            silence.all { abs(it) < 1e-6f },
            "the filter rang on into silence after a reset: ${silence.maxOf { abs(it) }}",
        )
    }

    @Test
    fun `impossible settings are refused at construction`() {
        assertFailsWith<IllegalArgumentException> { EqualizerSettings(List(9) { 0f }) }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings(List(10) { 20f }) }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings(List(10) { Float.NaN }) }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings(List(10) { 0f }, preampDb = 30f) }
        assertFailsWith<IllegalArgumentException> { EqualizerStage(channels = 0, sampleRate = rate) }
        assertFailsWith<IllegalArgumentException> { EqualizerStage(channels = 2, sampleRate = 0) }
    }

    /** Silence after sound leaves no subnormal value in the filters, which x86 multiplies slowly (#824). */
    @Test
    fun silenceAfterSoundComesOutAsTrueZero() {
        val stage = EqualizerStage(channels = 1, sampleRate = rate)
        stage.set(bandGains(0 to 12f, 9 to -6f))
        val tone = sine(31f)
        stage.apply(tone, tone.size)
        var subnormal = 0
        // The smallest normal float; below it, down to zero, are the subnormals.
        val minNormal = 1.17549435e-38f
        // The 31 Hz band of this setting falls below the normal floats about 2.4 s into silence.
        repeat(4 * rate / 512) {
            val block = FloatArray(512)
            stage.apply(block, block.size)
            subnormal += block.count { it != 0f && abs(it) < minNormal }
        }
        assertEquals(0, subnormal, "subnormal samples in four seconds of silence")
    }

    /** The gain at [hz] on one channel at [sampleRate], from the sum of squares over whole seconds. */
    private fun gainDbAt(hz: Double, sampleRate: Int, settings: EqualizerSettings): Double {
        val stage = EqualizerStage(channels = 1, sampleRate = sampleRate)
        stage.set(settings)
        // The lowest band takes a third of a second to settle to a hundredth of a decibel.
        val settle = sampleRate * 2 / 3
        val samples = FloatArray(settle + sampleRate) { 0.1f * sin(2.0 * PI * hz * it / sampleRate).toFloat() }
        val original = samples.copyOf()
        stage.apply(samples, samples.size)
        var power = 0.0
        var before = 0.0
        for (i in settle until samples.size) {
            power += samples[i].toDouble() * samples[i]
            before += original[i].toDouble() * original[i]
        }
        return 10 * log10(power / before)
    }

    /** The lowest band is as exact at the rate of a DSD file as at 48 kHz (#1234). */
    @Test
    fun theLowestBandIsExactAtTheRateOfADsdFile() {
        val db = gainDbAt(31.25, 352_800, bandGains(0 to 6f))
        val gain = 10.0.pow(db / 20)
        assertTrue(gain in 1.95..2.05, "+6 dB at 31.25 Hz measured a factor of $gain")
        assertEquals(1.0, gainDbAt(20.0, 352_800, bandGains(0 to 6f)) / gainDbAt(20.0, 48_000, bandGains(0 to 6f)), 0.02, "the gain at 20 Hz")
    }

    /** The gain at each centre is the number on its slider, whatever its neighbours are at (#1239). */
    @Test
    fun theGainAtEachCentreIsItsSlider() {
        val settings = listOf(
            EqualizerSettings(List(10) { 6f }),
            EqualizerSettings(List(10) { 12f }),
            EqualizerSettings(listOf(6f, 3f, 0f, -3f, -6f, -6f, -3f, 0f, 3f, 6f)),
            bandGains(5 to 6f),
            EqualizerSettings(List(10) { if (it % 2 == 0) 12f else -12f }),
        )
        for (setting in settings) {
            for (band in EqualizerSettings.Bands.indices) {
                val measured = gainDbAt(EqualizerSettings.Bands[band].toDouble(), rate, setting)
                assertEquals(setting.gainsDb[band].toDouble(), measured, 0.1, "band $band of ${setting.gainsDb}")
            }
        }
    }

    /**
     * No change while sound plays makes a step above twice the largest one of the tone itself
     * (#1122): a preset turned off, one turned on, one replaced by another, and the preamp alone,
     * each at 48 places of the wave, and a slider that moves faster than one change fades.
     */
    @Test
    fun aChangeWhilePlayingNeverClicks() {
        val bass = EqualizerSettings(listOf(0f, 9f, 9f, 9f, 6f, 0f, 0f, 0f, 0f, 0f))
        val cut = EqualizerSettings(List(10) { -9f })
        val changes = listOf(
            Triple(100.0, bass, EqualizerSettings.Flat),
            Triple(100.0, EqualizerSettings.Flat, bass),
            Triple(100.0, bass, cut),
            Triple(220.0, EqualizerSettings(List(10) { 0f }, preampDb = -6f), EqualizerSettings.Flat),
        )
        for ((hz, first, second) in changes) {
            for (place in 0 until 48) {
                val stage = EqualizerStage(channels = 1, sampleRate = rate)
                stage.set(first)
                val before = 24_000 + place * 11
                val tone = FloatArray(before + 24_000) { 0.25f * sin(2.0 * PI * hz * it / rate).toFloat() }
                val head = tone.copyOfRange(0, before)
                stage.apply(head, before)
                stage.set(second)
                val tail = tone.copyOfRange(before, tone.size)
                stage.apply(tail, tail.size)
                fun largest(samples: FloatArray, from: Int, to: Int) = (from + 1 until to).maxOf { abs(samples[it] - samples[it - 1]) }
                val steady = maxOf(largest(head, before - 4_800, before), largest(tail, tail.size - 4_800, tail.size))
                val joined = head + tail
                val step = largest(joined, before - 10, joined.size)
                assertTrue(step <= 2 * steady, "from ${first.gainsDb} to ${second.gainsDb} at $before: a step of $step, the tone's own $steady")
                if (second.isFlat) {
                    assertTrue(stage.isFlat, "the stage never settled to flat")
                    assertContentEquals(tone.copyOfRange(before + 12_000, tone.size), tail.copyOfRange(12_000, tail.size), "the sound after the fade")
                }
            }
        }
    }

    /** A slider that sends many small changes gives no rattle, and the last one is the one that stays (#1122). */
    @Test
    fun aDraggedSliderNeverRattlesAndItsLastValueStays() {
        val stage = EqualizerStage(channels = 1, sampleRate = rate)
        val tone = FloatArray(96_000) { 0.25f * sin(2.0 * PI * 1000.0 * it / rate).toFloat() }
        val heard = tone.copyOf()
        var at = 0
        var db = 0f
        while (at < tone.size) {
            if (at < 48_000) stage.set(bandGains(5 to db)).also { db = if (db >= 6f) -6f else db + 0.5f }
            else if (at == 48_000) stage.set(bandGains(5 to 6f))
            val block = heard.copyOfRange(at, at + 128)
            stage.apply(block, 128)
            block.copyInto(heard, at)
            at += 128
        }
        val largest = (1 until heard.size).maxOf { abs(heard[it] - heard[it - 1]) }
        // At +6 dB the tone's own largest step is 0.065.
        assertTrue(largest < 0.075f, "a step of $largest")
        val end = (72_000 until heard.size).maxOf { abs(heard[it]) }
        assertEquals(0.5f, end, 0.01f, "the last value of the slider")
    }

    /** The bands take a block of frames each (#1512), and make what they make of one frame at a time. */
    @Test
    fun aBufferInOneCallEqualsTheSameBufferFrameByFrame() {
        for (channels in 1..3) {
            val settings = EqualizerSettings(List(10) { if (it % 2 == 0) 6f else -4f }, preampDb = -2f)
            val random = Random(1512)
            val whole = FloatArray(1_300 * channels) { random.nextFloat() - 0.5f }
            val single = whole.copyOf()
            EqualizerStage(channels, rate).apply { set(settings) }.apply(whole, 1_300)
            val stage = EqualizerStage(channels, rate).apply { set(settings) }
            for (frame in 0 until 1_300) {
                val one = single.copyOfRange(frame * channels, (frame + 1) * channels)
                stage.apply(one, 1)
                one.copyInto(single, frame * channels)
            }
            assertContentEquals(single, whole, "$channels channels")
        }
    }
}
