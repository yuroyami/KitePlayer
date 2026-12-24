package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/** Media that refuses a seek, with nothing broken, plays on (#1796). */
class SeekRefusalTest {

    /** The way back is allowed, so playback goes on from where it was. */
    @Test
    fun oneRefusedSeekLeavesPlaybackWhereItWas() = runTest {
        for (playing in listOf(true, false)) {
            val faults = FaultPlan()
            val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000), faults = faults)
            val player = KitePlayer(harness.core)
            harness.openWithRenderer()
            player.play()
            harness.run(1.seconds)
            if (!playing) player.pause()
            harness.run(100.milliseconds)
            assertTrue(player.state.value.seekable)
            val before = player.position()

            faults.seeksRefused = 1
            assertFailsWith<UnsupportedOperationException> { player.seek(6.seconds) }
            val after = player.position()
            assertTrue(after in before - 50.milliseconds..before + 200.milliseconds, "playing $playing: from $before to $after")
            assertNull(harness.core.snapshots.value.error)
            harness.run(100.milliseconds)
            assertEquals(false, player.state.value.seekable, "a control hides its seek bar")
            assertEquals(if (playing) PlaybackStatus.Playing else PlaybackStatus.Paused, player.state.value.status)
            assertFailsWith<UnsupportedOperationException> { player.seek(2.seconds) }

            player.play()
            harness.run(1.seconds)
            assertTrue(player.position() in after + 800.milliseconds..after + 1_300.milliseconds, "it plays on: ${player.position()}")
            harness.run(10.seconds)
            assertEquals(PlaybackStatus.Ended, player.state.value.status)
            harness.close()
        }
    }

    /** The way back is refused too, so playback goes on from where the reads stand. */
    @Test
    fun aFileThatRefusesTheWayBackPlaysOnFromItsReads() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), faults = faults)
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        player.play()
        harness.run(1.seconds)
        val before = player.position()
        faults.seeksRefused = 2
        assertFailsWith<UnsupportedOperationException> { player.seek(6.seconds) }
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        assertTrue(player.position() > before + 900.milliseconds, "it plays on: ${player.position()}")
        assertEquals(2, harness.source.seeks, "it is asked for the target and for the way back")
        harness.close()
    }

    /** A picture file reads nothing for a seek: the picture stays, and the five seconds count from the target. */
    @Test
    fun aSeekInAPictureFileMovesItsTimeOnly() = runTest {
        val script = MediaScript(
            durationUs = 5_000_000,
            videoTimestampsUs = listOf(0L),
            videoKeyframesUs = setOf(0L),
            hasAudio = false,
            videoIsPicture = true,
        )
        val harness = CoreHarness(this, script = script)
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        val shown = harness.renderer!!.count
        for (playing in listOf(false, true)) {
            if (playing) player.play()
            player.seek(2.seconds)
            assertEquals(2.seconds, player.position())
            if (!playing) harness.run(1.seconds)
        }
        harness.run(1.seconds)
        assertTrue(player.position() in 2_800.milliseconds..3_100.milliseconds, "its time runs on: ${player.position()}")
        harness.run(1_800.milliseconds)
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        harness.run(500.milliseconds)
        assertEquals(PlaybackStatus.Ended, player.state.value.status, "three seconds were left")
        assertEquals(0, harness.source.seeks, "the file was never asked")
        assertEquals(shown, harness.renderer!!.count, "the picture was not drawn again")
        // Back from the end, it stands again.
        player.pause()
        player.seek(1.seconds)
        assertEquals(PlaybackStatus.Paused, player.state.value.status)
        harness.close()
    }

    /** A viewer who goes back from the end of such a file finds it still ended, and not failed. */
    @Test
    fun aRefusedSeekAfterTheEndLeavesTheItemEnded() = runTest {
        for (refusals in listOf(1, 2)) {
            val faults = FaultPlan()
            val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000), faults = faults)
            val player = KitePlayer(harness.core)
            harness.openWithRenderer()
            player.play()
            harness.run(3.seconds)
            assertEquals(PlaybackStatus.Ended, player.state.value.status)
            val end = player.position()
            faults.seeksRefused = refusals
            assertFailsWith<UnsupportedOperationException> { player.seek(500.milliseconds) }
            harness.run(1.seconds)
            assertEquals(PlaybackStatus.Ended, player.state.value.status, "after $refusals refusals")
            assertNull(player.state.value.error)
            assertTrue((player.position() - end).absoluteValue < 50.milliseconds, "from $end to ${player.position()}")
            harness.close()
        }
    }
}
