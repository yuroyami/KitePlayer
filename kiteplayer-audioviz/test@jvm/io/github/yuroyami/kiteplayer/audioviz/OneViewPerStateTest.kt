package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Several views of one state show one picture, which steps once a frame (#674). Both stepped the
 * state's own drawings, so every drawing stepped twice a frame and its motion ran at twice the
 * speed. Then each further view drew a copy, which showed another picture (#1203).
 */
class OneViewPerStateTest {
    init { useSkiaGraphics() }

    /** Draws nothing, and counts the steps it is drawn at. */
    private class Counting(override val name: String) : Visualization {
        override val transitions: List<VizTransition> get() = emptyList()
        private var lastInstant = Double.NaN
        var steps = 0
        var resets = 0

        override fun reset() {
            resets++
        }

        override fun DrawScope.draw(state: VizRenderState) {
            if (state.instant == lastInstant) return
            lastInstant = state.instant
            steps++
        }
    }

    @Test
    fun twoViewsOfOneStateStepItsDrawingOnceAFrame() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        val shared = Counting("count")
        state.drawing = shared
        frames(31, { Column { repeat(2) { KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false) } } })
        assertTrue(shared.steps in 25..31, "two views stepped the drawing ${shared.steps} times in 31 frames")
        assertEquals(0, ShownStates.count(state), "a view that left the composition is still counted")
    }

    /** The mini view shows what the full one does, its form and its place in a change included (#1203). */
    @Test
    fun aFurtherViewShowsThePictureOfTheFirst() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.director.show(Halves("one", Color.Red, Color.Green))
        val next = Halves("two", Color.Blue, Color.White)
        var changing = 0
        state.directed = true
        frames(300, {
            Column {
                KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false)
                KiteAudioViz(state, Modifier.size(320.dp, 180.dp), post = false)
            }
        }, each = { frame, image ->
            if (frame == 20) state.director.begin(next, VizTransition.Crossfade, SpectrumFrame.silent(4, 4), pulses = 8)
            if (frame < 10) return@frames
            if (state.director.changing) changing++
            for ((x, y) in listOf(20 to 45, 60 to 20, 100 to 70, 140 to 45)) {
                val mini = image.getRGB(x, y)
                val full = image.getRGB(2 * x, 90 + 2 * y)
                for (shift in listOf(0, 8, 16)) {
                    val apart = abs((mini shr shift and 0xFF) - (full shr shift and 0xFF))
                    assertTrue(apart <= 12, "frame $frame, $x $y: the mini view shows ${mini.toString(16)} and the full one ${full.toString(16)}")
                }
            }
        })
        assertTrue(changing > 20, "the change ran for $changing frames only")
        assertEquals("two", state.director.current.name)
    }

    /** Two views of ten milliseconds each are a frame of twenty, over the limit of fourteen (#1203). */
    @Test
    fun theGovernorCountsWhatAllTheViewsCost() {
        val givenUp = listOf(1, 2).map { views ->
            val state = AudioVizState(clock = { VizClockReading(0L) })
            state.drawing = Trailing()
            var nanos = 0L
            // Each view reads the clock as it starts and as it ends.
            state.quality.clock = { nanos += 10_000_000L; nanos }
            frames(60, { Column { repeat(views) { KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false) } } })
            state.quality.givenUp
        }
        assertEquals(emptySet(), givenUp[0], "one view of ten milliseconds fits")
        assertTrue(givenUp[1].isNotEmpty(), "two views of ten milliseconds do not")
    }

    /** Nothing that keeps the drawing on screen starts it over (#1470). */
    @Test
    fun theDrawingGoesOnThroughEveryChangeAroundIt() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        val shared = Counting("count")
        state.drawing = shared
        val mini = mutableStateOf(true)
        val full = mutableStateOf(false)
        val post = mutableStateOf(false)
        val said = mutableListOf<String>()
        frames(240, {
            Column {
                if (mini.value) KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = post.value)
                if (full.value) KiteAudioViz(state, Modifier.size(320.dp, 180.dp), post = post.value)
            }
        }, each = { frame, _ ->
            if (frame % 20 == 19) said += "after ${(frame - 19) / 20}: ${shared.resets}"
            when (frame) {
                20 -> post.value = true
                40 -> post.value = false
                60 -> state.directed = true
                80 -> state.directed = false
                100 -> state.visible = false
                140 -> state.visible = true
                160 -> full.value = true
                180 -> mini.value = false
                200 -> { mini.value = true; full.value = false }
            }
        })
        assertEquals(1, shared.resets, "the drawing started over: $said")
    }

    /** Turning the director off in the middle of a change ends the change (#1470). */
    @Test
    fun turningTheDirectorOffEndsARunningChange() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.drawing = Counting("count")
        state.directed = true
        state.director.begin(Counting("other"), VizTransition.Crossfade, SpectrumFrame.silent(4, 4), pulses = 8)
        state.directed = false
        assertTrue(!state.director.changing)
        assertEquals("count", state.drawing.name)
        assertEquals("count", state.director.current.name)
    }

    /** Two halves of plain colour, on the whole screen. */
    private class Halves(override val name: String, private val left: Color, private val right: Color) : Visualization {
        override val transitions: List<VizTransition> get() = listOf(VizTransition.Crossfade)
        override fun DrawScope.draw(state: VizRenderState) {
            drawRect(left, size = Size(size.width / 2f, size.height))
            drawRect(right, Offset(size.width / 2f, 0f), Size(size.width / 2f, size.height))
        }
    }

    private class Trailing : Visualization {
        override val name: String get() = "trailing"
        override val transitions: List<VizTransition> get() = emptyList()
        override val trail: Float get() = 0.9f
        override fun DrawScope.draw(state: VizRenderState) = drawRect(Color.Red)
    }

    private fun frames(count: Int, content: @Composable () -> Unit, each: (Int, BufferedImage) -> Unit = { _, _ -> }) {
        val scene = ImageComposeScene(320, 360, Density(1f), content = content)
        try {
            repeat(count) { frame ->
                val image = scene.render(frame * 16_666_667L)
                each(frame, image.toComposeImageBitmap().toAwtImage())
                image.close()
            }
        } finally {
            scene.close()
        }
    }

    /**
     * When the first view of a state leaves, the one left takes over the state's own drawings
     * (#950). The role was decided once, as a view was composed, so the view left stayed a copy, and
     * with directed play the director never advanced again and the settings no longer reached it.
     */
    @Test
    fun theViewLeftTakesOverWhenTheFirstLeaves() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.framesPerSecond = 0
        val shared = Counting("count")
        state.drawing = shared
        val showFirst = mutableStateOf(true)
        val scene = ImageComposeScene(320, 360, Density(1f), content = {
            Column {
                if (showFirst.value) {
                    KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false)
                }
                KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false)
            }
        })
        try {
            var nanos = 0L
            repeat(20) {
                scene.render(nanos).close()
                nanos += 16_666_667L
            }
            val beforeLeaving = shared.steps
            showFirst.value = false
            repeat(20) {
                scene.render(nanos).close()
                nanos += 16_666_667L
            }
            assertEquals(1, ShownStates.count(state), "one view is left")
            assertTrue(
                shared.steps - beforeLeaving > 10,
                "the view left kept drawing a copy: the state's own drawing stepped ${shared.steps - beforeLeaving} times after the first view left",
            )
        } finally {
            scene.close()
        }
        assertEquals(0, ShownStates.count(state), "a view that left the composition is still counted")
    }
}
