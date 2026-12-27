@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Interstitials the application puts in an item, for media that announces none (#1296). */
class ItemInterstitialTest {

    private val main = MediaScript(durationUs = 8_000_000, hasVideo = false)
    private val ad = MediaScript(durationUs = 2_000_000, hasVideo = false)
    private val adItem = MediaItem("scripted://ad")

    private suspend fun open(scope: TestScope, vararg asked: Interstitial, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val harness = CoreHarness(scope, script = main, config = config)
        harness.backend.scriptFor = { item -> if (item.uri.startsWith("scripted://ad")) ad else null }
        harness.core.open(MediaItem("scripted://media", interstitials = asked.toList()))
        return harness
    }

    private fun TestScope.watch(harness: CoreHarness): MutableList<Pair<PlayerEvent, Long>> {
        val seen = mutableListOf<Pair<PlayerEvent, Long>>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                if (event is PlayerEvent.InterstitialStarted || event is PlayerEvent.InterstitialEnded || event is PlayerEvent.Ended) {
                    seen += event to harness.sink.framesPlayed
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

    private fun framesBefore(us: Long): Long = us / main.audioBufferDurationUs * main.audioBufferFrames

    @Test
    fun aBreakOfTheItemPlaysAtItsPlaceAndTheItemGoesOnWhereItStopped() = runTest {
        val asked = Interstitial(3.seconds, listOf(adItem))
        val harness = open(this, asked)
        val seen = watch(harness)
        harness.core.play()

        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        val playing = assertNotNull(harness.core.interstitial.value)
        assertEquals("scripted://ad", playing.assetUri)
        assertEquals(asked, playing.interstitial)
        assertNull(playing.dateRange, "no playlist asked for it")
        assertEquals(2.seconds, playing.duration)
        assertEquals(3.seconds, harness.core.position(), "the item holds at the break")
        assertEquals("scripted://media", harness.core.snapshots.value.media?.uri)
        assertEquals(8.seconds, harness.core.snapshots.value.duration)

        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() > 3.seconds }, "the item goes on")
        assertTrue(harness.core.position() < 3.5.seconds, "it goes on where it stopped: ${harness.core.position()}")
        assertEquals(listOf("open", "resume", "start"), harness.sink.calls, "one device, never stopped")
        assertEquals(0L, harness.core.stats.value.audioUnderruns)

        assertTrue(harness.runUntil(8.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        assertEquals(
            listOf(PlayerEvent.InterstitialStarted::class, PlayerEvent.InterstitialEnded::class, PlayerEvent.Ended::class),
            seen.map { it.first::class },
        )
        val frame = 2L * main.audioBufferFrames
        assertTrue(seen[0].second in framesBefore(3_000_000)..framesBefore(3_000_000) + frame, "it began after ${seen[0].second} frames")
        val whole = framesBefore(8_000_000) + framesBefore(2_000_000)
        assertTrue(abs(harness.sink.framesPlayed - whole) <= frame, "every sample once: ${harness.sink.framesPlayed} against $whole")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    @Test
    fun aBreakAtTheStartPlaysBeforeTheItemAndOnePastTheEndAfterIt() = runTest {
        val harness = open(this, Interstitial(Duration.ZERO, listOf(adItem)), Interstitial(9.seconds, listOf(MediaItem("scripted://ad2"))))
        val seen = watch(harness)
        harness.core.play()
        assertTrue(harness.runUntil(1.seconds) { harness.core.interstitial.value != null }, "the first break came at once")
        assertEquals("scripted://ad", harness.core.interstitial.value?.assetUri)
        assertTrue(harness.core.position() < 50.milliseconds, "the item did not start: ${harness.core.position()}")
        assertTrue(harness.runUntil(15.seconds) { seen.any { it.first is PlayerEvent.Ended } }, "the item ends")
        assertEquals(
            listOf("scripted://ad", "scripted://ad2"),
            seen.mapNotNull { (it.first as? PlayerEvent.InterstitialStarted)?.playback?.assetUri },
        )
        assertTrue(seen.last().first is PlayerEvent.Ended, "the end is reported after the last asset")
        harness.close()
    }

    @Test
    fun aBreakThatCannotBeSkippedRefusesASkipAndPlaysBeforeASeekOverIt() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(adItem), skippable = false, once = true))
        harness.core.play()
        harness.run(500.milliseconds)
        val answer = async { harness.core.seek(Pts(6_000_000L), SeekMode.Precise) }
        assertTrue(harness.runUntil(2.seconds) { harness.core.interstitial.value != null }, "the seek plays the break first")
        assertTrue(answer.await() is SeekResult.Applied)
        assertEquals(false, harness.core.interstitial.value?.skippable)
        assertEquals(false, harness.core.skipInterstitial())
        assertFailsWith<IllegalStateException> { harness.core.seek(Pts(1_000_000L), SeekMode.Precise) }
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null && harness.core.position() > 6.seconds }, "the item goes on at the target")
        // It played once, so the same place plays nothing the second time.
        harness.core.seek(Pts(2_500_000L), SeekMode.Precise)
        assertTrue(harness.runUntil(3.seconds) { harness.core.position() > 3.5.seconds }, "playback passed the break")
        assertNull(harness.core.interstitial.value)
        harness.close()
    }

    @Test
    fun aBreakWithNoOffsetGoesOnAsFarAsTheAssetsPlayed() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(adItem, adItem), resumeOffset = null, playoutLimit = 3.seconds))
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the first asset started")
        assertEquals(2, harness.core.interstitial.value?.assetCount)
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value == null && harness.core.position() > 5.9.seconds }, "the item goes on")
        assertTrue(harness.core.position() < 6.5.seconds, "three seconds on: ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun aPlayerWithInterstitialsOffPlaysTheItemStraightThrough() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(adItem)), config = PlayerConfig(interstitials = false))
        val seen = watch(harness)
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { seen.isNotEmpty() })
        assertTrue(seen.single().first is PlayerEvent.Ended)
        harness.close()
    }

    @Test
    fun anInterstitialRefusesWhatCannotPlay() {
        assertFailsWith<IllegalArgumentException> { Interstitial(3.seconds, emptyList()) }
        assertFailsWith<IllegalArgumentException> { Interstitial(3.seconds, listOf(adItem), resumeOffset = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { Interstitial(3.seconds, listOf(adItem), playoutLimit = Duration.INFINITE) }
    }

    @Test
    fun aSavedStateKeepsTheInterstitialsOfAnItem() {
        val item = MediaItem(
            "https://example.com/film.mp4?token=1",
            headers = mapOf("Authorization" to "Bearer film"),
            interstitials = listOf(
                Interstitial(Duration.ZERO, listOf(MediaItem("https://example.com/a.mp4", headers = mapOf("X-Ad" to "a.header.b")))),
                Interstitial(20.seconds, listOf(adItem, MediaItem("scripted://ad2", title = "Two")), skippable = false, once = true, resumeOffset = null, playoutLimit = 30.seconds),
                Interstitial(Duration.INFINITE, listOf(adItem)),
            ),
            thumbnailsFromVideo = false,
        )
        val memento = PlayerMemento(
            queue = listOf(item, MediaItem("scripted://second", headers = mapOf("B" to "2"))),
            queueIndex = 0, position = Duration.ZERO, speed = 1.0, preservePitch = true, volume = 1f, muted = false,
            loop = LoopMode.Off, shuffle = false, subtitleDelay = Duration.ZERO, audioDelay = Duration.ZERO,
            audioLanguage = null, subtitleLanguage = null, subtitlesOff = false,
        )
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
        assertTrue(memento.asProperties(includeSecrets = false).values.none { "Bearer" in it || "token" in it || it == "a.header.b" })
    }

    /** An ad server that takes the request and never answers (#1877). */
    @Test
    fun anAssetThatNeverOpensEndsInTimeAndTheNextOnePlays() = runTest {
        for (at in listOf(3.seconds, Duration.ZERO, Duration.INFINITE)) {
            val harness = open(this, Interstitial(at, listOf(MediaItem("scripted://hangs"), adItem)), config = PlayerConfig(interstitialWait = 2.seconds))
            harness.backend.openGateFor = { item -> if (item.uri == "scripted://hangs") CompletableDeferred() else null }
            val seen = watch(harness)
            harness.core.play()
            val asked = "at $at"
            assertTrue(harness.runUntil(10.seconds) { harness.backend.lastOpenedItem?.uri == "scripted://hangs" }, asked)
            if (at == 3.seconds) assertTrue(harness.runUntil(5.seconds) { harness.core.position() >= 3.seconds }, asked)
            if (at.isInfinite()) assertTrue(harness.runUntil(9.seconds) { harness.core.position() >= 7.9.seconds }, asked)
            harness.run(200.milliseconds)
            assertEquals(PlaybackStatus.Buffering, harness.core.snapshots.value.status, asked)
            assertTrue(harness.runUntil(2.5.seconds) { harness.core.interstitial.value?.assetUri == "scripted://ad" }, "$asked the next asset plays: $seen")
            assertEquals(InterstitialEnd.Failed, seen.firstNotNullOf { it.first as? PlayerEvent.InterstitialEnded }.reason, asked)
            assertTrue(harness.runUntil(12.seconds) { seen.lastOrNull()?.first is PlayerEvent.Ended }, "$asked the item ends: $seen")
            harness.close()
            assertEquals(0, harness.ledger.liveCount, "$asked nothing leaked")
        }
    }

    @Test
    fun anAssetThatStopsInTheMiddleEndsInTimeAndTheItemGoesOn() = runTest {
        // Little is read ahead, so the asset runs dry long before the read of a film would be given up.
        val config = PlayerConfig(interstitialWait = 2.seconds, buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds))
        val harness = open(this, Interstitial(3.seconds, listOf(adItem)), config = config)
        var hangs = false
        harness.backend.scriptFor = { item ->
            if (item.uri != "scripted://ad") null else {
                MediaScript(durationUs = 60_000_000, hasVideo = false, readDelayAt = { if (hangs) 1_000_000L else 0L })
            }
        }
        val seen = watch(harness)
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        hangs = true
        assertTrue(harness.runUntil(60.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Buffering }, "the asset ran dry")
        // A pause is no wait for the server.
        harness.core.pause()
        harness.run(5.seconds)
        assertNotNull(harness.core.interstitial.value)
        harness.core.play()
        assertTrue(harness.runUntil(2.5.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertEquals(InterstitialEnd.Failed, seen.firstNotNullOf { it.first as? PlayerEvent.InterstitialEnded }.reason)
        assertTrue(harness.runUntil(3.seconds) { harness.core.position() > 3.5.seconds }, "the item goes on: ${harness.core.position()}")
        harness.close()
    }

    /** The first ad is gone, and the second of the same break still plays. */
    @Test
    fun aBrokenFirstAssetLeavesTheNextItsTurn() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(MediaItem("scripted://gone"), adItem)))
        harness.backend.openFailureFor = { item -> if (item.uri == "scripted://gone") IllegalStateException("404") else null }
        val seen = watch(harness)
        harness.core.play()
        assertTrue(harness.runUntil(14.seconds) { seen.lastOrNull()?.first is PlayerEvent.Ended }, "the item ends: $seen")
        val ends = seen.mapNotNull { it.first as? PlayerEvent.InterstitialEnded }
        assertEquals(listOf(InterstitialEnd.Failed, InterstitialEnd.Finished), ends.map { it.reason })
        assertEquals("scripted://ad", ends.last().playback.assetUri)
        harness.close()
    }

    /** The network goes away in the middle of an ad and comes back later (#1116). */
    @Test
    fun aNetworkThatHangsDuringAnAssetIsWaitedForByTheItem() = runTest {
        for (assets in listOf(1, 2)) for (recovery in listOf(null, NetworkRecovery(60.seconds, null))) {
            val config = PlayerConfig(
                interstitialWait = 5.seconds, network = NetworkConfig(autoResolve = false, recovery = recovery),
                buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds),
            )
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false), config = config)
            var hangs = false
            harness.backend.scriptFor = { item ->
                if ("ad" !in item.uri) null else MediaScript(durationUs = 60_000_000, hasVideo = false, readDelayAt = { if (hangs) 12_000L else 0L })
            }
            val seen = watch(harness)
            harness.core.open(MediaItem("https://cdn.test/film", interstitials = listOf(Interstitial(3.seconds, List(assets) { MediaItem("https://cdn.test/ad$it") }))))
            harness.core.play()
            assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
            hangs = true
            harness.backend.openFailureFor = { IllegalStateException("no route to host") }
            harness.run(28.seconds)
            val asked = "$assets assets, $recovery: $seen"
            assertTrue(harness.core.snapshots.value.reconnecting, asked)
            assertEquals(3.seconds, harness.core.position(), asked)
            harness.backend.openFailureFor = null
            harness.run(15.seconds)
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status, asked)
            assertTrue(harness.core.position() > 7.seconds, "$asked at ${harness.core.position()}")
            assertTrue(seen.none { it.first is PlayerEvent.Failed }, asked)
            harness.close()
        }
    }

    @Test
    fun anAssetIsWaitedForWithoutALimitWhenAsked() = runTest {
        val config = PlayerConfig(interstitialWait = Duration.INFINITE, buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds))
        val harness = open(this, Interstitial(3.seconds, listOf(adItem)), config = config)
        var hangs = false
        harness.backend.scriptFor = { item ->
            if (item.uri != "scripted://ad") null else MediaScript(durationUs = 20_000_000, hasVideo = false, readDelayAt = { if (hangs) 1_000L else 0L })
        }
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        hangs = true
        assertTrue(harness.runUntil(20.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Buffering }, "the asset ran dry")
        harness.run(3.seconds)
        hangs = false
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Playing }, "the asset goes on: ${harness.core.debugState}")
        assertNotNull(harness.core.interstitial.value)
        harness.close()
    }

    /** The first try to open the item again behind the asset fails, or never answers. */
    @Test
    fun anAssetCutAtItsLimitLeavesTheItemItsTurn() = runTest {
        for (fails in listOf(true, false)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false))
            harness.backend.scriptFor = { item -> if ("ad" in item.uri) MediaScript(durationUs = 40_000_000, hasVideo = false) else null }
            harness.core.open(MediaItem("scripted://film", interstitials = listOf(Interstitial(3.seconds, listOf(adItem), playoutLimit = 20.seconds))))
            harness.core.play()
            assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
            var once = true
            fun first(uri: String) = (once && uri == "scripted://film").also { if (it) once = false }
            if (fails) harness.backend.openFailureFor = { if (first(it.uri)) IllegalStateException("503") else null }
            else harness.backend.openGateFor = { if (first(it.uri)) CompletableDeferred() else null }
            harness.run(25.seconds)
            assertNull(harness.core.interstitial.value, "fails: $fails")
            assertTrue(harness.core.position() in 6.5.seconds..9.seconds, "fails: $fails, at ${harness.core.position()}")
            harness.close()
        }
    }

    private fun TestScope.told(harness: CoreHarness): MutableList<String> {
        val seen = mutableListOf<String>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                when (event) {
                    is PlayerEvent.InterstitialStarted -> seen += "start ${event.playback.assetIndex}"
                    is PlayerEvent.InterstitialProgressed -> {
                        seen += "${event.percent}"
                        val length = event.playback.duration
                        if (length != null) assertTrue(event.playback.position >= length * event.percent / 100 - 50.milliseconds, "${event.percent} at ${event.playback.position}")
                    }
                    is PlayerEvent.InterstitialEnded -> seen += "${event.reason}"
                    else -> Unit
                }
            }
        }
        return seen
    }

    /** Each quarter is told once and in order, whatever holds the asset up on its way (#1594). */
    @Test
    fun eachQuarterOfAnAssetIsToldOnceItPlayed() = runTest {
        for (gapless in listOf(true, false)) for (speed in listOf(0.5, 1.0, 2.0)) {
            val harness = open(this, Interstitial(3.seconds, listOf(adItem, MediaItem("scripted://ad2"))), config = PlayerConfig(queue = QueueConfig(gapless = gapless)))
            val seen = told(harness)
            harness.core.play()
            assertTrue(harness.runUntil(6.seconds) { harness.core.interstitial.value != null })
            harness.core.setSpeed(speed)
            harness.run(200.milliseconds)
            harness.core.pause()
            val before = seen.toList()
            harness.run(10.seconds)
            assertEquals(before, seen, "a pause counts nothing")
            harness.core.play()
            assertTrue(harness.runUntil(20.seconds) { harness.core.interstitial.value == null && "start 1" in seen && seen.last() == "Finished" })
            val quarters = listOf("25", "50", "75", "100", "Finished")
            assertEquals(listOf("start 0") + quarters + "start 1" + quarters, seen, "gapless $gapless, speed $speed")
            harness.close()
        }
    }

    /** A file can state more than it holds, and nobody saw the rest. */
    @Test
    fun anAssetThatEndsEarlyTellsOnlyWhatPlayed() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(adItem)))
        harness.backend.scriptFor = { item -> if (item.uri.startsWith("scripted://ad")) MediaScript(durationUs = 3_000_000, declaredDurationUs = 10_000_000, hasVideo = false) else null }
        val seen = told(harness)
        harness.core.play()
        assertTrue(harness.runUntil(20.seconds) { seen.lastOrNull() == "Finished" })
        assertEquals(listOf("start 0", "25", "Finished"), seen)
        harness.close()
    }

    /** The film is open behind a short ad already, and the end that the file states is near. */
    @Test
    fun aShortAssetThatEndsEarlyTellsOnlyWhatPlayed() = runTest {
        val told = listOf(
            Triple(200, 2_000, emptyList<String>()), Triple(1_200, 4_000, listOf("25")), Triple(4_000, 6_000, listOf("25", "50")),
            Triple(28_000, 30_000, listOf("25", "50", "75")), Triple(2_000, 2_000, listOf("25", "50", "75", "100")),
        )
        for ((holds, states, quarters) in told) for (gapless in listOf(true, false)) {
            val harness = open(this, Interstitial(3.seconds, listOf(adItem)), config = PlayerConfig(queue = QueueConfig(gapless = gapless)))
            harness.backend.scriptFor = { item ->
                if (item.uri.startsWith("scripted://ad")) MediaScript(durationUs = holds * 1_000L, declaredDurationUs = states * 1_000L, hasVideo = false) else null
            }
            val seen = told(harness)
            harness.core.play()
            assertTrue(harness.runUntil(40.seconds) { seen.lastOrNull() == "Finished" })
            assertEquals(listOf("start 0") + quarters + "Finished", seen, "$holds of $states ms, gapless: $gapless")
            harness.close()
        }
    }

    @Test
    fun aSkipAndAPlayoutLimitLeaveOutWhatDidNotPlay() = runTest {
        val skipped = open(this, Interstitial(3.seconds, listOf(adItem)))
        val ofSkipped = told(skipped)
        skipped.core.play()
        assertTrue(skipped.runUntil(6.seconds) { (skipped.core.interstitial.value?.position ?: Duration.ZERO) >= 1200.milliseconds })
        assertTrue(skipped.core.skipInterstitial())
        skipped.run(100.milliseconds)
        assertEquals(listOf("start 0", "25", "50", "Skipped"), ofSkipped)
        skipped.close()

        val cut = open(this, Interstitial(3.seconds, listOf(adItem), playoutLimit = 1600.milliseconds))
        val ofCut = told(cut)
        cut.core.play()
        assertTrue(cut.runUntil(8.seconds) { ofCut.lastOrNull() == "Finished" })
        assertEquals(listOf("start 0", "25", "50", "75", "Finished"), ofCut)
        cut.close()
    }

    @Test
    fun anAssetIsSkippedOnlyAfterItsTime() = runTest {
        val asked = Interstitial(3.seconds, listOf(adItem, MediaItem("scripted://ad2")), skipAfter = 1.seconds, links = listOf(null, "https://shop.test"))
        val harness = open(this, asked)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.core.interstitial.value != null })
        for (index in 0..1) {
            assertTrue(harness.runUntil(1.seconds) { harness.core.interstitial.value?.assetIndex == index })
            val first = assertNotNull(harness.core.interstitial.value)
            assertEquals(1.seconds, first.skippableFrom)
            assertEquals(asked.links[index], first.link)
            assertEquals(false, first.skippable)
            assertEquals(false, harness.core.skipInterstitial(), "asset $index was skipped at ${first.position}")
            assertFailsWith<IllegalStateException> { harness.core.seek(Pts(6_000_000L), SeekMode.Precise) }
            harness.run(1300.milliseconds)
            assertEquals(true, harness.core.interstitial.value?.skippable)
            assertTrue(harness.core.skipInterstitial(), "asset $index is not skipped after its time")
        }
        assertNull(harness.core.interstitial.value)
        harness.close()
    }

    /** Each ad of an ad server's break has a rule of its own (#1593). */
    @Test
    fun eachAssetIsSkippedByItsOwnRule() = runTest {
        val ads = listOf(adItem, MediaItem("scripted://ad2"), MediaItem("scripted://ad3"))
        val harness = open(this, Interstitial(3.seconds, ads, assetSkipAfter = listOf(Duration.ZERO, Duration.INFINITE)))
        val player = harness.core
        player.play()
        assertTrue(harness.runUntil(6.seconds) { player.interstitial.value?.assetIndex == 0 })
        assertEquals(true, player.interstitial.value?.skippable)
        assertFailsWith<IllegalStateException>("a seek left out the asset that must play") { player.seek(Pts(6_000_000L), SeekMode.Precise) }
        assertTrue(player.skipInterstitial())
        assertTrue(harness.runUntil(1.seconds) { player.interstitial.value?.assetIndex == 1 })
        assertNull(player.interstitial.value?.skippableFrom)
        harness.run(1.seconds)
        assertEquals(false, player.skipInterstitial())
        assertTrue(harness.runUntil(6.seconds) { player.interstitial.value?.assetIndex == 2 })
        assertEquals(true, player.interstitial.value?.skippable)
        backgroundScope.launch { player.seek(Pts(6_000_000L), SeekMode.Precise) }
        assertTrue(harness.runUntil(1.seconds) { player.interstitial.value == null })
        harness.close()
    }

    @Test
    fun aBreakThatIsSkippedLaterPlaysWhenASeekJumpsOverIt() = runTest {
        val harness = open(this, Interstitial(3.seconds, listOf(adItem), skipAfter = 1.seconds))
        harness.core.play()
        harness.run(1.seconds)
        backgroundScope.launch { harness.core.seek(Pts(5_000_000L), SeekMode.Precise) }
        assertTrue(harness.runUntil(1.seconds) { harness.core.interstitial.value != null }, "the seek jumped over the break")
        harness.close()
    }

    @Test
    fun aBreakRefusesAnEndlessSkipTimeAndMoreLinksThanAssets() {
        assertFailsWith<IllegalArgumentException> { Interstitial(1.seconds, listOf(adItem), links = listOf("a", "b")) }
        assertFailsWith<IllegalArgumentException> { Interstitial(1.seconds, listOf(adItem), skipAfter = Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { Interstitial(1.seconds, listOf(adItem), assetSkipAfter = listOf(1.seconds, 1.seconds)) }
    }
}
