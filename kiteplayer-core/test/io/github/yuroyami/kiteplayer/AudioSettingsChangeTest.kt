package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** ReplayGain, the binaural downmix and the output mode change while an item plays (#1267). */
class AudioSettingsChangeTest {

    private val stereo = AudioFormat(48_000, 2, SampleFormat.F32)

    /** One AC-3 unit of 1536 frames, as far as the engine reads it. */
    private fun ac3Unit(ptsUs: Long): ByteArray =
        byteArrayOf(0x0B, 0x77, 0, 0, 0x14, 0, 0, 0) + ByteArray(8) { (ptsUs / 1000 shr (8 * it)).toByte() }

    private fun surround() = MediaScript(
        hasVideo = false,
        sampleRate = 48_000,
        channels = 6,
        audioBufferFrames = 1536,
        audioCodec = "ac3",
        audioPacketBytes = ::ac3Unit,
    )

    private fun CoreHarness.replayGain(mode: ReplayGainMode, preampDb: Float = 0f, fallbackDb: Float = 0f) =
        core.post(CoreCommand.SetReplayGain(mode, preampDb, fallbackDb, CompletableDeferred()))

    /** The loudest sample of the next 100 ms. The sink keeps each value once, so its record starts empty here. */
    private suspend fun CoreHarness.peakNow(): Float {
        sink.audibleValues.clear()
        run(100.milliseconds)
        return sink.audibleValues.maxOf { abs(it) }
    }

    @Test
    fun replayGainTurnsOnAndOffWhileATaggedItemPlays() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 20_000_000, containerTags = mapOf("REPLAYGAIN_TRACK_GAIN" to "-6.02 dB")),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        assertNull(harness.core.snapshots.value.appliedReplayGainDb)
        val loud = harness.peakNow()

        harness.replayGain(ReplayGainMode.Track)
        harness.run(1.seconds)
        val state = harness.core.snapshots.value
        assertEquals(ReplayGainMode.Track, state.audioSettings.replayGain)
        assertEquals(-6.02f, state.appliedReplayGainDb!!, absoluteTolerance = 0.01f)
        assertEquals(1, harness.sink.openCount, "the same output plays on")
        assertEquals(loud * 0.5f, harness.peakNow(), absoluteTolerance = 0.01f)

        harness.replayGain(ReplayGainMode.Off)
        harness.run(1.seconds)
        assertNull(harness.core.snapshots.value.appliedReplayGainDb)
        assertEquals(loud, harness.peakNow(), absoluteTolerance = 0.02f)
        assertTrue(harness.core.position().inWholeMilliseconds in 2_600..2_900, "${harness.core.position()}")
        harness.close()
    }

    @Test
    fun theGainOfAnItemCountsOnlyWhenTheFileHasNone() = runTest {
        suspend fun applied(scope: TestScope, tags: Map<String, String>, itemGain: Float?): Float? {
            val harness = CoreHarness(
                scope,
                script = MediaScript(durationUs = 5_000_000, containerTags = tags),
                config = PlayerConfig(audio = AudioConfig(replayGain = ReplayGainMode.Track, replayGainFallbackDb = -1f)),
            )
            harness.core.open(MediaItem("scripted://gain", replayGainDb = itemGain))
            harness.core.play()
            harness.run(200.milliseconds)
            return harness.core.snapshots.value.appliedReplayGainDb.also { harness.close() }
        }
        val tagged = mapOf("REPLAYGAIN_TRACK_GAIN" to "-6.02 dB")
        assertEquals(-9f, applied(this, emptyMap(), itemGain = -9f)!!, absoluteTolerance = 0.01f)
        assertEquals(-6.02f, applied(this, tagged, itemGain = -9f)!!, absoluteTolerance = 0.01f)
        assertEquals(-1f, applied(this, emptyMap(), itemGain = null)!!, absoluteTolerance = 0.01f)
        assertFailsWith<IllegalArgumentException> { MediaItem("scripted://gain", replayGainDb = Float.NaN) }
    }

    @Test
    fun theCrossfeedIsPublishedAndChangesNoOutput() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.core.post(CoreCommand.SetCrossfeed(0.5f, onlyOnHeadphones = true, CompletableDeferred()))
        harness.run(100.milliseconds)
        val settings = harness.core.snapshots.value.audioSettings
        assertEquals(0.5f to true, settings.crossfeed to settings.crossfeedOnlyOnHeadphones)
        harness.close()
    }

    @Test
    fun theBinauralDownmixTurnsOnAndOffWhileTheItemPlays() = runTest {
        val harness = CoreHarness(this, script = surround(), sinkAccepts = stereo)
        harness.core.open(MediaItem("scripted://headphones"))
        harness.core.play()
        harness.run(500.milliseconds)
        var current = harness.sink
        for (on in listOf(true, false)) {
            val next = ScriptedSink(accepts = stereo)
            harness.output.laterSinks += next
            backgroundScope.launch { next.runDevice(harness.clock) }
            val before = harness.core.position().inWholeMilliseconds
            harness.core.post(CoreCommand.SetBinauralDownmix(on, CompletableDeferred()))
            harness.run(1.seconds)

            assertTrue(current.closed, "the output opens again, in the same format")
            assertTrue(next.framesPlayed > 20_000, "${next.framesPlayed}")
            val moved = harness.core.position().inWholeMilliseconds - before
            assertTrue(moved in 900..1_100, "the position runs on, and moved $moved ms in one second")
            val state = harness.core.snapshots.value
            assertEquals(on, state.audioSettings.binauralDownmix)
            assertEquals(PlaybackStatus.Playing, state.status)
            current = next
        }
        harness.close()
    }

    @Test
    fun passthroughTurnsOnAndOffWhileTheItemPlays() = runTest {
        val harness = CoreHarness(this, script = surround())
        harness.core.open(MediaItem("scripted://receiver"))
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(AudioOutputMode.Pcm, harness.core.snapshots.value.audioOutput?.mode ?: AudioOutputMode.Pcm)

        val receiver = ScriptedSink().also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) }
        harness.output.laterSinks += receiver
        backgroundScope.launch { receiver.runDevice(harness.clock) }
        harness.core.post(CoreCommand.SetOutputMode(AudioOutputMode.Passthrough, PassthroughConfig.Everything, CompletableDeferred()))
        harness.run(1.seconds)
        assertEquals(AudioOutputMode.Passthrough, harness.core.snapshots.value.audioOutput?.mode)
        assertTrue(receiver.unitsPlayed.size > 15, "${receiver.unitsPlayed.size} units")
        assertTrue(harness.core.position().inWholeMilliseconds in 1_300..1_600, "${harness.core.position()}")

        val speaker = ScriptedSink()
        harness.output.laterSinks += speaker
        backgroundScope.launch { speaker.runDevice(harness.clock) }
        harness.core.post(CoreCommand.SetOutputMode(AudioOutputMode.Pcm, PassthroughConfig.Everything, CompletableDeferred()))
        harness.run(1.seconds)
        assertTrue(receiver.closed)
        assertNotEquals(AudioOutputMode.Passthrough, harness.core.snapshots.value.audioOutput?.mode)
        assertTrue(speaker.framesPlayed > 20_000, "${speaker.framesPlayed}")
        assertTrue(harness.core.position().inWholeMilliseconds in 2_300..2_600, "${harness.core.position()}")
        assertEquals(AudioOutputMode.Pcm, harness.core.snapshots.value.audioSettings.outputMode)
        harness.close()
    }

    @Test
    fun aSettingChangedBeforeTheOpenHoldsForIt() = runTest {
        val harness = CoreHarness(this, script = surround())
        harness.sink.passthroughEncodings = setOf(AudioEncoding.Ac3)
        harness.core.post(CoreCommand.SetOutputMode(AudioOutputMode.Passthrough, PassthroughConfig.Everything, CompletableDeferred()))
        harness.core.open(MediaItem("scripted://receiver-first"))
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(AudioOutputMode.Passthrough, harness.core.snapshots.value.audioOutput?.mode)
        harness.close()
    }
}
