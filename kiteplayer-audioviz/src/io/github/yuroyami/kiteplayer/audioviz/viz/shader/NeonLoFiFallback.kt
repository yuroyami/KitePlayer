package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.*

/**
 * The portable background: the same sky, sun, land and wet road as [NeonLoFiSky], drawn with
 * gradients and one mesh of tonal strips instead of a per-pixel shader. Each strip is a band of
 * the ground between two rows, cut across at the material edges and shaded by [groundColour], the
 * shader's ground without its fine noise.
 */
internal class NeonLoFiFallback {
    private val path = Path()
    private val disc = Path()
    /** The ground's strips, and the light the sun and the lamps throw on the wet road. */
    val ground = TriangleMesh(4096, 6144)
    val light = TriangleMesh(2048, 3072)
    private val rgb = FloatArray(3)
    private val air = FloatArray(3)
    private val point = FloatArray(4)

    fun DrawScope.draw(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView) {
        val h = size.height; val w = size.width; val horizon = view.horizon
        sky(world, paint, view, w, h, horizon)
        buildGround(world, paint, view, w, h)
        drawMesh(ground)
        drawMesh(light, BlendMode.Plus)
    }

    private fun DrawScope.sky(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView, w: Float, h: Float, horizon: Float) {
        val e = paint.skyExposure
        val haze = 0.45f + 0.5f * view.sunVisible * (0.4f + world.controls[8])
        val ups = floatArrayOf(0f, 0.04f, 0.1f, 0.2f, 0.35f, 0.55f, 0.75f, 1f)
        val colors = ArrayList<Color>(ups.size)
        val stops = ArrayList<Float>(ups.size)
        for (i in ups.indices.reversed()) {
            val up = ups[i]
            val t = NeonLoFiHistory.smooth(0f, 0.75f, up.pow(0.5f))
            val hz = exp(-up * (horizon / h) / 0.045f) * haze * 0.12f
            for (c in 0..2) {
                val low = paint.roles[NeonLoFiPaint.SKY_LOW * 3 + c]
                val base = low + (paint.roles[NeonLoFiPaint.SKY_TOP * 3 + c] - low) * t
                val hazeColour = low * 0.7f + paint.roles[NeonLoFiPaint.SUN_LOW * 3 + c] * 0.3f
                rgb[c] = (base + hazeColour * hz) * e
            }
            colors.add(NeonLoFiPaint.display(rgb)); stops.add(1f - up)
        }
        drawRect(Brush.verticalGradient(*Array(colors.size) { stops[it] to colors[it] }, startY = 0f, endY = horizon),
            Offset.Zero, Size(w, horizon + 1f))
        // The static glow round the sun.
        val r = view.sun[2]
        val centre = Offset(view.sun[0], view.sun[1])
        val outs = floatArrayOf(0f, 0.5f, 1f, 2f, 3.5f, 5f)
        val glowColours = Array(outs.size) { i ->
            val o = outs[i]
            val g = exp(-o / 0.8f) * 0.5f + exp(-o / 3.2f) * 0.2f
            for (c in 0..2) rgb[c] = paint.roles[NeonLoFiPaint.SUN_LOW * 3 + c] * 0.12f * g * e
            ((1f + o) / 6f) to NeonLoFiPaint.display(rgb)
        }
        drawCircle(Brush.radialGradient(*glowColours, center = centre, radius = r * 6f), r * 6f, centre, blendMode = BlendMode.Plus)
        // The disc and its seven still bands across the lower half, darker sky showing through each.
        disc.rewind(); disc.addOval(Rect(centre - Offset(r, r), Size(r * 2, r * 2)))
        val top = NeonLoFiPaint.display(FloatArray(3) { paint.roles[NeonLoFiPaint.SUN_TOP * 3 + it] * 1.7f * e })
        val bottom = NeonLoFiPaint.display(FloatArray(3) { paint.roles[NeonLoFiPaint.SUN_LOW * 3 + it] * 1.7f * e })
        val brush = Brush.verticalGradient(0f to top, 0.075f to top, 0.95f to bottom, 1f to bottom,
            startY = centre.y - r, endY = centre.y + r)
        airAt(world, paint, view, view.sun[0], w, h)
        val shade = NeonLoFiPaint.display(FloatArray(3) { air[it] * NeonLoFiSky.GAP_SHADE })
        clipPath(disc) {
            drawRect(shade, Offset(centre.x - r, centre.y - r), Size(r * 2, r * 2))
            var from = centre.y - r
            for (k in 0 until NeonLoFiSky.STRIPES) {
                val fk = k / (NeonLoFiSky.STRIPES - 1f)
                val middle = centre.y + (NeonLoFiSky.STRIPE_FROM + NeonLoFiSky.STRIPE_SPAN * fk) * r
                val half = (NeonLoFiSky.GAP_MIN + NeonLoFiSky.GAP_GROW * fk) * r
                if (middle - half > from) drawRect(brush, Offset(centre.x - r, from), Size(r * 2, middle - half - from))
                from = max(from, middle + half)
            }
            drawRect(brush, Offset(centre.x - r, from), Size(r * 2, centre.y + r - from))
        }
        // The far ridge, then the near ridge and the headland, from the same table as the shader.
        airAt(world, paint, view, view.sun[0], w, h)
        for (ridge in 1 downTo 0) {
            path.rewind(); path.moveTo(0f, horizon + 1f)
            val columns = NeonLoFiWorld.RIDGE_COLUMNS
            for (i in 0 until columns) {
                val x = i / (columns - 1f) * w
                path.lineTo(x, horizon - h * world.profile[ridge * columns + i].coerceIn(0f, 0.5f))
            }
            path.lineTo(w, horizon + 1f); path.close()
            val role = if (ridge == 1) NeonLoFiPaint.FAR_LAND else NeonLoFiPaint.LAND
            for (c in 0..2) rgb[c] = paint.roles[role * 3 + c] * e * (if (ridge == 1) 0.82f else 1f) +
                (if (ridge == 1) air[c] * 0.55f * 0.18f else 0f)
            drawPath(path, NeonLoFiPaint.display(rgb))
        }
    }

