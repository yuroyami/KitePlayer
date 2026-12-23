package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Detail
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.DetailKind
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Ground
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.GroundKind
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A reset ground and a reset detail layer start like new ones, palette turn included. */
class GroundResetTest {

    init { useSkiaGraphics() }

    @Test
    fun aResetForgetsTheTurnOfThePalette() {
        // The layers are drawn before the drawing sets this, so the first frame after a restart reads it as it is.
        val ground = Ground(GroundKind.Grid).also { it.walk = 0.5f }
        ground.reset()
        assertEquals(0f, ground.walk, "the ground kept the palette turn of the last run")
        val detail = Detail(DetailKind.Hatch).also { it.walk = 0.5f }
        detail.reset()
        assertEquals(0f, detail.walk, "the detail layer kept the palette turn of the last run")
    }

    /** A change inside a running one goes on from what is on screen (#1251). */
    @Test
    fun aSecondChangeOfGroundDoesNotJump() {
        val ground = Ground(GroundKind.Grid)
        val kinds = GroundKind.entries
        val seen = (0 until 40).map { frame ->
            if (frame == 5) ground.kind = kinds.first { it != GroundKind.Grid }
            if (frame == 12) ground.kind = kinds.last()
            ground.advance(VizRenderState(SpectrumFrame.silent(BAND_COUNT, SCOPE_POINTS), frame / 60f, 1f / 60f, VizPalette.Prism))
            kinds.associateWith { ground.shareOf(it) }
        }
        assertTrue(ground.shareOf(kinds.last()) > 0f)
        for ((before, after) in seen.zipWithNext()) for (kind in kinds) {
            val step = kotlin.math.abs(after.getValue(kind) - before.getValue(kind))
            assertTrue(step < 0.1f, "$kind jumped by $step")
        }
    }
}
