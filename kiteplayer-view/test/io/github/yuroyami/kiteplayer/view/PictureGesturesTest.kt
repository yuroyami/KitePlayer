package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.cbrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pointer and the wheel of a mouse over the picture (#1698, #1699). */
@OptIn(ExperimentalCoroutinesApi::class)
class PictureGesturesTest {
    private fun film() = ScriptedControlsPlayer(playingSnapshot(duration = 100).copy(media = MediaItem("film.mkv")))

    private fun TestScope.after(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun thePointerHidesWithTheControlsWhileTheFilmPlays() = runTest {
        val player = film()
        val model = controlsModel(player)
        runCurrent()
        assertFalse(model.state.value.hidesPointer)
        after(3_100)
        assertFalse(model.state.value.visible)
        assertTrue(model.state.value.hidesPointer)
        // A move.
        model.poke()
        assertFalse(model.state.value.hidesPointer)
        // An open menu.
        model.hold(true)
        after(10_000)
        assertFalse(model.state.value.hidesPointer)
        model.hold(false)
        after(3_100)
        assertTrue(model.state.value.hidesPointer)
        player.state.value = player.state.value.copy(playRequested = false, status = PlaybackStatus.Paused)
        runCurrent()
        assertFalse(model.state.value.hidesPointer)
        model.close()
    }

    @Test
    fun thePointerStaysWhereTheApplicationKeepsIt() = runTest {
        val model = controlsModel(film())
        model.options = PlayerControlsOptions(hidesPointer = false)
        after(3_100)
        assertFalse(model.state.value.visible)
        assertFalse(model.state.value.hidesPointer)
        model.close()
    }

    @Test
    fun theWheelChangesTheVolumeAndSaysItForAMoment() = runTest {
        val player = film()
        val model = controlsModel(player)
        after(3_100)
        assertTrue(model.wheel(-1f, overSeekBar = false))
        assertEquals(0.95f, cbrt(player.state.value.volume), 0.001f)
        assertEquals("Volume: 95 percent", model.state.value.note?.text)
        assertFalse(model.state.value.visible)
        repeat(10) { model.wheel(-0.1f, overSeekBar = false) }
        assertEquals(0.9f, cbrt(player.state.value.volume), 0.001f)
        after(1_100)
        assertNull(model.state.value.note)
        repeat(5) { model.wheel(1f, overSeekBar = false) }
        assertEquals(1f, player.state.value.volume)
        model.close()
    }

    @Test
    fun theWheelTurnsNoBoostDownByGoingUp() = runTest {
        val player = film()
        player.state.value = player.state.value.copy(volume = 2f)
        val model = controlsModel(player)
        model.wheel(1f, overSeekBar = false)
        assertEquals(2f, player.state.value.volume)
        model.close()
    }

    @Test
    fun theWheelMovesThePositionOverTheBarAndWhereAskedOverThePicture() = runTest {
        val player = film()
        val model = controlsModel(player)
        model.wheel(2f, overSeekBar = true)
        assertEquals("0:10", model.state.value.note?.text)
        model.options = PlayerControlsOptions(wheel = PlayerControlsWheel.Seek)
        model.wheel(3f, overSeekBar = false)
        assertEquals(listOf("seek 10s KeyframeThenRefine", "seek 15s KeyframeThenRefine"), player.calls.filter { it.startsWith("seek") })
        player.calls.clear()
        model.options = PlayerControlsOptions(wheel = PlayerControlsWheel.Off)
        assertFalse(model.wheel(1f, overSeekBar = true))
        assertFalse(model.wheel(1f, overSeekBar = false))
        assertEquals(emptyList(), player.calls.filterNot { it.startsWith("inset") })
        model.close()
    }
}
