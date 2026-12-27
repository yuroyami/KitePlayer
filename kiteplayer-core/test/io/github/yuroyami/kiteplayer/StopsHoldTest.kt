@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.spi.SourceEditionPart
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What else happens while playback stands at a marker (#1814) or in the silence between two rounds (#1763). */
class StopsHoldTest {
    private val sound = MediaScript(durationUs = 10_000_000, hasVideo = false)
    private val short = MediaScript(durationUs = 2_000_000, hasVideo = false)
    private val variants = listOf(StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080), StreamVariant(index = 1, bitrate = 800_000, width = 640, height = 360))

    private fun stop(at: Duration, id: String = "stop", resumeAfter: Duration? = null) = Marker(at, id, stops = true, resumeAfter = resumeAfter)

    private val CoreHarness.now get() = core.snapshots.value
    private fun CoreHarness.reached() = events.filterIsInstance<PlayerEvent.MarkerReached>().map { it.marker.id }

    private suspend fun TestScope.opened(
        script: MediaScript,
        items: List<MediaItem> = listOf(MediaItem("scripted://a")),
        scriptFor: ((MediaItem) -> MediaScript?)? = null,
    ): CoreHarness {
        val harness = CoreHarness(this, script = script)
        if (script.hasVideo) harness.attachRenderer()
        harness.backend.scriptFor = scriptFor
        harness.core.openQueue(items, 0)
        return harness
    }

    private suspend fun CoreHarness.section(a: Duration?, b: Duration?, rounds: LoopRounds?) {
        val reply = CompletableDeferred<Unit>()
        core.post(CoreCommand.SetAbLoop(a, b, reply, rounds))
        reply.await()
    }

    private suspend fun CoreHarness.repeat(mode: LoopMode, rounds: LoopRounds?) {
        val reply = CompletableDeferred<Unit>()
        core.post(CoreCommand.SetLoop(mode, reply, rounds))
        reply.await()
    }

    private suspend fun CoreHarness.ended() {
        close()
        assertEquals(0, ledger.liveCount)
    }

    @Test
    fun aLoopSwitchedOffInTheSilenceAtTheEndLetsTheQueueGoOn() = runTest {
        for (mode in listOf(LoopMode.Off, LoopMode.All, null)) {
            val harness = opened(short, listOf(MediaItem("scripted://a"), MediaItem("scripted://b")))
            if (mode == null) harness.section(1.seconds, null, LoopRounds(count = 3, pause = 10.seconds)) else harness.repeat(LoopMode.One, LoopRounds(count = 3, pause = 10.seconds))
            harness.core.play()
            harness.run(4.seconds)
            assertEquals(1, harness.now.loopRound)
            if (mode == null) harness.section(null, null, null) else harness.repeat(mode, null)
            harness.run(1.seconds)
            assertEquals(1, harness.now.queueIndex, "$mode")
            assertEquals(PlaybackStatus.Playing, harness.now.status)
            harness.ended()
        }
    }

    @Test
    fun anItemPlaysAgainAfterItsLoopWasSwitchedOffInTheSilence() = runTest {
        val harness = opened(short)
        harness.repeat(LoopMode.One, LoopRounds(pause = 10.seconds))
        harness.core.play()
        harness.run(4.seconds)
        harness.repeat(LoopMode.Off, null)
        harness.run(20.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.ended()
    }

    @Test
    fun anItemOpenedAgainAtTheMarkerStillStandsThereAndGoesOn() = runTest {
        for (video in listOf(true, false)) {
            val script = MediaScript(durationUs = 10_000_000, hasVideo = video, variants = variants)
            val waits = opened(script)
            waits.core.setMarkers(listOf(stop(2.seconds, resumeAfter = 5.seconds)))
            waits.core.play()
            waits.run(3.seconds)
            waits.core.selectVariant(1)
            waits.run(1.seconds)
            assertEquals("stop", waits.now.stoppedAtMarker?.id)
            waits.run(5.seconds)
            assertEquals(PlaybackStatus.Playing, waits.now.status, "it goes on by itself after its time")
            assertEquals(listOf("stop"), waits.reached())
            waits.ended()

            val holds = opened(script)
            holds.core.setMarkers(listOf(stop(2.seconds)))
            holds.core.play()
            holds.run(3.seconds)
            holds.core.selectVariant(1)
            holds.run(1.seconds)
            assertEquals("stop", holds.now.stoppedAtMarker?.id)
            holds.core.play()
            holds.run(1.seconds)
            assertEquals(PlaybackStatus.Playing, holds.now.status, "one play is enough")
            assertEquals(listOf("stop"), holds.reached())
            holds.ended()
        }
    }

    @Test
    fun theNextRoundFollowsWhenTheItemOpenedAgainInTheSilence() = runTest {
        val harness = opened(MediaScript(durationUs = 10_000_000, hasVideo = false, variants = variants))
        harness.section(1.seconds, 2.seconds, LoopRounds(count = 3, pause = 5.seconds))
        harness.core.play()
        harness.run(3.seconds)
        harness.core.selectVariant(1)
        harness.run(1.seconds)
        assertEquals(1, harness.now.loopRound)
        harness.run(3500.milliseconds)
        assertEquals(2, harness.now.loopRound)
        harness.run(20.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.ended()
    }

    @Test
    fun aPhotoStopsAtTheMarkerAndNotAtItsFirstPicture() = runTest {
        val harness = opened(MediaScript(durationUs = 40_000, hasAudio = false, videoIsPicture = true), listOf(MediaItem("scripted://photo", stillDuration = 5.seconds)))
        harness.core.setMarkers(listOf(stop(2.seconds, resumeAfter = 2.seconds)))
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        assertEquals(emptyList(), harness.reached())
        harness.run(2.seconds)
        assertEquals("stop", harness.now.stoppedAtMarker?.id)
        assertTrue((harness.core.position() - 2.seconds).absoluteValue < 60.milliseconds, "${harness.core.position()}")
        harness.run(2.seconds)
        assertTrue((harness.core.position() - 3.seconds).absoluteValue < 60.milliseconds, "${harness.core.position()}")
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.ended()
    }

    @Test
    fun aSeekToTheMarkerPlaysOn() = runTest {
        for (script in listOf(sound, MediaScript(durationUs = 10_000_000), MediaScript(durationUs = 10_000_000, hasAudio = false))) {
            for (at in listOf(5_000_000L, 5_013_337L)) for (mode in SeekMode.entries) {
                val harness = opened(script)
                harness.core.setMarkers(listOf(stop(Pts(at).asDuration)))
                harness.core.play()
                harness.run(1.seconds)
                harness.core.seek(Pts(at), mode)
                harness.run(1.seconds)
                assertEquals(PlaybackStatus.Playing, harness.now.status, "$at $mode sound=${script.hasAudio} picture=${script.hasVideo}")
                harness.ended()
            }
        }
    }

    @Test
    fun anAdInsideTheSectionKeepsItsRounds() = runTest {
        val harness = opened(sound, listOf(MediaItem("scripted://film", interstitials = listOf(Interstitial(1500.milliseconds, listOf(MediaItem("scripted://ad"))))))) {
            if (it.uri.endsWith("ad")) MediaScript(durationUs = 1_000_000, hasVideo = false) else null
        }
        harness.section(1.seconds, 2.seconds, LoopRounds(count = 3))
        harness.core.play()
        val rounds = mutableListOf<Int>()
        repeat(100) {
            harness.run(100.milliseconds)
            harness.now.loopRound?.let { if (rounds.lastOrNull() != it) rounds += it }
        }
        assertEquals(listOf(1, 2, 3), rounds)
        harness.ended()
    }

    @Test
    fun aMarkerWhereOnePartOfAnEditionFollowsAnotherStops() = runTest {
        fun part(startUs: Long, endUs: Long) = SourceEditionPart(Pts(startUs), Pts(endUs), null, false, null, null)
        val edition = SourceEdition(
            uid = 1L, title = "cut", isDefault = true, isHidden = false, isOrdered = true, chapters = emptyList(),
            parts = listOf(part(0L, 1_000_000L), part(3_000_000L, 5_000_000L)),
        )
        for (video in listOf(true, false)) {
            val harness = opened(MediaScript(durationUs = 6_000_000, hasVideo = video, editions = listOf(edition)))
            harness.core.setMarkers(listOf(stop(1.seconds, "between"), stop(1100.milliseconds, "after")))
            for (lap in 1..2) {
                harness.core.play()
                harness.run(3.seconds)
                assertEquals("between", harness.now.stoppedAtMarker?.id)
                assertTrue((harness.core.position() - 1.seconds).absoluteValue < 45.milliseconds, "${harness.core.position()}")
                harness.core.play()
                harness.run(3.seconds)
                assertEquals("after", harness.now.stoppedAtMarker?.id)
                harness.core.seek(Pts(500_000), SeekMode.Precise)
            }
            harness.core.setMarkers(listOf(stop(1.seconds, "goes on", resumeAfter = 1.seconds)))
            harness.core.play()
            harness.run(2.seconds)
            assertTrue((harness.core.position() - 1500.milliseconds).absoluteValue < 200.milliseconds, "${harness.core.position()}")
            harness.ended()
        }
    }

    @Test
    fun aMarkerWhereOneRunOfAStreamFollowsAnotherStops() = runTest {
        val listed = List(3) { SourceRun("r$it", Pts(2_000_000L)) }
        fun run(index: Int) = MediaScript(durationUs = 2_000_000, hasVideo = false, videoCodec = "codec-$index", streamRuns = { SourceRuns(listed, index, Pts(2_000_000L), live = false) })
        val harness = opened(run(0)) { item -> run(listed.indexOfFirst { it.key == item.demux.streamRun }.coerceAtLeast(0)) }
        harness.core.setMarkers(listOf(stop(2.seconds, "first"), stop(4.seconds, "second")))
        harness.core.play()
        harness.run(4.seconds)
        assertEquals("first", harness.now.stoppedAtMarker?.id)
        harness.core.play()
        harness.run(4.seconds)
        assertEquals("second", harness.now.stoppedAtMarker?.id)
        harness.core.play()
        harness.run(4.seconds)
        assertEquals(PlaybackStatus.Ended, harness.now.status)
        harness.ended()
    }

    @Test
    fun aSectionThatEndsWithTheItemHasItsSilencesAndItsLastPause() = runTest {
        for (last in listOf(false, true)) {
            val harness = opened(short)
            harness.section(1.seconds, 2.seconds, LoopRounds(count = 3, pause = 1.seconds, pausesAfterLast = last))
            harness.core.play()
            harness.run(2500.milliseconds)
            assertEquals(1, harness.now.loopRound)
            assertEquals(false, harness.now.status.isActive, "the silence after the first round")
            harness.run(2.seconds)
            assertEquals(2, harness.now.loopRound)
            assertEquals(false, harness.now.status.isActive, "the silence after the second round")
            harness.run(1.seconds)
            assertEquals(3, harness.now.loopRound)
            harness.run(3.seconds)
            assertNull(harness.now.loopRound)
            assertEquals(if (last) PlaybackStatus.Paused else PlaybackStatus.Ended, harness.now.status)
            harness.ended()
        }
    }

    @Test
    fun aRepeatedItemCountsItsRoundsWithAMarkerAtItsEnd() = runTest {
        val harness = opened(short, listOf(MediaItem("scripted://a"), MediaItem("scripted://b")))
        harness.core.setMarkers(listOf(stop(2.seconds)))
        harness.repeat(LoopMode.One, LoopRounds(count = 2))
        harness.core.play()
        harness.run(3.seconds)
        assertEquals("stop", harness.now.stoppedAtMarker?.id)
        assertEquals(1, harness.now.loopRound)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(2, harness.now.loopRound)
        harness.run(2.seconds)
        assertEquals("stop", harness.now.stoppedAtMarker?.id)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(1, harness.now.queueIndex, "the queue goes on after the last round")
        harness.ended()
    }

    @Test
    fun anItemPlaysAgainAfterItsLoopWasSwitchedOffDuringAPauseInTheSilence() = runTest {
        val harness = opened(short)
        harness.repeat(LoopMode.One, LoopRounds(count = 3, pause = 2.seconds))
        harness.core.play()
        harness.run(2500.milliseconds)
        harness.core.pause()
        harness.repeat(LoopMode.Off, null)
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.ended()
    }

    @Test
    fun aLoopThatPlaybackDidNotReachStaysWithItsItem() = runTest {
        for (section in listOf(true, false)) {
            val harness = opened(sound, listOf(MediaItem("scripted://a"), MediaItem("scripted://b")))
            if (section) harness.section(8.seconds, 9.seconds, LoopRounds(count = 2)) else harness.repeat(LoopMode.One, LoopRounds(count = 2))
            harness.core.queueNext()
            assertNull(harness.now.loopRounds, "section=$section")
            assertNull(harness.now.abLoopA)
            harness.ended()
        }
    }

    @Test
    fun theNextItemPlaysWhenItIsAskedForInTheSilence() = runTest {
        for (removes in listOf(false, true)) {
            val harness = opened(sound, listOf(MediaItem("scripted://a"), MediaItem("scripted://b")))
            harness.section(1.seconds, 2.seconds, LoopRounds(pause = 10.seconds))
            harness.core.play()
            harness.run(3.seconds)
            if (removes) harness.core.removeFromQueue(0) else harness.core.queueNext()
            harness.run(1.seconds)
            assertEquals(PlaybackStatus.Playing, harness.now.status)
            assertNull(harness.now.loopRound)
            harness.ended()
        }
    }

    @Test
    fun aSeekTheMediaRefusesLeavesTheWaitAlone() = runTest {
        val harness = opened(MediaScript(durationUs = 10_000_000, hasVideo = false, seekable = false))
        harness.core.setMarkers(listOf(stop(2.seconds, resumeAfter = 3.seconds)))
        harness.core.play()
        harness.run(3.seconds)
        assertFailsWith<UnsupportedOperationException> { harness.core.seek(Pts(1_000_000), SeekMode.Precise) }
        assertEquals("stop", harness.now.stoppedAtMarker?.id)
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        harness.ended()
    }
}
