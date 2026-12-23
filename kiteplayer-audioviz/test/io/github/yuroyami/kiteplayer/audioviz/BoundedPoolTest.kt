package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Particles
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import kotlin.test.Test
import kotlin.test.assertEquals

/** A pool the governor caps keeps to its share of slots, and a drawing's kit applies the share (#682). */
class BoundedPoolTest {

    @Test
    fun aCappedPoolUsesOnlyItsShareOfSlots() {
        val pool = Particles(10)
        pool.limit = 4
        repeat(30) { pool.spawn(0f, 0f, 0f, 0f, seconds = 5f, tintPosition = 0f, radius = 1f) }
        assertEquals(4, (0 until pool.capacity).count { pool.life[it] > 0f }, "live particles in a pool capped at 4")
        pool.limit = 10
        repeat(30) { pool.spawn(0f, 0f, 0f, 0f, seconds = 5f, tintPosition = 0f, radius = 1f) }
        assertEquals(10, (0 until pool.capacity).count { pool.life[it] > 0f }, "live particles once the cap is lifted")
    }

    @Test
    fun theKitHalvesItsPoolsWhenTheSurfaceAsks() {
        useSkiaGraphics() // the kit's impulse image is a Compose ImageBitmap
        val kit = Kit(1L)
        val pool = Particles(400).also { kit.pools += it }
        val state = VizRenderState(SpectrumFrame.silent(BAND_COUNT, 64), 1f / 60f, 1f / 60f, VizPalette.Prism)
        state.poolShare = 0.5f
        kit.advance(state, Size(160f, 90f))
        assertEquals(200, pool.limit)
        val next = VizRenderState(SpectrumFrame.silent(BAND_COUNT, 64), 2f / 60f, 1f / 60f, VizPalette.Prism)
        next.instant = 2.0 / 60.0
        kit.advance(next, Size(160f, 90f))
        assertEquals(400, pool.limit, "a full share gives the pool its whole cap back")
    }
}
