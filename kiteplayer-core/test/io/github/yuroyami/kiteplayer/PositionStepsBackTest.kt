@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The times a sound device names vary by some milliseconds, and the position must not follow them back (#1856). */
class PositionStepsBackTest {

    private suspend fun playing(harness: CoreHarness): KitePlayer {
        val player = KitePlayer(harness.core)
        harness.sink.deadlineErrorNanos = { buffer -> if (buffer % 3 == 0) 6_000_000L else 0L }
        harness.attachRenderer()
        player.open(MediaItem("scripted://film"))
        player.play()
        delay(500.milliseconds)
        return player
    }

    @Test
    fun thePositionNeverStepsBackWhileAFilmPlays() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val player = playing(harness)
        var last = Duration.ZERO
        var stepsBack = 0
        repeat(5_000) {
            val now = player.position()
            if (now < last) stepsBack++
            last = now
            delay(1.milliseconds)
        }
        assertEquals(0, stepsBack)
        assertTrue(last in 5.seconds..6.seconds, "the position ran to $last")
        harness.close()
    }

    @Test
    fun aSmallSeekBackAndAStepBackStillMoveThePosition() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, videoFrameDurationUs = 10_000))
        val player = playing(harness)
        delay(1.seconds)
        player.pause()
        delay(100.milliseconds)
        val paused = player.position()
        player.stepFrame(StepDirection.Backward)
        assertTrue(player.position() < paused, "${player.position()} is not before $paused")
        val stepped = player.position()
        player.play()
        delay(5.milliseconds)
        assertTrue(player.position() < stepped + 30.milliseconds, "the position jumped to ${player.position()} from $stepped")
        val before = player.position()
        player.seek(before - 30.milliseconds)
        assertTrue(player.position() < before, "${player.position()} is not before $before")
        harness.close()
    }
}
