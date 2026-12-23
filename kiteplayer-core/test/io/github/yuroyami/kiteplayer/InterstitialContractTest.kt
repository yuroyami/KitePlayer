@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * The parts of the HLS interstitial contract past one asset at its start (#1010): an asset list, a
 * playout limit, a seek that may not jump over one, a pre-roll and a post-roll, a seek that lands
 * too near one for the handoff, and an asset whose sound the handoff cannot take. See
 * `docs/interstitials.md`.
 */
class InterstitialContractTest {

    private val ad = MediaScript(durationUs = 2_000_000, hasVideo = false)
    private val ad2 = MediaScript(durationUs = 1_500_000, hasVideo = false)

    private fun range(vararg attributes: Pair<String, String>) = HlsDateRange(
        3.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_003_000L, null, null, false,
        mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, *attributes),
    )

    private fun harness(scope: TestScope, range: HlsDateRange, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val main = MediaScript(durationUs = 8_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range)))
        val harness = CoreHarness(scope, script = main, config = config)
        harness.backend.scriptFor = { item ->
            when (item.uri) {
                "scripted://ad" -> ad
                "scripted://ad2" -> ad2
                "scripted://ad44" -> MediaScript(durationUs = 2_000_000, hasVideo = false, sampleRate = 44_100)
                else -> null
            }
        }
        return harness
    }

    private fun TestScope.watch(harness: CoreHarness): MutableList<PlayerEvent> {
        val seen = mutableListOf<PlayerEvent>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                if (event is PlayerEvent.InterstitialStarted || event is PlayerEvent.InterstitialEnded ||
                    event is PlayerEvent.Ended || event is PlayerEvent.TimedEventReached
                ) {
                    seen += event
                }
            }
        }
        return seen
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

    private fun List<PlayerEvent>.started() = filterIsInstance<PlayerEvent.InterstitialStarted>()
    private fun List<PlayerEvent>.ended() = filterIsInstance<PlayerEvent.InterstitialEnded>()

    @Test
    fun aSeekOverAJumpRestrictedInterstitialPlaysItAndThenGoesOnFromTheTarget() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "X-RESTRICT" to "JUMP"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() >= 1.seconds })
        harness.core.seek(Pts(6_000_000), SeekMode.Precise)
        assertTrue(harness.runUntil(1.seconds) { harness.core.interstitial.value != null }, "the jumped interstitial plays")
        assertEquals(3.seconds, harness.core.position(), "the main content holds at the range's start")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() >= 6.seconds }, "the main content goes on from the target")
        assertTrue(harness.core.position() < 6.5.seconds, "it resumed at the target: ${harness.core.position()}")
        assertEquals(1, seen.started().size)
        assertEquals(InterstitialEnd.Finished, seen.ended().single().reason)
        harness.close()
    }

    @Test
    fun aSeekOverAnUnrestrictedInterstitialPlaysNothing() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() >= 1.seconds })
        harness.core.seek(Pts(6_000_000), SeekMode.Precise)
        assertTrue(harness.runUntil(3.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended })
        assertEquals(emptyList(), seen.started(), "a seek skips an interstitial without JUMP")
        harness.close()
    }

    @Test
    fun aTurnThatStartsJustBeforeAnInterstitialStillPlaysIt() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "X-RESUME-OFFSET" to "0"))
        val seen = watch(harness)
        harness.open()
        // Half a second before the start, too near for the asset to open before it.
        harness.core.seek(Pts(2_500_000), SeekMode.Precise)
        harness.run(100.milliseconds)
        harness.core.play()
        assertTrue(harness.runUntil(2.seconds) { harness.core.interstitial.value != null }, "the asset plays")
        assertEquals(3.seconds, harness.core.position(), "the main content holds at the range's start")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > 3.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 3.6.seconds, "it resumed near the range's start: ${harness.core.position()}")
        assertEquals(1, seen.started().size)
        assertEquals(InterstitialEnd.Finished, seen.ended().single().reason)
        harness.close()
    }

    @Test
    fun aPreRollPlaysBeforeTheMainContentsFirstSample() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "CUE" to "PRE"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(1.seconds) { harness.core.interstitial.value != null }, "the pre-roll plays")
        assertEquals(Duration.ZERO, harness.core.position(), "the main content holds at its start")
        assertTrue(harness.sink.framesPlayed < 4096, "no more than the asset's first buffers were heard: ${harness.sink.framesPlayed}")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the pre-roll ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > Duration.ZERO }, "the main content plays")
        assertTrue(harness.core.position() < 1.seconds, "it started where it would have: ${harness.core.position()}")
        assertTrue(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended })
        assertEquals(1, seen.started().size, "the pre-roll plays once, not again at its date range's position")
        harness.close()
    }

    @Test
    fun aPostRollPlaysAtTheEndAndTheItemEndsAfterIt() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "CUE" to "POST"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.core.interstitial.value != null }, "the post-roll plays")
        assertTrue(seen.none { it is PlayerEvent.Ended }, "the item has not ended yet")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the post-roll ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends: $seen ${harness.core.snapshots.value.status} ${harness.core.position()} ${harness.sink.calls}")
        harness.run(500.milliseconds)
        val order = seen.filter { it !is PlayerEvent.TimedEventReached }.map { it::class }
        assertEquals(
            listOf(PlayerEvent.InterstitialStarted::class, PlayerEvent.InterstitialEnded::class, PlayerEvent.Ended::class),
            order,
            "the post-roll, then the item's end, once",
        )
        assertEquals("scripted://media", harness.core.snapshots.value.media?.uri)
        harness.close()
    }

    @Test
    fun anAssetListPlaysEachAssetInTurn() = runTest {
        val list = """{"ASSETS": [{"URI": "scripted://ad", "DURATION": 2.0}, {"URI": "scripted://ad2", "DURATION": 1.5}]}"""
        val resolver = MediaIoResolver { uri -> if (uri == "https://cdn.test/ads.json") MediaIo.ofBytes(list.encodeToByteArray()).open() else null }
        val harness = harness(
            this,
            range("X-ASSET-LIST" to "https://cdn.test/ads.json", "X-RESUME-OFFSET" to "0"),
            PlayerConfig(network = NetworkConfig(ioResolver = resolver)),
        )
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(8.seconds) { harness.core.interstitial.value?.assetIndex == 1 }, "the second asset plays: $seen ${harness.core.snapshots.value.status} ${harness.core.interstitial.value} ${harness.core.position()}")
        val second = assertNotNull(harness.core.interstitial.value)
        assertEquals("scripted://ad2", second.assetUri)
        assertEquals(2, second.assetCount)
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the list ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() > 3.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 3.5.seconds, "it resumed at the range's start: ${harness.core.position()}")
        assertEquals(listOf(0, 1), seen.started().map { it.playback.assetIndex })
        assertEquals(listOf(InterstitialEnd.Finished, InterstitialEnd.Finished), seen.ended().map { it.reason })
        assertEquals(listOf("open", "resume", "start"), harness.sink.calls.take(3), "one device through both joins")
        assertTrue(harness.sink.calls.none { it == "stop" }, "the device never stopped: ${harness.sink.calls}")
        harness.close()
    }

    @Test
    fun aPlayoutLimitEndsTheAssetsEarlyAndTheResumeCountsOnlyThat() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "X-PLAYOUT-LIMIT" to "1"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset plays")
        assertTrue(harness.runUntil(2.seconds) { harness.core.interstitial.value == null }, "the limit ended it: $seen ${harness.core.snapshots.value.status} ${harness.core.interstitial.value}")
        val ended = seen.ended().single()
        assertEquals(InterstitialEnd.Finished, ended.reason)
        assertTrue(ended.playback.position in 0.9.seconds..1.1.seconds, "it played for the limit: ${ended.playback.position}")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() > 4.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 4.5.seconds, "it resumed one second on, as long as the asset played: ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun anAssetWhoseSoundDoesNotFitTheRingPlaysByANewOpen() = runTest {
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad44", "X-RESUME-OFFSET" to "0"))
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset plays")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > 3.seconds }, "the main content plays on")
        assertEquals(1, seen.started().size)
        assertEquals(InterstitialEnd.Finished, seen.ended().single().reason, "it played rather than failing")
        harness.close()
    }

    private fun twoAds(scope: TestScope): CoreHarness {
        val list = """{"ASSETS": [{"URI": "scripted://ad", "DURATION": 2.0}, {"URI": "scripted://ad2", "DURATION": 1.5}]}"""
        val resolver = MediaIoResolver { uri -> if (uri == "https://cdn.test/ads.json") MediaIo.ofBytes(list.encodeToByteArray()).open() else null }
        return harness(
            scope,
            range("X-ASSET-LIST" to "https://cdn.test/ads.json", "X-RESUME-OFFSET" to "0"),
            PlayerConfig(network = NetworkConfig(ioResolver = resolver)),
        )
    }

    /** The pause of an ad outlives a skip to the next one, as it outlives the way back to the film (#1232). */
    @Test
    fun aSkipWhilePausedLeavesTheNextAssetPaused() = runTest {
        val harness = twoAds(this)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the first asset plays")
        harness.core.pause()
        harness.run(100.milliseconds)
        harness.core.skipInterstitial()
        harness.run(300.milliseconds)
        assertEquals(1, harness.core.interstitial.value?.assetIndex)
        assertFalse(harness.core.snapshots.value.playRequested, "the skip pressed play")
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status)
        harness.core.play()
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the second asset plays on")
        harness.close()
    }

    /** A stop while an asset opens ends the break once, as stopped, and opens nothing more (#1232). */
    @Test
    fun aStopDuringTheOpenOfAnAssetEndsTheBreakOnce() = runTest {
        val harness = twoAds(this)
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the first asset plays")
        harness.core.pause()
        harness.run(100.milliseconds)
        harness.backend.openDelay = 500.milliseconds
        val skip = launch { runCatching { harness.core.skipInterstitial() } }
        harness.run(200.milliseconds)
        val opens = harness.backend.openCalls
        harness.core.stop()
        harness.run(3.seconds)
        skip.join()
        assertEquals(listOf(InterstitialEnd.Skipped, InterstitialEnd.Stopped), seen.ended().map { it.reason })
        assertEquals(opens, harness.backend.openCalls, "the stop opened something")
        assertEquals(PlaybackStatus.Idle, harness.core.snapshots.value.status)
        assertNull(harness.core.interstitial.value)
        harness.close()
    }

    /** An ad near the end of a film resumes it past its end, which ends the film once (#1114). */
    private suspend fun TestScope.filmEndsAfterAnAdThatOutlastsIt(uri: String, seekToEnd: Boolean = false) {
        val late = HlsDateRange(
            7.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_007_000L, null, null, false,
            mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to uri),
        )
        val harness = harness(this, late)
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(9.seconds) { harness.core.interstitial.value != null }, "the asset plays")
        if (seekToEnd) harness.core.seek(Pts(8_000_000), SeekMode.Precise)
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the film ends after the ad")
        assertTrue(harness.core.position() > 7.5.seconds, "it ended at ${harness.core.position()}")
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status, "it does not play again")
        assertEquals(1, seen.count { it is PlayerEvent.Ended })
        assertTrue(harness.core.warningHistory().none { it.warning is PlaybackWarning.StartPositionIgnored })
        harness.close()
    }

    @Test
    fun aFilmEndsWhenAJoinedAdWouldResumeItPastItsEnd() = runTest { filmEndsAfterAnAdThatOutlastsIt("scripted://ad") }

    @Test
    fun aFilmEndsWhenAReopenedAdWouldResumeItPastItsEnd() = runTest { filmEndsAfterAnAdThatOutlastsIt("scripted://ad44") }

    @Test
    fun aFilmEndsWhenTheViewerSeeksToItsEndDuringAnAd() = runTest { filmEndsAfterAnAdThatOutlastsIt("scripted://ad", seekToEnd = true) }

    /** A reader whose server refuses its address when the test says so. */
    private class Reader : MediaIo {
        override val size: Long = 4096
        override val seekable: Boolean = true
        var refusal: SourceRefusal? = null
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun seek(position: Long) = Unit
        override fun takeRefusal(): SourceRefusal? = refusal.also { refusal = null }
        override fun close() {}
    }

    /** An address that expires during an ad opens the ad again, and not the film in its place (#1116). */
    @Test
    fun aRefusedAddressDuringAnAdOpensTheAdAgain() = runTest {
        val readers = ArrayList<Reader>()
        val config = PlayerConfig(network = NetworkConfig(ioResolver = MediaIoResolver { Reader().also { readers += it } }))
        val harness = harness(this, range("X-ASSET-URI" to "scripted://ad", "X-RESUME-OFFSET" to "0"), config)
        val opened = ArrayList<String>()
        val scripts = harness.backend.scriptFor
        harness.backend.scriptFor = { item -> opened += item.uri; scripts?.invoke(item) }
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null })
        harness.run(500.milliseconds)
        opened.clear()
        readers.forEach { it.refusal = SourceRefusal("https://cdn.test/ad.ts", 403) }
        assertTrue(harness.runUntil(1.seconds) { opened.isNotEmpty() }, "something opened again")
        assertEquals("scripted://ad", opened.first(), "the ad opened again")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the ad ended")
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > 3.seconds }, "the film goes on")
        assertTrue(harness.core.position() < 3.6.seconds, "it resumed at ${harness.core.position()}")
        assertEquals(1, seen.started().size)
        harness.close()
    }

    /** A network lost during an ad is waited for with the film, at the place where it resumes (#1116). */
    @Test
    fun aNetworkLostDuringAnAdWaitsWithTheFilm() = runTest {
        val faults = FaultPlan()
        val config = PlayerConfig(network = NetworkConfig(autoResolve = false, recovery = NetworkRecovery(60.seconds, null)))
        val film = MediaScript(
            durationUs = 60_000_000, hasVideo = false,
            timedEvents = listOf(0L to listOf<TimedEvent>(range("X-ASSET-URI" to "https://cdn.test/ad.m3u8", "X-RESUME-OFFSET" to "0"))),
        )
        val harness = CoreHarness(this, script = film, faults = faults, config = config)
        harness.backend.scriptFor = { item -> if (item.uri.endsWith("ad.m3u8")) MediaScript(durationUs = 40_000_000, hasVideo = false) else null }
        val seen = watch(harness)
        harness.core.open(MediaItem("https://cdn.test/film.m3u8"))
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null })
        harness.run(500.milliseconds)
        faults.readsFail = true
        harness.backend.openFailureFor = { IllegalStateException("no route to host") }
        assertTrue(harness.runUntil(40.seconds) { harness.core.snapshots.value.reconnecting }, "the player waits, and is ${harness.core.snapshots.value.status}")
        assertNull(harness.core.interstitial.value, "no ad plays in the wait")
        assertEquals(InterstitialEnd.Failed, seen.ended().single().reason)
        assertEquals(3.seconds, harness.core.position(), "the film waits where it stopped")
        faults.readsFail = false
        harness.backend.openFailureFor = null
        assertTrue(harness.runUntil(40.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Playing }, "the film goes on")
        harness.run(500.milliseconds)
        assertTrue(harness.core.position() in 3.seconds..5.seconds, "it goes on at ${harness.core.position()}")
        harness.close()
    }
}
