package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A paused picture is drawn once it has come to rest, and no more until something moves it (#1304). */
class RestingPictureTest {
    init { useSkiaGraphics() }

    private class Counting : Visualization {
        override val name: String get() = "count"
        override val transitions: List<VizTransition> get() = emptyList()
        private var lastInstant = Double.NaN
        var steps = 0
        var resets = 0
        var longest = 0f

        override fun reset() {
            resets++
        }

        override fun DrawScope.draw(state: VizRenderState) {
            if (state.instant == lastInstant) return
            lastInstant = state.instant
            steps++
            longest = maxOf(longest, state.deltaSeconds)
        }
    }

    @Test
    fun aLongPauseDrawsNothingUntilTheMusicOrAControlMoves() {
        var reading = VizClockReading(1_000_000L, 0.0)
        val state = AudioVizState(clock = { reading })
        val drawing = Counting()
        state.drawing = drawing
        val scene = ImageComposeScene(160, 90, Density(1f), content = { KiteAudioViz(state, Modifier.size(160.dp, 90.dp)) })
        var frame = 0L
        fun seconds(count: Double) = repeat((count * 60).toInt()) { scene.render(frame++ * 16_666_667L).close() }
        try {
            seconds(10.0)
            assertTrue(drawing.steps in 300..400, "the picture took ${drawing.steps} steps to come to rest")
            var before = drawing.steps
            seconds(10.0)
            assertEquals(before, drawing.steps, "the paused picture was stepped again")

            // A palette, which Compose sees, and a setting that it does not.
            state.palette = VizPalette.Fire
            seconds(0.1)
            assertTrue(drawing.steps > before, "a new palette did not reach the picture")
            seconds(10.0)
            before = drawing.steps
            state.quality.scale = 0.5f
            waitForPoll()
            seconds(0.1)
            assertTrue(drawing.steps > before, "a control did not wake the picture")

            seconds(10.0)
            before = drawing.steps
            reading = VizClockReading(1_000_000L, 1.0)
            waitForPoll()
            repeat(3) {
                reading = VizClockReading(1_000_000L + it * 16_667L, 1.0)
                seconds(0.02)
            }
            assertTrue(drawing.steps > before, "the picture stayed at rest after the resume")
            assertEquals(1, drawing.resets, "the rest started the drawing over")
            assertTrue(drawing.longest < 0.05f, "one step was ${drawing.longest} seconds long")
        } finally {
            scene.close()
        }
    }

    /** The state looks at the clock every 50 ms of real time while it rests. */
    private fun waitForPoll() = Thread.sleep(200)
}