    /** The air over the horizon at screen column [px], in linear light, into [air]. */
    private fun airAt(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView, px: Float, w: Float, h: Float) {
        val r = view.sun[2]
        val dx = px - view.sun[0]; val dy = view.horizon - view.sun[1]
        val out = max(sqrt(dx * dx + dy * dy) - r, 0f)
        val glow = exp(-out / (r * 0.8f)) * 0.5f + exp(-out / (r * 3.2f)) * 0.2f
        val haze = 0.45f + 0.5f * view.sunVisible * (0.4f + world.controls[8])
        for (c in 0..2) {
            val low = paint.roles[NeonLoFiPaint.SKY_LOW * 3 + c]
            val sun = paint.roles[NeonLoFiPaint.SUN_LOW * 3 + c]
            air[c] = (low + sun * 0.12f * glow + (low * 0.7f + sun * 0.3f) * haze * 0.12f) * paint.skyExposure
        }
    }

    /** The ground's colour at road-local [x] and distance [d], in linear light, as the shader without its noise. */
    internal fun groundColour(world: NeonLoFiWorld, paint: NeonLoFiPaint, x: Float, d: Float, into: FloatArray) {
        val roles = paint.roles
        val road = if (abs(x) < 3.25f) 1f else 0f
        val sea = NeonLoFiHistory.smooth(3.9f, 6f, x) * world.regions.weights[NeonLoFiRegions.COAST].coerceAtLeast(SEA_FLOOR)
        val detail = 1f - NeonLoFiHistory.smooth(20f, 60f, d)
        val tyres = exp(-((abs(abs(x) - 1.62f) - 0.85f) / 0.32f).pow(2)) * detail
        val waterMix = NeonLoFiHistory.smooth(8f, 160f, d)
        val landMix = NeonLoFiHistory.smooth(3.5f, 3.9f, abs(x))
        val wet = world.wet * (0.75f + 0.35f * stain(world, x)) * road + sea * 0.9f + (1f - road) * (1f - sea) * 0.15f
        for (c in 0..2) {
            val asphalt = roles[NeonLoFiPaint.ASPHALT * 3 + c] * 0.98f * (1f - 0.18f * tyres)
            val shoulder = roles[NeonLoFiPaint.ASPHALT * 3 + c] * 0.7f
            val land = roles[NeonLoFiPaint.LAND * 3 + c] * 1.25f
            val water = roles[NeonLoFiPaint.SEA * 3 + c] * (1f - waterMix) + air[c] / max(paint.skyExposure, 0.001f) * 0.35f * waterMix
            val beside = shoulder + (land - shoulder) * landMix
            val off = if (x < 0f) beside else beside + (water - beside) * sea
            into[c] = off + (asphalt - off) * road
        }
        val fog = NeonLoFiHistory.smooth(45f, 300f, d) * (0.45f + 0.55f * max(road, sea))
        for (c in 0..2) into[c] = into[c] * paint.exposure * (1f - fog) + air[c] * 0.7f * fog
        // The bands' wet lanes mirror the horizon glow, as in the shader without its streaks.
        val stainLight = stain(world, x) * road * NeonLoFiSky.STAIN * 0.8f * (1f - NeonLoFiHistory.smooth(30f, 90f, d))
        for (c in 0..2) into[c] += (roles[NeonLoFiPaint.SKY_LOW * 3 + c] * 0.7f + roles[NeonLoFiPaint.SUN_LOW * 3 + c] * 0.3f) *
            stainLight * paint.exposure * (1f - fog)
        // The puddle, the rail's light and the rain, as in the shader.
        val close = 1f - NeonLoFiHistory.smooth(15f, 70f, d)
        val railSide = NeonLoFiHistory.smooth(-1f, 3.2f, x) * max(road, sea)
        val far = 1f - NeonLoFiHistory.smooth(40f, 160f, d)
        for (c in 0..2) into[c] += (roles[NeonLoFiPaint.WARM * 3 + c] * world.puddle * NeonLoFiSky.PUDDLE_WASH * road * close +
            roles[NeonLoFiPaint.RAIL * 3 + c] * world.controls[11] * world.railLight * NeonLoFiSky.RAIL_WASH * railSide * close +
            (roles[NeonLoFiPaint.SKY_TOP * 3 + c] + roles[NeonLoFiPaint.SKY_LOW * 3 + c]) * 0.5f * world.rain * world.controls[9] *
                NeonLoFiSky.RAIN_MIRROR * road * far) * paint.exposure * (1f - fog)
        // The wetness lifts the sheen a little, as the shader's reflections do on average.
        for (c in 0..2) into[c] += roles[NeonLoFiPaint.SKY_LOW * 3 + c] * 0.04f * wet * paint.exposure * (1f - fog)
    }

