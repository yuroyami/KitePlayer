package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.AudioPipeline
import io.github.yuroyami.kiteplayer.internal.MixLayout
import io.github.yuroyami.kiteplayer.internal.VoiceStage
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The dialogue level of a stereo film: the voices in the middle move, and the music at the sides stays (#1789). */
class VoiceStageTest {

    private val rate = 48_000
    private val frames = rate * 3

    private fun tone(hertz: Double, level: Double, at: Int) = level * sin(2 * PI * hertz * at / rate)

    /** A voice of a few harmonics that starts and stops four times a second, as syllables do. */
    private fun voice(at: Int): Double {
        val syllable = 0.55 + 0.45 * sin(2 * PI * 4 * at / rate)
        return syllable * (1..12).sumOf { tone(180.0 * it, 0.05 / it.coerceAtMost(4), at) }
    }

    /** Chords, one in each side, louder than the voice. */
    private fun leftMusic(at: Int) = listOf(261.6, 523.3, 1318.5, 2637.0).sumOf { tone(it, 0.03, at) }
    private fun rightMusic(at: Int) = listOf(392.0, 659.3, 1568.0, 3520.0).sumOf { tone(it, 0.03, at) }

    private fun stereo(left: (Int) -> Double, right: (Int) -> Double) =
        FloatArray(frames * 2) { (if (it % 2 == 0) left(it / 2) else right(it / 2)).toFloat() }

    private fun moved(input: FloatArray, db: Float, channels: Int = 2): FloatArray =
        input.copyOf().also { VoiceStage(channels, rate).apply { set(db) }.apply(it, it.size / channels) }

    /** How much of [part] is in [mix], in decibels against all of it, over the last two seconds. */
    private fun levelOf(part: (Int) -> Double, mix: (Int) -> Double): Double {
        var shared = 0.0
        var own = 0.0
        for (at in rate until frames) {
            shared += part(at) * mix(at)
            own += part(at) * part(at)
        }
        return 20 * log10(abs(shared / own))
    }

    @Test
    fun theVoiceRisesByTheLevelAndTheMusicStays() {
        val input = stereo({ voice(it) + leftMusic(it) }, { voice(it) + rightMusic(it) })
        for (db in listOf(6f, 12f, -9f)) {
            val out = moved(input, db)
            val voiceDb = levelOf(::voice) { (out[it * 2] + out[it * 2 + 1]) / 2.0 }
            val leftDb = levelOf(::leftMusic) { out[it * 2].toDouble() }
            val rightDb = levelOf(::rightMusic) { out[it * 2 + 1].toDouble() }
            // Where the music covers a part of the voice, that part stays, which a cut shows more than a rise.
            val reach = if (db > 0) 0.75 else 0.66
            assertTrue(voiceDb / db in reach..1.05, "at $db dB the voice moved by $voiceDb dB")
            assertTrue(abs(leftDb) < abs(db) / 4 && abs(rightDb) < abs(db) / 4, "at $db dB the music moved by $leftDb and $rightDb dB")
        }
    }

    @Test
    fun aVoiceAloneRisesByTheLevelOnceTheFilmWasStereo() {
        val input = stereo({ if (it < rate / 2) leftMusic(it) else voice(it) }, { if (it < rate / 2) rightMusic(it) else voice(it) })
        val out = moved(input, 9f)
        assertEquals(9.0, levelOf(::voice) { out[it * 2].toDouble() }, 0.8)
    }

    @Test
    fun musicWithNoVoiceStaysNearlyAsItWas() {
        val noise = Random(7)
        val left = DoubleArray(frames) { noise.nextDouble(-0.2, 0.2) }
        val right = DoubleArray(frames) { noise.nextDouble(-0.2, 0.2) }
        val out = moved(stereo({ left[it] }, { right[it] }), 12f)
        val change = levelOf({ left[it] }, { out[it * 2].toDouble() })
        assertTrue(abs(change) < 1.5, "noise with nothing in common moved by $change dB")
        val chords = moved(stereo(::leftMusic, ::rightMusic), 12f)
        assertTrue(abs(levelOf(::leftMusic) { chords[it * 2].toDouble() }) < 0.5)
    }

    @Test
    fun monoGetsHalfOfTheLevelInTheRangeOfAVoice() {
        val out = moved(FloatArray(frames) { voice(it).toFloat() }, 12f, channels = 1)
        assertEquals(6.0, levelOf(::voice) { out[it].toDouble() }, 0.8)
        val bass = { at: Int -> tone(50.0, 0.3, at) }
        val low = moved(FloatArray(frames) { bass(it).toFloat() }, 12f, channels = 1)
        assertEquals(0.0, levelOf(bass) { low[it].toDouble() }, 0.5)
    }

    /** Prints what the stage costs, for the notes of #1789. */
    @Test
    fun theStageKeepsUpWithTheSound() {
        val input = stereo(::leftMusic, ::rightMusic)
        moved(input, 6f)
        val spent = kotlin.time.measureTime { moved(input, 6f) }
        println("VoiceStageTest: ${frames / rate} s of stereo at $rate Hz took $spent")
        assertTrue(spent < 3.seconds, "3 s of sound took $spent")
    }

    @Test
    fun zeroLeavesEverySampleAndAChangeGlides() {
        val input = stereo({ voice(it) + leftMusic(it) }, { voice(it) + rightMusic(it) })
        assertContentEquals(input, moved(input, 0f))

        val stage = VoiceStage(2, rate)
        val slow = { at: Int -> tone(200.0, 0.2, at) }
        val out = stereo(slow, slow)
        val piece = rate / 2 * 2
        for (part in 0 until 6) {
            stage.set(if (part % 2 == 0) 12f else 0f)
            val copy = out.copyOfRange(part * piece, (part + 1) * piece)
            stage.apply(copy, piece / 2)
            copy.copyInto(out, part * piece)
        }
        assertTrue(stage.isIdentity, "the stage did not come to rest at zero")
        val steepest = (2 until out.size).maxOf { abs(out[it] - out[it - 2]) }
        assertTrue(steepest < 0.02, "a change of the level jumped by $steepest in one frame")
    }

    @Test
    fun theDialogueLevelMovesAStereoFilmThroughThePipelineAndSaysHow() {
        fun format(channels: Int, mask: Long? = null) = AudioFormat(rate, channels, SampleFormat.F32, channelLayoutMask = mask)
        val input = stereo({ voice(it) + leftMusic(it) }, { voice(it) + rightMusic(it) })
        val kept = input.copyOf()
        AudioPipeline(format(2), format(2)).use { pipeline ->
            assertEquals(DialogueSource.Calculated, pipeline.dialogueSource)
            pipeline.setDialogueLevel(6f)
            assertEquals(frames, pipeline.process(input, frames), "the sound lost its time")
            assertContentEquals(kept, input, "the caller's samples were changed")
            assertEquals(6.0, levelOf(::voice) { (pipeline.output[it * 2] + pipeline.output[it * 2 + 1]) / 2.0 }, 1.5)
            pipeline.setDialogueLevel(0f)
        }
        val surround = format(6, MixLayout.Surround51.mask)
        AudioPipeline(surround, format(2)).use { assertEquals(DialogueSource.CenterChannel, it.dialogueSource) }
        AudioPipeline(surround, surround).use { assertEquals(DialogueSource.None, it.dialogueSource) }
    }
}
