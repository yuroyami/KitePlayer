package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The colours of one frame of [HiveMesh], all in display values from 0 to 1.
 *
 * [metal] scales the graphite and [glass] scales the lit glass, so the flash guard and the music's
 * level reach both. [footR] to [rimB] are the glass colours at the foot and the rim of a wall.
 */
internal class HivePaint {
    var metal = 1f
    var glass = 1f
    var footR = 0f
    var footG = 0f
    var footB = 0f
    var rimR = 0f
    var rimG = 0f
    var rimB = 0f
    var treble = 0f
}

/**
 * Builds the hive as triangles: for each cell, from far to near, a lit seam, the glass walls it
 * shows above the neighbour in front, a bevel ring and a top, graphite or, when lit, glass.
 *
 * Heights are in pixels. A wall is drawn only where it faces the viewer and only the part above the
 * neighbouring top, so no wall shows through a taller neighbour. Whole cells go into a batch, and a
 * batch is drawn before it could overflow the mesh. The metal takes one strip light from the upper
 * left. The glass runs from dark amber at its foot to gold at its rim. A dark cell's top stays
 * graphite, and a lit cell's top turns to glass.
 */
internal class HiveMesh {

    private val mesh = TriangleMesh(maxVertices = BATCH_VERTICES, maxIndices = BATCH_VERTICES * 3)

    /** Vertices the last frame used, over all its batches. */
    var vertices: Int = 0
        private set

    /** Walls the last frame showed, and how many of them were lit glass. */
    var walls: Int = 0
        private set
    var litWalls: Int = 0
        private set

    // Corner colours of the cap under construction.
    private val cornerShade = FloatArray(6)

