package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One of Twin Bloom's two poppy heads: two unequal whorls of [PoppyPetal] round a golden heart.
 *
 * The head keeps its petals for its whole life, each with a stable id, a seeded angle, fan width,
 * fold, scallop and veins. It is drawn in its own tilted basis, in a fixed shingle order worked out
 * once from that tilt: the far petals of the outer whorl first, then the inner whorl, then the
 * heart, and last the outer half of one large front lip. The order never changes while it plays,
 * so a petal never pops in front of another.
 *
 * [build] writes the head into a shared [TriangleMesh]. The veins of each petal follow right after
 * its sheet, so the petals in front of it hide them too.
 */
internal class BloomHead(
    /** Petals in the outer whorl and in the inner one. */
    outer: Int,
    inner: Int,
    seed: Int,
    /** The tilt of the face, about the screen's x and y axes, in radians. */
    private val tiltX: Float,
    private val tiltY: Float,
    /** The angle the large front lip points at, and the angle of a long petal that spills sideways. */
    lipAngle: Float,
    spillAngle: Float,
    /** The share of the head's band groups, first and count. */
    firstGroup: Int,
    groupCount: Int,
    /** How many seed head rays and stamens the heart has. */
    private val stamens: Int,
    /** The seed head's radius in units of the flower's radius. */
    private val seedRadius: Float,
    /** How deep this head's ridged folds are against the plan's. */
    foldScale: Float = 1f,
) {
    val petals: List<PoppyPetal>

    /** The order the petals are drawn in, far to near; the last one is the front lip. */
    val order: IntArray

    /** The front lip's index in [petals]. */
    val lip: Int

    /** Each petal's pose for the next build. */
    val poses: List<PetalPose>

    // The basis of the tilted face, rows of a rotation.
    private val m00: Float
    private val m01: Float
    private val m02: Float
    private val m10: Float
    private val m11: Float
    private val m12: Float
    private val m20: Float
    private val m21: Float
    private val m22: Float

    /** Where the head sits on screen and its outer radius, in pixels. */
    var centreX = 0f
    var centreY = 0f
    var radius = 1f

    // The stamens' seeded angles, lengths and droops, and which carry a yellow tip.
    private val stamenAngle = FloatArray(stamens)
    private val stamenLength = FloatArray(stamens)
    private val stamenLift = FloatArray(stamens)
    private val stamenTip = BooleanArray(stamens)

    init {
        val rng = Rng(seed.toLong() * 7_919L + 13L)
        val total = outer + inner
        val list = ArrayList<PoppyPetal>(total)
        // The outer whorl covers the full turn with jittered gaps; the inner one sits between.
        val lipIndex = 0
        for (index in 0 until total) {
            val isInner = index >= outer
            val count = if (isInner) inner else outer
            val slot = if (isInner) index - outer else index
            val step = 2f * PI.toFloat() / count
            val jitter = (rng.next() - 0.5f) * 0.35f * step
            var angle = lipAngle + slot * step + jitter + if (isInner) step * 0.5f else 0f
            if (!isInner && slot == 0) angle = lipAngle
            val spill = !isInner && abs(wrap(angle - spillAngle)) < step * 0.5f
            val fan = if (isInner) 0.62f + 0.2f * rng.next() else 0.68f + 0.2f * rng.next()
            val length = when {
                spill -> 1.12f
                isInner -> 0.76f + 0.1f * rng.next()
                slot == 0 -> 1.1f
                else -> 0.98f + 0.12f * rng.next()
            }
            val groups = max(1, groupCount / total + 1)
            val group = firstGroup + (index * groupCount) / total
            val petal = PoppyPetal(
                angle = angle,
                fan = fan,
                length = length,
                hand = if (rng.next() < 0.5f) -1f else 1f,
                inner = isInner,
                fold = (0.03f + 0.025f * rng.next()) * foldScale,
                foldPhase = rng.next() * 6.283f,
                scallopA = 0.035f + 0.04f * rng.next(),
                scallopPhaseA = rng.next() * 6.283f,
                scallopB = 0.01f + 0.018f * rng.next(),
                scallopPhaseB = rng.next() * 6.283f,
                crimpPhase = rng.next() * 6.283f,
                group = min(group, firstGroup + groupCount - 1),
                groups = min(groups, firstGroup + groupCount - group),
            )
            // Eight to eighteen forking veins, spread over the whole width near the root.
            val veins = 8 + (rng.next() * 11f).toInt().coerceAtMost(10)
            petal.veins = veins
            for (v in 0 until veins) {
                val across = -0.9f + 1.8f * (v + 0.5f + 0.4f * (rng.next() - 0.5f)) / veins
                petal.veinFrom[v] = across * 0.25f
                petal.veinTo[v] = across
                petal.veinFork[v] = if (rng.next() < 0.55f) 0.35f + 0.3f * rng.next() else 2f
                petal.veinForkTo[v] = (across + (if (rng.next() < 0.5f) -1f else 1f) * (0.08f + 0.1f * rng.next())).coerceIn(-0.95f, 0.95f)
            }
            for (c in 0 until PoppyPetal.STRIPES) petal.stripes[c] = 0.86f + 0.24f * rng.next()
            list += petal
        }
        petals = list
        poses = List(total) { PetalPose() }
        lip = lipIndex

        val cx = cos(tiltX)
        val sx = sin(tiltX)
        val cy = cos(tiltY)
        val sy = sin(tiltY)
        // A turn about x, then about y.
        m00 = cy; m01 = sy * sx; m02 = sy * cx
        m10 = 0f; m11 = cx; m12 = -sx
        m20 = -sy; m21 = cy * sx; m22 = cy * cx

        // The fixed shingle order: each whorl far to near by its tip's depth when fully open.
        val probe = FloatArray(3)
        val pose = PetalPose()
        val depth = FloatArray(total) { index ->
            list[index].local(1f, 0f, pose, probe, 0)
            m20 * probe[0] + m21 * probe[1] + m22 * probe[2]
        }
        val outerOrder = (0 until outer).filter { it != lipIndex }.sortedBy { depth[it] }
        val innerOrder = (outer until total).sortedBy { depth[it] }
        order = (outerOrder + innerOrder + lipIndex).toIntArray()

        for (k in 0 until stamens) {
            stamenAngle[k] = 2f * PI.toFloat() * (k + 0.5f * rng.next()) / stamens
            stamenLength[k] = 0.12f + 0.14f * rng.next()
            stamenLift[k] = 0.03f + 0.05f * rng.next()
            stamenTip[k] = rng.next() < 0.7f
        }
    }

    // Scratch for one sheet: points on screen with depth, and the shading of each corner.
    private val px = FloatArray(MOST_CORNERS)
    private val py = FloatArray(MOST_CORNERS)
    private val pz = FloatArray(MOST_CORNERS)
    private val point = FloatArray(3)

    /** Where petal [index]'s lip tip lands on screen now, into [out] as x and y. */
    fun tip(index: Int, out: FloatArray) {
        petals[index].local(1f, 0f, poses[index], point, 0)
        out[0] = centreX + radius * (m00 * point[0] + m01 * point[1] + m02 * point[2])
        out[1] = centreY + radius * (m10 * point[0] + m11 * point[1] + m12 * point[2])
    }

    /** The mean distance of the lip tips from the heart, as a share of the radius: how far the head spreads. */
    fun spread(): Float {
        var sum = 0f
        for (index in petals.indices) {
            tip(index, tipScratch)
            val dx = tipScratch[0] - centreX
            val dy = tipScratch[1] - centreY
            sum += sqrt(dx * dx + dy * dy)
        }
        return sum / petals.size / radius
    }

    private val tipScratch = FloatArray(2)

    /**
     * Adds the whole head to [mesh] in [dye], at [light]. [along] and [across] set the corners of
     * each sheet, [veinShare] how many of each petal's veins are drawn and [veinAlpha] how strong.
     */
    fun build(mesh: TriangleMesh, look: BloomLight, dye: BloomLight.Dye, light: Float, along: Int, across: Int,
              veinShare: Float, veinAlpha: Float, stamenShare: Float) {
        var lipBase = -1
        for (position in order.indices) {
            val index = order[position]
            shadow(mesh, index)
            if (index == lip) {
                // The lip's root half goes under the heart, its outer half over it.
                lipBase = sheet(mesh, look, dye, light, index, along, across)
                if (lipBase >= 0) quads(mesh, lipBase, along, across, 0, LIP_SPLIT * (along - 1))
                heart(mesh, look, stamenShare)
                if (lipBase >= 0) {
                    quads(mesh, lipBase, along, across, (LIP_SPLIT * (along - 1)).toInt(), (along - 1).toFloat())
                    veins(mesh, dye, light, index, veinShare, veinAlpha)
                }
                continue
            }
            val base = sheet(mesh, look, dye, light, index, along, across)
            if (base < 0) continue
            quads(mesh, base, along, across, 0, (along - 1).toFloat())
            veins(mesh, dye, light, index, veinShare, veinAlpha)
        }
        if (lipBase < 0 && order.isEmpty()) heart(mesh, look, stamenShare)
    }

    /** Projects a point of the flower's space onto the screen, into [px], [py] and [pz] at [k]. */
    private fun project(x: Float, y: Float, z: Float, k: Int) {
        px[k] = centreX + radius * (m00 * x + m01 * y + m02 * z)
        py[k] = centreY + radius * (m10 * x + m11 * y + m12 * z)
        pz[k] = radius * (m20 * x + m21 * y + m22 * z)
    }

    /** Adds the corners of petal [index]'s sheet with their colours, and answers the first corner, or -1. */
    private fun sheet(mesh: TriangleMesh, look: BloomLight, dye: BloomLight.Dye, light: Float, index: Int, along: Int, across: Int): Int {
        val count = along * across
        if (mesh.vertexCount + count > mesh.maxVertices) return -1
        val petal = petals[index]
        val pose = poses[index]
        for (i in 0 until along) {
            val s = i / (along - 1f)
            for (j in 0 until across) {
                val t = -1f + 2f * j / (across - 1f)
                petal.local(s, t, pose, point, 0)
                project(point[0], point[1], point[2], i * across + j)
            }
        }
        val first = mesh.vertexCount
        val stripeStep = (PoppyPetal.STRIPES - 1) / max(1, across - 1)
        for (i in 0 until along) {
            val s = i / (along - 1f)
            for (j in 0 until across) {
                val k = i * across + j
                // The normal from the neighbouring corners along and across.
                val a0 = if (i > 0) k - across else k
                val a1 = if (i < along - 1) k + across else k
                val b0 = if (j > 0) k - 1 else k
                val b1 = if (j < across - 1) k + 1 else k
                val ux = px[a1] - px[a0]
                val uy = py[a1] - py[a0]
                val uz = pz[a1] - pz[a0]
                val vx = px[b1] - px[b0]
                val vy = py[b1] - py[b0]
                val vz = pz[b1] - pz[b0]
                var nx = uy * vz - uz * vy
                var ny = uz * vx - ux * vz
                var nz = ux * vy - uy * vx
                val n = sqrt(nx * nx + ny * ny + nz * nz)
                if (n > 1e-6f) { nx /= n; ny /= n; nz /= n } else { nx = 0f; ny = 0f; nz = 1f }
                // Two-sided: the side the viewer sees faces the viewer.
                if (nz < 0f) { nx = -nx; ny = -ny; nz = -nz }
                val lit = nx * LIGHT_X + ny * LIGHT_Y + nz * LIGHT_Z
                val t = -1f + 2f * j / (across - 1f)
                val rim = max(PoppyPetal.smooth(0.9f, 1f, s), PoppyPetal.smooth(0.9f, 1f, abs(t)) * PoppyPetal.smooth(0.25f, 0.7f, s))
                val stripe = petal.stripes[(j * stripeStep).coerceAtMost(PoppyPetal.STRIPES - 1)]
                val rgb = look.shade(dye, s, rim, nz, lit, 1f + (stripe - 1f) * PoppyPetal.smooth(0.08f, 0.5f, s), light)
                val edge = i == along - 1 || j == 0 || j == across - 1
                val alpha = if (edge) RIM_ALPHA else BODY_ALPHA
                mesh.vertex(px[k], py[k], (alpha shl 24) or rgb)
            }
        }
        return first
    }

    /**
     * The shadow petal [index] casts on the petals under it: its own outline, a little away from the
     * light, dark in the middle and clear at the rim. The petal then covers all of it but the band
     * that falls outside its edge, so each overlap reads as a layer.
     */
    private fun shadow(mesh: TriangleMesh, index: Int) {
        val along = SHADOW_ALONG
        val across = SHADOW_ACROSS
        if (mesh.vertexCount + along * across > mesh.maxVertices) return
        val petal = petals[index]
        val pose = poses[index]
        val dx = -LIGHT_X * SHADOW_REACH * radius
        val dy = -LIGHT_Y * SHADOW_REACH * radius
        val first = mesh.vertexCount
        for (i in 0 until along) {
            val s = i / (along - 1f)
            for (j in 0 until across) {
                val t = -1f + 2f * j / (across - 1f)
                petal.local(s, t, pose, point, 0)
                project(point[0], point[1], point[2], 0)
                val rim = i == along - 1 || j == 0 || j == across - 1
                val alpha = if (rim) 0 else (SHADOW_ALPHA * PoppyPetal.smooth(0f, 0.3f, s)).toInt()
                mesh.vertex(px[0] + dx, py[0] + dy, alpha shl 24)
            }
        }
        quads(mesh, first, along, across, 0, (along - 1).toFloat())
    }

    /** Joins the rows of a sheet from [fromRow] up to [toRow]. */
    private fun quads(mesh: TriangleMesh, base: Int, along: Int, across: Int, fromRow: Int, toRow: Float) {
        val last = min(along - 1, toRow.toInt())
        for (i in fromRow until last) for (j in 0 until across - 1) {
            val a = base + i * across + j
            mesh.quad(a, a + 1, a + 1 + across, a + across)
        }
    }

    /** Branching veins in material coordinates, mapped through the same sheet, thinned where they crowd. */
    private fun veins(mesh: TriangleMesh, dye: BloomLight.Dye, light: Float, index: Int, share: Float, strength: Float) {
        if (share <= 0f || strength <= 0f) return
        val petal = petals[index]
        val pose = poses[index]
        val drawn = max(1, (petal.veins * share).toInt())
        // The projected width at mid length, over the veins drawn, is their spacing in pixels.
        petal.local(0.6f, -1f, pose, point, 0)
        project(point[0], point[1], point[2], 0)
        petal.local(0.6f, 1f, pose, point, 0)
        project(point[0], point[1], point[2], 1)
        val spacing = hypot(px[1] - px[0], py[1] - py[0]) / drawn
        val fade = PoppyPetal.smooth(1.5f, 4.5f, spacing)
        if (fade <= 0.01f) return
        val alpha = (strength * fade * 255f).toInt().coerceIn(0, 255)
        val rgb = (BloomLight.encode(dye.vein[0] * light) shl 16) or (BloomLight.encode(dye.vein[1] * light) shl 8) or
            BloomLight.encode(dye.vein[2] * light)
        val colour = (alpha shl 24) or rgb
        val step = petal.veins.toFloat() / drawn
        for (n in 0 until drawn) {
            val v = (n * step).toInt().coerceAtMost(petal.veins - 1)
            line(mesh, petal, pose, colour, petal.veinFrom[v], petal.veinTo[v], VEIN_START, VEIN_END, VEIN_SAMPLES)
            val fork = petal.veinFork[v]
            if (fork < 1f) {
                val at = petal.veinFrom[v] + (petal.veinTo[v] - petal.veinFrom[v]) * curve(fork)
                lineFrom(mesh, petal, pose, colour, at, petal.veinForkTo[v], fork, VEIN_END)
            }
        }
    }

    private fun curve(s: Float): Float = (s - VEIN_START) / (VEIN_END - VEIN_START)

    /** A vein from ([s0], across [from]) to ([s1], across [to]), its t eased along s. */
    private fun line(mesh: TriangleMesh, petal: PoppyPetal, pose: PetalPose, colour: Int,
                     from: Float, to: Float, s0: Float, s1: Float, samples: Int) {
        if (mesh.vertexCount + samples * 2 > mesh.maxVertices) return
        for (n in 0 until samples) {
            val u = n / (samples - 1f)
            val s = s0 + (s1 - s0) * u
            val t = from + (to - from) * u
            petal.local(s, t, pose, point, 0)
            project(point[0], point[1], point[2], n)
        }
        strip(mesh, samples, colour)
    }

    private fun lineFrom(mesh: TriangleMesh, petal: PoppyPetal, pose: PetalPose, colour: Int,
                         from: Float, to: Float, s0: Float, s1: Float) =
        line(mesh, petal, pose, colour, from, to, s0, s1, FORK_SAMPLES)

    /** A strip about a pixel wide along the first [samples] points of the scratch. */
    private fun strip(mesh: TriangleMesh, samples: Int, colour: Int, half: Float = VEIN_HALF) {
        var before = -1
        for (n in 0 until samples) {
            val a = max(0, n - 1)
            val b = min(samples - 1, n + 1)
            var ox = -(py[b] - py[a])
            var oy = px[b] - px[a]
            val l = sqrt(ox * ox + oy * oy)
            if (l > 1e-4f) { ox = ox / l * half; oy = oy / l * half } else { ox = 0f; oy = half }
            val v = mesh.vertex(px[n] - ox, py[n] - oy, colour)
            mesh.vertex(px[n] + ox, py[n] + oy, colour)
            if (before >= 0 && v >= 0) mesh.quad(before, v, v + 1, before + 1)
            before = v
        }
    }

    /** The heart: a ring of fine dark stamens with sparse yellow tips round a ribbed golden seed head. */
    private fun heart(mesh: TriangleMesh, look: BloomLight, share: Float) {
        val lift = HEART_LIFT * poses[lip].cup
        val drawn = (stamens * share).toInt().coerceIn(0, stamens)
        val filament = (FILAMENT_ALPHA shl 24) or (look.filament and 0xFFFFFF)
        val anther = (0xFF shl 24) or (look.anther and 0xFFFFFF)
        val stride = if (drawn > 0) stamens.toFloat() / drawn else 1f
        val half = max(0.5f, radius * 0.0036f)
        for (n in 0 until drawn) {
            val k = (n * stride).toInt().coerceAtMost(stamens - 1)
            val ca = cos(stamenAngle[k])
            val sa = sin(stamenAngle[k])
            for (u in 0 until STAMEN_SAMPLES) {
                val f = u / (STAMEN_SAMPLES - 1f)
                val r = seedRadius * 0.8f + stamenLength[k] * f
                val z = lift + stamenLift[k] * f * (1.6f - f)
                project(ca * r, sa * r, z, u)
            }
            strip(mesh, STAMEN_SAMPLES, filament, half)
            if (stamenTip[k]) {
                val tx = px[STAMEN_SAMPLES - 1]
                val ty = py[STAMEN_SAMPLES - 1]
                val size = max(0.9f, radius * 0.011f)
                if (mesh.vertexCount + 4 <= mesh.maxVertices) {
                    val a = mesh.vertex(tx - size, ty, anther)
                    mesh.vertex(tx, ty - size, anther)
                    mesh.vertex(tx + size, ty, anther)
                    mesh.vertex(tx, ty + size, anther)
                    mesh.quad(a, a + 1, a + 2, a + 3)
                }
            }
        }
        // The seed head: a fan of rays from a raised middle, alternating light and dark.
        if (mesh.vertexCount + SEED_RAYS + 2 > mesh.maxVertices) return
        project(0f, 0f, lift + seedRadius * 0.6f, 0)
        val middle = mesh.vertex(px[0], py[0], (0xFF shl 24) or (look.seed and 0xFFFFFF))
        val first = mesh.vertexCount
        for (ray in 0 until SEED_RAYS) {
            val a = 2f * PI.toFloat() * ray / SEED_RAYS
            project(cos(a) * seedRadius, sin(a) * seedRadius, lift + seedRadius * 0.15f, 1)
            val c = if (ray % 2 == 0) look.seed else look.seedRay
            mesh.vertex(px[1], py[1], (0xFF shl 24) or (c and 0xFFFFFF))
        }
        for (ray in 0 until SEED_RAYS) mesh.triangle(middle, first + ray, first + (ray + 1) % SEED_RAYS)
    }

    internal companion object {
        const val MOST_ALONG = 25
        const val MOST_ACROSS = 33
        const val MOST_CORNERS = MOST_ALONG * MOST_ACROSS

        /** The share of the lip's rows drawn under the heart. */
        const val LIP_SPLIT = 0.28f
        const val BODY_ALPHA = 0xF5
        const val RIM_ALPHA = 0x90

        // The light comes from the upper left and a little in front.
        private const val LIGHT_X = -0.62f
        private const val LIGHT_Y = -0.58f
        private const val LIGHT_Z = 0.53f

        // The cast shadow: a coarse copy of the sheet, moved away from the light by a share of the radius.
        const val SHADOW_ALONG = 13
        const val SHADOW_ACROSS = 17
        const val SHADOW_REACH = 0.04f
        const val SHADOW_ALPHA = 150f

        const val VEIN_START = 0.06f
        const val VEIN_END = 0.93f
        const val VEIN_SAMPLES = 10
        const val FORK_SAMPLES = 5
        const val VEIN_HALF = 0.45f

        const val HEART_LIFT = 0.05f
        const val STAMEN_SAMPLES = 4
        const val FILAMENT_ALPHA = 0xE0
        const val SEED_RAYS = 18

        /** The corners one head needs at most: sheets, veins and the heart. */
        fun cornersOf(petals: Int, stamens: Int): Int =
            petals * (MOST_CORNERS + SHADOW_ALONG * SHADOW_ACROSS + PoppyPetal.MOST_VEINS * (VEIN_SAMPLES + FORK_SAMPLES) * 2) +
                stamens * (STAMEN_SAMPLES * 2 + 4) + SEED_RAYS + 1

        private fun wrap(a: Float): Float {
            var x = a
            while (x > PI) x -= 2f * PI.toFloat()
            while (x < -PI) x += 2f * PI.toFloat()
            return x
        }

        private fun hypot(x: Float, y: Float): Float = sqrt(x * x + y * y)
    }
}
