@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.LiveWindow
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoSize
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The keys of a keyboard, by the model that every native view gives them to (#1624). */
class ControlsShortcutsTest {

    private val subtitles = Tracks(
        all = listOf(TrackInfo(TrackId(1), TrackKind.Audio, "aac"), TrackInfo(TrackId(2), TrackKind.Audio, "aac")) +
            listOf(3, 4).map { TrackInfo(TrackId(it), TrackKind.Subtitle, "srt") },
        selectedAudio = TrackId(2),
    )
    private val film = playingSnapshot(duration = 100).copy(tracks = subtitles, videoSize = VideoSize(1920, 1080))

    private fun ScriptedControlsPlayer.commands() = calls.filterNot { "inset" in it }

    private fun PlayerControlsModel.press(key: PlayerControlsKey, shift: Boolean = false, repeated: Boolean = false, menus: MutableList<Any> = mutableListOf()) =
        key(key, shift, repeated, openMenu = { menus.add(it) }, showShortcuts = { menus.add(it) })

    @Test
    fun theNumbersAndHomeAndEndGoToAPlaceInTheFilm() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        for (key in listOf(PlayerControlsKey.Digit3, PlayerControlsKey.End, PlayerControlsKey.Digit0, PlayerControlsKey.Digit9, PlayerControlsKey.Home)) {
            assertTrue(model.press(key))
        }
        val places = player.commands().filter { it.startsWith("seek") }.map { it.removePrefix("seek ").removeSuffix(" KeyframeThenRefine") }
        assertEquals(listOf("30s", "1m 40s", "0s", "1m 30s", "0s"), places, "${player.calls}")
    }

    @Test
    fun aKeyWithNothingToDoIsLeftToTheApplication() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(playingSnapshot()))
        for (key in listOf(PlayerControlsKey.N, PlayerControlsKey.R, PlayerControlsKey.V, PlayerControlsKey.F, PlayerControlsKey.PageUp, PlayerControlsKey.G)) {
            assertFalse(model.press(key), "$key")
        }
    }

    @Test
    fun theSubtitlesGoAwayAndComeBackAsTheyWere() = runTest {
        val player = ScriptedControlsPlayer(film.copy(tracks = subtitles.copy(selectedSubtitle = TrackId(4))))
        val model = controlsModel(player)
        assertTrue(model.press(PlayerControlsKey.V))
        player.state.value = film
        testScheduler.runCurrent()
        assertTrue(model.press(PlayerControlsKey.V))
        assertTrue(model.press(PlayerControlsKey.C, shift = true))
        assertTrue(model.press(PlayerControlsKey.A, shift = true))
        testScheduler.runCurrent()
        val expected = listOf("Subtitle" to null, "Subtitle" to 4, "Subtitle" to 3, "Audio" to 1).map { (kind, id) -> "select $kind ${id?.let(::TrackId)}" }
        assertEquals(expected, player.commands().filter { it.startsWith("select") })
    }

    @Test
    fun aPictureStepPausesFirstAndShiftChangesTheSpeed() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        assertTrue(model.press(PlayerControlsKey.Period))
        player.state.value = film.copy(status = PlaybackStatus.Paused, playRequested = false)
        testScheduler.runCurrent()
        assertTrue(model.press(PlayerControlsKey.Period))
        testScheduler.runCurrent()
        assertTrue(model.press(PlayerControlsKey.Comma))
        testScheduler.runCurrent()
        assertTrue(model.press(PlayerControlsKey.Period, shift = true))
        assertTrue(model.press(PlayerControlsKey.Comma, shift = true))
        assertEquals(listOf("pause", "step Forward", "step Backward", "speed 1250", "speed 1000"), player.commands())
    }

    @Test
    fun lGoesToTheLiveEdgeOrAheadInAFilm() = runTest {
        val player = ScriptedControlsPlayer(film, Progress(position = 10.seconds))
        val model = controlsModel(player)
        assertTrue(model.press(PlayerControlsKey.L))
        assertTrue(player.commands().single().startsWith("seek 20s"), "${player.calls}")
        val live = ScriptedControlsPlayer(playingSnapshot().copy(duration = null), Progress(position = 140.seconds, liveWindow = LiveWindow(100.seconds, 200.seconds)))
        assertTrue(controlsModel(live).press(PlayerControlsKey.L))
        testScheduler.runCurrent()
        assertEquals(listOf("live"), live.commands())
    }

    @Test
    fun aHeldKeyRunsOnOnlyThroughTheFilm() = runTest {
        val player = ScriptedControlsPlayer(film, Progress(position = 50.seconds))
        val model = controlsModel(player)
        assertTrue(model.press(PlayerControlsKey.K))
        assertTrue(model.press(PlayerControlsKey.K, repeated = true))
        assertEquals(listOf("pause"), player.commands())
        repeat(2) { assertTrue(model.press(PlayerControlsKey.J, repeated = true)) }
        assertEquals(3, player.commands().size)
    }

    @Test
    fun anApplicationChangesTheKeysAndTheListSaysWhatIsLeft() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        val opened = mutableListOf<Any>()
        assertTrue(model.press(PlayerControlsKey.A, menus = opened))
        assertTrue(model.press(PlayerControlsKey.H, menus = opened))
        val lines = opened[1] as List<*>
        assertEquals(SideButton.Audio, opened[0])
        assertTrue("Space, K: Play, Pause" in lines && "Shift+A: Next audio track" in lines, "$lines")
        assertTrue(lines.any { "0 \u2013 9: " in it.toString() }, "$lines")
        assertTrue(lines.none { "Next chapter" in it.toString() || "Live" in it.toString() }, "$lines")

        var liked = 0
        model.options = PlayerControlsOptions(shortcuts = listOf(PlayerControlsShortcut(PlayerControlsKey.G, "Like") { liked++ }))
        assertTrue(model.press(PlayerControlsKey.G))
        assertTrue(model.press(PlayerControlsKey.G, repeated = true))
        assertEquals(1, liked)
        assertFalse(model.press(PlayerControlsKey.K))
        model.options = PlayerControlsOptions(shortcuts = emptyList())
        assertFalse(model.press(PlayerControlsKey.G))
    }

    @Test
    fun aShortcutIsAValue() {
        val one = PlayerControlsShortcut(PlayerControlsKey.G, PlayerControlsCommand.Pause)
        val same = PlayerControlsShortcut(PlayerControlsKey.G, PlayerControlsCommand.Pause)
        assertEquals(one, same)
        assertEquals(one.hashCode(), same.hashCode())
        assertNotEquals(one, PlayerControlsShortcut(PlayerControlsKey.G, PlayerControlsCommand.Pause, shift = true))
        assertNotEquals(one, PlayerControlsShortcut(PlayerControlsKey.G, PlayerControlsCommand.Play))
        assertEquals("PlayerControlsShortcut(key=G, shift=false, command=Pause, name=null, onPress=null)", one.toString())
    }
}
