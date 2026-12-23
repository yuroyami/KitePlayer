package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

/** What survives a screen that is made again, as on a phone that turns (#1460). */
class RecreatedStateTest {

    /** Composes a state over [saved], lets [use] change it, and answers what the screen saved. */
    private fun compose(player: KitePlayer, saved: Map<String, List<Any?>>?, use: (AudioVizState) -> Unit): Map<String, List<Any?>> {
        val registry = SaveableStateRegistry(saved) { it is String || it is ArrayList<*> }
        var state: AudioVizState? = null
        val scene = ImageComposeScene(16, 16, Density(1f), content = {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { state = rememberAudioVizState(player) }
        })
        try {
            scene.render(0L).close()
            use(checkNotNull(state))
            // Copied, because the registry's own map has no equality of its content.
            return registry.performSave().toList().toMap()
        } finally {
            scene.close()
        }
    }

    @Test
    fun aRecreatedScreenShowsWhatTheViewerChose() = runBlocking {
        val player = KitePlayer()
        val saved = compose(player, null) { state ->
            state.drawing = state.catalogue.first { it.name == "Silk" }
            state.palette = VizPalette.Fire
            state.switches = PostSwitches(grain = false)
            state.framesPerSecond = 30
            state.reducedMotion = true
            state.quality.scale = 0.5f
            state.director.preferred = VizTransition.Crossfade
            val param = state.drawing.params.first()
            param.value = param.max
        }
        val again = compose(player, saved) { state ->
            assertEquals("Silk", state.drawing.name)
            assertEquals(VizPalette.Fire, state.palette)
            assertEquals(PostSwitches(grain = false), state.switches)
            assertEquals(30, state.framesPerSecond)
            assertEquals(true, state.reducedMotion)
            assertEquals(0.5f, state.quality.scale)
            assertEquals(VizTransition.Crossfade, state.director.preferred)
            assertEquals(state.drawing.params.first().max, state.drawing.params.first().value)
        }
        assertEquals(saved, again, "a second turn lost something")
        player.closeAndAwait()
    }

    @Test
    fun aDirectedStateComesBackOnTheDrawingThatWasShown() = runBlocking {
        val player = KitePlayer()
        val saved = compose(player, null) { state ->
            state.directed = true
            state.director.show(state.catalogue.first { it.name == "Iris" })
        }
        compose(player, saved) { state ->
            assertEquals(true, state.directed)
            assertEquals("Iris", state.showing.name)
        }
        player.closeAndAwait()
    }

    /** A state beside the player goes on listening while no screen shows it. */
    @Test
    fun aStateOutsideACompositionListensUntilItIsClosed() = runBlocking {
        val player = KitePlayer()
        val state = AudioVizState(player)
        val feed = assertNotNull(state.boundFeed)
        val screen = AudioVizState(player)
        assertSame(feed, screen.boundFeed, "two states of one player share one analysis")
        screen.close()
        assertEquals(false, feed.isClosed)
        state.close()
        state.close()
        assertNull(state.boundFeed)
        assertEquals(true, feed.isClosed)
        player.closeAndAwait()
        AudioVizState(player).close()
    }
}
