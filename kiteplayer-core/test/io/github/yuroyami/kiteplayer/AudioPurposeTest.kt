package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the sound is for reaches each output, and a voice message moves to the ear and back (#1808). */
class AudioPurposeTest {

    @Test
    fun theOutputHearsWhatTheSoundIsFor() = runTest {
        for (purpose in AudioPurpose.entries) {
            val harness = CoreHarness(this, config = PlayerConfig(audio = AudioConfig(purpose = purpose)))
            harness.open()
            assertEquals(listOf(purpose), harness.sink.declaredPurposes)
            assertEquals(purpose, harness.core.snapshots.value.audioSettings.purpose)
            harness.close()
        }
    }

    @Test
    fun aVoiceMessageMovesToTheEarAndBackWhileItPlays() = runTest {
        val harness = CoreHarness(this, config = PlayerConfig(audio = AudioConfig(purpose = AudioPurpose.VoiceMessage)))
        harness.open()
        harness.core.play()
        harness.run(500.milliseconds)
        var current = harness.sink
        for (purpose in listOf(AudioPurpose.VoiceMessageAtEar, AudioPurpose.VoiceMessage)) {
            val next = ScriptedSink()
            harness.output.laterSinks += next
            backgroundScope.launch { next.runDevice(harness.clock) }
            val before = harness.core.position().inWholeMilliseconds
            harness.core.post(CoreCommand.SetAudioPurpose(purpose, CompletableDeferred()))
            harness.run(1.seconds)
            assertTrue(current.closed)
            assertEquals(listOf(purpose), next.declaredPurposes)
            val moved = harness.core.position().inWholeMilliseconds - before
            assertTrue(moved in 900..1_100, "the message runs on, and moved $moved ms in one second")
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
            current = next
        }
        harness.close()
    }

    @Test
    fun onlyMediaPlaysInAnotherModeThanPcm() = runTest {
        for (mode in listOf(AudioOutputMode.BitPerfect, AudioOutputMode.Passthrough)) {
            val harness = CoreHarness(this, config = PlayerConfig(audio = AudioConfig(purpose = AudioPurpose.Game, outputMode = mode)))
            harness.open()
            harness.run(100.milliseconds)
            assertEquals(listOf(AudioOutputMode.Pcm), harness.sink.requestedModes)
            val warning = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AudioOutputModeRefused>().single()
            assertTrue("only media" in warning.message && "Game" in warning.message, warning.message)
            harness.close()
        }
    }
}