    fun DrawScope.draw(
        layout: HiveLayout,
        height: FloatArray,
        glow: FloatArray,
        highlight: FloatArray,
        roughness: FloatArray,
        paint: HivePaint,
        bevel: Float,
        detailed: Boolean,
        register: FloatArray? = null,
    ) {
        mesh.clear()
        vertices = 0
        walls = 0
        litWalls = 0
        val r = layout.radius
        val cap = CAP * r
        val inner = cap * bevel
        val m = paint.metal
        for (at in 0 until layout.count) {
            val cell = layout.order[at]
            if (mesh.vertexCount + CELL_VERTICES > BATCH_VERTICES) flush()
            val h = height[cell]
            val g = glow[cell].coerceIn(0f, 1f)
            val cx = layout.screenX(layout.x[cell])
            val baseY = layout.y[cell]

            // A lit seam: a full cell at the top's height, so only the joint around the top glows.
            if (g > SEAM_FLOOR) {
                val k = g * SEAM * paint.glass
                val colour = argb(paint.footR * k, paint.footG * k, paint.footB * k)
                val mid = mesh.vertex(cx, layout.screenY(baseY, h), colour)
                val first = mesh.vertexCount
                for (c in 0 until 6) {
                    mesh.vertex(cx + layout.cornerX(c, r), layout.screenY(baseY + layout.cornerY(c, r), h), colour)
                }
                for (c in 0 until 6) mesh.triangle(mid, first + c, first + (c + 1) % 6)
            }

            // The walls that face the viewer, above the neighbour in front.
            for (edge in 0 until 6) {
                val facing = HiveLayout.EDGE_SIN[edge]
                if (facing <= FACING_FLOOR) continue
                val other = layout.neighbour[cell * 6 + (edge + 1) % 6]
                val foot = if (other >= 0) height[other] else 0f
                if (wallSpan(h, foot) < WALL_FLOOR) continue
                walls++
                val a = edge
                val b = (edge + 1) % 6
                val ax = cx + layout.cornerX(a, cap)
                val bx = cx + layout.cornerX(b, cap)
                val ay = baseY + layout.cornerY(a, cap)
                val by = baseY + layout.cornerY(b, cap)
                val light = dot(HiveLayout.EDGE_COS[edge], facing)
                val steel = (WALL_DARK + WALL_LIT * light) * m
                // Glass reads brighter where the wall is taller: more glass for the light to cross.
                val depth = ((h - foot) / (RELIEF * r)).coerceIn(0f, 1f)
                val lit = g * (0.55f + 0.45f * depth)
                if (lit > 0.05f) litWalls++
                val gl = paint.glass * lit
                val keep = 1f - lit
                val top = argb(steel * keep * GRAPHITE_R + paint.rimR * gl, steel * keep * GRAPHITE_G + paint.rimG * gl, steel * keep * GRAPHITE_B + paint.rimB * gl)
                val low = argb(steel * keep * FOOT_DARK * GRAPHITE_R + paint.footR * gl, steel * keep * FOOT_DARK * GRAPHITE_G + paint.footG * gl, steel * keep * FOOT_DARK * GRAPHITE_B + paint.footB * gl)
                val p = mesh.vertex(ax, layout.screenY(ay, h), top)
                val q = mesh.vertex(bx, layout.screenY(by, h), top)
                val u = mesh.vertex(bx, layout.screenY(by, foot), low)
                val v = mesh.vertex(ax, layout.screenY(ay, foot), low)
                mesh.quad(p, q, u, v)
            }

            // The top: contact shadows from taller neighbours darken the corners they share.
            val rough = roughness[cell]
            for (c in 0 until 6) {
                var shadow = 0f
                for (side in 0 until 2) {
                    val other = layout.neighbour[cell * 6 + (c + side) % 6]
                    if (other < 0) continue
                    shadow = max(shadow, ((height[other] - h) / (SHADOW_REACH * r)).coerceIn(0f, 1f))
                }
                cornerShade[c] = 1f - SHADOW * shadow
            }
            val treble = paint.treble * highlight[cell]
            // A lit channel cell has a glass top: the light shows through it, brightest at the rim.
            val o = glassTop(g)
            val reg = register?.get(cell)?.coerceIn(0f, 1f) ?: 0f
            // A dimly lit cell is dark glass, never a grey and amber mix.
            val through = o * paint.glass * (GLASS_DIM + (1f - GLASS_DIM) * g)
            if (detailed) {
                for (edge in 0 until 6) {
                    val a = edge
                    val b = (edge + 1) % 6
                    val facing = dot(HiveLayout.EDGE_COS[edge], HiveLayout.EDGE_SIN[edge])
                    val shade = (BEVEL_DARK + (BEVEL_LIT - BEVEL_DARK) * facing * facing * facing) * m * (0.9f + 0.2f * rough) * (1f - o)
                    // The glass beside this edge, and the treble on a lifted cell, catch on the bevel.
                    val other = layout.neighbour[cell * 6 + b]
                    val near = if (other >= 0) glow[other].coerceIn(0f, 1f) else 0f
                    val catch = GLINT * near * near * paint.glass * (1f - o) + RIM_GLOW * through
                    // Treble is a pale glint on the lit side of a lifted cell's bevel.
                    val spark = SPARK * treble * facing * facing * paint.glass
                    val outerA = colourOf(shade * cornerShade[a], catch, spark)
                    val outerB = colourOf(shade * cornerShade[b], catch, spark)
                    val innerColour = colourOf(shade, catch * 0.6f, spark * 0.5f)
                    val p = mesh.vertex(cx + layout.cornerX(a, cap), layout.screenY(baseY + layout.cornerY(a, cap), h), outerA)
                    val q = mesh.vertex(cx + layout.cornerX(b, cap), layout.screenY(baseY + layout.cornerY(b, cap), h), outerB)
                    val u = mesh.vertex(cx + layout.cornerX(b, inner), layout.screenY(baseY + layout.cornerY(b, inner), h), innerColour)
                    val v = mesh.vertex(cx + layout.cornerX(a, inner), layout.screenY(baseY + layout.cornerY(a, inner), h), innerColour)
                    mesh.quad(p, q, u, v)
                }
            } else {
                // Low detail joins the bevel into one ring that shares its corners.
                val first = mesh.vertexCount
                for (c in 0 until 6) {
                    val facing = dot(HiveLayout.CORNER_COS[c], HiveLayout.CORNER_SIN[c])
                    val shade = (BEVEL_DARK + (BEVEL_LIT - BEVEL_DARK) * facing * facing * facing) * m * cornerShade[c] * (1f - o)
                    mesh.vertex(cx + layout.cornerX(c, cap), layout.screenY(baseY + layout.cornerY(c, cap), h), colourOf(shade, RIM_GLOW * through))
                    mesh.vertex(cx + layout.cornerX(c, inner), layout.screenY(baseY + layout.cornerY(c, inner), h), colourOf(shade * 0.8f, RIM_GLOW * through))
                }
                for (c in 0 until 6) {
                    val n = (c + 1) % 6
                    mesh.quad(first + c * 2, first + n * 2, first + n * 2 + 1, first + c * 2 + 1)
                }
            }
            val base = (CAP_BASE * (0.88f + 0.24f * rough)) * m
            val keep = 1f - o
            // The glass warms from deep amber at the channel's low end to pale gold at its high end.
            val core = REGISTER_CORE * reg
            val coreR = (paint.footR + (paint.rimR - paint.footR) * core) * through * CORE
            val coreG = (paint.footG + (paint.rimG - paint.footG) * core) * through * CORE
            val coreB = (paint.footB + (paint.rimB - paint.footB) * core) * through * CORE
            val edgeMix = EDGE_MIX + (1f - EDGE_MIX) * REGISTER_EDGE * reg
            // The glass top runs from the dark foot colour in the middle to the rim colour at its edge.
            val centre = mesh.vertex(cx, layout.screenY(baseY, h), argb(
                base * keep * GRAPHITE_R + coreR,
                base * keep * GRAPHITE_G + coreG,
                base * keep * GRAPHITE_B + coreB,
            ))
            val first = mesh.vertexCount
            for (c in 0 until 6) {
                val toward = dot(HiveLayout.CORNER_COS[c], HiveLayout.CORNER_SIN[c])
                val shade = (base + CAP_SLOPE * m * (toward - 0.5f)) * cornerShade[c] * keep
                mesh.vertex(cx + layout.cornerX(c, inner), layout.screenY(baseY + layout.cornerY(c, inner), h), argb(
                    shade * GRAPHITE_R + (paint.footR + (paint.rimR - paint.footR) * edgeMix) * through,
                    shade * GRAPHITE_G + (paint.footG + (paint.rimG - paint.footG) * edgeMix) * through,
                    shade * GRAPHITE_B + (paint.footB + (paint.rimB - paint.footB) * edgeMix) * through,
                ))
            }
            for (c in 0 until 6) mesh.triangle(centre, first + c, first + (c + 1) % 6)

            // Machining marks: two faint strips across a graphite top, inside the bevel.
            if (detailed && o < 0.5f) {
                val mark = colourOf(base * MARK_GAIN, 0f)
                for (line in 0 until 2) {
                    val offset = (if (line == 0) -MARK_OFFSET else MARK_OFFSET) * inner
                    val half = MARK_HALF * inner
                    val ox = -MARK_SIN * offset
                    val oy = MARK_COS * offset
                    val w = max(0.6f, MARK_WIDTH * r)
                    val x0 = cx + ox - MARK_COS * half
                    val x1 = cx + ox + MARK_COS * half
                    val y0 = baseY + oy - MARK_SIN * half
                    val y1 = baseY + oy + MARK_SIN * half
                    val p = mesh.vertex(x0, layout.screenY(y0, h) - w / 2f, mark)
                    val q = mesh.vertex(x1, layout.screenY(y1, h) - w / 2f, mark)
                    val u = mesh.vertex(x1, layout.screenY(y1, h) + w / 2f, mark)
                    val v = mesh.vertex(x0, layout.screenY(y0, h) + w / 2f, mark)
                    mesh.quad(p, q, u, v)
                }
            }
        }
        flush()
    }

