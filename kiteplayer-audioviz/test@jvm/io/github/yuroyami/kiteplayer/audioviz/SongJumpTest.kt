package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** A seek or another song leaves nothing of the old sound in any drawing (#1119). */
class SongJumpTest {

    init { useSkiaGraphics() }

    /** [inner], which sees nothing before the calm song. */
    private class Late(private val inner: Visualization) : Visualization by inner {
        override fun DrawScope.draw(state: VizRenderState) {
            if (state.instant > START) with(inner) { draw(state) }
        }

        override fun DrawScope.drawFront(state: VizRenderState) {
            if (state.instant > START) with(inner) { drawFront(state) }
        }
    }

    @Test
    fun aSecondAfterAJumpEveryDrawingShowsWhatAFreshOneShows() {
        val names = VizCatalog.create().map { it.name }
        val differing = RenderHarness.inParallel(names) { name ->
            fun drawing() = VizCatalog.create().first { it.name == name }
            val old = lastPicture(drawing())
            val fresh = lastPicture(Late(drawing()))
            var sum = 0L
            for (i in old.indices) for (shift in listOf(0, 8, 16)) sum += abs((old[i] shr shift and 0xFF) - (fresh[i] shr shift and 0xFF))
            name to sum / (old.size * 3 * 255f)
        }
        println("after a jump, the difference from a fresh drawing: $differing")
        val wrong = differing.filter { it.second > 0.002f }
        assertTrue(wrong.isEmpty(), "these keep something of the old song: $wrong")
    }

    /** Ten loud seconds, then one of a calm song. */
    private fun lastPicture(drawing: Visualization): IntArray {
        val loud = RenderHarness.player(RenderHarness.Song.Lively, 14f)
        val calm = RenderHarness.player(RenderHarness.Song.Calm, 5f)
        val pixels = IntArray(96 * 54)
        RenderHarness.forEachFrameOf(drawing, 96, 54, LOUD + 60, VizPalette.Prism,
            source = { step -> (if (step < LOUD) loud else calm).next(1f / 60f) }) { bitmap, step ->
            if (step == LOUD + 59) bitmap.readPixels(pixels)
        }
        return pixels
    }

    private companion object {
        const val LOUD = 600

        /** Half a step before the first calm frame, whose instant is step 601 of the clock. */
        const val START = (LOUD + 0.5) / 60
    }
}
