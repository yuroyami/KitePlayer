@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An HLS interstitial (#1010): the main content stops at the date range's start, the asset plays
 * there through the gapless handoff, and the main content resumes by the rule in
 * `docs/interstitials.md`.
 */
class InterstitialTest {

    private val main = MediaScript(durationUs = 8_000_000, hasVideo = false)
    private val ad = MediaScript(durationUs = 2_000_000, hasVideo = false)

    private fun range(vararg extra: Pair<String, String>) = HlsDateRange(
        3.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_003_000L, null, null, false,
        mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to "scripted://ad", *extra),
    )

    private fun harness(scope: TestScope, range: HlsDateRange, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val harness = CoreHarness(scope, script = MediaScript(durationUs = main.durationUs, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range))), config = config)
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") ad else null }
        return harness
    }

    /** What the device had played, and where the player stood, when each interstitial event came. */
    private class Seen(val event: PlayerEvent, val framesPlayed: Long, val position: Duration)

    private fun TestScope.watch(harness: CoreHarness): MutableList<Seen> {
        val seen = mutableListOf<Seen>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                if (event is PlayerEvent.InterstitialStarted || event is PlayerEvent.InterstitialEnded ||
                    event is PlayerEvent.TimedEventReached
                ) {
                    seen += Seen(event, harness.sink.framesPlayed, harness.core.position())
                }
            }
        }
        return seen
    }

    /** Frames one scripted item delivers: whole decoder buffers covering its duration. */
    private fun framesOf(script: MediaScript): Long {
        val buffers = (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs
        return buffers * script.audioBufferFrames
    }

    /**
     * Frames the device plays from a precise seek to [at] to the end of [script], which starts from
     * the keyframe the seek lands on, as the pass that resumes the main content does.
     */
    private suspend fun TestScope.framesFromSeekTo(script: MediaScript, at: Duration): Long {
        val harness = CoreHarness(this, script = script)
        harness.open()
        harness.core.seek(Pts(at.inWholeMicroseconds), SeekMode.Precise)
        harness.run(100.milliseconds)
        val before = harness.sink.framesPlayed
        harness.core.play()
        check(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended })
        val played = harness.sink.framesPlayed - before
        harness.close()
        return played
    }

    /** Frames of [script] before [us], in whole decoder buffers. */
    private fun framesBefore(script: MediaScript, us: Long): Long = us / script.audioBufferDurationUs * script.audioBufferFrames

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
    fun theAssetPlaysAtItsTimeAndTheMainContentResumesWhereItStopped() = runTest {
        val range = range("X-RESUME-OFFSET" to "0")
        val harness = harness(this, range)
        val seen = watch(harness)
        harness.open()
        harness.core.play()

        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        val playing = assertNotNull(harness.core.interstitial.value)
        assertEquals("scripted://ad", playing.assetUri)
        assertEquals(2.seconds, playing.duration)
        assertEquals(3.seconds, harness.core.position(), "the main content holds at the range's start")
        assertEquals("scripted://media", harness.core.snapshots.value.media?.uri, "the item stays the main content")
        assertEquals(8.seconds, harness.core.snapshots.value.duration, "the duration stays the main content's")

        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() > 3.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 3.5.seconds, "it resumed at the range's start: ${harness.core.position()}")
        assertEquals(listOf("open", "resume", "start"), harness.sink.calls, "one device, never stopped across either join")
        assertEquals(0L, harness.core.stats.value.audioUnderruns, "the device never ran dry")

        assertTrue(harness.runUntil(8.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        val kinds = seen.map { it.event::class }
        assertEquals(
            listOf(PlayerEvent.TimedEventReached::class, PlayerEvent.InterstitialStarted::class, PlayerEvent.InterstitialEnded::class),
            kinds,
            "the range once, then the asset's start and end once each",
        )
        // Heard to the frame: the main content's sound before the start, then the asset's.
        val frame = main.audioBufferFrames.toLong()
        val started = seen[1]
        val atStart = framesBefore(main, 3_000_000)
        assertTrue(started.framesPlayed in atStart..atStart + 2 * frame, "the asset began after ${started.framesPlayed} frames, at $atStart")
        val ended = seen[2]
        assertEquals(InterstitialEnd.Finished, (ended.event as PlayerEvent.InterstitialEnded).reason)
        val atEnd = atStart + framesOf(ad)
        assertTrue(ended.framesPlayed in atEnd..atEnd + 2 * frame, "the main content came back after ${ended.framesPlayed} frames, at $atEnd")
        val expected = 3 * 48_000L + framesOf(ad) + framesFromSeekTo(main, 3.seconds)
        assertTrue(
            abs(harness.sink.framesPlayed - expected) <= 16,
            "every sample was heard once, cut and resumed at the range's start to within a few samples: " +
                "${harness.sink.framesPlayed} frames against $expected",
        )
        assertFalse(harness.events.any { it is PlayerEvent.Opened && it.media.uri == "scripted://ad" }, "the asset is not an item")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    @Test
    fun withNoResumeOffsetTheMainContentResumesAfterTheTimeTheAssetPlayed() = runTest {
        val harness = harness(this, range())
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() >= 5.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 5.5.seconds, "it resumed two seconds on: ${harness.core.position()}")
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        val expected = 3 * 48_000L + framesOf(ad) + framesFromSeekTo(main, 5.seconds)
        assertTrue(abs(harness.sink.framesPlayed - expected) <= 16, "${harness.sink.framesPlayed} frames against $expected")
        harness.close()
    }

    @Test
    fun aSkipEndsTheAssetAndASeekBackPlaysItAgain() = runTest {
        val range = range("X-RESUME-OFFSET" to "0")
        val harness = harness(this, range)
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.run(500.milliseconds)
        assertTrue(harness.core.skipInterstitial(), "the asset may be skipped")
        assertNull(harness.core.interstitial.value)
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > 3.seconds && harness.core.snapshots.value.status == PlaybackStatus.Playing }, "the main content plays on")
        val skipped = seen.map { it.event }.filterIsInstance<PlayerEvent.InterstitialEnded>().single()
        assertEquals(InterstitialEnd.Skipped, skipped.reason)

        harness.core.seek(Pts(1_000_000), SeekMode.Precise)
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset plays again on the next pass")
        harness.close()
    }

    @Test
    fun aSeekDuringTheAssetGoesToTheMainContentUnlessTheRangeForbidsIt() = runTest {
        val harness = harness(this, range("X-RESUME-OFFSET" to "0"))
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.core.seek(Pts(6_000_000), SeekMode.Precise)
        assertNull(harness.core.interstitial.value)
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() >= 6.seconds }, "the main content plays from the target")
        val ended = harness.events.filterIsInstance<PlayerEvent.InterstitialEnded>().single()
        assertEquals(InterstitialEnd.Sought, ended.reason)
        harness.close()

        val locked = harness(this, range("X-RESUME-OFFSET" to "0", "X-RESTRICT" to "SKIP,JUMP"))
        locked.open()
        locked.core.play()
        assertTrue(locked.runUntil(5.seconds) { locked.core.interstitial.value != null }, "the asset started")
        assertFalse(locked.core.interstitial.value!!.skippable)
        assertFalse(locked.core.skipInterstitial(), "a skip is refused")
        assertTrue(runCatching { locked.core.seek(Pts(6_000_000), SeekMode.Precise) }.isFailure, "a seek is refused")
        assertNotNull(locked.core.interstitial.value, "the asset plays on")
        locked.close()
    }

    @Test
    fun withInterstitialsOffTheMainContentPlaysStraightThrough() = runTest {
        val harness = harness(this, range(), PlayerConfig(interstitials = false))
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        assertFalse(harness.events.any { it is PlayerEvent.InterstitialStarted })
        assertEquals(framesOf(main), harness.sink.framesPlayed)
        harness.close()
    }
}
