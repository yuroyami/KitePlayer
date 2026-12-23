package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Play on a player that failed (#1375), and the progress of a seek that has not landed (#1498). */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayAfterFailureTest {

    @Test
    fun playOpensAFailedItemAgainWhereItStopped() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), faults = faults)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        faults.readsFail = true
        assertTrue(harness.runUntil(60.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Failed }, "the item fails")
        val reached = harness.core.position()
        assertTrue(reached >= 3.seconds, "$reached")

        faults.readsFail = false
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Playing }, "it plays again")
        val back = harness.core.position()
        assertTrue(back >= reached - 100.milliseconds && back < reached + 2.seconds, "$back after $reached")
        assertEquals(null, harness.core.snapshots.value.error)
        harness.close()
    }

    @Test
    fun anItemThatFailsAgainFailsThePlayerAgain() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), faults = faults)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        faults.readsFail = true
        assertTrue(harness.runUntil(60.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Failed })
        harness.core.play()
        assertTrue(harness.runUntil(60.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Failed }, "it answers")
        harness.close()
    }

    @Test
    fun theProgressFollowsASeekAtOnce() = runTest {
        for (playing in listOf(true, false)) {
            val faults = FaultPlan()
            val harness = CoreHarness(
                this,
                script = MediaScript(durationUs = 60_000_000),
                faults = faults,
                config = PlayerConfig(progressInterval = 1.seconds),
            )
            harness.openWithRenderer()
            if (playing) harness.core.play()
            harness.run(2_300.milliseconds)
            faults.videoDecodeReceiveDelay = 300.milliseconds
            harness.core.seekLater(Pts(40_200_000), SeekMode.KeyframeThenRefine)
            harness.run(100.milliseconds)
            assertEquals(harness.core.position(), harness.core.progress.value.position, "playing: $playing")
            assertEquals(40_200.milliseconds, harness.core.progress.value.position, "playing: $playing")
            harness.close()
        }
    }

    /** Runs until [done], and answers whether that came within [limit]. */
    private suspend fun CoreHarness.runUntil(limit: Duration, done: () -> Boolean): Boolean {
        var spent = Duration.ZERO
        while (!done()) {
            if (spent >= limit) return false
            run(20.milliseconds)
            spent += 20.milliseconds
        }
        return true
    }
}
