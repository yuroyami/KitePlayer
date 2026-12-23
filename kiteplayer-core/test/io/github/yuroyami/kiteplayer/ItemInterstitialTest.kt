@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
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
}