    private fun DrawScope.flush() {
        if (mesh.vertexCount == 0) return
        vertices += mesh.vertexCount
        drawMesh(mesh)
        mesh.clear()
    }

    // The glass rim colour that the bevels catch.
    private var rimR = 0f
    private var rimG = 0f
    private var rimB = 0f

    /** Sets the rim colour that [colourOf] lays over the metal. */
    fun rim(paint: HivePaint) {
        rimR = paint.rimR
        rimG = paint.rimG
        rimB = paint.rimB
    }

    /** Graphite at [shade] with [catch] of the glass rim colour laid over it. */
    private fun colourOf(shade: Float, catch: Float, spark: Float = 0f): Int =
        argb(shade * GRAPHITE_R + rimR * catch + spark, shade * GRAPHITE_G + rimG * catch + spark, shade * GRAPHITE_B + rimB * catch + spark)

    internal companion object {
        /** Whole cells per batch never pass this many vertices. */
        const val BATCH_VERTICES = 12_000

        /** The most vertices one cell adds: seam 7, three walls 12, bevel 24, top 7, marks 8. */
        const val CELL_VERTICES = 58

        /** The top's radius as a share of the cell's. The rest is the joint. */
        const val CAP = 0.96f

        /** How far a relief may rise, as a share of the radius. */
        const val RELIEF = 0.42f

        /** The light comes from the upper left: its direction on the screen. */
        private val LIGHT_X = -0.55f / sqrt(0.55f * 0.55f + 0.83f * 0.83f)
        private val LIGHT_Y = -0.83f / sqrt(0.55f * 0.55f + 0.83f * 0.83f)

        // The graphite's faint cool tint.
        const val GRAPHITE_R = 0.95f
        const val GRAPHITE_G = 0.97f
        const val GRAPHITE_B = 1.04f

        // Metal values at full light, as display values.
        const val PLATE = 0.015f
        const val CAP_BASE = 0.26f
        const val CAP_SLOPE = 0.16f
        const val BEVEL_LIT = 0.95f
        const val BEVEL_DARK = 0.025f
        const val WALL_DARK = 0.03f
        const val WALL_LIT = 0.08f
        const val FOOT_DARK = 0.6f
        const val MARK_GAIN = 1.12f

        /** A glass top shows from this glow and fully from the next. */
        const val GLASS_FROM = 0.14f
        const val GLASS_TO = 0.4f

        /** How far the register moves a glass top's middle and edge toward the rim colour at the high end. */
        const val REGISTER_CORE = 0.8f
        const val REGISTER_EDGE = 0.8f

        /** A glass top's light at the lowest glow, as a share of its full light. */
        const val GLASS_DIM = 0.35f

        /** The glass top's middle, as a share of the foot colour, and how far its edge leans to the rim. */
        const val CORE = 1.2f
        const val EDGE_MIX = 0.4f

        /** A glass top's bevel, as a share of the rim colour. */
        const val RIM_GLOW = 1.25f

        /** The treble's pale glint on a lifted bevel at full treble. */
        const val SPARK = 1f

        /** The glass's light on the bevel beside it. */
        const val GLINT = 1f

        /** The seam's share of the glass foot colour. */
        const val SEAM = 1.3f
        const val SEAM_FLOOR = 0.03f

        /** A taller neighbour darkens shared corners by up to this, over this share of the radius of height. */
        const val SHADOW = 0.55f
        const val SHADOW_REACH = 0.3f

        /** Walls shorter than this many pixels are left out. */
        const val WALL_FLOOR = 0.25f

        /** A wall faces the viewer when its normal points this far down the screen. */
        const val FACING_FLOOR = 0.02f

        private const val MARK_OFFSET = 0.3f
        private const val MARK_HALF = 0.55f
        private const val MARK_WIDTH = 0.035f
        private const val MARK_COS = 0.97f
        private const val MARK_SIN = -0.24f

        /** The height of wall a cell [h] high shows above a neighbour [foot] high: none below a taller one. */
        fun wallSpan(h: Float, foot: Float): Float = max(0f, h - foot)

        /** How much of a cell's top is glass at glow [g]: none on a dark cell, all on a lit one. */
        fun glassTop(g: Float): Float {
            val t = ((g - GLASS_FROM) / (GLASS_TO - GLASS_FROM)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** How much an outward normal (x, y) faces the light, 0 away to 1 toward. */
        fun dot(x: Float, y: Float): Float = (0.5f + 0.5f * (x * LIGHT_X + y * LIGHT_Y)).coerceIn(0f, 1f)

        /** A packed opaque colour from display values, each clamped to 0..1. */
        fun argb(r: Float, g: Float, b: Float): Int {
            val ri = (min(1f, max(0f, r)) * 255f + 0.5f).toInt()
            val gi = (min(1f, max(0f, g)) * 255f + 0.5f).toInt()
            val bi = (min(1f, max(0f, b)) * 255f + 0.5f).toInt()
            return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
    }
}
