package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackException
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The first README sample against an address that refuses the connection (#1097). A failed open that
 * leaves the effect ends the composition, so the sample catches it, and the screen goes on updating.
 */
class ReadmeSampleTest {

    @Test
    fun aFailedOpenLeavesTheCompositionRunning() {
        // A port that was free a moment ago and that nobody listens on now.
        val port = ServerSocket(0).use { it.localPort }
        val shownProblem = AtomicReference<String?>(null)
        val tick = mutableStateOf(0)
        var shownTick = -1
        val scene = ImageComposeScene(200, 100, Density(1f), content = {
            val player = rememberKitePlayer()
            var problem by remember { mutableStateOf<String?>(null) }

            Box { problem?.let { BasicText("Cannot play this movie: $it") } }
            shownProblem.set(problem)
            shownTick = tick.value

            LaunchedEffect(player) {
                try {
                    player.open(MediaItem("http://127.0.0.1:$port/movie.mkv"))
                    player.play()
                } catch (failure: PlaybackException) {
                    problem = failure.message
                }
            }
        })
        try {
            val deadline = System.nanoTime() + 60_000_000_000L
            var frame = 0L
            while (shownProblem.get() == null && System.nanoTime() < deadline) {
                scene.render(frame++ * 16_666_667L)
                Thread.sleep(20)
            }
            assertNotNull(shownProblem.get(), "the sample never showed that the open failed")
            tick.value = 7
            repeat(3) { scene.render(frame++ * 16_666_667L) }
            assertEquals(7, shownTick, "the composition no longer updates after the failed open")
        } finally {
            scene.close()
        }
    }
}
