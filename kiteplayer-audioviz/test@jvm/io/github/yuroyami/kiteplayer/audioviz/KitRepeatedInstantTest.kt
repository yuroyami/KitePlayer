package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A new frame at a display instant the kit already drew adds no time to any of its clocks (#1049). */
class KitRepeatedInstantTest {

    @Test
    fun aNewFrameAtTheSameInstantAgesNothing() {
        val kit = Kit(seed = 5L)
        val player = SongPlayer(SyntheticSong.drumLoop(120f), bandCount = 48)
        val size = Size(320f, 180f)
        val step = 1f / 60f
        var elapsed = 0f
        repeat(20) {
            elapsed += step
            kit.advance(VizRenderState(player.next(step), elapsed, step, VizPalette.Prism), size)
        }
        kit.impulses.add(kind = 0, strength = 1f, x = 0.5f, y = 0.5f, seed = 0f)

        elapsed += step
        val first = player.next(step)
        assertTrue(first.audible > 0f, "the fixture must be audible, or the step it adds is zero anyway")
        kit.advance(VizRenderState(first, elapsed, step, VizPalette.Prism), size)
        val age = kit.impulses.ageOf(0)
        val activity = kit.evolution.activity

        // A second frame at the same instant, as a caller of the public drawing API can pass.
        val second = player.next(step)
        val integrated = kit.advance(VizRenderState(second, elapsed, step, VizPalette.Prism), size)

        assertEquals(0f, integrated?.deltaSeconds, "the kit must hand its actors a zero step")
        assertEquals(age, kit.impulses.ageOf(0), "an impulse must not age twice at one instant")
        assertEquals(activity, kit.evolution.activity, "the pacer must not count one instant twice")
    }
}
