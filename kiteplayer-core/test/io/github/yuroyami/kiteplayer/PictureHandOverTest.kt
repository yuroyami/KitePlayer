package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The only picture of a file leaves the queue before the renderer has answered for it. In between the
 * item looks over with no picture shown, and an open that asked then warned of an empty screen (#1798).
 */
class PictureHandOverTest {

    @Test
    fun aRendererThatTakesItsTimeStillShowedThePicture() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 40_000, videoTimestampsUs = listOf(0L), videoKeyframesUs = setOf(0L), hasAudio = false),
            renderer = RecordingRenderer(presentDuration = 200.milliseconds),
        )
        harness.openWithRenderer()
        assertEquals(1, assertNotNull(harness.renderer).count)
        assertEquals(emptyList(), harness.core.warningHistory().map { it.warning.message })
        harness.close()
    }

    /** The queue is empty while the last picture is on its way to the screen, and the film has not ended then. */
    @Test
    fun aFilmEndsAfterItsLastPictureIsShown() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 80_000, videoTimestampsUs = listOf(0L, 40_000L), videoKeyframesUs = setOf(0L), hasAudio = false),
            renderer = RecordingRenderer(presentDuration = 200.milliseconds),
        )
        harness.openWithRenderer()
        harness.core.play()
        val playedFrom = testScheduler.currentTime
        while (harness.core.snapshots.value.status != PlaybackStatus.Ended && testScheduler.currentTime - playedFrom < 5_000) {
            harness.run(1.milliseconds)
        }
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(2, assertNotNull(harness.renderer).count)
        val took = testScheduler.currentTime - playedFrom
        assertTrue(took >= 200, "it ended $took ms after play, and the last picture alone takes 200 ms to show")
        harness.close()
    }

    /** The text of a warning that is right names the time that passed, not the longest there could be. */
    @Test
    fun theWarningNamesTheTimeThatPassed() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 40_000, videoTimestampsUs = listOf(0L), videoKeyframesUs = setOf(0L), hasAudio = false),
            faults = FaultPlan().also { it.videoDecodeProducesNothing = true },
        )
        harness.openWithRenderer()
        val message = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.StartupIncomplete>().single().message
        assertTrue("10s" !in message && "that the player waited" in message, message)
        harness.close()
    }
}
