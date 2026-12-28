@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The question whether somebody still watches, and the pause when nobody answers (#1790). */
class ViewerCheckTest {
    private val now get() = harness.core.snapshots.value
    private lateinit var harness: CoreHarness

    private suspend fun TestScope.plays(check: ViewerCheck?, items: Int = 1, length: Duration = 60.seconds) {
        harness = CoreHarness(this, config = PlayerConfig(viewerCheck = check), script = MediaScript(durationUs = length.inWholeMicroseconds))
        harness.core.openQueue(List(items) { MediaItem("test://$it") }, 0)
        harness.core.play()
    }

    @Test
    fun nobodyAnswersAndThePlayerPauses() = runTest {
        plays(ViewerCheck(after = 5.seconds, wait = 3.seconds))
        harness.run(4500.milliseconds)
        assertFalse(now.asksViewer)
        harness.run(1.seconds)
        assertTrue(now.asksViewer && now.status == PlaybackStatus.Playing)
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Paused to PauseReason.NoViewer, now.status to now.pauseReason)
        assertFalse(now.asksViewer)
        // A play starts a new count.
        harness.core.play()
        harness.run(4500.milliseconds)
        assertEquals(PlaybackStatus.Playing to false, now.status to now.asksViewer)
        harness.run(1.seconds)
        assertTrue(now.asksViewer)
        harness.close()
    }

    @Test
    fun anAnswerInTimeStartsTheCountAgain() = runTest {
        plays(ViewerCheck(after = 5.seconds, wait = 3.seconds))
        val player = KitePlayer(harness.core)
        harness.run(6.seconds)
        assertTrue(now.asksViewer)
        player.reportViewerAct()
        harness.run(4500.milliseconds)
        assertEquals(PlaybackStatus.Playing to false, now.status to now.asksViewer)
        harness.run(1.seconds)
        assertTrue(now.asksViewer)
        harness.close()
    }

    @Test
    fun pressesCountAndTheCommandsOfTheAppDoNot() = runTest {
        plays(ViewerCheck(after = 5.seconds, wait = 30.seconds))
        val player = KitePlayer(harness.core)
        harness.run(3.seconds)
        ViewerPresses(player).setSpeed(1.0)
        harness.run(3.seconds)
        assertFalse(now.asksViewer, "a press of the viewer counts")
        player.setVolume(0.5f)
        player.pause()
        harness.run(20.seconds)
        player.play()
        harness.run(1.seconds)
        assertFalse(now.asksViewer, "a paused player does not count")
        harness.run(1500.milliseconds)
        assertTrue(now.asksViewer)
        player.pause(PauseReason.Remote)
        harness.run(100.milliseconds)
        assertFalse(now.asksViewer, "a pause on the lock screen is an answer")
        harness.close()
    }

    @Test
    fun itemsInARowCount() = runTest {
        plays(ViewerCheck(items = 2, wait = 1.seconds), items = 5, length = 3.seconds)
        harness.run(5.seconds)
        assertEquals(1 to false, now.queueIndex to now.asksViewer)
        harness.run(1500.milliseconds)
        assertEquals(2 to true, now.queueIndex to now.asksViewer)
        harness.run(1500.milliseconds)
        assertEquals(2 to PauseReason.NoViewer, now.queueIndex to now.pauseReason)
        harness.close()
    }

    @Test
    fun thePauseCanWaitForTheEndOfTheItem() = runTest {
        plays(ViewerCheck(after = 1.seconds, wait = 1.seconds, atItemEnd = true), items = 3, length = 5.seconds)
        harness.run(4.seconds)
        assertEquals(PlaybackStatus.Playing to true, now.status to now.asksViewer)
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, now.status)
        assertEquals(0 to PauseReason.NoViewer, now.queueIndex to now.pauseReason)
        assertFalse(now.asksViewer)
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(1 to PlaybackStatus.Playing, now.queueIndex to now.status)
        // An answer after the wait still keeps the queue going.
        harness.run(3500.milliseconds)
        assertTrue(now.asksViewer)
        harness.core.viewerActed()
        harness.run(1500.milliseconds)
        assertEquals(2 to PlaybackStatus.Playing, now.queueIndex to now.status)
        harness.close()
    }

    @Test
    fun theFirstOfTheTwoTimersWins() = runTest {
        plays(ViewerCheck(after = 4.seconds, wait = Duration.ZERO))
        val reply = CompletableDeferred<Unit>()
        harness.core.post(CoreCommand.SetSleepTimer(SleepTimer.After(2.seconds), Duration.ZERO, reply))
        harness.run(3.seconds)
        assertEquals(PauseReason.SleepTimer, now.pauseReason)
        harness.core.play()
        harness.run(2500.milliseconds)
        assertEquals(PauseReason.NoViewer, now.pauseReason, "with no wait there is no question")
        harness.close()
    }

    @Test
    fun itIsOffUntilAnAppAsksForIt() = runTest {
        plays(null)
        harness.run(5.seconds)
        harness.core.reconfigure { viewerCheck = ViewerCheck(after = 2.seconds) }
        harness.run(1.seconds)
        assertFalse(now.asksViewer, "the time before the check does not count")
        harness.run(1500.milliseconds)
        assertTrue(now.asksViewer)
        harness.core.reconfigure { viewerCheck = null }
        harness.run(100.milliseconds)
        assertFalse(now.asksViewer)
        harness.close()
    }

    @Test
    fun aCheckNeedsALimit() {
        assertFailsWith<IllegalArgumentException> { ViewerCheck() }
        assertFailsWith<IllegalArgumentException> { ViewerCheck(after = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ViewerCheck(items = 0) }
        assertFailsWith<IllegalArgumentException> { ViewerCheck(items = 1, wait = Duration.INFINITE) }
    }
}
