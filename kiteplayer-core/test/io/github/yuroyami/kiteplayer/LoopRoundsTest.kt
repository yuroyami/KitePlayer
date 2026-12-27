@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** A loop that plays a number of rounds, with a pause and a change of speed between them (#1763). */
class LoopRoundsTest {

    private val sound = MediaScript(durationUs = 4_000_000, hasVideo = false)
    private val film = MediaScript(durationUs = 4_000_000)

    /** The scripted sound ends on a whole buffer. */
    private fun framesOf(script: MediaScript): Long =
        (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs * script.audioBufferFrames

    /** What a seek to [a] hands the device up to the end: the scripted file lays its buffers out from there. */
    private suspend fun TestScope.framesFromSeekTo(script: MediaScript, a: Duration): Long {
        val harness = CoreHarness(this, script = script)
        harness.open()
        harness.core.seek(Pts(a.inWholeMicroseconds), SeekMode.Precise)
        harness.core.play()
        harness.run(10.seconds)
        return harness.sink.framesPlayed.also { harness.close() }
    }

    private fun state(harness: CoreHarness): PlayerSnapshot = harness.core.snapshots.value

    private suspend fun CoreHarness.loopRounds(a: Duration?, b: Duration?, rounds: LoopRounds?) {
        val reply = CompletableDeferred<Unit>()
        core.post(CoreCommand.SetAbLoop(a, b, reply, rounds))
        reply.await()
    }

    private suspend fun CoreHarness.repeat(rounds: LoopRounds) {
        val reply = CompletableDeferred<Unit>()
        core.post(CoreCommand.SetLoop(LoopMode.One, reply, rounds))
        reply.await()
    }

    /** One reading each 5 ms over [span]. */
    private class Reading(val at: Duration, val position: Duration, val status: PlaybackStatus, val round: Int?, val speed: Double)

    private suspend fun CoreHarness.watch(span: Duration): List<Reading> {
        val readings = mutableListOf<Reading>()
        var waited = Duration.ZERO
        while (waited < span) {
            run(5.milliseconds)
            waited += 5.milliseconds
            val now = core.snapshots.value
            readings += Reading(waited, core.position(), now.status, now.loopRound, now.speed)
        }
        return readings
    }

    private fun List<Reading>.rounds(): List<Int> = mapNotNull { it.round }.distinct()

    private fun List<Reading>.wraps(): Int = zipWithNext().count { (last, now) -> now.position < last.position - 500.milliseconds }

    @Test
    fun threeRoundsPlayWithNoGapAndPlaybackGoesOnPastB() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 3))
        harness.core.play()
        val readings = harness.watch(7.seconds)
        assertEquals(listOf(1, 2, 3), readings.rounds())
        assertNull(readings.first().round, "the section has not started")
        assertEquals(2, readings.wraps())
        // The first second, three times the section and the rest of the item.
        val expected = 3 * 48_000L + framesFromSeekTo(sound, 1.seconds)
        assertTrue(harness.sink.framesPlayed - expected in -16L..16L, "${harness.sink.framesPlayed}")
        assertEquals(listOf("open", "resume", "start"), harness.sink.calls.take(3))
        assertEquals(1, harness.sink.calls.count { it == "start" })
        assertEquals(0L, harness.core.stats.value.audioUnderruns)
        val end = state(harness)
        assertEquals(PlaybackStatus.Ended, end.status)
        assertNull(end.abLoopA)
        assertNull(end.loopRounds)
        assertNull(end.loopRound)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aSilenceFollowsEachRoundButTheLast() = runTest {
        for (script in listOf(sound, film)) {
            val harness = CoreHarness(this, script = script)
            if (script.hasVideo) harness.openWithRenderer() else harness.open()
            harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 3, pause = 700.milliseconds))
            harness.core.play()
            val readings = harness.watch(8_500.milliseconds)
            assertEquals(listOf(1, 2, 3), readings.rounds())
            val stops = readings.zipWithNext().filter { (last, now) -> last.status == PlaybackStatus.Playing && now.status == PlaybackStatus.Paused }
            assertEquals(2, stops.size)
            for ((_, stop) in stops) {
                assertTrue((stop.position - 2.seconds).absoluteValue <= 40.milliseconds, "the sound ended at ${stop.position}")
                val back = readings.first { it.at > stop.at && it.status == PlaybackStatus.Playing }
                assertTrue(back.at - stop.at in 690.milliseconds..900.milliseconds, "it was silent for ${back.at - stop.at}")
                assertTrue((back.position - 1.seconds).absoluteValue <= 60.milliseconds, "the round starts at ${back.position}")
            }
            assertEquals(PlaybackStatus.Ended, state(harness).status)
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun eachRoundIsFasterUntilTheEndSpeed() = runTest {
        for (pause in listOf(Duration.ZERO, 200.milliseconds)) {
            val harness = CoreHarness(this, script = sound)
            harness.open()
            harness.loopRounds(1.seconds, 3.seconds, LoopRounds(count = 5, pause = pause, speedStep = 0.2, endSpeed = 1.5))
            harness.core.play()
            val readings = harness.watch(11.seconds)
            val speeds = (1..5).map { round -> readings.last { it.round == round }.speed }
            assertEquals(listOf(1.0, 1.2, 1.4, 1.5, 1.5), speeds)
            val lengths = (2..4).map { round -> readings.count { it.round == round && it.status == PlaybackStatus.Playing } * 5 }
            for ((length, wanted) in lengths.zip(listOf(1_667, 1_429, 1_333))) {
                assertTrue(length in wanted - 70..wanted + 70, "a round took $length ms instead of $wanted")
            }
            assertEquals(1.5, state(harness).speed, "the speed stays")
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun afterTheLastRoundPlaybackPausesAtB() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 2, pausesAfterLast = true))
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Paused, state(harness).status)
        assertEquals(false, state(harness).playRequested)
        assertTrue((harness.core.position() - 2.seconds).absoluteValue <= 2.milliseconds, "${harness.core.position()}")
        assertNull(state(harness).abLoopA, "the loop is over")
        harness.core.play()
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        val expected = 2 * 48_000L + framesFromSeekTo(sound, 1.seconds)
        assertTrue(harness.sink.framesPlayed - expected in -16L..16L, "${harness.sink.framesPlayed}")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aRepeatedItemTakesRoundsToo() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000, hasVideo = false))
        harness.open()
        harness.repeat(LoopRounds(count = 3))
        harness.core.play()
        val readings = harness.watch(5.seconds)
        assertEquals(listOf(1, 2, 3), readings.rounds())
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertEquals(LoopMode.Off, state(harness).loop)
        assertTrue(harness.sink.framesPlayed - 3 * framesOf(MediaScript(durationUs = 1_000_000, hasVideo = false)) in -16L..16L, "${harness.sink.framesPlayed}")
        assertEquals(3, harness.events.count { it is PlayerEvent.Ended })
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aRepeatedItemWaitsAtItsEndBetweenRounds() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000, hasVideo = false))
        harness.open()
        harness.repeat(LoopRounds(count = 2, pause = 1.seconds, pausesAfterLast = true))
        harness.core.play()
        val readings = harness.watch(5.seconds)
        assertEquals(listOf(1, 2), readings.rounds())
        val ended = readings.first { it.status == PlaybackStatus.Ended }.at
        val again = readings.first { it.at > ended && it.status == PlaybackStatus.Playing }.at
        assertTrue(again - ended in 990.milliseconds..1_200.milliseconds, "it waited ${again - ended}")
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertEquals(false, state(harness).playRequested)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aSectionUpToTheEndHasRoundsToo() = runTest {
        for (pause in listOf(Duration.ZERO, 500.milliseconds)) {
            val harness = CoreHarness(this, script = sound)
            harness.open()
            harness.loopRounds(3.seconds, null, LoopRounds(count = 3, pause = pause))
            harness.core.play()
            val readings = harness.watch(9.seconds)
            assertEquals(listOf(1, 2, 3), readings.rounds())
            assertEquals(2, readings.wraps())
            assertEquals(PlaybackStatus.Ended, state(harness).status)
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun aSeekOutOfTheSectionEndsTheLoopAndOneInsideDoesNot() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 5))
        harness.core.seek(Pts(1_000_000), SeekMode.Precise)
        harness.core.play()
        harness.run(1_500.milliseconds)
        assertEquals(2, state(harness).loopRound)
        harness.core.seek(Pts(1_200_000), SeekMode.Precise)
        harness.run(100.milliseconds)
        assertEquals(2, state(harness).loopRound)
        harness.core.seek(Pts(2_500_000), SeekMode.Precise)
        harness.run(100.milliseconds)
        assertNull(state(harness).loopRound)
        assertNull(state(harness).abLoopA)
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aNewItemEndsTheLoopAndOneSetBeforeTheFirstItemStays() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 5))
        harness.open()
        assertEquals(LoopRounds(count = 5), state(harness).loopRounds)
        harness.core.play()
        harness.run(1_500.milliseconds)
        assertEquals(1, state(harness).loopRound)
        harness.core.stop()
        harness.open()
        assertNull(state(harness).loopRounds)
        assertNull(state(harness).abLoopA)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun playPauseAndAClearedLoopInTheSilence() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(pause = 10.seconds))
        harness.core.play()
        harness.run(2_500.milliseconds)
        assertEquals(PlaybackStatus.Paused, state(harness).status)
        assertNull(state(harness).stoppedAtMarker)
        // A play starts the next round at once.
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(2, state(harness).loopRound)
        assertTrue(harness.core.position() in 1_300.milliseconds..1_510.milliseconds, "${harness.core.position()}")
        harness.run(1.seconds)
        // A pause holds the player past the silence.
        harness.core.pause()
        harness.run(20.seconds)
        assertEquals(PlaybackStatus.Paused, state(harness).status)
        harness.core.play()
        harness.run(1_500.milliseconds)
        assertEquals(3, state(harness).loopRound)
        assertEquals(PlaybackStatus.Paused, state(harness).status)
        // Without the loop, playback goes on past B.
        harness.loopRounds(null, null, null)
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertTrue(harness.core.position() in 2_800.milliseconds..3_010.milliseconds, "${harness.core.position()}")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aSeekInTheSilencePlaysOnFromThere() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(pause = 10.seconds))
        harness.core.play()
        harness.run(2_500.milliseconds)
        harness.core.seek(Pts(1_500_000), SeekMode.Precise)
        harness.run(200.milliseconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertEquals(1, state(harness).loopRound)
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Paused, state(harness).status, "the silence comes at B again")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun theNextItemOfTheQueueFollowsTheLastRound() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false))
        harness.core.openQueue(listOf(MediaItem("a"), MediaItem("b")), 0)
        harness.repeat(LoopRounds(count = 2))
        harness.core.play()
        val readings = harness.watch(5.seconds)
        assertEquals(listOf(1, 2), readings.rounds())
        assertEquals(1, state(harness).queueIndex)
        assertEquals(LoopMode.Off, state(harness).loop)
        assertEquals(1, harness.sink.calls.count { it == "start" }, "the item followed with no gap")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aMementoHoldsNoLoopWithRounds() = runTest {
        val harness = CoreHarness(this, script = sound)
        val player = KitePlayer(harness.core)
        harness.open()
        player.setAbLoop(1.seconds, 2.seconds, LoopRounds(count = 2))
        harness.run(100.milliseconds)
        assertNull(player.memento()?.abLoopA)
        player.setAbLoop(1.seconds, 2.seconds)
        harness.run(100.milliseconds)
        assertEquals(1.seconds, player.memento()?.abLoopA)
        assertFailsWith<IllegalArgumentException> { player.setLoop(LoopMode.All, LoopRounds(count = 2)) }
        harness.close()
    }

    @Test
    fun roundsRefuseWhatNoLoopCanDo() {
        assertFailsWith<IllegalArgumentException> { LoopRounds(count = 0) }
        assertFailsWith<IllegalArgumentException> { LoopRounds(pause = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { LoopRounds(speedStep = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { LoopRounds(endSpeed = 9.0) }
        assertEquals(0.8, LoopRounds(speedStep = -0.1, endSpeed = 0.8).speedAfter(0.85))
        assertEquals(2.0, LoopRounds(speedStep = 0.1, endSpeed = 1.5).speedAfter(2.0), "a speed past the end stays")
        assertEquals(4.0, LoopRounds(speedStep = 1.0).speedAfter(3.5))
    }

    @Test
    fun theSilenceOfARepeatedItemSaysThatItGoesOn() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.repeat(LoopRounds(count = 2, pause = 2.seconds))
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertEquals(PauseReason.LoopRounds, state(harness).pauseReason)
        assertTrue(state(harness).resumesByItself)
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertNull(state(harness).pauseReason)
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertNull(state(harness).pauseReason, "the last round is a plain end")
        harness.close()
    }

    @Test
    fun aRefusedStepInTheSilenceKeepsTheNextRound() = runTest {
        val harness = CoreHarness(this, script = sound)
        harness.open()
        harness.loopRounds(1.seconds, 2.seconds, LoopRounds(count = 2, pause = 1.seconds))
        harness.core.play()
        harness.run(2_300.milliseconds)
        assertEquals(PlaybackStatus.Paused, state(harness).status)
        assertFailsWith<UnsupportedOperationException> { harness.core.stepFrame() }
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertEquals(2, state(harness).loopRound)
        harness.close()
    }
}
