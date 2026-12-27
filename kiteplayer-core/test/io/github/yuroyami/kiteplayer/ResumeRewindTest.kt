@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** After a long pause playback goes back some seconds (#1809). */
class ResumeRewindTest {

    private val talk = MediaScript(durationUs = 120_000_000, hasVideo = false)
    /** [ResumeRewind.Speech] with its pauses ten times shorter: a paused player still costs a slow machine real time. */
    private val speech = PlayerConfig(resumeRewind = listOf(ResumeRewind(6.seconds, 5.seconds), ResumeRewind(60.seconds, 15.seconds), ResumeRewind(8_640.seconds, 30.seconds)))

    private suspend fun TestScope.opened(
        item: MediaItem = MediaItem("scripted://talk"),
        config: PlayerConfig = speech,
        script: MediaScript = talk,
    ): CoreHarness {
        val harness = CoreHarness(this, script = script, config = config)
        if (script.hasVideo) harness.attachRenderer()
        harness.core.open(item)
        return harness
    }

    private suspend fun CoreHarness.reach(place: Duration) {
        core.play()
        while (core.position() < place) run(20.milliseconds)
    }

    /** How far back playback went for a pause of [pause], and that nothing of the old place played first. */
    private suspend fun CoreHarness.stepAfter(pause: Duration): Duration {
        core.pause()
        run(100.milliseconds)
        val stood = core.position()
        run(pause)
        assertEquals(stood, core.position(), "nothing moves before the play")
        core.play()
        run(1.milliseconds)
        val first = core.position()
        assertTrue(first <= stood + 5.milliseconds, "$first after $stood")
        run(500.milliseconds)
        assertEquals(PlaybackStatus.Playing, core.snapshots.value.status)
        val now = core.position()
        assertTrue(now - first in 200.milliseconds..600.milliseconds, "plays on from $first and is at $now")
        return stood - first
    }

    private fun about(expected: Duration, actual: Duration) =
        assertTrue(actual in expected - 50.milliseconds..expected + 50.milliseconds, "$actual and not $expected")

    @Test
    fun eachStepOfTheTableIsTaken() = runTest {
        for (script in listOf(talk, MediaScript(durationUs = 120_000_000))) {
            val harness = opened(script = script)
            harness.reach(50.seconds)
            about(Duration.ZERO, harness.stepAfter(5.seconds))
            about(5.seconds, harness.stepAfter(6100.milliseconds))
            about(15.seconds, harness.stepAfter(1.minutes))
            about(15.seconds, harness.stepAfter(2.minutes))
            harness.close()
        }
    }

    @Test
    fun withNoTableItGoesOnWhereItWas() = runTest {
        val harness = opened(config = PlayerConfig())
        harness.reach(20.seconds)
        about(Duration.ZERO, harness.stepAfter(2.minutes))
        assertNull(KitePlayer(harness.core).memento().stoppedAtMillis)
        harness.close()
    }

    @Test
    fun itStopsAtTheStartOfTheItemAndOfItsClip() = runTest {
        for (clip in listOf(null, MediaClip(30.seconds, 60.seconds))) {
            val harness = opened(MediaItem("scripted://talk", clip = clip))
            harness.reach(3.seconds)
            harness.core.pause()
            harness.run(2.minutes)
            harness.core.play()
            harness.run(1.milliseconds)
            assertTrue(harness.core.position() < 50.milliseconds, "${harness.core.position()}")
            harness.close()
        }
    }

    /** A seek lands on a sample or on a picture, which is seldom the exact place that was asked for. */
    @Test
    fun aPlaceBetweenTwoSamplesOrPicturesStaysToo() = runTest {
        for (script in listOf(MediaScript(durationUs = 120_000_000, hasVideo = false), MediaScript(durationUs = 120_000_000))) {
            for (mode in SeekMode.entries) for (paused in listOf(true, false)) {
                val harness = opened(script = script)
                harness.reach(3.seconds)
                if (paused) harness.core.pause()
                harness.run(2.minutes.takeIf { paused } ?: 1.seconds)
                harness.core.seek(Pts(61_733_337), mode)
                harness.core.pause()
                harness.run(1.seconds)
                val landed = harness.core.position()
                harness.run(2.minutes)
                harness.core.play()
                harness.run(1.milliseconds)
                assertTrue(harness.core.position() >= landed - 1.milliseconds, "$mode ${harness.core.position()} after $landed")
                harness.close()
            }
        }
    }

    /** The scripted window can only be of a source that does not seek, as a live list is. */
    @Test
    fun aLiveStreamGoesOnWhereItStood() = runTest {
        for (live in listOf(MediaScript(durationUs = 120_000_000, hasVideo = false, live = true), MediaScript(durationUs = 120_000_000, hasVideo = false, seekable = false, liveWindow = LiveWindow(0.seconds, 100.seconds)))) {
            val harness = opened(script = live)
            harness.reach(20.seconds)
            val seeks = harness.events.count { it is PlayerEvent.SeekCompleted }
            harness.core.pause()
            harness.run(2.minutes)
            harness.core.play()
            harness.run(1.seconds)
            assertTrue(harness.core.position() >= 20.seconds, "${harness.core.position()}")
            assertEquals(seeks, harness.events.count { it is PlayerEvent.SeekCompleted })
            harness.close()
        }
    }

    /** A seek over an ad that has to play first goes on at its target after the ad. */
    @Test
    fun aPlaceBehindAnAdThatPlaysFirstStays() = runTest {
        val range = HlsDateRange(
            20.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_003_000L, null, null, false,
            mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to "scripted://ad", "X-RESTRICT" to "JUMP"),
        )
        val main = MediaScript(durationUs = 120_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range)))
        val harness = CoreHarness(this, script = main, config = speech)
        harness.backend.scriptFor = { if (it.uri.endsWith("ad")) MediaScript(durationUs = 2_000_000, hasVideo = false) else null }
        harness.core.open(MediaItem("scripted://film"))
        harness.reach(2.seconds)
        harness.core.seek(Pts(60_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals("scripted://ad", harness.core.interstitial.value?.assetUri)
        harness.run(3.seconds)
        val stood = harness.core.position() - 60.seconds
        assertTrue(stood in 1.seconds..4.seconds, "$stood")
        about(stood, harness.stepAfter(2.minutes))
        harness.close()
    }

    @Test
    fun aPlaceThatTheViewerChoseStays() = runTest {
        val harness = opened()
        harness.reach(5.seconds)
        harness.core.seek(Pts(40_000_000), SeekMode.Precise)
        harness.reach(42.seconds)
        about(2.seconds, harness.stepAfter(2.minutes))
        // During the pause.
        harness.core.pause()
        harness.run(2.minutes)
        harness.core.seek(Pts(70_000_000), SeekMode.Precise)
        harness.run(2.minutes)
        harness.core.play()
        harness.run(1.milliseconds)
        about(70.seconds, harness.core.position())
        // A seek back below the last one counts from there.
        harness.core.seek(Pts(10_000_000), SeekMode.Precise)
        harness.reach(30.seconds)
        about(15.seconds, harness.stepAfter(2.minutes))
        harness.close()
    }

    @Test
    fun aSecondPauseDoesNotStartTheTimeAgain() = runTest {
        val harness = opened()
        harness.reach(30.seconds)
        harness.core.pause()
        harness.run(54.seconds)
        about(15.seconds, harness.stepAfter(12.seconds))
        harness.close()
    }

    @Test
    fun anAdBeforeThePauseDoesNotPlayAgain() = runTest {
        val harness = CoreHarness(this, script = talk, config = speech)
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") MediaScript(durationUs = 2_000_000, hasVideo = false) else null }
        harness.core.open(MediaItem("scripted://talk", interstitials = listOf(Interstitial(10.seconds, listOf(MediaItem("scripted://ad")), once = false))))
        harness.core.play()
        harness.run(17.seconds)
        assertNull(harness.core.interstitial.value)
        about(5.seconds, harness.stepAfter(2.minutes))
        assertNull(harness.core.interstitial.value)
        harness.close()
    }

    @Test
    fun whatCannotGoBackIsLeftAlone() = runTest {
        val harness = opened(script = MediaScript(durationUs = 120_000_000, hasVideo = false, seekable = false))
        harness.reach(30.seconds)
        about(Duration.ZERO, harness.stepAfter(2.minutes))
        harness.close()
    }

    @Test
    fun theNextItemDoesNotKnowThePauseOfTheOneBefore() = runTest {
        val harness = CoreHarness(this, script = talk, config = speech)
        harness.core.openQueue(listOf(MediaItem("scripted://a"), MediaItem("scripted://b", startPosition = 40.seconds)), 0)
        harness.reach(20.seconds)
        harness.core.pause()
        harness.run(2.minutes)
        harness.core.queueNext()
        harness.core.play()
        harness.run(1.milliseconds)
        about(40.seconds, harness.core.position())
        harness.close()
    }

    @Test
    fun aSleepTimerIsAPauseToo() = runTest {
        val harness = opened()
        harness.reach(10.seconds)
        KitePlayer(harness.core).setSleepTimer(SleepTimer.After(10.seconds))
        harness.run(12.seconds)
        assertEquals(PlaybackStatus.Paused, harness.core.snapshots.value.status)
        val stood = harness.core.position()
        harness.run(2.minutes)
        harness.core.play()
        harness.run(1.milliseconds)
        about(stood - 15.seconds, harness.core.position())
        harness.close()
    }

    @Test
    fun aSavedPlaceCountsFromWhenItWasLeft() = runTest {
        val first = opened()
        first.reach(50.seconds)
        first.core.pause()
        first.run(100.milliseconds)
        val memento = KitePlayer(first.core).memento()
        val left = assertNotNull(memento.stoppedAtMillis)
        assertTrue(Clock.System.now().toEpochMilliseconds() - left in 0..600_000)
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
        first.close()

        for ((ago, back) in listOf(2.days to 30.seconds, Duration.ZERO to Duration.ZERO)) {
            val second = CoreHarness(this, script = talk, config = speech)
            val player = KitePlayer(second.core)
            player.restore(memento.copy(stoppedAtMillis = left - ago.inWholeMilliseconds))
            about(memento.position, second.core.position())
            assertEquals(left - ago.inWholeMilliseconds, player.memento().stoppedAtMillis, "saved again before it played")
            second.core.play()
            second.run(1.milliseconds)
            about(memento.position - back, second.core.position())
            second.close()
        }
    }

    @Test
    fun theStepsAreChecked() {
        assertFailsWith<IllegalArgumentException> { ResumeRewind(Duration.ZERO, 1.seconds) }
        assertFailsWith<IllegalArgumentException> { ResumeRewind(1.seconds, (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { ResumeRewind(1.seconds, Duration.INFINITE) }
        assertEquals(ResumeRewind(60.seconds, 5.seconds), ResumeRewind.ofMillis(60_000, 5_000))
        assertEquals(emptyList(), PlayerConfig().resumeRewind)
        assertEquals(listOf(60 to 5, 600 to 15, 86_400 to 30), ResumeRewind.Speech.map { it.after.inWholeSeconds.toInt() to it.back.inWholeSeconds.toInt() })
    }
}