    private fun stain(world: NeonLoFiWorld, x: Float): Float {
        val at = ((x + 3.25f) / 6.5f).coerceIn(0f, 1f) * 8f - 0.5f
        var s = 0f
        for (i in 0 until 8) s += stainOf(world, i) * max(0f, 1f - abs(at - i))
        return s
    }

    private fun buildGround(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView, w: Float, h: Float) {
        ground.clear(); light.clear()
        val f = world.flight
        val horizon = view.horizon
        val rows = ROWS
        var topY = horizon
        for (i in 1..rows) {
            val bottomY = horizon + (h - horizon) * (i / rows.toFloat()).pow(1.7f)
            val dTop = min(f.groundDistance(topY + 0.5f, w, h), 600f)
            val dBottom = f.groundDistance(bottomY, w, h)
            val dMid = sqrt(dTop * dBottom)
            airAt(world, paint, view, w * 0.5f, w, h)
            // The zones: the screen's left edge, the material edges, then the right edge.
            val left = f.groundLocal(0f, dMid, w, h)
            val right = f.groundLocal(w, dMid, w, h)
            var from = left
            for (k in 0..EDGES.size) {
                val to = if (k < EDGES.size) EDGES[k] else right
                if (to <= from) continue
                val end = min(to, right)
                if (end > from) {
                    groundColour(world, paint, (from + end) * 0.5f, dTop, rgb)
                    val far = NeonLoFiPaint.display(rgb).toArgb()
                    groundColour(world, paint, (from + end) * 0.5f, dBottom, rgb)
                    val near = NeonLoFiPaint.display(rgb).toArgb()
                    val a = cornerX(f, from, dTop, w, h, 0f); val b = cornerX(f, end, dTop, w, h, w)
                    val c = cornerX(f, end, dBottom, w, h, w); val dd = cornerX(f, from, dBottom, w, h, 0f)
                    val v = ground.vertex(a, topY, far); ground.vertex(b, topY, far)
                    ground.vertex(c, bottomY, near); ground.vertex(dd, bottomY, near)
                    ground.quad(v, v + 1, v + 2, v + 3)
                }
                from = max(from, to)
                if (from >= right) break
            }
            reflection(world, paint, view, topY, bottomY, dTop, dBottom, w, h)
            topY = bottomY
        }
        lampStreaks(world, paint, view, w, h)
    }

