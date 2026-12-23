package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.shader.NeonLoFiFlight
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.NeonLoFiRegions
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.NeonLoFiSky
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Night Drive's clocks still move after days of play at 144 Hz (#960). */
class NeonLoFiLongRunClockTest {

    @Test
    fun theRegionClockStillAddsA144HzStepAfter36Hours() {
        val regions = NeonLoFiRegions()
        val step = 1f / 144f
        // 40 hours in one step, then one display step: a Float clock past 131,072 s added nothing.
        regions.advance(40f * 3600f, 1f, manual = 0, pace = 1f, seed = 0f, level = 0f, density = 0f, centroid = 0f, structure = false)
        val before = regions.clock
        regions.advance(step, 1f, manual = 0, pace = 1f, seed = 0f, level = 0f, density = 0f, centroid = 0f, structure = false)
        assertEquals(step.toDouble(), regions.clock - before, 1e-9, "one step of heard time")
    }

    @Test
    fun thirtyMinutesOfDrivingKeepTheRouteExactAndTheRoadPatternsWhole() {
        val f = NeonLoFiFlight()
        // 30 minutes at the fastest cruise, in display steps of 144 Hz.
        val step = 1f / 144f
        repeat(30 * 60 * 144) { f.advance(step, 1f, 1f, 2f) }
        assertTrue(f.travel > 35_000.0, "the car drove ${f.travel}")
        for (i in 0 until NeonLoFiFlight.ARCS) {
            val phase = f.travel * NeonLoFiFlight.OMEGA[i] + f.layout * NeonLoFiFlight.PHASE[i]
            assertEquals(sin(phase).toFloat(), f.arcSin[i], 1e-4f, "arc $i sine")
            assertEquals(cos(phase).toFloat(), f.arcCos[i], 1e-4f, "arc $i cosine")
        }
        // The shader gets the travel's remainder of one road period, so a pattern never jumps.
        val wrapped = (f.travel % NeonLoFiSky.Z_PERIOD).toFloat()
        assertTrue(wrapped in 0f..NeonLoFiSky.Z_PERIOD.toFloat())
        // Each ground noise repeats after a whole number of its cells in one road period: 64 cells of 2 units, 512 of a quarter.
        assertEquals(0.0, NeonLoFiSky.Z_PERIOD % 2.0)
        assertEquals(0.0, (NeonLoFiSky.Z_PERIOD * 4.0) % 512.0)
    }
}
