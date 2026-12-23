package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.viz.DirectedVisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderStats
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizQualityControl
import io.github.yuroyami.kiteplayer.audioviz.viz.VizQualityStep
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The governor holds a whole composed frame to its budget (#682): two expensive drawings in a
 * change, each with an echo, a sharp front and spawned things, under a finishing pass with glow.
 *
 * The real directed surface and its finishing pass draw the frames, but what each part costs is
 * injected: a drawing adds its cost to a clock the governor reads, so the test does not depend on
 * how busy the machine is. The echo costs in proportion to its buffer's area, the spawned things in
 * proportion to the pool share, and the glow is charged while the finishing pass would draw it.
 */
class FrameBudgetTest {
    init { useSkiaGraphics() }

    /** The injected clock, in nanoseconds. Only the drawings move it. */
    private class Costs {
        var nanos = 0L

        fun add(millis: Float) {
            nanos += (millis * 1_000_000f).toLong()
        }
    }

    private class Expensive(
        override val name: String,
        private val costs: Costs,
        private val quality: RenderQuality,
        private val glowing: () -> Visualization,
    ) : Visualization {
        override val trail: Float get() = 0.5f
        override val post: PostSpec get() = PostSpec.Default
        override val mapping: VizMapping =
            VizMapping(emptyList(), quality = listOf(VizQualityControl.EchoResolution, VizQualityControl.BoundedPool))

        override fun DrawScope.draw(state: VizRenderState) {
            val share = size.width / WIDTH
            costs.add(ECHO_MILLIS * share * share)
            costs.add(POOL_MILLIS * state.poolShare)
        }

        override fun DrawScope.drawFront(state: VizRenderState) {
            costs.add(FRONT_MILLIS)
            // The finishing pass's glow belongs to the drawing whose finishing the surface uses.
            if (glowing() === this@Expensive && VizQualityStep.Glow !in quality.givenUp) costs.add(GLOW_MILLIS)
        }
    }

    private class Run(val costs: List<Float>, val changing: List<Boolean>, val order: List<VizQualityStep>, val stats: RenderStats)

    private fun run(governed: Boolean): Run {
        val costs = Costs()
        val quality = RenderQuality(dynamic = governed)
        quality.clock = { costs.nanos }
        val stats = RenderStats()
        lateinit var director: VizDirector
        val drawings = listOf(
            Expensive("one", costs, quality) { director.current },
            Expensive("two", costs, quality) { director.current },
        )
        director = VizDirector(drawings, seed = 7L, minimumHoldSeconds = 0f).apply {
            maximumHoldSeconds = 0.05f
            preferred = VizTransition.Crossfade
        }
        val silence = SpectrumFrame.silent(BAND_COUNT, 64)
        val scene = ImageComposeScene(WIDTH.toInt(), HEIGHT, Density(1f)) {
            DirectedVisualizerSurface(director, { silence }, VizPalette.Prism, Modifier.fillMaxSize(), stats = stats, quality = quality)
        }
        val perFrame = ArrayList<Float>()
        val changing = ArrayList<Boolean>()
        val order = ArrayList<VizQualityStep>()
        try {
            var nanos = 0L
            repeat(FRAMES) {
                val before = costs.nanos
                nanos += 1_000_000_000L / 60
                scene.render(nanos).close()
                perFrame += (costs.nanos - before) / 1_000_000f
                changing += director.changing
                for (step in quality.givenUp) if (step !in order) order += step
            }
        } finally {
            scene.close()
        }
        return Run(perFrame, changing, order, stats)
    }

    @Test
    fun twoExpensiveDrawingsInAChangeStayInsideTheBudget() {
        val governed = run(governed = true)
        val change = governed.changing.indexOfFirst { it }
        val end = governed.changing.indexOfLast { it }
        println("governed: change from frame $change to $end, steps in order ${governed.order}")
        println("governed costs: ${governed.costs.joinToString(" ") { "%.1f".format(it) }}")
        assertTrue(change in 0..10 && end - change > SETTLE + 20, "the change ran from $change to $end")
        // Once it has settled, every frame of the change fits.
        val settled = governed.costs.subList(change + SETTLE, end + 1)
        assertTrue(settled.all { it <= BUDGET }, "frames of the change cost up to ${settled.max()} ms against $BUDGET")
        assertEquals(
            listOf(VizQualityStep.Glow, VizQualityStep.EchoResolution, VizQualityStep.BoundedPool, VizQualityStep.OutgoingSceneRate),
            governed.order,
            "the steps were given up in another order",
        )
        assertTrue(governed.stats.frame <= BUDGET, "the reported frame was ${governed.stats.frame} ms")
        assertEquals(BUDGET, governed.stats.budget, 0.01f, "the reported budget")

        val free = run(governed = false)
        val freeChange = free.costs.subList(change + SETTLE, end + 1)
        println("ungoverned costs: ${free.costs.joinToString(" ") { "%.1f".format(it) }}")
        assertTrue(freeChange.all { it > BUDGET }, "without the governor a frame of the change fit: ${freeChange.min()} ms")
        assertTrue(free.order.isEmpty() && free.stats.givenUp.isEmpty(), "without the governor it gave up ${free.order}")
    }

    private companion object {
        const val WIDTH = 160f
        const val HEIGHT = 90
        const val FRAMES = 110

        /** The 60 Hz budget. */
        const val BUDGET = 14f

        /** Frames the governor may take to settle once the change starts: about a second. */
        const val SETTLE = 64

        const val FRONT_MILLIS = 4f
        const val ECHO_MILLIS = 6f
        const val POOL_MILLIS = 4f
        const val GLOW_MILLIS = 3f
    }
}
