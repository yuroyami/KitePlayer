package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.AudioPipeline
import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.internal.MixLayout
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The singer comes out of a stereo song, and the bass and the sides stay (#1735). */
class VocalRemovalTest {
    private val rate = 48_000
    private val frames = rate * 3

    private fun format(channels: Int, mask: Long? = null) = AudioFormat(rate, channels, SampleFormat.F32, channelLayoutMask = mask)

    private fun tone(hertz: Double, at: Int) = 0.1 * sin(2 * PI * hertz * at / rate)

    private fun sound(channels: Int, of: (Int, Int) -> Double) = FloatArray(frames * channels) { of(it % channels, it / channels).toFloat() }

    /** How loud [hertz] is in [channel] of stereo [samples] over the last second, against the 0.1 that went in, in decibels. */
    private fun level(samples: FloatArray, channel: Int, hertz: Double): Double {
        var s = 0.0
        var c = 0.0
        for (at in frames - rate until frames) {
            s += samples[at * 2 + channel] * sin(2 * PI * hertz * at / rate)
            c += samples[at * 2 + channel] * cos(2 * PI * hertz * at / rate)
        }
        return 20 * log10((hypot(s, c) * 2 / rate / 0.1).coerceAtLeast(1e-9))
    }

    private fun played(input: FloatArray, source: AudioFormat, strength: Float): FloatArray =
        AudioPipeline(source, format(2)).use { pipeline ->
            pipeline.setVocalRemoval(strength)
            assertEquals(frames, pipeline.process(input, frames))
            pipeline.output.copyOf(frames * 2)
        }

    private val song = sound(2) { channel, at -> tone(1_000.0, at) + tone(80.0, at) + tone(if (channel == 0) 440.0 else 2_500.0, at) }

    @Test
    fun theVoiceInTheMiddleGoesAndTheRestStays() {
        val out = played(song, format(2), 1f)
        for (channel in 0..1) {
            assertTrue(level(out, channel, 1_000.0) < -20, "the voice in channel $channel is at ${level(out, channel, 1_000.0)} dB")
            assertEquals(0.0, level(out, channel, 80.0), 1.0, "the bass in channel $channel")
        }
        assertEquals(0.0, level(out, 0, 440.0), 1.0)
        assertEquals(0.0, level(out, 1, 2_500.0), 1.0)
    }

    @Test
    fun halfOfTheStrengthLeavesHalfOfTheVoice() {
        assertEquals(-6.0, level(played(song, format(2), 0.5f), 0, 1_000.0), 1.0)
    }

    @Test
    fun aStrengthOfNothingLeavesEverySample() {
        assertContentEquals(song, played(song, format(2), 0f))
    }

    @Test
    fun aSongInMonoStays() {
        val mono = sound(2) { _, at -> tone(1_000.0, at) }
        assertEquals(0.0, level(played(mono, format(2), 1f), 0, 1_000.0), 0.1)
    }

    @Test
    fun theCentreOfASurroundSongGoes() {
        val tones = doubleArrayOf(440.0, 2_500.0, 1_000.0, 60.0, 700.0, 900.0)
        val input = sound(6) { channel, at -> tone(tones[channel], at) }
        val source = format(6, MixLayout.Surround51.mask)
        val before = played(input, source, 0f)
        val after = played(input, source, 1f)
        assertTrue(level(after, 0, 1_000.0) < level(before, 0, 1_000.0) - 60)
        assertEquals(level(before, 0, 440.0), level(after, 0, 440.0), 0.1)
    }

    @Test
    fun aChangeGlides() {
        val input = sound(2) { channel, at -> tone(200.0, at) * 2 + if (channel == 0) tone(150.0, at) / 2 else 0.0 }
        AudioPipeline(format(2), format(2)).use { pipeline ->
            val out = FloatArray(frames * 2)
            val piece = rate / 2
            for (part in 0 until 6) {
                pipeline.setVocalRemoval(if (part % 2 == 0) 1f else 0f)
                pipeline.process(input.copyOfRange(part * piece * 2, (part + 1) * piece * 2), piece)
                pipeline.output.copyInto(out, part * piece * 2, 0, piece * 2)
            }
            val steepest = (2 until out.size).maxOf { abs(out[it] - out[it - 2]) }
            assertTrue(steepest < 0.02, "a change jumped by $steepest in one frame")
        }
    }

    @Test
    fun theStrengthIsPublished() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.core.post(CoreCommand.SetVocalRemoval(0.5f, CompletableDeferred()))
        harness.run(100.milliseconds)
        assertEquals(0.5f, harness.core.snapshots.value.audioSettings.vocalRemoval)
        harness.close()
    }
}
