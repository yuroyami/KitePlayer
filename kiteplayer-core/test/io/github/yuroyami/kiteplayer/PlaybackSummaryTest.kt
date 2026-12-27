package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the player says of how the playback of an item went (#1539). */
class PlaybackSummaryTest {

    private fun CoreHarness.finished(): List<PlaybackSummary> = events.filterIsInstance<PlayerEvent.ItemFinished>().map { it.summary }

    private fun assertNear(expected: Duration, actual: Duration, what: String) =
        assertTrue((actual - expected).absoluteValue <= 150.milliseconds, "$what: $actual, expected about $expected")

    private fun PlaybackSummary.whole(): Duration = starting + playing + paused + loading + seeking + adBreaks

    private suspend fun TestScope.film(durationUs: Long = 10_000_000, readDelayUs: Long = 0): CoreHarness =
        CoreHarness(this, script = MediaScript(durationUs = durationUs, readDelayUs = readDelayUs)).also { it.attachRenderer() }

    @Test
    fun aFilmPlayedWithAPauseAndAJumpAddsUp() = runTest {
        val harness = film()
        assertNull(harness.core.playbackSummary())
        harness.core.open(MediaItem("https://user:secret@cdn.test/film.mkv?token=1", id = "film-7"))
        harness.core.play()
        harness.run(2.seconds)
        harness.core.pause()
        harness.run(3.seconds)
        harness.core.play()
        harness.run(1.seconds)
        KitePlayer(harness.core).seek(8.seconds, SeekMode.Precise)
        assertNull(assertNotNull(harness.core.playbackSummary()).end)
        harness.run(4.seconds)
        val summary = harness.finished().single()
        assertEquals("film-7", summary.itemId)
        assertEquals(SummaryEnd.Ended, summary.end)
        assertNear(3.seconds, summary.paused, "paused")
        assertNear(5.seconds, summary.playing, "playing")
        assertEquals(1, summary.seeks)
        assertEquals(0, summary.stops)
        assertEquals(ZERO, summary.loading)
        assertNotNull(summary.timeToFirstPicture)
        assertEquals(false, summary.openedAhead)
        assertEquals(summary.playing, summary.qualities.single().playing)
        assertTrue("secret" !in summary.toJson() && "cdn.test" !in summary.toJson(), summary.toJson())
        assertNull(harness.core.playbackSummary())
        harness.close()
    }

    @Test
    fun everyMomentCountsOnce() = runTest {
        val harness = film(durationUs = 60_000_000)
        val began = testScheduler.currentTime
        harness.core.open(MediaItem("film.mkv"))
        harness.core.play()
        harness.run(3.seconds)
        KitePlayer(harness.core).seek(30.seconds, SeekMode.Precise)
        harness.run(2.seconds)
        harness.core.pause()
        harness.run(1.seconds)
        val took = (testScheduler.currentTime - began).milliseconds
        val now = assertNotNull(harness.core.playbackSummary())
        assertTrue((now.whole() - took).absoluteValue <= 20.milliseconds, "${now.whole()} of $took: $now")
        harness.core.stop()
        val last = harness.finished().single()
        assertEquals(SummaryEnd.Stopped, last.end)
        assertEquals(1, last.seeks)
        harness.close()
    }

    @Test
    fun aStopToLoadIsCountedWithItsLength() = runTest {
        // 50 ms of reading for every 40 ms of media.
        val harness = film(durationUs = 4_000_000, readDelayUs = 50_000)
        harness.core.open(MediaItem("film.mkv"))
        harness.core.play()
        harness.run(25.seconds)
        val summary = harness.finished().single()
        assertTrue(summary.stops > 0, summary.toString())
        assertEquals(harness.core.stats.value.rebuffers, summary.stops.toLong())
        assertTrue(summary.loading > 100.milliseconds, summary.toString())
        assertNear(4.seconds, summary.playing, "playing")
        harness.close()
    }

    @Test
    fun eachItemOfAQueueAndEachTurnOfARepeatHasItsOwn() = runTest {
        val harness = film(durationUs = 3_000_000)
        harness.core.openQueue(listOf(MediaItem("a.mkv", id = "a"), MediaItem("b.mkv", id = "b")), 0)
        harness.core.play()
        harness.run(8.seconds)
        assertEquals(listOf("a" to 0, "b" to 1), harness.finished().map { it.itemId to it.queueIndex })
        assertEquals(listOf(false, true), harness.finished().map { it.openedAhead })
        for (summary in harness.finished()) assertNear(3.seconds, summary.playing, "${summary.itemId}")
        harness.core.stop()
        harness.core.setLoop(LoopMode.One)
        harness.core.open(MediaItem("c.mkv", id = "c"))
        harness.core.play()
        harness.run(7.seconds)
        val turns = harness.finished().filter { it.itemId == "c" }
        assertEquals(2, turns.size)
        for (turn in turns) {
            assertEquals(SummaryEnd.Ended, turn.end)
            assertEquals(0, turn.seeks)
            assertNear(3.seconds, turn.playing, "a turn")
        }
        harness.close()
    }

    @Test
    fun anItemThatIsReplacedOrNeverShownSaysSo() = runTest {
        val harness = film(durationUs = 6_000_000)
        harness.core.openQueue(listOf(MediaItem("a.mkv", id = "a"), MediaItem("b.mkv", id = "b"), MediaItem("c.mkv", id = "c")), 0)
        harness.core.play()
        harness.run(5.seconds)
        KitePlayer(harness.core).removeFromQueue(1)
        KitePlayer(harness.core).next()
        harness.run(1.seconds)
        assertEquals(
            setOf("b" to SummaryEnd.NeverShown, "a" to SummaryEnd.Replaced),
            harness.finished().map { it.itemId to it.end }.toSet(),
        )
        assertEquals("c", harness.core.playbackSummary()?.itemId)
        harness.close()
        assertEquals("c" to SummaryEnd.Stopped, harness.finished().last().let { it.itemId to it.end })
    }

    @Test
    fun theJsonOfASummaryIsPlain() {
        val summary = PlaybackSummary(
            itemId = "a \"b\"\n", queueIndex = 2, end = SummaryEnd.Failed, error = "SourceUnavailable", errorReason = SourceFailureReason.NotFound,
            timeToFirstPicture = 420.milliseconds, playing = 9.seconds, stops = 1,
            qualities = listOf(QualityTime(1920, 1080, 5_000_000, 9.seconds), QualityTime(null, null, null, 1.seconds)),
        )
        assertEquals(
            "{\"itemId\":\"a \\\"b\\\"\\u000a\",\"queueIndex\":2,\"end\":\"Failed\",\"error\":\"SourceUnavailable\",\"errorReason\":\"NotFound\"," +
                "\"openedAhead\":false,\"timeToFirstPictureMillis\":420,\"startingMillis\":0,\"playingMillis\":9000,\"pausedMillis\":0," +
                "\"loadingMillis\":0,\"stops\":1,\"seekingMillis\":0,\"seeks\":0,\"adBreaksMillis\":0,\"qualities\":[" +
                "{\"width\":1920,\"height\":1080,\"bitrate\":5000000,\"playingMillis\":9000},{\"playingMillis\":1000}]," +
                "\"droppedPictures\":0,\"bytes\":0}",
            summary.toJson(),
        )
    }
}
