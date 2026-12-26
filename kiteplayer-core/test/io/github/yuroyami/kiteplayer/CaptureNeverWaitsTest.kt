package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A capture neither waits for a frame a paused schedule never draws nor for a picture turned off (#797). */
class CaptureNeverWaitsTest {

    @Test
    fun aCaptureArmedJustBeforeAPauseStillCompletes() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val capture = async(start = CoroutineStart.UNDISPATCHED) { harness.core.captureFrame() }
        harness.core.pause()
        harness.run(2.seconds)
        assertTrue(capture.isCompleted, "the capture waited for a play that never came")
        capture.await()
        harness.close()
    }

    @Test
    fun aCaptureWithThePictureTurnedOffIsRefused() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000))
        harness.openWithRenderer()
        harness.core.post(CoreCommand.SetVideoEnabled(false, CompletableDeferred()))
        harness.run(20.milliseconds)
        harness.core.play()
        harness.run(500.milliseconds)
        assertFailsWith<IllegalStateException> { harness.core.captureFrame() }
        harness.close()
    }

    /**
     * A capture on a paused player re-presents its frame by a seek to the clock's position, and
     * a seek the viewer just asked for must not be replaced by it: the capture is the frame the
     * viewer's seek lands on (#794).
     */
    @Test
    fun aPausedCaptureRightAfterASeekTakesTheSeeksFrame() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        harness.core.pause()
        harness.run(500.milliseconds)
        harness.core.seekLater(Pts(40_000_000), SeekMode.Precise)
        val capture = async(start = CoroutineStart.UNDISPATCHED) { harness.core.captureFrame() }
        harness.run(3.seconds)
        val frame = capture.await()
        assertTrue(kotlin.math.abs(frame.pts.micros - 40_000_000) < 100_000, "the capture is at ${frame.pts.micros}")
        assertTrue(kotlin.math.abs(harness.core.position().inWholeMicroseconds - 40_000_000) < 100_000, "the player is at ${harness.core.position()}")
        harness.close()
    }

    /** #1836: the call waited for the next slide, and answered with that one. */
    @Test
    fun aCaptureOfASlideAnswersAtOnceWithThatSlide() = runTest {
        val slides = List(6) { it * 5_000_000L }
        for (speed in listOf(1.0, 0.25)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet()))
            harness.openWithRenderer()
            harness.core.setSpeed(speed)
            harness.core.seek(Pts(5_000_000), SeekMode.Precise)
            harness.core.play()
            harness.run(1.seconds)
            val asked = testScheduler.currentTime
            assertEquals(Pts(5_000_000), harness.core.captureFrame().pts, "speed $speed")
            assertTrue(testScheduler.currentTime - asked < 100, "speed $speed: ${testScheduler.currentTime - asked} ms")
            harness.close()
        }
    }

    /** A song's cover is its only picture, and it is on screen already (#1192). */
    @Test
    fun aCaptureOfACoverAnswersAtOnce() = runTest {
        for (playing in listOf(true, false)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, videoIsCoverArt = true, videoEndUs = 40_000))
            harness.openWithRenderer()
            harness.core.play()
            harness.run(2.seconds)
            if (!playing) harness.core.pause()
            harness.run(100.milliseconds)
            repeat(2) {
                val capture = async(start = CoroutineStart.UNDISPATCHED) { harness.core.captureFrame() }
                harness.run(1.seconds)
                assertTrue(capture.isCompleted, "playing $playing, capture $it still waits")
                capture.await()
            }
            harness.close()
        }
    }

    @Test
    fun aCaptureAfterTheLastPictureIsRefusedInTime() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, videoEndUs = 2_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(4.seconds)
        val capture = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.core.captureFrame() } }
        harness.run(1.seconds)
        assertTrue(capture.isCompleted, "the capture waits for a picture that never comes")
        assertTrue(capture.await().exceptionOrNull() is IllegalStateException)
        harness.close()
    }
}
