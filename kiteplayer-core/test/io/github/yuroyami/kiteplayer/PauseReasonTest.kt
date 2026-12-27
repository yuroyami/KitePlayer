@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The snapshot says why the player is paused, and whether it goes on by itself (#1758). */
class PauseReasonTest {
    private val sound = MediaScript(durationUs = 4_000_000, hasVideo = false)

    private suspend fun TestScope.playing(): CoreHarness {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        assertEquals(null to false, harness.why(), "nobody paused an item that has just opened")
        harness.core.play()
        harness.run(1.seconds)
        assertNull(harness.why().first)
        return harness
    }

    private fun CoreHarness.why() = core.snapshots.value.let { it.pauseReason to it.resumesByItself }

    @Test
    fun aPauseNamesItsReasonAndPlayTakesItAway() = runTest {
        val harness = playing()
        harness.core.pause()
        harness.run(100.milliseconds)
        assertEquals(PauseReason.App to false, harness.why())
        harness.core.play()
        harness.run(100.milliseconds)
        assertNull(harness.why().first)
        harness.core.pause(PauseReason.Remote)
        harness.run(100.milliseconds)
        assertEquals(PauseReason.Remote to false, harness.why())
        harness.close()
    }

    @Test
    fun aPauseOfTheViewerDuringACallReplacesTheCall() = runTest {
        val harness = playing()
        harness.core.pause(PauseReason.Interruption, resumes = true)
        harness.run(100.milliseconds)
        assertEquals(PauseReason.Interruption to true, harness.why())
        harness.core.pause(PauseReason.Viewer)
        harness.run(100.milliseconds)
        assertEquals(PauseReason.Viewer to false, harness.why())
        harness.close()
    }

    @Test
    fun aSeekWhilePausedKeepsTheReasonAndANewItemHasNone() = runTest {
        val harness = playing()
        harness.core.pause(PauseReason.Viewer)
        harness.run(100.milliseconds)
        harness.core.seek(Pts(2_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(PauseReason.Viewer to false, harness.why())
        harness.core.stop()
        assertNull(harness.why().first)
        harness.open()
        assertNull(harness.why().first)
        harness.close()
    }

    @Test
    fun theSleepTimerIsAReason() = runTest {
        val harness = playing()
        harness.command { CoreCommand.SetSleepTimer(SleepTimer.After(500.milliseconds), 100.milliseconds, it) }
        harness.run(1.seconds)
        assertEquals(PauseReason.SleepTimer to false, harness.why())
        harness.core.play()
        harness.command { CoreCommand.SetSleepTimer(SleepTimer.EndOfItem, 100.milliseconds, it) }
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(PauseReason.SleepTimer to false, harness.why())
        harness.close()
    }

    @Test
    fun aStopAtAMarkerSaysWhetherItGoesOn() = runTest {
        val harness = playing()
        harness.core.setMarkers(listOf(Marker(2.seconds, "a", stops = true, resumeAfter = 2.seconds), Marker(3.seconds, "b", stops = true)))
        harness.run(2.seconds)
        assertEquals(PauseReason.Marker to true, harness.why())
        harness.run(5.seconds)
        assertEquals(PauseReason.Marker to false, harness.why())
        harness.close()
    }

    @Test
    fun aQueueThatWaitsAtTheEndOfAnItemSaysSoAndAPlainEndIsNoReason() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.core.openQueue(listOf(MediaItem("scripted://a"), MediaItem("scripted://b")), 0)
        harness.command { CoreCommand.SetPauseAtItemEnd(true, it) }
        harness.core.play()
        harness.run(6.seconds)
        assertEquals(PauseReason.ItemEnd to false, harness.why())
        harness.close()

        val plain = playing()
        plain.run(6.seconds)
        assertEquals(PlaybackStatus.Ended, plain.core.snapshots.value.status)
        plain.core.pause()
        plain.run(100.milliseconds)
        assertNull(plain.why().first)
        plain.close()
    }

    @Test
    fun aMoveInTheQueueEndsThePromiseOfACall() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.core.openQueue(listOf(MediaItem("scripted://a"), MediaItem("scripted://b"), MediaItem("scripted://c")), 0)
        harness.core.play()
        harness.run(1.seconds)
        harness.core.pause(PauseReason.Interruption, resumes = true)
        harness.run(100.milliseconds)
        // The guard keeps its claim over an edit, and gives it up over a move.
        harness.core.removeFromQueue(0)
        harness.run(500.milliseconds)
        assertEquals(PauseReason.Interruption to true, harness.why())
        harness.core.queueNext()
        harness.run(500.milliseconds)
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status)
        assertEquals(null to false, harness.why())
        harness.close()
    }

    @Test
    fun aCallInTheSilenceOfARepeatedItemSaysSo() = runTest {
        val harness = playing()
        harness.command { CoreCommand.SetLoop(LoopMode.One, it, LoopRounds(count = 3, pause = 2.seconds)) }
        harness.run(4.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(PauseReason.LoopRounds to true, harness.why())
        harness.core.pause(PauseReason.Interruption, resumes = true)
        harness.run(5.seconds)
        assertEquals(PauseReason.Interruption to true, harness.why())
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(2, harness.core.snapshots.value.loopRound)
        assertNull(harness.why().first)
        harness.run(4.seconds)
        harness.core.pause(PauseReason.HeadphonesUnplugged)
        harness.run(100.milliseconds)
        assertEquals(PauseReason.HeadphonesUnplugged to false, harness.why())
        harness.close()
    }

    @Test
    fun theSilenceBetweenTwoRoundsGoesOnAndThePauseAfterTheLastDoesNot() = runTest {
        val harness = playing()
        val rounds = LoopRounds(count = 2, pause = 2.seconds, pausesAfterLast = true)
        harness.command { CoreCommand.SetAbLoop(500.milliseconds, 1_500.milliseconds, it, rounds) }
        harness.run(1.seconds)
        assertEquals(PauseReason.LoopRounds to true, harness.why())
        harness.run(5.seconds)
        assertEquals(PauseReason.LoopRounds to false, harness.why())
        harness.close()
    }

    private suspend fun CoreHarness.command(make: (CompletableDeferred<Unit>) -> CoreCommand) {
        val reply = CompletableDeferred<Unit>()
        core.post(make(reply))
        reply.await()
    }
}
