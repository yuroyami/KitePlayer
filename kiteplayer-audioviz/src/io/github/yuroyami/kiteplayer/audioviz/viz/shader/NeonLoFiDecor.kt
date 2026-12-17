package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.*
import kotlin.math.*

/**
 * Everything that stands beside the road, in world places that only the travel moves: the far city,
 * the poles and sagging wires on the hill side, the rail, the barrier and the lamp posts, and the
 * lamps' light. Every point goes through [NeonLoFiFlight.projectLocal].
 */
internal class NeonLoFiDecor {
    /** The city on the far horizon, shown in the City region. */
    val far = TriangleMesh(1024, 1536)
    /** The poles and their wires on the hill side. */
    val wires = TriangleMesh(2048, 3072)
    /** The rail, the barrier and the lamp posts. */
    val near = TriangleMesh(4096, 6144)
    /** The lamps' heads, added on top. */
    val glow = TriangleMesh(512, 768)
    private val p = FloatArray(8)
    private val q = FloatArray(4)
    /** How many lamp heads and wire spans the last build drew. */
    var lampCount = 0; private set
    var spanCount = 0; private set

    fun build(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, portable: Boolean) {
        far.clear(); wires.clear(); near.clear(); glow.clear()
        val f = world.flight
        val core = max(0.6f, min(width, height) / 700f)
        city(world, paint, width, height, portable)
        poles(world, paint, width, height, core, portable)
        rail(world, paint, width, height, portable)
        lamps(world, paint, width, height, core)
    }

    /** Fade with distance, so nothing pops in at the far end. */
    private fun distanceFade(d: Float, far: Float): Float = 1f - NeonLoFiHistory.smooth(far * 0.6f, far, d)

    private fun city(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, portable: Boolean) {
        val weight = world.regions.weights[NeonLoFiRegions.CITY].coerceIn(0f, 1f)
        if (weight < 0.02f) return
        val f = world.flight
        val first = floor((f.travel + 170.0) / CITY_SPACING).toLong()
        for (k in first until first + (if (portable) 6 else 12)) {
            val d = (k * CITY_SPACING - f.travel).toFloat()
            if (d < 170f || d > 290f) continue
            val seed = hash((k % 4096).toFloat(), 3f)
            val x = 24f + seed * 60f
            val tall = (5f + 16f * hash((k % 4096).toFloat(), 7f)) * weight
            val half = 3f + 4f * seed
            val alpha = weight * NeonLoFiHistory.smooth(170f, 190f, d) * (1f - NeonLoFiHistory.smooth(260f, 290f, d))
            f.projectLocal(x - half, 0f, d, width, height, p, 0)
            f.projectLocal(x + half, 0f, d, width, height, p, 2)
            f.projectLocal(x + half, tall, d, width, height, p, 4)
            f.projectLocal(x - half, tall, d, width, height, p, 6)
            quad(far, paint.mix(NeonLoFiPaint.FAR_LAND, NeonLoFiPaint.SKY_LOW, 0.3f, 0.9f, alpha).toArgb(), p)
            // A few warm windows, fixed by the building's seed.
            val window = paint.color(NeonLoFiPaint.LAMP, 0.10f, alpha).toArgb()
            for (w in 0 until 4) {
                if (hash(k.toFloat() % 4096f, w + 11f) < 0.45f) continue
                val wx = x - half * 0.6f + w * half * 0.4f
                val wy = tall * (0.3f + 0.5f * hash(w.toFloat(), k.toFloat() % 4096f))
                f.projectLocal(wx, wy, d, width, height, q, 0)
                f.projectLocal(wx + half * 0.15f, wy + 0.8f, d, width, height, q, 2)
                rect(far, q[0], q[3], q[2], q[1], window)
            }
        }
    }

