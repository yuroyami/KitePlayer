@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

/**
 * Stepping a paused player advances exactly one frame period and presents it,
 * stepping a playing player refuses, and captureFrame copies the presented frame's own pixels at
 * the presentation boundary in both the paused and the playing shape.
 */
class StepCaptureTest {

    @Test
    fun `a paused step advances one frame period and presents one frame`() = runTest {
        val script = MediaScript(durationUs = 4_000_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        val before = harness.core.position().inWholeMicroseconds
        val presentedBefore = harness.renderer!!.presentations.size

        harness.core.stepFrame()
        harness.run(200.milliseconds)

        val moved = harness.core.position().inWholeMicroseconds - before
        assertTrue(
            abs(moved - script.videoFrameDurationUs) <= script.videoFrameDurationUs,
            "one step must move about one frame period (${script.videoFrameDurationUs} us), moved $moved us",
        )
        assertTrue(moved > 0, "the step must move forward, moved $moved us")
        assertTrue(
            harness.renderer!!.presentations.size > presentedBefore,
            "the stepped frame must reach the renderer",
        )
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status, "a step stays paused")
        harness.close()
    }

    @Test
    fun `stepping a playing player refuses typed`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)
        assertFailsWith<IllegalStateException> { harness.core.stepFrame() }
        harness.close()
    }

    @Test
    fun `an armed capture fails when stop tears the session down`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        // Paused: the capture arms and queues a precise seek, and stop runs before that seek.
        val capture = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.core.captureFrame() } }
        harness.core.stop()
        harness.run(5.seconds)
        assertTrue(capture.isCompleted, "the capture must not wait for ever after stop")
        assertTrue(capture.await().exceptionOrNull() is IllegalStateException)
        harness.close()
    }

    @Test
    fun `an armed capture fails when close tears the session down`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        val capture = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.core.captureFrame() } }
        harness.close()
        assertTrue(capture.isCompleted, "the capture must not outlive close")
        assertTrue(capture.await().exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `a capture after the media ended fails at once`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val capture = async { runCatching { harness.core.captureFrame() } }
        harness.run(1.seconds)
        assertTrue(capture.isCompleted, "a capture at the end must not wait for a frame that never comes")
        assertTrue(capture.await().exceptionOrNull() is IllegalStateException)
        harness.close()
    }

    @Test
    fun `a paused capture copies the presented frame's own pixels`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.run(200.milliseconds)

        val captured = harness.core.captureFrame()
        assertEquals(3, captured.planeCount, "the scripted frame carries three planes")
        val luma = ByteArray(captured.planeStride(0) * captured.planeHeight(0))
        captured.copyPlane(0, luma)
        val expected = (captured.pts.micros % 251).toByte()
        assertTrue(
            luma.all { it == expected },
            "the captured luma must be the presented frame's own bytes " +
                "(pts ${captured.pts.micros} expects $expected, got ${luma.toList()})",
        )
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status, "a capture stays paused")
        harness.close()
    }

    @Test
    fun `a playing capture completes from the next presented frame`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)

        val capture = async { harness.core.captureFrame() }
        harness.run(1.seconds)
        val captured = capture.await()
        val luma = ByteArray(captured.planeStride(0) * captured.planeHeight(0))
        captured.copyPlane(0, luma)
        assertEquals(
            (captured.pts.micros % 251).toByte(),
            luma[0],
            "the copy must match the frame it names",
        )
        harness.close()
    }

    @Test
    fun `capture refuses typed without video`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(hasVideo = false))
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        assertFailsWith<IllegalStateException> { harness.core.captureFrame() }
        harness.close()
    }

    /** The sound of a paused player stands between two pictures, and the capture is the one on screen (#1132). */
    @Test
    fun aPausedCaptureIsThePictureOnScreen() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1_015.milliseconds)
        harness.core.pause()
        harness.run(200.milliseconds)
        val shown = harness.renderer!!.timestamps.last().micros
        val position = harness.core.position()
        assertEquals(shown, harness.core.captureFrame().pts.micros)
        assertEquals(shown, harness.renderer!!.timestamps.last().micros, "the screen keeps its picture")
        assertEquals(position, harness.core.position(), "a capture moves nothing")
        harness.close()
    }

    @Test
    fun aPausedCaptureLeavesARecordingAlone() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, recordable = true))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1_015.milliseconds)
        harness.core.startRecording("/scripted/recording.mkv")
        harness.core.pause()
        harness.run(200.milliseconds)
        assertTrue(runCatching { harness.core.captureFrame() }.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf("start /scripted/recording.mkv"), harness.session.recordingSource!!.calls)
        harness.close()
    }

    /** The one picture of a picture file is kept, so it answers at any time, on any source (#1797). */
    @Test
    fun aPictureFileAnswersACaptureAtAnyTime() = runTest {
        for (seekable in listOf(true, false)) {
            val script = MediaScript(
                durationUs = 40_000,
                videoTimestampsUs = listOf(0L),
                videoKeyframesUs = setOf(0L),
                hasAudio = false,
                videoIsPicture = true,
                seekable = seekable,
            )
            val harness = CoreHarness(this, script = script)
            harness.openWithRenderer()
            harness.run(200.milliseconds)
            assertEquals(0L, harness.core.captureFrame().pts.micros, "paused, seekable $seekable")
            harness.core.play()
            harness.run(1.seconds)
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
            assertEquals(0L, harness.core.captureFrame().pts.micros, "playing, seekable $seekable")
            harness.run(6.seconds)
            assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
            assertEquals(0L, harness.core.captureFrame().pts.micros, "ended, seekable $seekable")
            harness.close()
        }
    }

    /** A source that cannot seek gives its next picture, as a frame step does (#1797). */
    @Test
    fun aPausedCaptureOfALiveSourceMovesOnByOnePicture() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, seekable = false, recordable = true))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1_015.milliseconds)
        harness.core.startRecording("/scripted/recording.mkv")
        harness.core.pause()
        harness.run(200.milliseconds)
        val renderer = harness.renderer!!
        val shown = renderer.timestamps.last().micros
        val count = renderer.count

        val captured = harness.core.captureFrame().pts.micros
        assertEquals(shown + 40_000, captured, "the next picture")
        assertEquals(count + 1, renderer.count, "the screen moved on by one picture")
        assertEquals(captured, renderer.timestamps.last().micros, "and shows the captured one")
        assertEquals(captured, harness.core.position().inWholeMicroseconds, "the position stands on it")
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status)
        assertEquals(1, harness.session.recordingSource!!.calls.size, "the recording goes on")

        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.core.position() > 1_500.milliseconds, "playback goes on")
        harness.close()
    }

    /** A capture asked for while playing that meets a pause is answered in the same way. */
    @Test
    fun aCaptureThatMeetsAPauseOfALiveSourceIsAnswered() = runTest {
        val slides = MediaScript(
            durationUs = 20_000_000,
            // Under the time after which a picture is kept and answers at once (#1836).
            videoTimestampsUs = List(50) { it * 400_000L },
            videoKeyframesUs = List(50) { it * 400_000L }.toSet(),
            seekable = false,
        )
        val harness = CoreHarness(this, script = slides)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        val capture = async { harness.core.captureFrame() }
        harness.run(20.milliseconds)
        harness.core.pause()
        assertEquals(800_000L, capture.await().pts.micros)
        harness.close()
    }
}
