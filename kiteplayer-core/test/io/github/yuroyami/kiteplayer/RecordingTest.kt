package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The engine side of a recording: which calls reach the source, and which end of a recording is a
 * surprise worth a warning. The scripted source writes no file, so the file itself is proven by the
 * FFmpeg backend's own tests.
 */
class RecordingTest {

    private val recordable = MediaScript(recordable = true)

    @Test
    fun `a source without the capability refuses to record`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()

        assertFailsWith<UnsupportedOperationException> { harness.core.startRecording(PATH) }
        harness.close()
    }

    @Test
    fun `recording needs an open media item`() = runTest {
        val harness = CoreHarness(this, script = recordable)

        assertFailsWith<IllegalStateException> { harness.core.startRecording(PATH) }
        harness.close()
    }

    @Test
    fun `start and stop reach the source without a warning`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.openWithRenderer()

        harness.core.startRecording(PATH)
        harness.run(300.milliseconds)
        harness.core.stopRecording()

        assertEquals(listOf("start $PATH", "stop"), harness.session.recordingSource!!.calls)
        assertEquals(emptyList(), recordingWarnings(harness))
        harness.close()
    }

    @Test
    fun `a second start while recording is refused`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.openWithRenderer()
        harness.core.startRecording(PATH)

        assertFailsWith<IllegalStateException> { harness.core.startRecording("$PATH.second") }
        assertEquals(listOf("start $PATH"), harness.session.recordingSource!!.calls)
        harness.close()
    }

    @Test
    fun `a seek ends the recording with a warning`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.openWithRenderer()
        harness.core.startRecording(PATH)

        harness.core.seek(Pts(2_000_000), SeekMode.Precise)

        assertEquals(listOf("start $PATH", "stop"), harness.session.recordingSource!!.calls)
        val warning = recordingWarnings(harness).single()
        assertEquals(PATH, warning.path)
        harness.close()
    }

    @Test
    fun `stopping the player ends the recording without a warning`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.openWithRenderer()
        harness.core.startRecording(PATH)
        val recording = harness.session

        harness.core.stop()

        assertEquals(listOf("start $PATH", "stop"), recording.recordingSource!!.calls)
        assertEquals(emptyList(), recordingWarnings(harness))
        harness.close()
    }

    @Test
    fun `moving to the next queue item ends the recording with a warning`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.attachRenderer()
        harness.core.openQueue(listOf(MediaItem("scripted://first"), MediaItem("scripted://second")), 0)
        harness.core.startRecording(PATH)
        // The first session, which records: the gapless preload may already have opened the second.
        val recording = harness.backend.sessions.first()

        harness.core.queueNext()

        assertEquals(listOf("start $PATH", "stop"), recording.recordingSource!!.calls)
        assertEquals(PATH, recordingWarnings(harness).single().path)
        harness.close()
    }

    @Test
    fun `closing the player ends the recording without a warning`() = runTest {
        val harness = CoreHarness(this, script = recordable)
        harness.openWithRenderer()
        harness.core.startRecording(PATH)
        val recording = harness.session

        harness.close()

        assertEquals(listOf("start $PATH", "stop"), recording.recordingSource!!.calls)
        assertEquals(emptyList(), recordingWarnings(harness))
    }

    /** A place with no path is recorded into as a file is, and a warning calls it by its name (#1328). */
    @Test
    fun aRecordingCanGoToASink() = runTest {
        val sink = object : RecordingSink {
            override val seekable = false
            override val name = "holiday.mkv"
            override fun write(from: ByteArray, offset: Int, length: Int) = Unit
            override fun seek(position: Long) = Unit
            override fun close() = Unit
        }
        val harness = CoreHarness(this)
        assertFailsWith<IllegalStateException> { harness.core.startRecording(sink) }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media"))
        assertFailsWith<UnsupportedOperationException> { harness.core.startRecording(sink) }
        harness.close()
    }

    /** The reads go back for the recording, and what plays goes on as it was (#1842). */
    @Test
    fun aRecordingHoldsWhatIsWatchedAndPlaybackGoesOn() = runTest {
        for (separate in listOf(false, true)) {
            val media = MediaScript(durationUs = 20_000_000, recordable = true, otherAngleIndex = 7, separateAudioRenditions = separate)
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(3.seconds)
            val statuses = mutableSetOf<PlaybackStatus>()
            val watch = backgroundScope.launch { harness.core.snapshots.collect { statuses += it.status } }
            val began = testScheduler.currentTime
            val from = harness.core.position()
            harness.core.startRecording(PATH)
            val source = harness.session.recordingSource!!
            assertEquals(from.inWholeMicroseconds, source.watchedUs.first())
            harness.run(4.seconds)
            assertEquals(from.inWholeMicroseconds, harness.source.seekTargets.last(), "the reads did not go back")
            val to = harness.core.position()
            harness.core.stopRecording()
            assertEquals(listOf("start $PATH", "stop"), source.calls)
            assertTrue((source.watchedUs.last() - to.inWholeMicroseconds) in 0..20_000, "stopped at $to and told ${source.watchedUs.last()}")
            assertEquals(source.watchedUs.sorted(), source.watchedUs)
            assertTrue((testScheduler.currentTime - began) * 1_000 - (harness.core.position() - from).inWholeMicroseconds < 20_000)
            assertEquals(setOf(PlaybackStatus.Playing), statuses)
            assertEquals(emptyList(), recordingWarnings(harness))
            harness.run(15.seconds)
            assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
            assertTrue(harness.sink.framesPlayed >= 20L * 48_000 - 1_000, "heard ${harness.sink.framesPlayed}")
            watch.cancel()
            harness.close()
        }
    }

    /** A server that is slow to give the part again is waited for, up to a limit (#1842). */
    @Test
    fun aStopWaitsForThePictureTheRecordingEndsOn() = runTest {
        for ((delayMs, waits) in listOf(20L to 300L..2_000L, 200L to 4_900L..5_100L)) {
            var slow = 0L
            val media = MediaScript(durationUs = 60_000_000, recordable = true, readDelayAt = { slow })
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(3.seconds)
            slow = delayMs
            harness.core.startRecording(PATH)
            harness.run(1.seconds)
            val began = testScheduler.currentTime
            val stops = List(2) { async { harness.core.stopRecording() } }
            stops.forEach { it.await() }
            val waited = testScheduler.currentTime - began
            assertTrue(waited in waits, "a read of $delayMs ms: waited $waited ms")
            assertEquals(listOf("start $PATH", "stop"), harness.session.recordingSource!!.calls)
            assertEquals(emptyList(), recordingWarnings(harness))
            harness.close()
        }
    }

    /** A stop that still waits when the viewer jumps or closes ends there, and tells its caller (#1842). */
    @Test
    fun aStopThatWaitsEndsWithTheMedia() = runTest {
        for (jump in listOf(true, false)) {
            var slow = 0L
            val media = MediaScript(durationUs = 60_000_000, recordable = true, readDelayAt = { slow })
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(3.seconds)
            slow = 200L
            harness.core.startRecording(PATH)
            val source = harness.session.recordingSource!!
            val stop = async(start = CoroutineStart.UNDISPATCHED) { harness.core.stopRecording() }
            harness.run(100.milliseconds)
            slow = 0L
            if (jump) harness.core.seek(Pts(20_000_000), SeekMode.Precise) else harness.core.stop()
            stop.await()
            assertEquals(listOf("start $PATH", "stop"), source.calls)
            assertEquals(emptyList(), recordingWarnings(harness))
            harness.close()
        }
    }

    /** The other picture is another track, so a file that went on would hold two halves. */
    @Test
    fun anotherVideoTrackEndsTheRecording() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, recordable = true, otherAngleIndex = 7))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        harness.core.startRecording(PATH)
        harness.run(1.seconds)
        harness.core.selectTrack(TrackKind.Video, TrackId(7))
        assertEquals("the video track changed", recordingWarnings(harness).single().reason)
        harness.close()
    }

    /** A source that only copies what it reads must not be moved: the jump would be in its file (#1842). */
    @Test
    fun aSourceThatRecordsItsReadsIsNotMovedForARecording() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, recordable = true))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val source = harness.session.recordingSource!!
        source.recordsWhatIsWatched = false
        harness.core.startRecording(PATH)
        harness.run(1.seconds)
        assertEquals(0, harness.source.seeks)
        harness.core.stopRecording()
        assertEquals(listOf("start $PATH", "stop"), source.calls)
        harness.close()
    }

    /** A live stream is not read twice: the file holds what is read, which is close to what is seen. */
    @Test
    fun aSourceThatCannotSeekRecordsWhatItReads() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, recordable = true, seekable = false))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        harness.core.startRecording(PATH)
        harness.run(1.seconds)
        harness.core.stopRecording()
        val source = harness.session.recordingSource!!
        assertEquals(listOf("start $PATH", "stop"), source.calls)
        assertEquals(emptyList(), source.watchedUs)
        assertEquals(0, harness.source.seeks)
        harness.close()
    }

    private fun recordingWarnings(harness: CoreHarness): List<PlaybackWarning.RecordingStopped> =
        harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.RecordingStopped>()

    private companion object {
        const val PATH = "/recordings/scripted.mkv"
    }
}
