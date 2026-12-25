package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The output has the format of the audio track that plays, whatever track the item started with (#1857). */
class TrackOutputFormatTest {

    private val mono = TrackId(1)
    private val stereo = TrackId(3)
    private val surround = TrackId(4)
    private val stereoToo = TrackId(5)
    private val slowerStereo = TrackId(6)

    private val film = MediaScript(
        durationUs = 20_000_000,
        channels = 1,
        additionalAudioTracks = listOf(
            ScriptedAudioTrack(index = 3, marker = 0.5f, language = "eng", title = "stereo", channels = 2),
            ScriptedAudioTrack(index = 4, marker = 0.25f, language = "eng", title = "5.1", channels = 6),
            ScriptedAudioTrack(index = 5, marker = 0.125f, language = "eng", title = "stereo too", channels = 2),
            ScriptedAudioTrack(index = 6, marker = 0.5f, language = "eng", title = "44.1 kHz", channels = 2, sampleRate = 44_100),
        ),
    )

    private val stereoDevice = AudioFormat(48_000, 2, SampleFormat.F32)

    /** Devices for the next opens, each one played by its own loop. */
    private fun TestScope.nextDevices(harness: CoreHarness, count: Int, accepts: AudioFormat? = null): List<ScriptedSink> =
        List(count) { ScriptedSink(accepts = accepts) }.onEach { sink ->
            harness.output.laterSinks += sink
            backgroundScope.launch { sink.runDevice(harness.clock) }
        }

    private suspend fun CoreHarness.choose(track: TrackId) {
        assertIs<TrackChange.Applied>(core.selectTrack(TrackKind.Audio, track))
    }

    private fun CoreHarness.sourceChanges(): Int =
        core.warningHistory().count { it.warning is PlaybackWarning.AudioSourceFormatChanged }

    private suspend fun CoreHarness.finish() {
        assertEquals(0, sourceChanges(), "a chosen track is no news")
        assertEquals(PlaybackStatus.Playing, core.snapshots.value.status)
        close()
        assertEquals(0, ledger.liveCount, "every packet and buffer is closed")
        assertEquals(0, ledger.doubleCloseCount)
    }

    @Test
    fun eachTrackOpensTheOutputInItsOwnFormat() = runTest {
        val harness = CoreHarness(this, script = film)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        val later = nextDevices(harness, 4)
        val devices = listOf(harness.sink) + later
        for (track in listOf(stereo, surround, stereo, mono)) {
            harness.choose(track)
            harness.run(500.milliseconds)
        }
        assertEquals(listOf(1, 2, 6, 2, 1), devices.map { it.openRequests.singleOrNull()?.channels })
        assertEquals(listOf(true, true, true, true, false), devices.map { it.closed }, "one output is open at the end")
        assertTrue(later.all { it.framesPlayed > 10_000 }, "each one plays: ${later.map { it.framesPlayed }}")
        assertEquals(listOf(2, 6, 2, 1), harness.events.filterIsInstance<PlayerEvent.AudioFormatChanged>().map { it.channels }.takeLast(4))
        harness.finish()
    }

    @Test
    fun aTrackAtAnotherRateOpensTheOutputAtThatRate() = runTest {
        val harness = CoreHarness(this, script = film)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        val (first, second) = nextDevices(harness, 2)
        harness.choose(stereo)
        harness.run(300.milliseconds)
        harness.choose(slowerStereo)
        harness.run(300.milliseconds)
        assertEquals(48_000, first.openRequests.single().sampleRate)
        assertEquals(44_100, second.openRequests.single().sampleRate)
        harness.finish()
    }

    @Test
    fun twoTracksOfOneFormatShareTheOutput() = runTest {
        val harness = CoreHarness(this, script = film)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        val (device, spare) = nextDevices(harness, 2)
        harness.choose(stereo)
        harness.run(300.milliseconds)
        harness.choose(stereoToo)
        harness.run(300.milliseconds)
        assertEquals(1, device.openCount)
        assertEquals(0, spare.openCount, "the second stereo track needs no new output")
        assertTrue(device.isRunning)
        harness.finish()
    }

    /** Two speakers take a 5.1 track as stereo, so a second output just like the first is not used. */
    @Test
    fun aDeviceThatWouldPlayTheSameFormatStaysOpen() = runTest {
        val harness = CoreHarness(this, script = film, sinkAccepts = stereoDevice)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        val spares = nextDevices(harness, 2, accepts = stereoDevice)
        harness.choose(surround)
        harness.run(300.milliseconds)
        assertTrue(harness.sink.isRunning && !harness.sink.closed, "the output plays on")
        assertEquals(0, spares.sumOf { it.startCount }, "no other output starts")
        assertTrue(spares.none { it.openCount > 0 && !it.closed }, "an output that was opened to ask is closed")
        harness.finish()
    }

    @Test
    fun aRefusedOutputLeavesTheOldOneToPlayTheNewTrack() = runTest {
        val harness = CoreHarness(this, script = film)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        val broken = ScriptedSink(faults = FaultPlan().also { it.sinkOpenFails = true })
        harness.output.laterSinks += broken
        harness.choose(stereo)
        harness.sink.audibleValues.clear()
        harness.run(500.milliseconds)
        assertTrue(broken.closed, "the refused output is released")
        assertTrue(harness.sink.isRunning && harness.sink.audibleValues.any { it > 0f }, "${harness.sink.audibleValues}")
        assertEquals(stereo, harness.core.snapshots.value.tracks.selectedAudio)
        assertEquals(1, harness.core.warningHistory().count { it.warning is PlaybackWarning.AudioDeviceChanged })

        val working = nextDevices(harness, 1).single()
        harness.choose(stereoToo)
        harness.run(300.milliseconds)
        assertTrue(working.isRunning && harness.sink.closed, "the next stereo track asks again")
        harness.finish()
    }

    /** With a picture and without, playing and paused: the clock goes on from where the change found it. */
    @Test
    fun thePositionGoesOnThroughAChangeOfOutput() = runTest {
        for (hasVideo in listOf(true, false)) for (playing in listOf(true, false)) {
            val script = MediaScript(
                durationUs = 20_000_000, channels = 1, hasVideo = hasVideo, additionalAudioTracks = film.additionalAudioTracks,
            )
            val harness = CoreHarness(this, script = script)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(1.seconds)
            if (!playing) harness.core.pause()
            harness.run(100.milliseconds)
            val device = nextDevices(harness, 1).single()
            val at = harness.scheduler.currentTime
            val first = harness.core.position().inWholeMicroseconds
            var last = first
            val change = backgroundScope.launch { harness.choose(stereo) }
            repeat(40) {
                harness.run(10.milliseconds)
                val now = harness.core.position().inWholeMicroseconds
                // With no picture the position is published about every 50 ms.
                assertTrue(now - last in -20_000L..70_000L, "video $hasVideo playing $playing: $last to $now us, ${harness.scheduler.currentTime - at} ms in")
                last = now
            }
            assertTrue(change.isCompleted)
            assertTrue(abs(last - first - if (playing) 400_000 else 0) <= 70_000, "it moved ${last - first} us in 400 ms")
            assertEquals(1, device.openCount)
            if (!playing) {
                harness.core.play()
                harness.run(500.milliseconds)
                val moved = harness.core.position().inWholeMicroseconds - last
                assertTrue(abs(moved - 500_000) < 60_000, "it plays on from there: $moved us in half a second")
            }
            harness.finish()
        }
    }
}
