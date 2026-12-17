package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.audioviz.viz.field.Flow
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Alchemy 2's gold filament: one ordered run of [COUNT] particles laid on a part of the newest fold,
 * carried by the same flow as the ink and drawn as a thin honey line over it.
 *
 * Positions are centred units, as the field's. Each step moves every particle with a midpoint
 * step through the flow, then spaces the particles evenly along the line again, so a stretch does
 * not leave gaps. The line fades only as it thins out or leaves the view, and a segment never
 * crosses the opening.
 */
internal class LeafTracer(private val rim: InkRim) {
    val xs: FloatArray = FloatArray(COUNT)
    val ys: FloatArray = FloatArray(COUNT)
    private val nextX = FloatArray(COUNT)
    private val nextY = FloatArray(COUNT)
    private val along = FloatArray(COUNT)
    private val point = FloatArray(2)
    private val velocity = FloatArray(2)
    private val path = Path()
    private var glowStroke = Stroke(1f)
    private var coreStroke = Stroke(1f)
    private var strokeHeight = -1f

    /** True while a filament shows. */
    var active: Boolean = false
        private set

    /** Heard seconds since the filament was laid. */
    var age: Float = 0f
        private set

    /** How much of the filament shows, 0 to 1. */
    var opacity: Float = 0f
        private set

    private var startLength = 1f

    /** Lays the filament on [span] of a turn of the rim, centred on the share [centre] of the way round. */
    fun spawn(centre: Float, span: Float, lift: Float) {
        for (i in 0 until COUNT) {
            rim.pointAt(centre - span * 0.5f + span * i / (COUNT - 1f), point)
            // A little outside the lip, on the crest that was written at the same moment.
            val dx = point[0] - rim.centreX
            val dy = point[1] - rim.centreY
            val n = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-4f)
            xs[i] = point[0] + dx / n * lift
            ys[i] = point[1] + dy / n * lift
        }
        startLength = length().coerceAtLeast(1e-3f)
        age = 0f
        opacity = 1f
        active = true
    }

    /** Moves the filament on by [dt] heard seconds through [flow]. Nothing happens while none shows. */
    fun advance(flow: Flow, aspect: Float, dt: Float) {
        if (!active || dt <= 0f) return
        for (i in 0 until COUNT) {
            val x = xs[i]
            val y = ys[i]
            flow.at(x, y, aspect, velocity)
            val mx = x + velocity[0] * dt * 0.5f
            val my = y + velocity[1] * dt * 0.5f
            flow.at(mx, my, aspect, velocity)
            xs[i] = x + velocity[0] * dt
            ys[i] = y + velocity[1] * dt
        }
        resample()
        age += dt
        var seen = 0
        for (i in 0 until COUNT) if (inView(xs[i], ys[i], aspect)) seen++
        val thin = sqrt(startLength / length().coerceAtLeast(1e-3f))
        val thinning = ((thin - 0.2f) / 0.4f).coerceIn(0f, 1f)
        val leaving = (seen / (COUNT * 0.25f)).coerceIn(0f, 1f)
        opacity = minOf(thinning, leaving)
        if (opacity <= 0.01f || age > MOST_SECONDS) clear()
    }

    /** Spaces the particles evenly along the line they make. */
    private fun resample() {
        along[0] = 0f
        for (i in 1 until COUNT) {
            val dx = xs[i] - xs[i - 1]
            val dy = ys[i] - ys[i - 1]
            along[i] = along[i - 1] + sqrt(dx * dx + dy * dy)
        }
        val total = along[COUNT - 1]
        if (total <= 0f) return
        var j = 0
        for (i in 0 until COUNT) {
            val want = total * i / (COUNT - 1f)
            while (j < COUNT - 2 && along[j + 1] < want) j++
            val span = (along[j + 1] - along[j]).coerceAtLeast(1e-6f)
            val f = ((want - along[j]) / span).coerceIn(0f, 1f)
            nextX[i] = xs[j] + (xs[j + 1] - xs[j]) * f
            nextY[i] = ys[j] + (ys[j + 1] - ys[j]) * f
        }
        nextX.copyInto(xs)
        nextY.copyInto(ys)
    }

    /** The filament's length in centred units. */
    fun length(): Float {
        var total = 0f
        for (i in 1 until COUNT) {
            val dx = xs[i] - xs[i - 1]
            val dy = ys[i] - ys[i - 1]
            total += sqrt(dx * dx + dy * dy)
        }
        return total
    }

    /** True inside the part of the opening that the lip never reaches, which the line never crosses. */
    fun insideCore(x: Float, y: Float): Boolean = rim.ellipseDistance(x, y) < -0.5f * rim.radiusB

    /** The share of particles inside a view of this aspect. */
    fun shareInView(aspect: Float): Float {
        var seen = 0
        for (i in 0 until COUNT) if (inView(xs[i], ys[i], aspect)) seen++
        return seen.toFloat() / COUNT
    }

    private fun inView(x: Float, y: Float, aspect: Float): Boolean = x >= -aspect && x <= aspect && y >= -1f && y <= 1f

    /** Draws the filament: a wide dim glow under a narrow honey core, both scaled by [light]. */
    fun DrawScope.drawFilament(light: Float, honey: Color, glow: Color) {
        if (!active || light <= 0f || opacity <= 0f) return
        val half = size.height * 0.5f
        val middle = size.width * 0.5f
        val aspect = size.width / size.height
        path.reset()
        var open = false
        for (i in 0 until COUNT) {
            val x = xs[i]
            val y = ys[i]
            // A segment that leaves the view or reaches into the opening's clear core breaks the line.
            val usable = !insideCore(x, y) && x > -aspect - 0.1f && x < aspect + 0.1f && y > -1.1f && y < 1.1f
            if (!usable) {
                open = false
                continue
            }
            val px = middle + half * x
            val py = half + half * y
            if (open) path.lineTo(px, py) else path.moveTo(px, py)
            open = true
        }
        if (size.height != strokeHeight) {
            strokeHeight = size.height
            glowStroke = Stroke(max(3f, size.height / 45f), cap = StrokeCap.Round, join = StrokeJoin.Round)
            coreStroke = Stroke(max(1.5f, size.height / 100f), cap = StrokeCap.Round, join = StrokeJoin.Round)
        }
        val alpha = (opacity * light).coerceIn(0f, 1f)
        drawPath(path, glow, alpha = 0.32f * alpha, style = glowStroke)
        drawPath(path, honey, alpha = alpha, style = coreStroke)
    }

    fun clear() {
        active = false
        opacity = 0f
        age = 0f
    }

    companion object {
        /** Particles in the filament. */
        const val COUNT = 96

        /** The longest a filament lasts, in heard seconds, whatever the flow does. */
        const val MOST_SECONDS = 12f
    }
}
