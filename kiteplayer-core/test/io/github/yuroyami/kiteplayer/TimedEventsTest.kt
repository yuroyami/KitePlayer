@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The timed events a stream announces (#702) reach the application as a list for its seek bar and
 * as an event when playback reaches each one, by the rules of the markers: once per pass, again
 * after a seek back, and never for a seek that lands past one.
 */
class TimedEventsTest {

    private val range = HlsDateRange(
        1.seconds, "break-1", "com.example.ad", 1_791_000_001_000L, 2.seconds, null, false,
        mapOf("ID" to "break-1", "CLASS" to "com.example.ad"),
    )
    private val period = PeriodStart(2.seconds, "ad", 2.seconds, 3.seconds)
    private val splice = Scte35Splice(3.seconds, null, Scte35Splice.TIME_SIGNAL, byteArrayOf(0xFC.toByte(), 0x30))

    /** A stream that announces the date range and the Period start at its open, and the splice two seconds later. */
    private fun harness(scope: TestScope) = CoreHarness(
        scope,
        script = MediaScript(
            durationUs = 10_000_000,
            timedEvents = listOf(0L to listOf(period, range), 2_000_000L to listOf(splice)),
        ),
    )

    /** Each announced event with the position the player had reached when it came. */
    private fun TestScope.watch(harness: CoreHarness): MutableList<Pair<TimedEvent, Duration>> {
        val reached = mutableListOf<Pair<TimedEvent, Duration>>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                if (event is PlayerEvent.TimedEventReached) reached += event.event to harness.core.position()
            }
        }
        return reached
    }

    @Test
    fun eachEventFiresOnceAtItsTimeAndTheListHoldsThemInOrder() = runTest {
        val harness = harness(this)
        val reached = watch(harness)
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        // The read-ahead may already hold the splice's part; what is read is listed before it plays.
        assertEquals(listOf<TimedEvent>(range, period), harness.core.timedEvents.value.take(2), "the events of the open, by position")
        assertTrue(reached.isEmpty(), "nothing fired before play")

        harness.core.play()
        harness.run(5.seconds)
        assertEquals(listOf<TimedEvent>(range, period, splice), harness.core.timedEvents.value, "the splice joined when its part was read")
        assertEquals(listOf<TimedEvent>(range, period, splice), reached.map { it.first }, "each once, in order")
        for ((event, at) in reached) {
            assertTrue(at >= event.position && at - event.position <= 40.milliseconds, "$event came at $at, more than a frame late")
        }
        harness.close()
    }

    @Test
    fun aSeekPastAnEventSkipsItAndASeekBackFiresItAgain() = runTest {
        val harness = harness(this)
        val reached = watch(harness)
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        harness.core.play()
        harness.run(1500.milliseconds)
        assertEquals(listOf<TimedEvent>(range), reached.map { it.first })

        // Past the Period start: it does not fire, and the splice ahead of the landing does.
        harness.core.seek(Pts(2_500_000), SeekMode.Precise)
        harness.run(1500.milliseconds)
        assertEquals(listOf<TimedEvent>(range, splice), reached.map { it.first }, "landing past the Period start announced it")

        // Back to the start: every event fires again on the second pass.
        harness.core.seek(Pts(0), SeekMode.Precise)
        harness.run(4.seconds)
        assertEquals(listOf<TimedEvent>(range, splice, range, period, splice), reached.map { it.first })
        harness.close()
    }

    @Test
    fun anEventReadAgainReplacesTheOneWithItsIdentity() {
        val later = range.copy(duration = 30.seconds, attributes = range.attributes + ("END-DATE" to "x"))
        val merged = io.github.yuroyami.kiteplayer.internal.mergeTimedEvents(listOf(range, period), listOf(later, period))
        assertEquals(listOf<TimedEvent>(later, period), merged)
    }

    /** As for a marker at 0: an item that follows without a gap announces what lies at its start (#1238). */
    @Test
    fun anEventAtTheStartFiresForAnItemThatFollowsWithoutAGap() = runTest {
        val start = PeriodStart(0.seconds, "film", 0.seconds, 3.seconds)
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 3_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(start))),
        )
        val reached = watch(harness)
        harness.core.openQueue(listOf(MediaItem("scripted://first"), MediaItem("scripted://second")), 0)
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(1, harness.core.snapshots.value.queueIndex)
        assertEquals(2, reached.size, "$reached")
        harness.close()
    }
}
