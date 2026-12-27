@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A queue that waits for a play at the end of each item (#1757). */
class PauseAtItemEndTest {

    private val song = MediaScript(durationUs = 8_000_000, hasVideo = false)
    private val film = MediaScript(durationUs = 8_000_000)
    private val items = listOf(MediaItem("scripted://first"), MediaItem("scripted://second"), MediaItem("scripted://third"))

    private suspend fun TestScope.queue(script: MediaScript = song, config: PlayerConfig = PlayerConfig(), start: Int = 0): CoreHarness {
        val harness = CoreHarness(this, script = script, config = config)
        if (script.hasVideo) harness.attachRenderer()
        harness.core.openQueue(items, start)
        return harness
    }

    private suspend fun CoreHarness.pauseAtItemEnd(on: Boolean) {
        core.post(CoreCommand.SetPauseAtItemEnd(on, CompletableDeferred()))
        run(20.milliseconds)
    }

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(5.milliseconds)
            waited += 5.milliseconds
        }
        return true
    }

    private val CoreHarness.now get() = core.snapshots.value

    @Test
    fun theQueueWaitsForAPlayAtEachItemsEnd() = runTest {
        for (script in listOf(song, film)) {
            val harness = queue(script)
            harness.pauseAtItemEnd(true)
            assertTrue(harness.now.pauseAtItemEnd)
            harness.core.play()
            harness.run(20.seconds)
            assertEquals(PlaybackStatus.Ended, harness.now.status)
            assertEquals(0, harness.now.queueIndex)
            assertFalse(harness.now.playRequested)
            assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
            assertEquals(1, harness.now.preloadedIndex, "the next item is open")
            assertEquals(2, harness.backend.openCalls)
            val pictures = harness.renderer?.count

            // An hour later the next one starts at once, from what is open.
            harness.run(60.seconds)
            assertEquals(pictures, harness.renderer?.count)
            harness.core.play()
            assertTrue(harness.runUntil(200.milliseconds) { harness.now.status == PlaybackStatus.Playing }, "${harness.now.status}")
            assertEquals(1, harness.now.queueIndex)
            assertEquals(2, harness.backend.openCalls)
            harness.run(20.seconds)
            assertEquals(PlaybackStatus.Ended, harness.now.status)
            assertEquals(1, harness.now.queueIndex)
            assertEquals(emptyList(), harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.GaplessFallback>())
            harness.close()
            assertEquals(0, harness.ledger.liveCount, "nothing leaked")
        }
    }

    @Test
    fun aPlayAtTheEndOfTheQueueStartsTheLastItemAgain() = runTest {
        val harness = queue(start = 2)
        harness.pauseAtItemEnd(true)
        harness.core.play()
        harness.run(10.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        assertEquals(2, harness.now.queueIndex)
        assertTrue(harness.core.position() < 2.seconds)
        // With the whole queue on repeat, the first item follows the last one.
        harness.core.setLoop(LoopMode.All)
        harness.run(10.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(0, harness.now.queueIndex)
        harness.close()
    }

    @Test
    fun aChangeInTheLastSecondsCounts() = runTest {
        for (left in listOf(3_000, 1_000, 100, 20)) {
            val on = queue()
            on.core.play()
            assertTrue(on.runUntil(9.seconds) { on.core.position() >= 8.seconds - left.milliseconds })
            on.pauseAtItemEnd(true)
            on.run(5.seconds)
            assertEquals(PlaybackStatus.Ended, on.now.status, "on with $left ms left")
            assertEquals(0, on.now.queueIndex, "on with $left ms left")
            on.core.play()
            on.run(1.seconds)
            assertEquals(1, on.now.queueIndex)
            assertEquals(PlaybackStatus.Playing, on.now.status)
            on.close()
            assertEquals(0, on.ledger.liveCount)

            val off = queue()
            off.pauseAtItemEnd(true)
            off.core.play()
            assertTrue(off.runUntil(9.seconds) { off.core.position() >= 8.seconds - left.milliseconds })
            off.pauseAtItemEnd(false)
            off.run(3.seconds + left.milliseconds)
            assertEquals(1, off.now.queueIndex, "off with $left ms left")
            assertEquals(PlaybackStatus.Playing, off.now.status, "off with $left ms left")
            off.close()
            assertEquals(0, off.ledger.liveCount)
        }
    }

    @Test
    fun aCrossfadeDoesNotStartTheNextSong() = runTest {
        val harness = queue(config = PlayerConfig(queue = QueueConfig(crossfade = 3.seconds)))
        harness.pauseAtItemEnd(true)
        harness.core.play()
        harness.run(12.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        assertEquals(0, harness.now.queueIndex)
        assertTrue(harness.core.position() >= 8.seconds, "the song played to its end: ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun aRepeatedItemAndAnABLoopGoOn() = runTest {
        for (loops in listOf(true, false)) {
            val harness = queue()
            harness.pauseAtItemEnd(true)
            if (loops) harness.core.setLoop(LoopMode.One) else harness.core.post(CoreCommand.SetAbLoop(1.seconds, null, CompletableDeferred()))
            harness.core.play()
            harness.run(20.seconds)
            assertEquals(PlaybackStatus.Playing, harness.now.status)
            assertEquals(0, harness.now.queueIndex)
            harness.close()
        }
    }

    @Test
    fun aSeekBackAndANextLeaveTheEnd() = runTest {
        val harness = queue()
        harness.pauseAtItemEnd(true)
        harness.core.play()
        harness.run(10.seconds)
        harness.core.seek(Pts(5_000_000), SeekMode.Precise)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(0, harness.now.queueIndex, "a play after a seek back goes on in the item")
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.core.queueNext()
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(1, harness.now.queueIndex)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.close()
    }

    @Test
    fun aQueueThatLostItsNextItemStartsTheSameOneAgain() = runTest {
        val harness = queue()
        harness.pauseAtItemEnd(true)
        harness.core.play()
        harness.run(10.seconds)
        harness.core.removeFromQueue(2)
        harness.core.removeFromQueue(1)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(0, harness.now.queueIndex)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.close()
    }

    @Test
    fun partsOfOneFileStopToo() = runTest {
        val harness = CoreHarness(this, script = song)
        harness.core.openQueue(
            listOf(MediaItem("scripted://album", clip = MediaClip(Duration.ZERO, 3.seconds)), MediaItem("scripted://album", clip = MediaClip(3.seconds, 6.seconds))),
            0,
        )
        harness.pauseAtItemEnd(true)
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        assertEquals(0, harness.now.queueIndex)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(1, harness.now.queueIndex)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.close()
    }

    @Test
    fun anItemThatOpensSlowlyGoesOnOpeningWhileTheQueueWaits() = runTest {
        val harness = CoreHarness(this, script = song)
        harness.core.openQueue(items, 0)
        harness.pauseAtItemEnd(true)
        harness.backend.openDelay = 14.seconds
        harness.core.play()
        harness.run(30.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        assertEquals(1, harness.now.preloadedIndex)
        assertEquals(emptyList(), harness.core.warningHistory())
        harness.core.play()
        assertTrue(harness.runUntil(200.milliseconds) { harness.now.status == PlaybackStatus.Playing }, "${harness.now.status}")
        assertEquals(2, harness.backend.openCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aQueueThatChangesWhileItWaitsOpensItsNewNextItem() = runTest {
        for (off in listOf(true, false)) {
            val harness = queue()
            harness.pauseAtItemEnd(true)
            harness.core.play()
            harness.run(10.seconds)
            harness.core.removeFromQueue(1)
            harness.run(1.seconds)
            if (off) harness.pauseAtItemEnd(false)
            harness.run(1.seconds)
            assertEquals(1, harness.now.preloadedIndex)
            assertEquals(emptyList(), harness.core.warningHistory())
            harness.core.play()
            harness.run(1.seconds)
            assertEquals("scripted://third", harness.now.media?.uri)
            assertEquals(PlaybackStatus.Playing, harness.now.status)
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun aSleepTimerForTheEndOfTheItemKeepsTheWait() = runTest {
        val harness = queue()
        harness.pauseAtItemEnd(true)
        KitePlayer(harness.core).setSleepTimer(SleepTimer.EndOfItem)
        harness.core.play()
        harness.run(10.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(1, harness.now.queueIndex)
        harness.close()
    }

    @Test
    fun aPlayerRestoredAtTheWaitGoesOnWithOnePlay() = runTest {
        val first = queue()
        first.pauseAtItemEnd(true)
        first.core.play()
        first.run(10.seconds)
        val saved = KitePlayer(first.core).memento()
        first.close()
        val second = CoreHarness(this, script = song)
        KitePlayer(second.core).restore(saved)
        second.run(1.seconds)
        assertEquals(0, second.now.queueIndex)
        second.core.play()
        second.run(1.seconds)
        assertEquals(1, second.now.queueIndex)
        assertEquals(PlaybackStatus.Playing, second.now.status)
        second.close()
    }
}