    /** Tall poles with crossbars on the hill side, and three wires that sag between them. */
    private fun poles(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, core: Float, portable: Boolean) {
        val f = world.flight
        spanCount = 0
        val first = floor(f.travel / POLE_SPACING).toLong()
        val segments = if (portable) 6 else 14
        val wireWidth = max(0.7f, core * 0.9f)
        for (k in first until first + 9) {
            val d0 = (k * POLE_SPACING - f.travel).toFloat()
            val d1 = d0 + POLE_SPACING.toFloat()
            if (d1 < NeonLoFiFlight.NEAR || d0 > POLE_FAR) continue
            val fade = distanceFade(max(d0, 1f), POLE_FAR)
            val ink = paint.color(NeonLoFiPaint.LAND, 1f, fade).toArgb()
            if (d0 >= NeonLoFiFlight.NEAR) {
                // The pole and its crossbar.
                f.projectLocal(POLE_X - 0.13f, 0f, d0, width, height, p, 0)
                f.projectLocal(POLE_X + 0.13f, 0f, d0, width, height, p, 2)
                f.projectLocal(POLE_X + 0.10f, POLE_HEIGHT, d0, width, height, p, 4)
                f.projectLocal(POLE_X - 0.10f, POLE_HEIGHT, d0, width, height, p, 6)
                quad(wires, ink, p)
                f.projectLocal(POLE_X - ARM, CROSSBAR, d0, width, height, q, 0)
                f.projectLocal(POLE_X + ARM, CROSSBAR, d0, width, height, q, 2)
                line(wires, q[0], q[1], q[2], q[3], max(wireWidth * 1.5f, 0.12f * height * NeonLoFiFlight.FOCAL / d0), ink)
            }
            // Three wires: one from each end of the crossbar and one from the top.
            for (w in 0 until 3) {
                val x = POLE_X + (w - 1) * ARM
                val y = if (w == 1) POLE_HEIGHT - 0.2f else CROSSBAR
                var px = 0f; var py = 0f
                var drawn = false
                for (s in 0..segments) {
                    val t = s / segments.toFloat()
                    val d = d0 + (d1 - d0) * t
                    if (d < NeonLoFiFlight.NEAR) continue
                    f.projectLocal(x, y - SAG * 4f * t * (1f - t), d, width, height, q, 0)
                    if (drawn) line(wires, px, py, q[0], q[1], wireWidth, ink)
                    px = q[0]; py = q[1]; drawn = true
                }
            }
            spanCount++
        }
    }

    /** The cyan-inlaid rail on the sea side and the matte barrier on the hill side. */
    private fun rail(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, portable: Boolean) {
        val f = world.flight
        val segments = if (portable) 16 else 40
        val metal = paint.color(NeonLoFiPaint.METAL, 0.9f).toArgb()
        val barrier = paint.color(NeonLoFiPaint.LAND, 1.4f).toArgb()
        val barrierCap = paint.color(NeonLoFiPaint.METAL, 0.45f).toArgb()
        val railLight = world.railLight * world.controls[11]
        // Geometric steps give equal screen steps from the near plane to the far end.
        var prevD = NeonLoFiFlight.NEAR
        for (s in 1..segments) {
            val d = NeonLoFiFlight.NEAR * (RAIL_FAR / NeonLoFiFlight.NEAR).pow(s / segments.toFloat())
            val fade = distanceFade(d, RAIL_FAR)
            // The barrier: a low matte wall.
            wall(near, f, -BARRIER_X, 0f, 0.42f, prevD, d, width, height, barrier, fade)
            wall(near, f, -BARRIER_X, 0.42f, 0.5f, prevD, d, width, height, barrierCap, fade)
            // The rail's metal band, then its thin cyan inlay.
            wall(near, f, NeonLoFiWorld.RAIL_X, 0.55f, 0.76f, prevD, d, width, height, metal, fade)
            val z = f.travel + (prevD + d) * 0.5
            var run = 0f
            for (a in world.accents) if (a.region == 1 && a.age < 3f) {
                val inside = abs(z - a.z) < a.length * 0.5
                if (inside) run = max(run, a.strength * exp(-a.age / 1.2f) * min(1f, a.age / 0.12f))
            }
            val power = (INLAY + 0.12f * railLight + RUN_LIGHT * run * world.controls[10]) * world.controls[11]
            wall(near, f, NeonLoFiWorld.RAIL_X - 0.02f, 0.64f, 0.69f, prevD, d, width, height,
                paint.color(NeonLoFiPaint.RAIL, power, fade).toArgb(), fade)
            prevD = d
        }
        // The rail's posts, dark, every few units.
        val first = ceil((f.travel + NeonLoFiFlight.NEAR) / RAIL_POSTS).toLong()
        val post = paint.color(NeonLoFiPaint.LAND, 1.2f).toArgb()
        for (k in first until first + (if (portable) 10 else 24)) {
            val d = (k * RAIL_POSTS - f.travel).toFloat()
            if (d > 60f) break
            f.projectLocal(NeonLoFiWorld.RAIL_X, 0f, d, width, height, p, 0)
            f.projectLocal(NeonLoFiWorld.RAIL_X + 0.12f, 0f, d, width, height, p, 2)
            f.projectLocal(NeonLoFiWorld.RAIL_X + 0.12f, 0.6f, d, width, height, p, 4)
            f.projectLocal(NeonLoFiWorld.RAIL_X, 0.6f, d, width, height, p, 6)
            quad(near, post, p)
        }
    }

