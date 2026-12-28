@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.math.cbrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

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

    @Test
    fun tapsOnASideSkipAndPutTheControlsBack() = runTest {
        val player = ScriptedControlsPlayer(playingSnapshot(duration = 100))
        val model = controlsModel(player)
        player.progress.value = player.progress.value.copy(position = 50.seconds)
        val shown = model.state.value.visible
        model.tapPicture(0.9f, 1_000)
        assertEquals(!shown, model.state.value.visible)
        assertEquals(emptyList(), player.calls.filter { it.startsWith("seek") })
        model.tapPicture(0.9f, 1_200)
        assertEquals(shown, model.state.value.visible)
        assertEquals("+0:10", model.state.value.note?.text)
        assertEquals(PlayerControlsNotePlace.Right, model.state.value.note?.place)
        model.tapPicture(0.9f, 1_700)
        assertEquals("+0:20", model.state.value.note?.text)
        assertEquals(2, player.calls.count { it.startsWith("seek") })
        // The other side begins again, and the middle only shows and hides.
        model.tapPicture(0.1f, 1_800)
        model.tapPicture(0.1f, 1_900)
        assertEquals("-0:10", model.state.value.note?.text)
        model.tapPicture(0.5f, 2_000)
        model.tapPicture(0.5f, 2_100)
        // Two slow taps are no double tap.
        model.tapPicture(0.9f, 3_000)
        model.tapPicture(0.9f, 3_400)
        assertEquals(3, player.calls.count { it.startsWith("seek") })
        model.close()
    }

    @Test
    fun aRestingFingerRunsTheFilmFasterAndGivesTheSpeedBack() = runTest {
        val player = ScriptedControlsPlayer(playingSnapshot(duration = 100).copy(speed = 1.25))
        val model = controlsModel(player)
        assertTrue(model.beginHold())
        assertEquals(2.0, player.state.value.speed)
        assertEquals(model.strings.speedName(2.0), model.state.value.note?.text)
        model.endHold()
        assertEquals(1.25, player.state.value.speed)
        assertEquals(null, model.state.value.note)
        assertTrue(model.beginHold())
        model.close()
        assertEquals(1.25, player.state.value.speed, "a view that goes away lets go of the film")
        val still = ScriptedControlsPlayer(playingSnapshot(duration = 100).copy(status = io.github.yuroyami.kiteplayer.PlaybackStatus.Paused))
        assertFalse(controlsModel(still).beginHold())
    }

    private class Light(override var level: Float = 0.5f) : PictureBrightness {
        var given = false
        override fun restore() {
            given = true
        }
    }

    @Test
    fun aDragUpChangesTheLevelOfItsHalf() = runTest {
        val player = ScriptedControlsPlayer(playingSnapshot(duration = 100).copy(volume = 1f)).apply { volumeCeiling = 8f }
        val model = controlsModel(player)
        val light = Light()
        model.brightness = light
        assertFalse(model.beginLevel(300f, 100f, 400f, 200f, 32f), "off by default")
        model.options = model.options.copy(dragsLevels = true)
        assertFalse(model.beginLevel(390f, 100f, 400f, 200f, 32f), "an edge belongs to the system")
        assertTrue(model.beginLevel(300f, 100f, 400f, 200f, 32f))
        model.moveLevel(0.5f)
        assertEquals(1.5f * 1.5f * 1.5f, player.state.value.volume, 0.001f)
        assertEquals(0.5f, model.state.value.note?.mark)
        assertEquals(0.75f, model.state.value.note!!.level!!, 0.001f)
        model.moveLevel(5f)
        assertEquals(8f, player.state.value.volume)
        model.moveLevel(-5f)
        assertEquals(0f, player.state.value.volume)
        model.endLevel()
        assertTrue(model.beginLevel(100f, 100f, 400f, 200f, 32f))
        model.moveLevel(0.25f)
        assertEquals(0.75f, light.level)
        assertEquals("Brightness: 75 percent", model.state.value.note?.text)
        model.close()
        assertTrue(light.given)
    }

    @Test
    fun aSteepDragChangesALevelOnlyWhereItMay() {
        assertEquals(PictureDrag.NotOurs, pictureDrag(2f, 30f, 8f))
        assertEquals(PictureDrag.Levels, pictureDrag(2f, 30f, 8f, levels = true))
        assertEquals(PictureDrag.NotOurs, pictureDrag(25f, 30f, 8f, levels = true))
        assertEquals(PictureDrag.Scrubs, pictureDrag(30f, 2f, 8f, levels = true))
        assertEquals("Forward 5 seconds", stepText(5.seconds, PlayerControlsStrings.Default))
        assertEquals("Back 10 seconds", stepText((-10).seconds, PlayerControlsStrings.Default))
    }
}
