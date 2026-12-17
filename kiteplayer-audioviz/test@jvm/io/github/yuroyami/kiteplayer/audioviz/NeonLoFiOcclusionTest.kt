package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.viz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.*
import kotlin.math.*
import kotlin.test.*

/**
 * An independent reference for the one projection every part of Night Drive draws with, and for
 * the land that hides the sun on both render paths.
 */
class NeonLoFiOcclusionTest {
    init { useSkiaGraphics() }

    /** The road's centre line at world distance [z], from its curvature, in Double. */
    private fun road(z: Double, f: NeonLoFiFlight): Double {
        var sum = (NeonLoFiFlight.BEND + f.steer) * z * z / 2.0
        for (i in 0 until NeonLoFiFlight.ARCS)
            sum += NeonLoFiFlight.AMPLITUDE[i] * sin(NeonLoFiFlight.OMEGA[i] * z + f.layout * NeonLoFiFlight.PHASE[i])
        return sum
    }

    @Test fun theProjectionMatchesTheRoadReferenceAndTheGroundInverseUndoesIt() {
        val f = NeonLoFiFlight()
        val point = FloatArray(2)
        for ((width, height) in listOf(960f to 540f, 432f to 960f)) {
            var checked = 0
            for (drive in listOf(0, 600, 3000)) {
                repeat(drive) { f.advance(1f / 60f, 1f, 0.8f, 2f) }
                val t = f.travel
                val slope = (road(t + 1e-3, f) - road(t - 1e-3, f)) / 2e-3
                val fx = f.horizontalFocal(width, height).toDouble()
                val horizon = height * NeonLoFiFlight.horizonFor(width, height).toDouble()
                for (d in listOf(1.5f, 4f, 12f, 40f, 120f)) for (x in listOf(-6.5f, -3.25f, 0f, 3.62f, 4.4f)) {
                    for (y in listOf(0f, 0.7f, 7.6f)) {
                        val delta = road(t + d, f) - road(t, f) - slope * d
                        val px = width * 0.5 + fx * (delta + x - NeonLoFiFlight.CAMERA_X) / d
                        val py = horizon + height * NeonLoFiFlight.FOCAL * (NeonLoFiFlight.EYE - y) / d
                        f.projectLocal(x, y, d, width, height, point)
                        assertEquals(px, point[0].toDouble(), 0.05 + abs(px) * 1e-4, "x of ($x, $y, $d) at travel $t")
                        assertEquals(py, point[1].toDouble(), 0.05, "y of ($x, $y, $d)")
                        if (y == 0f) {
                            val back = f.groundDistance(point[1], width, height)
                            assertEquals(d, back, d * 1e-4f, "the ground distance under ($x, $d)")
                            assertEquals(x, f.groundLocal(point[0], back, width, height), 0.01f + d * 1e-4f, "the ground x under ($x, $d)")
                        }
                        checked++
                    }
                }
            }
            assertTrue(checked > 200)
        }
        assertEquals(Float.POSITIVE_INFINITY, f.groundDistance(100f, 960f, 540f), "above the horizon there is no ground")
    }

    @Test fun theLandHidesTheSunOnBothPathsWhereTheRidgeTableSays() {
        for (portable in listOf(false, true)) {
            val viz = NeonLoFi().apply { params[6].value = 0f; forcePortable = portable }
            val settings = viz.params.map { it.value }.toFloatArray()
            for (i in 0..300) viz.world.advance(neonState(i), settings, 0.37f)
            // A headland halfway through its pass stands at its peak, across the sun.
            viz.world.birth()
            for (i in 301..(301 + 60 * NeonLoFiWorld.HEADLAND_SECONDS * 0.5f).toInt()) viz.world.advance(neonState(i), settings, 0.37f)
            val width = 640; val height = 360
            val image = ImageBitmap(width, height)
            val state = neonState(600, held = true)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(width.toFloat(), height.toFloat())) {
                with(viz) { draw(state) }
            }
            val pixels = IntArray(width * height); image.readPixels(pixels)
            val view = viz.view
            assertTrue(view.sunVisible < 0.97f, "the headland covers part of the sun: ${view.sunVisible}")
            val (cx, cy, r) = view.sun.toList()
            var above = 0; var below = 0; var wrong = 0
            for (x in (cx - r * 0.8f).toInt()..(cx + r * 0.8f).toInt() step 3) {
                val column = (x / width.toFloat() * (NeonLoFiWorld.RIDGE_COLUMNS - 1)).roundToInt()
                val land = view.horizon - height * max(viz.world.profile[column], viz.world.profile[NeonLoFiWorld.RIDGE_COLUMNS + column])
                val half = sqrt(max(0f, r * r - (x - cx) * (x - cx)))
                // Above the land and in the upper half of the disc, which has no gaps: the sun.
                val top = (cy - half * 0.8f).toInt(); val crownEnd = min(cy - r * 0.1f, land - 3f).toInt()
                for (y in top..crownEnd step 3) { above++; if (luma(pixels[y * width + x]) < 0.3f) wrong++ }
                // Below the land and above the horizon: dark land.
                for (y in (land + 3f).toInt() until (view.horizon - 2f).toInt() step 3) {
                    if (y < cy - half) continue
                    below++; if (luma(pixels[y * width + x]) > 0.2f) wrong++
                }
            }
            println("neon sun cover portable=$portable visible=${view.sunVisible} above=$above below=$below wrong=$wrong")
            assertTrue(above > 20 && below > 10, "too few samples: above $above, below $below")
            assertTrue(wrong <= (above + below) / 50, "the land and the sun disagree with the ridge table at $wrong of ${above + below} points")
        }
    }

    private fun luma(p: Int): Float =
        (0.2126f * (p shr 16 and 255) + 0.7152f * (p shr 8 and 255) + 0.0722f * (p and 255)) / 255f
}
