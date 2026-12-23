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

    /** Builds the marks; [sunX] is the sun's screen x, where the low-hit flares lie in its column. */
    fun build(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, sunX: Float = width * 0.5f) {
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
        streaks(world, paint, width, height, sunX)
    }

    /**
     * Low hits: a warm flare in the sun's column, fixed along the road where it landed. Each piece is
     * a thin bright core with soft edges, brightest in its middle, so it reads as light on wet asphalt.
     */
    private fun streaks(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, sunX: Float) {
        val f = world.flight
        streakCount = 0
        for (a in world.accents) {
            if (a.region != 0 || a.age >= 2.5f) continue
            // It warms in over a fifth of a second and dries late, so it never flashes a cell.
            val light = a.strength * world.controls[10] * min(1f, a.age / RISE_SECONDS) *
                (1f - NeonLoFiHistory.smooth(1.5f, 2.5f, a.age)) * (0.6f + 0.4f * a.wetness)
            if (light <= 0.005f) continue
            for (piece in 0 until PIECES) {
                val start = a.z - a.length * 0.5 + piece * a.length / PIECES
                val d0 = max(NeonLoFiFlight.NEAR, (start - f.travel).toFloat())
                val d1 = (start + a.length / PIECES * 0.8 - f.travel).toFloat()
                if (d1 <= d0) continue
                val dm = (d0 + d1) * 0.5f
                // The pieces and their gaps pass under the car faster than three a second, and near it one
                // piece covers a cell, so a streak fades out as the car reaches it (#1105).
                val near = NeonLoFiHistory.smooth(FADE_NEAR, FADE_FAR, dm)
                if (near <= 0.005f) continue
                val lit = paint.color(NeonLoFiPaint.WARM, STREAK_LIGHT * light, near).toArgb()
                val dim = paint.color(NeonLoFiPaint.WARM, STREAK_LIGHT * light, EDGE_ALPHA * near).toArgb()
                val clear = lit and 0x00FFFFFF
                val x = f.groundLocal(sunX, dm, width, height)
                // Ends fade to a dim glow, the middle carries the full light.
                strip(f, x - CORE_HALF, x + CORE_HALF, d0, dm, d1, width, height, dim, lit, dim)
                if (!portable) {
                    strip(f, x - HALO_HALF, x - CORE_HALF, d0, dm, d1, width, height, clear, dim, clear, rightLit = true)
                    strip(f, x + CORE_HALF, x + HALO_HALF, d0, dm, d1, width, height, clear, dim, clear, rightLit = false)
                }
            }
            streakCount++
        }
    }

    private val corner = FloatArray(2)
    private val colours = IntArray(3)
    private val distances = FloatArray(3)

    /**
     * Two quads from [d0] through [dm] to [d1] between road-local [x0] and [x1], coloured [near], [middle]
     * and [far] along the road. With [rightLit] set only the right side takes the colours and the left
     * stays clear, and the other way round when it is false; when it is null both sides take them.
     */
    private fun strip(f: NeonLoFiFlight, x0: Float, x1: Float, d0: Float, dm: Float, d1: Float, width: Float,
        height: Float, near: Int, middle: Int, far: Int, rightLit: Boolean? = null) {
        if (mesh.vertexCount + 6 > mesh.maxVertices) return
        colours[0] = near; colours[1] = middle; colours[2] = far
        distances[0] = d0; distances[1] = dm; distances[2] = d1
        var first = 0
        for (i in 0..2) {
            val left = if (rightLit == true) colours[i] and 0x00FFFFFF else colours[i]
            val right = if (rightLit == false) colours[i] and 0x00FFFFFF else colours[i]
            f.projectLocal(x0, 0f, distances[i], width, height, corner)
            val v = mesh.vertex(corner[0], corner[1], left)
            f.projectLocal(x1, 0f, distances[i], width, height, corner)
            mesh.vertex(corner[0], corner[1], right)
            if (i == 0) first = v
        }
        mesh.quad(first, first + 1, first + 3, first + 2)
        mesh.quad(first + 2, first + 3, first + 5, first + 4)
    }

    companion object {
        const val MOST_DASHES = 22
        const val DASH_LENGTH = 3f
        const val DASH_FAR = 150f
        const val EDGE_X = 3.05f
        const val EDGE_FAR = 160f
        /** The marks' light: low, so a mark passing under a cell changes it by less than a flash step. */
        const val EDGE_LIGHT = 0.35f
        const val DASH_LIGHT = 0.5f
        const val STREAK_LIGHT = 1f
        /** A low-hit streak's bright core and its soft edge, as half widths in world units. */
        const val CORE_HALF = 0.06f
        const val HALO_HALF = 0.28f
        /** How opaque a streak's ends and soft edges are. */
        const val EDGE_ALPHA = 0.45f
        /** The pieces a low-hit streak breaks into along the road. */
        const val PIECES = 4
        const val RISE_SECONDS = 0.2f
        /** How far ahead a streak has faded out, and where it is still whole. */
        const val FADE_NEAR = 2.5f
        const val FADE_FAR = 8f
    }
}
