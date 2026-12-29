@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The list of where each film was stopped, and the open that goes on there (#1683). */
class WatchHistoryTest {
    private class Memory(var text: String? = null) : WatchHistoryStore {
        var fails = false
        override suspend fun read(): String? = text
        override suspend fun write(text: String) {
            check(!fails) { "the disk is full" }
            this.text = text
        }
    }

    private val film = MediaItem("test://film?token=1")
    private val all = WatchHistoryRules(minimumLength = Duration.ZERO)

    private fun TestScope.player(history: WatchHistory?, length: Duration = 60.seconds) =
        CoreHarness(this, config = PlayerConfig(watchHistory = history), script = MediaScript(durationUs = length.inWholeMicroseconds))

    private fun near(wanted: Duration, got: Duration?) =
        assertTrue(got != null && (got - wanted).absoluteValue <= 1.seconds, "expected about $wanted, got $got")

    @Test
    fun aFilmOpensWhereItWasStopped() = runTest {
        val history = WatchHistory(rules = all)
        val first = player(history)
        first.core.openQueue(listOf(film), 0)
        first.core.play()
        first.run(20.seconds)
        first.core.stop()
        near(20.seconds, history.entryOf(film)?.position)
        first.close()

        // Another token of the same address is the same film.
        val second = player(history)
        second.core.openQueue(listOf(MediaItem("test://film?token=2")), 0)
        near(20.seconds, second.core.position())
        assertEquals(1, history.entries.value.size)
        second.close()
    }

    /** A time limit of the app's own is a cancellation to the coroutine that writes. */
    @Test
    fun aStoreThatRunsOutOfTimeIsAskedAgain() = runTest {
        var late = true
        var text = ""
        val store = object : WatchHistoryStore {
            override suspend fun read(): String? = null
            override suspend fun write(text: String) {
                if (late) kotlinx.coroutines.withTimeout(1.milliseconds) { kotlinx.coroutines.awaitCancellation() }
                saved(text)
            }
            private fun saved(value: String) { text = value }
        }
        val history = WatchHistory.load(store)
        history.put(WatchEntry("a", 1.seconds, 60.seconds, 1L))
        withContext(Dispatchers.Default) { kotlinx.coroutines.withTimeout(5.seconds) { history.flush() } }
        late = false
        history.put(WatchEntry("b", 1.seconds, 60.seconds, 2L))
        withContext(Dispatchers.Default) { kotlinx.coroutines.withTimeout(5.seconds) { history.flush() } }
        assertTrue("b" in text, text)
    }

    @Test
    fun aKilledAppLosesFiveSecondsAtMost() = runTest {
        val history = WatchHistory(rules = all)
        val harness = player(history)
        harness.core.openQueue(listOf(film), 0)
        harness.core.play()
        repeat(6) {
            harness.run(3.seconds)
            val at = harness.core.position()
            if (at < 16.seconds) return@repeat
            assertTrue(at - history.entryOf(film)!!.position <= 6.seconds, "at $at the list has ${history.entryOf(film)}")
        }
        harness.core.pause()
        harness.run(1.seconds)
        near(harness.core.position(), history.entryOf(film)?.position)
        harness.close()
    }

    @Test
    fun aFilmSeenToItsEndStartsFromTheBeginning() = runTest {
        val history = WatchHistory(rules = all)
        val harness = player(history, 30.seconds)
        harness.core.openQueue(listOf(film), 0)
        harness.core.play()
        harness.run(40.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(true to 30.seconds, history.entryOf(film)?.let { it.isSeen to it.position })
        harness.core.openQueue(listOf(film), 0)
        near(Duration.ZERO, harness.core.position())
        harness.close()
    }

    @Test
    fun aStartOfTheItemAndTheRuleOfTheAppGoFirst() = runTest {
        val entry = WatchEntry(WatchHistory.keyOf(film), 40.seconds, 60.seconds, 5L)
        val harness = player(WatchHistory(listOf(entry), all))
        harness.core.openQueue(listOf(film.copy(startPosition = 5.seconds)), 0)
        near(5.seconds, harness.core.position())
        harness.close()

        val asks = WatchHistory(listOf(entry), all.copy(resumes = false))
        val other = player(asks)
        other.core.openQueue(listOf(film), 0)
        near(Duration.ZERO, other.core.position())
        other.core.play()
        other.run(4.seconds)
        // Still the old place while the app asks.
        assertEquals(entry, asks.entryOf(film))
        other.close()
    }

    @Test
    fun aShortItemIsNotNotedAndARepeatStartsAtTheBeginning() = runTest {
        val history = WatchHistory()
        val short = player(history)
        short.core.openQueue(listOf(film), 0)
        short.core.play()
        short.run(20.seconds)
        short.close()
        assertEquals(emptyList(), history.entries.value)

        val again = player(WatchHistory(rules = all.copy(seenAt = 1.0)), 20.seconds)
        again.core.openQueue(listOf(film), 0)
        again.core.setLoop(LoopMode.One)
        again.core.play()
        again.run(23.seconds)
        near(3.seconds, again.core.position())
        again.close()
    }

    @Test
    fun theNextItemOfAQueueOpensAtItsPlaceToo() = runTest {
        val next = MediaItem("test://next")
        val harness = player(WatchHistory(listOf(WatchEntry(WatchHistory.keyOf(next), 30.seconds, 60.seconds, 5L)), all))
        harness.core.openQueue(listOf(film, next), 0)
        harness.core.seek(Pts(55_000_000), SeekMode.Precise)
        harness.core.play()
        harness.run(8.seconds)
        assertEquals(1, harness.core.snapshots.value.queueIndex)
        assertTrue(harness.core.position() in 30.seconds..36.seconds, "at ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun theTextHoldsEveryField() = runTest {
        val entries = listOf(
            WatchEntry("a\tb\\n=\nc", 1.minutes, 2.minutes, 9L, true, KeptTracks(KeptTrack("de", isCommentary = true), KeptTrack(null, isForced = true)), 1.5, "Title = \r\t1"),
            WatchEntry("off", 1.seconds, 2.minutes, 8L, tracks = KeptTracks(subtitlesOff = true)),
            WatchEntry("plain", Duration.ZERO, 2.minutes, 7L),
        )
        val store = Memory()
        withContext(Dispatchers.Default) {
            val history = WatchHistory.load(store)
            entries.forEach(history::put)
            history.flush()
            assertEquals(entries, WatchHistory.load(store).entries.value)
            // A line that no version wrote is left out, and so is one that was cut in the middle.
            store.text = store.text + "rubbish\nkey=x\tat=5"
            assertEquals(entries, WatchHistory.load(store).entries.value)
            store.fails = true
            history.clear()
            history.flush()
            store.fails = false
            history.put(entries[2])
            history.flush()
            assertEquals(listOf(entries[2]), WatchHistory.load(store).entries.value)
        }
    }

    @Test
    fun theListIsInOrderAndHasALimit() {
        val history = WatchHistory(rules = WatchHistoryRules(maximumEntries = 2))
        for (at in listOf(3L, 1L, 2L)) history.put(WatchEntry("$at", 1.seconds, 9.seconds, at))
        assertEquals(listOf("3", "2"), history.entries.value.map { it.key })
        history.put(WatchEntry("2", 4.seconds, 9.seconds, 5L))
        assertEquals(listOf("2", "3"), history.entries.value.map { it.key })
        history.remove("2")
        assertEquals(listOf("3"), history.entries.value.map { it.key })
    }

    @Test
    fun theKeyHoldsNoSecret() {
        assertEquals("https://host/a.mp4", WatchHistory.keyOf(MediaItem("https://me:word@host/a.mp4?token=1#t=5")))
        val both = MediaItem.ofParts(listOf(MediaPart("https://host/a.mp4?t=1"), MediaPart("https://host/b.mp4", MediaClip(2.seconds, 9.seconds))))
        assertEquals("https://host/a.mp4+https://host/b.mp4@2000", WatchHistory.keyOf(both))
        assertEquals("film-7", WatchHistory.keyOf(MediaItem("https://host/a.mp4", id = "film-7")))
        assertFalse("secret" in WatchEntry("secret", 1.seconds, 2.seconds, 1L, title = "secret").toString())
        assertNull(WatchHistory().entryOf(film))
    }
}
