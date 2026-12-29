@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.view.PosterOptions
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assumptions.assumeTrue

/** The poster over two real films in a queue (#1728). */
class PosterPlaybackTest {
    private val film = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "colors-bt709.mp4")

    private fun ComposeUiTest.posterIsThere() = onAllNodesWithTag("poster").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun thePosterStandsUntilTheFirstPictureOfEachItemAndUnderAFailure() {
        assumeTrue(film.isFile, "no $film")
        val player = KitePlayer()
        val scope = CoroutineScope(Dispatchers.Default)
        val shown = CopyOnWriteArrayList<Boolean>()
        try {
            runComposeUiTest {
                setContent {
                    KitePlayerVideo(player, Modifier.size(320.dp, 180.dp), path = KiteRenderPath.ComposeCanvas, keepDisplayAwake = false) {
                        KitePlayerPoster(player, options = PosterOptions(fade = kotlin.time.Duration.ZERO)) {
                            Box(Modifier.fillMaxSize().background(Color.Red).testTag("poster"))
                        }
                    }
                }
                assertEquals(true, posterIsThere(), "before the open")
                scope.launch { player.pictureShown.collect { shown += it } }
                scope.launch { player.openQueue(listOf(MediaItem(film.path), MediaItem(film.path), MediaItem("/no/such/film.mp4"))); player.play() }
                waitUntil(timeoutMillis = 20_000) { shown.lastOrNull() == true && !posterIsThere() }
                scope.launch { player.next() }
                waitUntil(timeoutMillis = 20_000) { shown.toList() == listOf(false, true, false, true) && !posterIsThere() }
                scope.launch { runCatching { player.next() } }
                waitUntil(timeoutMillis = 20_000) { player.state.value.status == io.github.yuroyami.kiteplayer.PlaybackStatus.Failed && posterIsThere() }
            }
        } finally {
            scope.cancel()
            player.close()
        }
    }
}