    /** A zone edge's screen x on row distance [d], held at the screen's edge [edge] when it is the screen's own edge. */
    private fun cornerX(f: NeonLoFiFlight, x: Float, d: Float, w: Float, h: Float, edge: Float): Float {
        f.projectLocal(x, 0f, d, w, h, point)
        return if (point[0] < 0f || point[0] > w) edge else point[0]
    }

    /** The sun's reflection on one row: a warm band under the sun, broken by the world's ripples. */
    private fun reflection(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView, topY: Float, bottomY: Float,
        dTop: Float, dBottom: Float, w: Float, h: Float) {
        val horizon = view.horizon
        val aspect = w / h
        val f = world.flight
        val d = sqrt(dTop * dBottom)
        val t = (((topY + bottomY) * 0.5f - horizon) / (h - horizon)).coerceIn(0f, 1f)
        val half = (0.0075f + (0.055f - 0.0075f) * t.pow(0.8f)) * min(aspect, NeonLoFiSky.REFLECT_ASPECT) * (1f - 0.3f * world.air) * (1f + NeonLoFiSky.BASS_WIDTH * world.bass) * h
        val x = f.groundLocal(view.sun[0], d, w, h)
        val road = abs(x) < 3.25f
        val sea = NeonLoFiHistory.smooth(3.9f, 6f, x) * world.regions.weights[NeonLoFiRegions.COAST].coerceAtLeast(SEA_FLOOR)
        val wet = (if (road) world.wet * (0.75f + 0.35f * stain(world, x)) else 0f) + sea * 0.9f +
            (if (road) 0f else (1f - sea) * 0.15f)
        val fresnel = 0.55f + 0.45f * NeonLoFiHistory.smooth(3f, 40f, d)
        val z = ((f.travel + d) % NeonLoFiSky.Z_PERIOD).toFloat()
        val rough = NeonLoFiDecor.hash(floor(z * 1.2f), 17f)
        val contrast = ((0.15f + 0.65f * NeonLoFiHistory.smooth(6f, 30f, d)) * (1f + 0.5f * world.air)).coerceIn(0f, 0.95f)
        val broken = 1f - contrast + contrast * NeonLoFiHistory.smooth(0.3f, 0.72f, rough)
        val fog = NeonLoFiHistory.smooth(45f, 300f, d)
        val strength = fresnel * broken * view.sunVisible * wet * (1f + 0.5f * world.puddle) *
            (1f + NeonLoFiSky.BASS_LIGHT * world.bass) * 0.5f * (1f - fog) * paint.exposure
        if (strength <= 0.002f) return
        for ((share, power) in REFLECTION_BANDS) {
            for (c in 0..2) rgb[c] = paint.roles[NeonLoFiPaint.WARM * 3 + c] * strength * power
            val color = NeonLoFiPaint.display(rgb).toArgb()
            val v = light.vertex(view.sun[0] - half * share, topY, color); light.vertex(view.sun[0] + half * share, topY, color)
            light.vertex(view.sun[0] + half * share, bottomY, color); light.vertex(view.sun[0] - half * share, bottomY, color)
            light.quad(v, v + 1, v + 2, v + 3)
        }
        // The side streaks the bass spreads and a puddle lights, at their mean light.
        val spread = (0.0075f + (0.055f - 0.0075f) * t.pow(0.8f)) * aspect * (0.3f + NeonLoFiSky.SPREAD_BASS * world.bass) *
            (1f - 0.3f * world.air) * h
        val spreadPower = SPREAD_MEAN * (NeonLoFiSky.SPREAD_LIGHT + NeonLoFiSky.PUDDLE_SPREAD * world.puddle)
        for (c in 0..2) rgb[c] = paint.roles[NeonLoFiPaint.WARM * 3 + c] * strength * spreadPower
        val spreadColor = NeonLoFiPaint.display(rgb).toArgb()
        val v = light.vertex(view.sun[0] - spread, topY, spreadColor); light.vertex(view.sun[0] + spread, topY, spreadColor)
        light.vertex(view.sun[0] + spread, bottomY, spreadColor); light.vertex(view.sun[0] - spread, bottomY, spreadColor)
        light.quad(v, v + 1, v + 2, v + 3)
    }