    /** Lamp posts on the sea side, each with an arm over the road and an amber head. */
    private fun lamps(world: NeonLoFiWorld, paint: NeonLoFiPaint, width: Float, height: Float, core: Float) {
        val f = world.flight
        lampCount = 0
        val first = floor(f.travel / LAMP_SPACING).toLong()
        val pole = paint.color(NeonLoFiPaint.METAL, 0.5f).toArgb()
        for (k in first until first + 8) {
            if (!lampStands(k)) continue
            val d = (k * LAMP_SPACING - f.travel).toFloat()
            if (d < NeonLoFiFlight.NEAR || d > LAMP_FAR) continue
            val tall = lampHeight(k)
            val fade = distanceFade(d, LAMP_FAR)
            f.projectLocal(LAMP_POST_X - 0.1f, 0f, d, width, height, p, 0)
            f.projectLocal(LAMP_POST_X + 0.1f, 0f, d, width, height, p, 2)
            f.projectLocal(LAMP_POST_X + 0.08f, tall, d, width, height, p, 4)
            f.projectLocal(LAMP_POST_X - 0.08f, tall, d, width, height, p, 6)
            quad(near, pole, p)
            f.projectLocal(LAMP_POST_X, tall, d, width, height, q, 0)
            f.projectLocal(LAMP_HEAD_X, tall - 0.1f, d, width, height, q, 2)
            val scale = height * NeonLoFiFlight.FOCAL / d
            line(near, q[0], q[1], q[2], q[3], max(core, 0.12f * scale), pole)
            // The head: small and dim near the car, so a passing lamp never flashes a cell.
            val head = 0.18f * scale
            val light = fade * NeonLoFiHistory.smooth(3f, 10f, d)
            glow.glow(q[2], q[3] + head * 0.4f, max(core * 1.2f, head), paint.color(NeonLoFiPaint.LAMP, 0.55f * light).toArgb(), 8)
            glow.glow(q[2], q[3] + head * 0.4f, max(core * 3f, head * 3.5f), paint.color(NeonLoFiPaint.LAMP, 0.06f * light, 0.5f).toArgb(), 10)
            lampCount++
        }
    }

