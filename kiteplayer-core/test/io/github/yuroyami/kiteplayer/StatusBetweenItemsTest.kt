@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An app and the system read `Ended` as the end of everything, so it comes only when nothing follows (#1841). */
class StatusBetweenItemsTest {

    private val song = MediaScript(durationUs = 2_000_000, hasVideo = false)
    private val otherRate = MediaScript(durationUs = 2_000_000, hasVideo = false, sampleRate = 44_100)
    private val items = listOf(MediaItem("scripted://first"), MediaItem("scripted://second"))

    private fun TestScope.harness(second: MediaScript = otherRate, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val harness = CoreHarness(this, script = song, config = config)
        harness.backend.scriptFor = { item -> if (item.uri.endsWith("second") || item.uri.endsWith("ad")) second else null }
        return harness
    }

    /** Every status an app sees from the moment playback runs, each with whether play is wanted. */
    private fun TestScope.watch(harness: CoreHarness): List<PlayerSnapshot> {
        val seen = mutableListOf<PlayerSnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.core.snapshots.collect {
                if ((seen.isNotEmpty() || it.status == PlaybackStatus.Playing) && it.status != seen.lastOrNull()?.status) seen += it
            }
        }
        return seen
    }

    private fun List<PlayerSnapshot>.statuses() = map { it.status }

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(5.milliseconds)
            waited += 5.milliseconds
        }
        return true
    }

    @Test
    fun aQueueEndsOnceAfterItsLastItem() = runTest {
        for (second in listOf(otherRate, MediaScript(durationUs = 2_000_000, hasAudio = false))) {
            val harness = harness(second)
            harness.attachRenderer()
            val events = mutableListOf<PlayerEvent>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { harness.core.events.collect { if (it is PlayerEvent.Ended) events += it } }
            harness.core.openQueue(items, 0)
            assertTrue(harness.core.snapshots.value.hasNext)
            assertFalse(harness.core.snapshots.value.hasPrevious)
            val seen = watch(harness)
            harness.core.play()
            assertTrue(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "${seen.statuses()}")
            assertEquals(1, harness.core.snapshots.value.queueIndex, "${seen.statuses()}")
            assertFalse(harness.core.snapshots.value.hasNext)
            assertTrue(harness.core.snapshots.value.hasPrevious)
            assertEquals(2, events.size, "each item still ends for itself")
            val between = seen.dropLast(1)
            assertTrue(PlaybackStatus.Opening in between.statuses(), "${seen.statuses()}")
            assertTrue(between.none { it.status == PlaybackStatus.Ended || it.status == PlaybackStatus.Paused }, "${seen.statuses()}")
            assertTrue(between.all { it.playRequested }, "play was never withdrawn")
            harness.close()
        }
    }

    @Test
    fun aQueueThatRepeatsNeverEnds() = runTest {
        val harness = harness()
        harness.core.openQueue(items, 0)
        harness.core.setLoop(LoopMode.All)
        val seen = watch(harness)
        harness.core.play()
        harness.run(10.seconds)
        assertTrue(seen.statuses().count { it == PlaybackStatus.Opening } >= 3, "${seen.statuses()}")
        assertTrue(seen.none { it.status == PlaybackStatus.Ended || it.status == PlaybackStatus.Paused }, "${seen.statuses()}")
        assertTrue(harness.core.snapshots.value.hasNext && harness.core.snapshots.value.hasPrevious)
        harness.close()
    }

    @Test
    fun anItemThatRepeatsByASeekNeverEnds() = runTest {
        val harness = harness(config = PlayerConfig(queue = QueueConfig(gapless = false)))
        harness.open()
        harness.core.setLoop(LoopMode.One)
        val seen = watch(harness)
        harness.core.play()
        harness.run(7.seconds)
        assertEquals(setOf(PlaybackStatus.Playing, PlaybackStatus.Buffering), seen.statuses().toSet())
        harness.close()
    }

    @Test
    fun aRepeatThatTheSourceRefusesEnds() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false, seekable = false))
        harness.open()
        harness.core.setLoop(LoopMode.One)
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended })
        assertFalse(harness.core.snapshots.value.playRequested)
        harness.close()
    }

    @Test
    fun aSleepTimerEndsAtTheEndOfItsItem() = runTest {
        val harness = harness()
        harness.core.openQueue(items, 0)
        harness.core.post(CoreCommand.SetSleepTimer(SleepTimer.EndOfItem, Duration.ZERO, CompletableDeferred()))
        val seen = watch(harness)
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(listOf(PlaybackStatus.Playing, PlaybackStatus.Ended), seen.statuses())
        assertEquals(0, harness.core.snapshots.value.queueIndex)
        harness.close()
    }

    /** The ad has another sample rate, so it opens in place of the film, and the film opens again after it. */
    @Test
    fun anAdLeavesThePlayerPlayingOrBuffering() = runTest {
        for (cue in listOf(emptyMap(), mapOf("CUE" to "POST"))) {
            val range = HlsDateRange(
                1.seconds, "ad", InterstitialPlayback.CLASS, 1_791_000_001_000L, null, null, false,
                mapOf("ID" to "ad", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to "scripted://ad") + cue,
            )
            val film = MediaScript(durationUs = 4_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range)))
            val harness = CoreHarness(this, script = film)
            harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") otherRate else null }
            harness.open()
            val seen = watch(harness)
            harness.core.play()
            assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "$cue: the ad plays")
            assertTrue(harness.runUntil(12.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "$cue: ${seen.statuses()}")
            assertEquals(setOf(PlaybackStatus.Playing, PlaybackStatus.Buffering), seen.dropLast(1).statuses().toSet(), "$cue: ${seen.statuses()}")
            harness.close()
        }
    }

    @Test
    fun aPauseWhileTheNextItemOpensIsAPause() = runTest {
        val harness = harness(config = PlayerConfig(queue = QueueConfig(gapless = false)))
        harness.core.openQueue(items, 0)
        val gate = CompletableDeferred<Unit>()
        harness.backend.openGate = gate
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Opening })
        val pause = backgroundScope.launch { harness.core.pause() }
        harness.run(50.milliseconds)
        gate.complete(Unit)
        harness.run(500.milliseconds)
        assertTrue(pause.isCompleted)
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status)
        assertFalse(harness.core.snapshots.value.playRequested)
        harness.close()
    }
}
