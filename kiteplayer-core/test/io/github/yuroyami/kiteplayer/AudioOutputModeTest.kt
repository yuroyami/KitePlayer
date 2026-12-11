package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The output mode the config asks for, and what the snapshot reports the output plays (#1008). The
 * scripted device stands in for a sink that can open each mode, and for one that knows none, as
 * every real sink is today.
 */
class AudioOutputModeTest {

    private val opened = AudioFormat(sampleRate = 44_100, channels = 2, sampleFormat = SampleFormat.F32)

    private fun config(mode: AudioOutputMode) = PlayerConfig(audio = AudioConfig(outputMode = mode))

    private fun refusals(harness: CoreHarness) =
        harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AudioOutputModeRefused>()

    @Test
    fun theSnapshotReportsWhatTheSinkOpenedAndNothingBefore() = runTest {
        val harness = CoreHarness(this, sinkAccepts = opened)
        assertNull(harness.core.snapshots.value.audioOutput, "no output is open yet")

        harness.core.open(MediaItem("scripted://output-state"))
        harness.run(100.milliseconds)
        assertEquals(
            AudioOutputState(AudioOutputMode.Pcm, channels = 2, sampleRate = 44_100),
            harness.core.snapshots.value.audioOutput,
            "the mode, channels and rate the device opened",
        )
        assertEquals(listOf(AudioOutputMode.Pcm), harness.sink.requestedModes, "the device was asked before it opened")
        harness.close()
    }

    @Test
    fun aSinkThatOpensEachModeReportsIt() = runTest {
        for (mode in AudioOutputMode.entries) {
            val harness = CoreHarness(
                this,
                config = config(mode),
                sinkAccepts = opened,
                sinkOutputModes = AudioOutputMode.entries.toSet(),
            )
            harness.core.open(MediaItem("scripted://accepts-$mode"))
            harness.run(100.milliseconds)
            assertEquals(mode, harness.core.snapshots.value.audioOutput?.mode, "asked for $mode")
            assertEquals(listOf(mode), harness.sink.requestedModes)
            assertTrue(refusals(harness).isEmpty(), "nothing refused: ${refusals(harness)}")
            harness.close()
        }
    }

    @Test
    fun aRefusedModePlaysPcmAndWarnsOnce() = runTest {
        // The scripted device knows no modes, as every real sink today: it opens PCM whatever it is asked.
        val harness = CoreHarness(this, config = config(AudioOutputMode.Passthrough), sinkAccepts = opened)
        harness.core.open(MediaItem("scripted://refused"))
        harness.core.play()
        harness.run(1.seconds)

        assertEquals(AudioOutputMode.Pcm, harness.core.snapshots.value.audioOutput?.mode, "the state says what it got")
        val refused = refusals(harness)
        assertEquals(1, refused.size, "one warning: $refused")
        assertEquals(AudioOutputMode.Passthrough, refused.single().requested)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertTrue(harness.sink.framesPlayed > 0, "the sound keeps playing")

        // A second item opens a second device, and the player has said it already.
        harness.core.stop()
        harness.core.open(MediaItem("scripted://refused-again"))
        harness.run(500.milliseconds)
        assertEquals(2, harness.sink.requestedModes.size, "the device was asked again: ${harness.sink.requestedModes}")
        assertEquals(1, refusals(harness).size, "still one warning: ${refusals(harness)}")
        harness.close()
    }

    @Test
    fun aRefusalCarriesTheReasonTheSinkGives() = runTest {
        val harness = CoreHarness(this, config = config(AudioOutputMode.BitPerfect), sinkAccepts = opened)
        harness.sink.refusalAnswer = "no USB audio device is connected"
        harness.core.open(MediaItem("scripted://refused-with-reason"))
        harness.run(100.milliseconds)

        val refused = refusals(harness).single()
        assertEquals(AudioOutputMode.BitPerfect, refused.requested)
        assertEquals("no USB audio device is connected", refused.detail)
        harness.close()
    }

    @Test
    fun bitPerfectAtAnotherSpeedAsksTheDeviceForPcmAndSaysWhy() = runTest {
        // A device that could open bit-perfect output is never asked while the speed is not 1,
        // because the tempo stage changes every sample (#432).
        val harness = CoreHarness(
            this,
            config = config(AudioOutputMode.BitPerfect),
            sinkAccepts = opened,
            sinkOutputModes = AudioOutputMode.entries.toSet(),
        )
        harness.core.setSpeed(1.5)
        harness.core.open(MediaItem("scripted://bit-perfect-fast"))
        harness.run(100.milliseconds)

        assertEquals(listOf(AudioOutputMode.Pcm), harness.sink.requestedModes)
        assertEquals(AudioOutputMode.Pcm, harness.core.snapshots.value.audioOutput?.mode)
        val refused = refusals(harness).single()
        assertEquals(AudioOutputMode.BitPerfect, refused.requested)
        assertTrue("speed" in refused.detail, "the warning says the speed is why: ${refused.detail}")
        harness.close()
    }
}
