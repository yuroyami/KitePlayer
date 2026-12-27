package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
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

    private suspend fun CoreHarness.runUntil(limit: Duration, done: () -> Boolean): Boolean {
        repeat((limit.inWholeMilliseconds / 10).toInt()) {
            if (done()) return true
            run(10.milliseconds)
        }
        return done()
    }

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
        assertEquals(listOf<SummaryEnd?>(SummaryEnd.Ended, SummaryEnd.Ended), harness.finished().map { it.end })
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

    private class CountingIo(private val total: Long) : MediaIo {
        private var position = 0L
        override val size: Long get() = total
        override val seekable: Boolean get() = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= total) return -1
            val count = minOf(length.toLong(), total - position).toInt()
            position += count
            return count
        }
        override suspend fun seek(position: Long) { this.position = position }
        override fun close() = Unit
    }

    private fun reading(name: String, megabytes: Int = 4) = MediaItem("scripted://$name", id = name, io = { CountingIo(megabytes.toLong() shl 20) })

    private suspend fun TestScope.filmWithAds(ads: List<String>, sampleRate: Int, config: PlayerConfig = PlayerConfig(), filmUs: Long = 8_000_000): CoreHarness {
        val harness = CoreHarness(this, script = MediaScript(durationUs = filmUs), config = config)
        harness.backend.scriptFor = { item -> if (item.uri.startsWith("scripted://ad")) MediaScript(durationUs = 3_000_000, sampleRate = sampleRate) else null }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", id = "film", interstitials = listOf(Interstitial(2.seconds, ads.map { MediaItem(it) }))))
        harness.core.play()
        return harness
    }

    @Test
    fun anAdThatBreaksHalfwayDoesNotEndTheFilm() = runTest {
        val config = PlayerConfig(
            network = NetworkConfig(autoResolve = false, recovery = null),
            buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds),
        )
        val harness = filmWithAds(listOf("scripted://ad"), 48_000, config)
        harness.run(3.seconds)
        assertNotNull(harness.core.interstitial.value)
        harness.backend.sessions.last().scriptedSource.readFailure = IllegalStateException("gone")
        harness.run(20.seconds)
        val summary = harness.finished().single()
        assertEquals(SummaryEnd.Ended, summary.end)
        assertNull(summary.error)
        harness.close()
    }

    @Test
    fun theOpensOfABreakAreTheBreaks() = runTest {
        val harness = filmWithAds(listOf("scripted://ad", "scripted://ad2"), 44_100, PlayerConfig(queue = QueueConfig(gapless = false)))
        harness.run(1.seconds)
        harness.backend.openDelay = 700.milliseconds
        harness.run(25.seconds)
        val summary = harness.finished().single()
        assertEquals(0, summary.stops, summary.toString())
        assertEquals(ZERO, summary.loading)
        assertNear(8.1.seconds, summary.adBreaks, "the break")
        assertNear(8.seconds, summary.playing, "playing")
        harness.close()
    }

    @Test
    fun aSeekOutOfAnAdCountsForTheFilm() = runTest {
        val harness = filmWithAds(listOf("scripted://ad"), 48_000)
        harness.run(3.seconds)
        assertNotNull(harness.core.interstitial.value)
        KitePlayer(harness.core).seek(5.seconds, SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(1, harness.core.playbackSummary()?.seeks)
        harness.close()
    }

    @Test
    fun aNetworkLostDuringAnAdIsAWait() = runTest {
        val config = PlayerConfig(
            interstitialWait = 5.seconds, network = NetworkConfig(autoResolve = false, recovery = NetworkRecovery(60.seconds, null)),
            buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds),
        )
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false), config = config)
        var hangs = false
        harness.backend.scriptFor = { item ->
            if ("ad" !in item.uri) null else MediaScript(durationUs = 60_000_000, hasVideo = false, readDelayAt = { if (hangs) 12_000L else 0L })
        }
        harness.core.open(MediaItem("https://cdn.test/film", interstitials = listOf(Interstitial(3.seconds, listOf(MediaItem("https://cdn.test/ad"))))))
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        hangs = true
        harness.backend.openFailureFor = { IllegalStateException("no route to host") }
        assertTrue(harness.runUntil(30.seconds) { harness.core.snapshots.value.reconnecting }, "it waits for the network")
        val before = checkNotNull(harness.core.playbackSummary())
        harness.run(10.seconds)
        val after = checkNotNull(harness.core.playbackSummary())
        assertNear(before.adBreaks, after.adBreaks, "the break")
        assertNear(before.loading + 10.seconds, after.loading, "the wait")
        assertEquals(1, after.stops)
        harness.close()
    }

    @Test
    fun aSeekOverAnAdThatStopsItIsOneSeek() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.backend.scriptFor = { item -> if (item.uri.startsWith("scripted://ad")) MediaScript(durationUs = 3_000_000) else null }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", interstitials = listOf(Interstitial(5.seconds, listOf(MediaItem("scripted://ad")), skippable = false))))
        harness.core.play()
        harness.run(1.seconds)
        KitePlayer(harness.core).seek(10.seconds, SeekMode.Precise)
        harness.run(6.seconds)
        assertNull(harness.core.interstitial.value)
        assertTrue(harness.core.position() > 10.seconds)
        assertEquals(1, harness.core.playbackSummary()?.seeks)
        harness.close()
    }

    @Test
    fun theWaitForAnotherQualityIsAWait() = runTest {
        val variants = listOf(
            StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 1, bitrate = 800_000, width = 640, height = 360),
        )
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, variants = variants))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(5.seconds)
        harness.backend.openDelay = 4.seconds
        harness.core.selectVariant(1)
        harness.run(2.seconds)
        val now = assertNotNull(harness.core.playbackSummary())
        assertNear(4.seconds, now.loading, "loading")
        assertEquals(1, now.stops)
        assertNear(7.seconds, now.playing, "playing")
        assertEquals(listOf<Int?>(1080, 360), now.qualities.map { it.height })
        assertNear(5.seconds, now.qualities[0].playing, "the first quality")
        harness.close()
    }

    /** A lane that a test holds back until [release]. */
    private class HeldLane(private val next: CoroutineDispatcher) : CoroutineDispatcher() {
        private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        private var open = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) next.dispatch(context, block) else held += context to block
        }

        fun release() {
            open = true
            while (held.isNotEmpty()) held.removeFirst().let { (context, block) -> next.dispatch(context, block) }
        }
    }

    @Test
    fun aSlowCloseIsNoPlayback() = runTest {
        val lane = HeldLane(StandardTestDispatcher(testScheduler))
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), releaseDispatcher = lane, closeDeadline = 8.seconds)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val _ = runCatching { harness.core.closeAndAwait() }
        lane.release()
        harness.run(1.seconds)
        harness.stopDevice()
        val summary = harness.finished().single()
        assertEquals(SummaryEnd.Stopped, summary.end)
        assertNull(summary.error)
        assertNear(3.seconds, summary.playing, "playing")
    }

    @Test
    fun aCloseTellsTheItemThatWasOpenedAhead() = runTest {
        val harness = film(durationUs = 6_000_000)
        harness.core.openQueue(listOf(reading("a"), reading("b")), 0)
        harness.core.play()
        harness.run(5.seconds)
        harness.close()
        assertEquals(setOf("a" to SummaryEnd.Stopped, "b" to SummaryEnd.NeverShown), harness.finished().map { it.itemId to it.end }.toSet())
        assertEquals(2, harness.finished().size)
        assertTrue(harness.finished().all { it.bytes > 500_000 }, harness.finished().map { it.bytes }.toString())
        assertEquals(harness.finished().single { it.itemId == "a" }.bytes, harness.core.stats.value.ioBytesTotal)
    }

    @Test
    fun eachTurnOfARepeatHasTheBytesItRead() = runTest {
        val harness = film(durationUs = 3_000_000)
        harness.core.setLoop(LoopMode.One)
        harness.core.open(reading("a"))
        harness.core.play()
        harness.run(10.seconds)
        val turns = harness.finished()
        assertEquals(3, turns.size)
        assertTrue(turns.all { it.bytes > 500_000 }, turns.map { it.bytes }.toString())
        harness.close()
    }

    @Test
    fun theBytesOfNowMoveWhileItPlays() = runTest {
        val harness = film(durationUs = 200_000_000)
        harness.core.open(reading("a", megabytes = 256))
        harness.core.play()
        harness.run(60.seconds)
        assertEquals(harness.core.stats.value.ioBytesTotal, harness.core.playbackSummary()?.bytes)
        harness.close()
    }

    @Test
    fun anItemThatIsSkippedBecauseItFailedSaysWhy() = runTest {
        for (asked in listOf(false, true)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000), config = PlayerConfig(queue = QueueConfig(onItemFailure = QueueItemFailure.Skip)))
            harness.attachRenderer()
            harness.backend.openFailureFor = { if (it.uri.endsWith("b")) IllegalStateException("no such file") else null }
            harness.core.openQueue(listOf("a", "b", "c").map { MediaItem("scripted://$it", id = it) }, 0)
            harness.core.play()
            harness.run(1.seconds)
            if (asked) KitePlayer(harness.core).next()
            harness.run(7.seconds)
            val summaries = harness.finished()
            assertEquals(
                listOf("a" to if (asked) SummaryEnd.Replaced else SummaryEnd.Ended, "b" to SummaryEnd.Failed, "c" to SummaryEnd.Ended),
                summaries.filter { it.end != SummaryEnd.NeverShown }.map { it.itemId to it.end },
            )
            assertNotNull(summaries.single { it.end == SummaryEnd.Failed }.error)
            harness.close()
        }
    }

    @Test
    fun theWaitAfterASeekWhilePausedIsTheSeeks() = runTest {
        val harness = film(durationUs = 60_000_000, readDelayUs = 15_000)
        harness.core.open(MediaItem("film.mkv"))
        harness.core.play()
        harness.run(5.seconds)
        harness.core.pause()
        KitePlayer(harness.core).seek(40.seconds, SeekMode.Precise)
        harness.run(100.milliseconds)
        harness.core.play()
        harness.run(5.seconds)
        val now = assertNotNull(harness.core.playbackSummary())
        assertEquals(0, now.stops, now.toString())
        assertTrue(now.seeking > 300.milliseconds, now.toString())
        assertEquals(1, now.seeks)
        harness.close()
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
