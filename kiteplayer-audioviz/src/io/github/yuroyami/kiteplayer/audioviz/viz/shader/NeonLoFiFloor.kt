package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import kotlin.math.*

/**
 * The marks on the road: the two edge lines, the centre dashes at fixed multiples of
 * [NeonLoFiFlight.DASH], and the warm streaks that low hits leave on a wheel track. Each mark has a
 * world place, so the car drives over it and nothing slides on its own.
 */
internal class NeonLoFiFloor {
    val mesh = TriangleMesh(4096, 6144)
    var portable = false
    /** The world places of the dashes drawn in the last build, from near to far, and how many. */
    val dashStarts = DoubleArray(MOST_DASHES)
    var dashCount = 0; private set
    /** How many hit streaks the last build drew. */
    var streakCount = 0; private set

    fun build(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float) {
        mesh.clear()
        val f = world.flight
        val segments = if (portable) 12 else 28
        // The edge lines, dim near the car so their passing texture never turns a cell.
        var prev = NeonLoFiFlight.NEAR
        for (s in 1..segments) {
            val d = NeonLoFiFlight.NEAR * (EDGE_FAR / NeonLoFiFlight.NEAR).pow(s / segments.toFloat())
            val fade = 1f - NeonLoFiHistory.smooth(EDGE_FAR * 0.5f, EDGE_FAR, d)
            val color = paint.color(NeonLoFiPaint.PAINT, EDGE_LIGHT, fade).toArgb()
            for (side in intArrayOf(-1, 1)) {
                val x = side * EDGE_X
                NeonLoFiDecor.band(mesh, f, x - 0.06f, x + 0.06f, prev, d, width, height, color)
            }
            prev = d
        }
        // The centre dashes: dash k runs from k DASH to k DASH + DASH_LENGTH, in world distance.
        dashCount = 0
        val first = floor(f.travel / NeonLoFiFlight.DASH).toLong()
        for (k in first until first + MOST_DASHES) {
            val start = k * NeonLoFiFlight.DASH.toDouble()
            val d0 = max(NeonLoFiFlight.NEAR, (start - f.travel).toFloat())
            val d1 = (start + DASH_LENGTH - f.travel).toFloat()
            if (d1 <= d0) continue
            if (d0 > DASH_FAR) break
            dashStarts[dashCount++] = start
            val near = NeonLoFiHistory.smooth(2f, 14f, d0)
            val fade = 1f - NeonLoFiHistory.smooth(DASH_FAR * 0.5f, DASH_FAR, d0)
            val color = paint.color(NeonLoFiPaint.PAINT, DASH_LIGHT * (0.6f + 0.4f * near), fade).toArgb()
            NeonLoFiDecor.band(mesh, f, -0.08f, 0.08f, d0, d1, width, height, color)
        }
        streaks(world, paint, width, height)
    }

    /** Low hits: a broken warm streak on one wheel track, fixed where it landed. */
    private fun streaks(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float) {
        val f = world.flight
        streakCount = 0
        for (a in world.accents) {
            if (a.region != 0 || a.age >= 2.5f) continue
            // It warms in over a fifth of a second and dries late, so it never flashes a cell.
            val light = a.strength * world.controls[10] * min(1f, a.age / RISE_SECONDS) *
                (1f - NeonLoFiHistory.smooth(1.5f, 2.5f, a.age)) * (0.6f + 0.4f * a.wetness)
            if (light <= 0.005f) continue
            val color = paint.color(NeonLoFiPaint.WARM, STREAK_LIGHT * light).toArgb()
            for (piece in 0 until 3) {
                val start = a.z - a.length * 0.5 + piece * a.length / 3.0
                val d0 = max(NeonLoFiFlight.NEAR, (start - f.travel).toFloat())
                val d1 = (start + a.length / 3.0 * 0.7 - f.travel).toFloat()
                if (d1 <= d0) continue
                NeonLoFiDecor.band(mesh, f, a.lateral - STREAK_WIDTH * 0.5f, a.lateral + STREAK_WIDTH * 0.5f,
                    d0, d1, width, height, color)
            }
            streakCount++
        }
    }

    companion object {
        const val MOST_DASHES = 22
        const val DASH_LENGTH = 3f
        const val DASH_FAR = 150f
        const val EDGE_X = 3.05f
        const val EDGE_FAR = 160f
        /** The marks' light: low, so a mark passing under a cell changes it by less than a flash step. */
        const val EDGE_LIGHT = 0.16f
        const val DASH_LIGHT = 0.20f
        const val STREAK_LIGHT = 0.4f
        const val STREAK_WIDTH = 0.35f
        const val RISE_SECONDS = 0.2f
    }
}