    companion object {
        /** Lamps: one every [LAMP_SPACING] units, two lane dashes, on posts at [LAMP_POST_X] with heads toward the road. */
        const val LAMP_SPACING = NeonLoFiFlight.DASH * NeonLoFiFlight.LAMP_EVERY.toDouble()
        const val LAMP_POST_X = 7.0f
        const val LAMP_HEAD_X = 5.2f
        const val LAMP_FAR = 160f
        /** Poles on the hill side: spacing, x, height, the crossbar's height and half width, and the wires' sag. */
        const val POLE_SPACING = 20.0
        const val POLE_X = -6.5f
        const val POLE_HEIGHT = 9f
        const val CROSSBAR = 8.4f
        const val ARM = 0.8f
        const val SAG = 0.9f
        const val POLE_FAR = 220f
        /** The rail's far end, its post spacing, the barrier's x, and the inlay's light at rest and in a body hit's run. */
        const val RAIL_FAR = 140f
        const val RAIL_POSTS = 2.5
        const val BARRIER_X = 3.8f
        const val INLAY = 0.30f
        const val RUN_LIGHT = 0.16f
        const val CITY_SPACING = 9.0

        /** Whether lamp [k] stands: most do, a few are missing, fixed by the world place. */
        fun lampStands(k: Long): Boolean = hash((k % 4096).toFloat(), 21f) > 0.18f
        /** Lamp [k]'s height: two groups of posts. */
        fun lampHeight(k: Long): Float = if (hash((k % 4096).toFloat(), 5f) > 0.5f) 6.4f else 5.6f

        fun hash(x: Float, y: Float): Float = fract(sin(x * 127.1f + y * 311.7f) * 43758.5453f)
        fun fract(x: Float): Float = x - floor(x)
        fun rect(mesh: TriangleMesh, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
            val v = mesh.vertex(left, top, color); mesh.vertex(right, top, color)
            mesh.vertex(right, bottom, color); mesh.vertex(left, bottom, color); mesh.quad(v, v + 1, v + 2, v + 3)
        }
        fun quad(mesh: TriangleMesh, color: Int, p: FloatArray) {
            val v = mesh.vertex(p[0], p[1], color)
            for (i in 1..3) mesh.vertex(p[i * 2], p[i * 2 + 1], color)
            mesh.quad(v, v + 1, v + 2, v + 3)
        }
        fun line(mesh: TriangleMesh, ax: Float, ay: Float, bx: Float, by: Float, width: Float, color: Int) {
            val dx = bx - ax; val dy = by - ay; val l = hypot(dx, dy).coerceAtLeast(0.001f)
            val nx = -dy / l * width * 0.5f; val ny = dx / l * width * 0.5f
            val v = mesh.vertex(ax + nx, ay + ny, color); mesh.vertex(bx + nx, by + ny, color)
            mesh.vertex(bx - nx, by - ny, color); mesh.vertex(ax - nx, ay - ny, color)
            mesh.quad(v, v + 1, v + 2, v + 3)
        }
        private val wallPoint = FloatArray(8)
        /** A vertical band at road-local [x] from height [y0] to [y1], between distances [d0] and [d1]. */
        fun wall(mesh: TriangleMesh, f: NeonLoFiFlight, x: Float, y0: Float, y1: Float, d0: Float, d1: Float,
            width: Float, height: Float, color: Int, fade: Float = 1f) {
            if (fade <= 0.01f) return
            val p = wallPoint
            f.projectLocal(x, y0, d0, width, height, p, 0)
            f.projectLocal(x, y0, d1, width, height, p, 2)
            f.projectLocal(x, y1, d1, width, height, p, 4)
            f.projectLocal(x, y1, d0, width, height, p, 6)
            quad(mesh, color, p)
        }
        /** A flat band on the road from road-local [x0] to [x1], between distances [d0] and [d1]. */
        fun band(mesh: TriangleMesh, f: NeonLoFiFlight, x0: Float, x1: Float, d0: Float, d1: Float,
            width: Float, height: Float, color: Int) {
            val p = wallPoint
            f.projectLocal(x0, 0f, d0, width, height, p, 0)
            f.projectLocal(x1, 0f, d0, width, height, p, 2)
            f.projectLocal(x1, 0f, d1, width, height, p, 4)
            f.projectLocal(x0, 0f, d1, width, height, p, 6)
            quad(mesh, color, p)
        }
    }
}
