package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The previous button of a music player as one call (#1760). */
class PreviousOrRestartTest {

    private suspend fun CoreHarness.playFrom(player: KitePlayer, index: Int) {
        attachRenderer()
        player.openQueue(List(2) { MediaItem("scripted://song$it") }, index)
        player.play()
    }

    @Test
    fun aPressInTheMiddleStartsTheSongAgainAndASecondOneGoesBack() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        harness.playFrom(player, index = 1)
        harness.run(10.seconds)
        player.previousOrRestart()
        harness.run(200.milliseconds)
        assertEquals(1, player.state.value.queueIndex)
        assertTrue(player.position() < 1.seconds, "at ${player.position()}")
        player.previousOrRestart()
        assertEquals(0, player.state.value.queueIndex)
        harness.close()
    }

    /** A button starts a coroutine for each press, so the second one can come before the first is done. */
    @Test
    fun aQuickDoublePressGoesBackOne() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        harness.playFrom(player, index = 1)
        harness.run(10.seconds)
        val first = launch { player.previousOrRestart() }
        harness.run(5.milliseconds)
        val second = launch { player.previousOrRestart() }
        harness.run(1.seconds)
        first.join()
        second.join()
        assertEquals(0, player.state.value.queueIndex)
        harness.close()
    }

    @Test
    fun theFirstSongStartsAgain() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        harness.playFrom(player, index = 0)
        harness.run(2.seconds)
        player.previousOrRestart()
        harness.run(200.milliseconds)
        assertEquals(0, player.state.value.queueIndex)
        assertTrue(player.position() < 1.seconds, "at ${player.position()}")
        harness.close()
    }

    @Test
    fun aLiveChannelGoesBackAtTheFirstPress() = runTest {
        val live = MediaScript(durationUs = 30_000_000, seekable = false, liveWindow = LiveWindow(0.seconds, 28.seconds))
        val harness = CoreHarness(this, script = live)
        val player = KitePlayer(harness.core)
        harness.playFrom(player, index = 1)
        harness.run(10.seconds)
        assertTrue(player.progress.value.liveWindow != null)
        player.previousOrRestart()
        assertEquals(0, player.state.value.queueIndex)
        harness.close()
    }
}