    /** The lamps' shorter streaks down the wet road, as tapered quads. */
    private fun lampStreaks(world: NeonLoFiWorld, paint: NeonLoFiPaint, view: NeonLoFiView, w: Float, h: Float) {
        for (i in 0 until NeonLoFiView.LAMPS) {
            val lightOf = view.lamps[i * 4 + 3]
            if (lightOf <= 0f) continue
            val x = view.lamps[i * 4] * h; val y = view.lamps[i * 4 + 1] * h; val d = view.lamps[i * 4 + 2]
            val foot = view.horizon + h * NeonLoFiFlight.FOCAL * NeonLoFiFlight.EYE / d
            val reach = (foot - y) * (1f + world.wet) * 0.9f
            val half = 0.18f * world.flight.horizontalFocal(w, h) / d
            for (c in 0..2) rgb[c] = paint.roles[NeonLoFiPaint.LAMP * 3 + c] * 0.4f * 0.67f * world.wet * lightOf * paint.exposure
            val color = NeonLoFiPaint.display(rgb).toArgb()
            val clear = NeonLoFiPaint.display(FloatArray(3)).toArgb()
            val v = light.vertex(x - half, foot, color); light.vertex(x + half, foot, color)
            light.vertex(x + half * 0.6f, foot + reach, clear); light.vertex(x - half * 0.6f, foot + reach, clear)
            light.quad(v, v + 1, v + 2, v + 3)
        }
    }

    companion object {
        const val ROWS = 32
        /** The material edges across the road, in road-local x. */
        val EDGES = floatArrayOf(-6f, -3.9f, -3.6f, -3.25f, -2.79f, -2.15f, -1.09f, -0.45f, 0.45f, 1.09f,
            2.15f, 2.79f, 3.25f, 3.6f, 3.9f, 6f, 12f)
        /** The reflection as two bands: a bright core and a softer shoulder, each a share of the half width and a power. */
        val REFLECTION_BANDS = listOf(0.55f to 0.75f, 1.2f to 0.3f)
        /** The share of the side streaks' light the canvas path draws as one soft band. */
        const val SPREAD_MEAN = 0.2f
        /** The least sea a region shows on the right, so the reflection always has water far out. */
        const val SEA_FLOOR = 0.35f
        /** Stain [i] of eight across the road, from the eased bands. */
        /** A pair of lanes stains as far as it stands above the spectrum's mean, so a full mix leaves the road dark. */
        fun stainOf(world: NeonLoFiWorld, i: Int): Float {
            val lanes = world.slowLanes
            val pair = (lanes[i * 2] + lanes[i * 2 + 1]) * 0.5f
            return ((pair - lanes.average().toFloat()) * STAIN_GAIN).coerceIn(0f, 1f) * world.controls[1]
        }

        /** How strongly a lane above the mean stains the road. */
        const val STAIN_GAIN = 2.5f
    }
}
