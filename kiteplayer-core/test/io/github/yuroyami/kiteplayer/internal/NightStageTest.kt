package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The night mode's compressor (#442), on stereo at 48 kHz in blocks of 512 frames, as the feeder
 * hands them over. Speech is a 1 kHz tone at -33 dBFS, which is -30 dBFS in a 5.1 centre folded
 * into two speakers, and an effect the same tone at -6 dBFS in the fronts.
 */
class NightStageTest {

    private val rate = 48_000

    private fun tone(seconds: Double, db: Double): FloatArray {
        val frames = (seconds * rate).toInt()
        val amplitude = 10.0.pow(db / 20.0)
        return FloatArray(frames * 2) { at -> (amplitude * sin(2 * PI * 1_000 * (at / 2) / rate)).toFloat() }
    }

    private fun NightStage.run(samples: FloatArray): FloatArray {
        val out = samples.copyOf()
        var at = 0
        while (at < out.size) {
            val frames = minOf(512, (out.size - at) / 2)
            val block = out.copyOfRange(at, at + frames * 2)
            apply(block, frames)
            block.copyInto(out, at)
            at += frames * 2
        }
        return out
    }

    /** The peak of the last half second of [samples], in decibels. */
    private fun tailPeakDb(samples: FloatArray): Double {
        val from = samples.size - rate
        return 20 * log10(samples.copyOfRange(from, samples.size).maxOf { abs(it) }.toDouble())
    }

    @Test
    fun offLeavesEverySampleAsItWas() {
        val stage = NightStage(2, rate)
        assertTrue(stage.isIdentity)
        val speech = tone(1.0, -33.0)
        assertTrue(speech.contentEquals(stage.run(speech)))
    }

    @Test
    fun theGapBetweenSpeechAndEffectsShrinks() {
        val stage = NightStage(2, rate).apply { set(true) }
        val speech = stage.run(tone(2.0, -33.0))
        val effects = stage.run(tone(2.0, -6.0))
        val speechDb = tailPeakDb(speech)
        val effectsDb = tailPeakDb(effects)
        assertTrue(speechDb > -33.0 + 6.0, "the speech rose only to $speechDb dB")
        assertTrue(effectsDb < -6.0 - 4.0, "the effects fell only to $effectsDb dB")
        val gap = effectsDb - speechDb
        assertTrue(gap < 27.0 - 12.0, "the 27 dB gap shrank only to $gap dB")
    }

    /** [samples] as the ring's limiter hands them to the device. */
    private fun behindTheRing(samples: FloatArray): FloatArray {
        val format = AudioFormat(rate, 2, SampleFormat.F32)
        val frames = samples.size / 2
        val ring = KotlinAudioRing(format, frames)
        assertEquals(frames, ring.write(samples, 0, frames, Pts(0)))
        val out = FloatArray(samples.size)
        var at = 0
        val buffer = object : AudioSinkBuffer {
            override val format: AudioFormat = format
            override fun writeInterleaved(source: FloatArray, sourceOffset: Int, destinationFrameOffset: Int, frames: Int) {
                source.copyInto(out, (at + destinationFrameOffset) * 2, sourceOffset, sourceOffset + frames * 2)
            }
            override fun writeSilence(frameOffset: Int, frames: Int) = Unit
        }
        while (at < frames) {
            val want = minOf(512, frames - at)
            assertEquals(want, ring.render(buffer, want, deadlineNanos = 1_000L + at))
            at += want
        }
        return out
    }

    /** The amplitude of the left channel at [hz], over the frames [from] until [to]. */
    private fun amplitudeAt(samples: FloatArray, from: Int, to: Int, hz: Double): Double {
        var real = 0.0
        var imaginary = 0.0
        for (frame in from until to) {
            val angle = 2 * PI * hz * frame / rate
            real += samples[frame * 2] * cos(angle)
            imaginary += samples[frame * 2] * sin(angle)
        }
        return 2 * sqrt(real * real + imaginary * imaginary) / (to - from)
    }

    /**
     * The start of a loud sound is turned down, not cut flat (#1249): a full-scale tone straight
     * after quiet speech, while the gain still lifts the speech, has no harmonics of a cut in its
     * first 8 ms, and the ring's limiter keeps it within full scale.
     */
    @Test
    fun theStartOfALoudSoundIsTurnedDownRatherThanCut() {
        val stage = NightStage(2, rate).apply { set(true) }
        val quiet = stage.run(tone(1.0, -40.0))
        val loud = stage.run(tone(0.5, 0.0))
        val heard = behindTheRing(quiet + loud)
        assertTrue(heard.all { abs(it) <= 1f }, "the loudest sample was ${heard.maxOf { abs(it) }}")
        val from = quiet.size / 2
        val to = from + rate * 8 / 1_000
        // Through a Hann window, because the gain moves inside these 8 ms and a bare cut-out of a
        // tone that changes level leaks into every frequency.
        val windowed = FloatArray((to - from) * 2) { index ->
            val shape = 0.5 - 0.5 * cos(2.0 * PI * (index / 2) / (to - from))
            (heard[from * 2 + index] * shape).toFloat()
        }
        val tone = amplitudeAt(windowed, 0, to - from, 1_000.0)
        val odd = sqrt((3..15 step 2).sumOf { amplitudeAt(windowed, 0, to - from, it * 1_000.0).pow(2) })
        assertTrue(odd < 0.001 * tone, "the odd harmonics are ${100 * odd / tone} percent of the tone")
    }

    @Test
    fun silenceAndHissAreNotRaised() {
        val stage = NightStage(2, rate).apply { set(true) }
        val hiss = stage.run(tone(1.0, -80.0))
        assertEquals(-80.0, tailPeakDb(hiss), absoluteTolerance = 0.1)
    }

    /** On a steady level the gain is what each frame was multiplied by, so a step in it is a click. */
    @Test
    fun turningTheModeOnOrOffNeverClicks() {
        val stage = NightStage(2, rate)
        val level = 0.25f
        val gains = ArrayList<Float>()
        fun play(seconds: Double) {
            val frames = (seconds * rate).toInt()
            var left = frames
            while (left > 0) {
                val count = minOf(512, left)
                val block = FloatArray(count * 2) { level }
                stage.apply(block, count)
                for (frame in 0 until count) gains += block[frame * 2] / level
                left -= count
            }
        }
        play(0.2)
        stage.set(true)
        play(1.0)
        stage.set(false)
        play(2.0)
        val largestStep = gains.zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0f
        assertTrue(largestStep < 0.01f, "the gain stepped by $largestStep in one frame")
        // A level of -12 dB is 18 dB over the threshold: a third of that, less the make-up, is -3 dB.
        assertTrue(gains.minOrNull()!! < 0.75f, "the mode never acted: ${gains.minOrNull()}")
        assertTrue(stage.isIdentity, "the stage never settled back to nothing once off")
        assertEquals(1f, gains.last())
    }
}
