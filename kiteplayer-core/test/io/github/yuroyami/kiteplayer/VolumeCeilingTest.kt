package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.KotlinAudioRing
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The boost's policy boundary, and the bound that makes it safe.
 *
 * The ring can multiply by up to 2 and turns down anything that would leave full scale. Whether a
 * PLAYER offers that is a separate question with a separate answer: the default ceiling is unity,
 * because amplifying audio nobody asked to have amplified is not a decision a library makes for
 * its consumer. Raising `AudioConfig.volumeCeiling` is how a consumer asks.
 *
 * The sample-level behaviour is proven where it lives, against the C ring it has to agree with:
 * `kiteplayer-rt/native/tests/test_ring_gain_boost.c` for the arithmetic and
 * `AudioRingDifferentialTest` for the two implementations matching bit for bit. What is left here
 * is the boundary and what a boost may do to a level, both of which are common code and testable
 * everywhere.
 */
class VolumeCeilingTest {

    @Test
    fun `the default configuration refuses any boost`() {
        val config = PlayerConfig()
        assertEquals(1f, config.audio.volumeCeiling, "the default ceiling is unity")
    }

    @Test
    fun `a ceiling is accepted between unity and the ring's maximum`() {
        assertEquals(1.5f, PlayerConfig(audio = AudioConfig(volumeCeiling = 1.5f)).audio.volumeCeiling)
        assertEquals(2f, PlayerConfig(audio = AudioConfig(volumeCeiling = 2f)).audio.volumeCeiling)
    }

    @Test
    fun `a ceiling below unity or past the maximum is refused at construction`() {
        // Below unity would be an attenuation nobody can undo through the public setter, and past
        // the ring's maximum would be a value the ring silently clamps, which is worse than a
        // refusal because it reads back as accepted.
        assertFailsWith<IllegalArgumentException> { AudioConfig(volumeCeiling = 0.5f) }
        assertFailsWith<IllegalArgumentException> { AudioConfig(volumeCeiling = 2.5f) }
        assertFailsWith<IllegalArgumentException> { AudioConfig(volumeCeiling = Float.NaN) }
        assertFailsWith<IllegalArgumentException> { AudioConfig(volumeCeiling = Float.POSITIVE_INFINITY) }
    }

    /** A full-scale peak plays at full scale at every volume, so it never drops as the volume rises (#822). */
    @Test
    fun aFullScalePeakNeverGetsQuieterAsTheVolumeRises() {
        for (gain in listOf(1.0001f, 1.001f, 1.01f, 1.1f, 1.25f, 1.5f, 2f)) {
            assertEquals(1f, rendered(1f, gain), 1e-6f, "full scale at gain $gain")
            assertTrue(rendered(0.9f, gain) >= 0.9f, "0.9 at gain $gain")
        }
    }

    @Test
    fun aBoostNeverPassesFullScaleHoweverHardItIsDriven() {
        for (value in listOf(0.8f, 1f, 4f, 100f, 100_000f)) {
            assertTrue(rendered(value, 2f) <= 1f, "$value at gain 2 gave ${rendered(value, 2f)}")
            assertEquals(-rendered(value, 2f), rendered(-value, 2f), "$value is not the same both ways")
        }
    }

    /** What a steady [value] leaves the ring as at a volume of [gain]. */
    private fun rendered(value: Float, gain: Float): Float {
        val format = AudioFormat(sampleRate = 48_000, channels = 1, sampleFormat = SampleFormat.F32)
        val ring = KotlinAudioRing(format, 1_024)
        ring.setGain(gain)
        assertEquals(512, ring.write(FloatArray(512) { value }, 0, 512, Pts(0)))
        val out = FloatArray(256)
        val buffer = object : AudioSinkBuffer {
            override val format = format
            override fun writeInterleaved(source: FloatArray, sourceOffset: Int, destinationFrameOffset: Int, frames: Int) {
                source.copyInto(out, destinationFrameOffset, sourceOffset, sourceOffset + frames)
            }

            override fun writeSilence(frameOffset: Int, frames: Int) = out.fill(0f, frameOffset, frameOffset + frames)
        }
        ring.render(buffer, 256, deadlineNanos = 0)
        return out[255]
    }
}
