@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The row at the top of the controls, with the title and the way back (#1771). */
class ControlsTitleTest {

    private fun names(model: PlayerControlsModel) = model.state.value.let { it.title to it.subtitle }

    @Test
    fun theTitleComesFromTheItemThenFromTheTagsThenFromTheFileName() = runTest {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val model = controlsModel(player)
        assertEquals(null to null, names(model))
        fun show(media: MediaItem, tags: Map<String, String> = emptyMap()) {
            player.state.value = player.state.value.copy(media = media, metadata = tags)
            testScheduler.runCurrent()
        }
        show(MediaItem("https://cdn.example/films/night%20train.mkv?key=1"))
        assertFalse("key" in names(model).first!!, "${names(model)}")
        assertNull(names(model).second)
        val tags = mapOf("TITLE" to "Night Train", "Artist" to "The Band", "album" to "Live")
        show(MediaItem("a.mkv"), tags)
        assertEquals("Night Train" to "The Band", names(model))
        show(MediaItem("a.mkv", title = "Episode 3", artist = "The Series"), tags)
        assertEquals("Episode 3" to "The Series", names(model))
        show(MediaItem("a.mkv", title = "Same", artist = "Same", album = "Season 1"))
        assertEquals("Same" to "Season 1", names(model))
    }

    @Test
    fun anApplicationTurnsTheTitleOffAndGivesAWayBack() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(playingSnapshot().copy(media = MediaItem("a.mkv", title = "Film", artist = "Someone"))))
        model.options = PlayerControlsOptions(showsTitle = false)
        assertEquals(null to null, names(model))
        assertFalse(model.state.value.canGoBack)
        var left = 0
        model.onBack = { left++ }
        assertTrue(model.state.value.canGoBack)
        model.goBack()
        assertEquals(1, left)
    }

    @Test
    fun aLowPlayerShowsTheTitleOnlyBesideAButton() {
        val film = PlayerControlsSnapshot(title = "Film")
        assertFalse(film.showsTitleAt(200f))
        assertTrue(film.showsTitleAt(300f))
        assertTrue(film.copy(canGoBack = true).showsTitleAt(200f))
        assertFalse(PlayerControlsSnapshot(canGoBack = true).showsTitleAt(300f))
    }
}
