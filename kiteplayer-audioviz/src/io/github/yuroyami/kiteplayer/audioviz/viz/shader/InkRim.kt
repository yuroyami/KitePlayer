package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import io.github.yuroyami.kiteplayer.audioviz.viz.PixelImage
import io.github.yuroyami.kiteplayer.audioviz.viz.TAU
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The lip of Alchemy 2's eddy: a tilted ellipse round the black opening, pushed in and out along its
 * normal by slow harmonics, the waveform and the bands.
 *
 * Positions are a memory field's centred units: 0,0 is the middle, one unit is half the view's
 * height and y points down. D is the view's shorter side, which is [d] centred units. A wide view
 * puts the opening a little right of the middle with its long axis rising to the right; a tall view
 * stands it up. The rim is evaluated once a step at [SAMPLES] angles and kept, so the ink written
 * into the field and the shader's shading read the same edge.
 */
internal class InkRim {
    /** The centre of the ellipse. */
    var centreX: Float = 0f
        private set
    var centreY: Float = 0f
        private set

    /** The half axes: [radiusA] along the tilted x axis, [radiusB] along the tilted y axis. */
    var radiusA: Float = 0.72f
        private set
    var radiusB: Float = 0.31f
        private set

    /** Cosine and sine of the tilt. A negative angle rises to the right, because y points down. */
    var tiltCos: Float = 1f
        private set
    var tiltSin: Float = 0f
        private set

    /** The view's shorter side in centred units. */
    var d: Float = 2f
        private set

    /** True for a tall view, which keeps one dark channel out of the core. */
    var tall: Boolean = false
        private set

    /** The displaced rim, closed: point [SAMPLES] repeats point 0. */
    val xs: FloatArray = FloatArray(SAMPLES + 1)
    val ys: FloatArray = FloatArray(SAMPLES + 1)

    /** Outward unit normals of the plain ellipse at each sample. */
    val normalX: FloatArray = FloatArray(SAMPLES + 1)
    val normalY: FloatArray = FloatArray(SAMPLES + 1)

    /** How far each sample sits out from the plain ellipse along its normal, in centred units. */
    val push: FloatArray = FloatArray(SAMPLES)

    private val bandsSmooth = FloatArray(SAMPLES)

    /** The band pressure round the rim, eased in heard time, for the shader to light the sheets by. */
    private val bandsHeard = FloatArray(SAMPLES)

    /** The push eased like the bands, for the sheets: crisp edges that followed each frame's waveform flashed. */
    private val pushHeard = FloatArray(SAMPLES)

    // Column 0 and the last column repeat the far ends, so the shader's linear read wraps cleanly.
    private val texture = PixelImage(SAMPLES + 2, 1)
    private var aspect = 0f

    /** Places the ellipse for a view of this width over height. */
    fun layout(aspect: Float) {
        if (aspect == this.aspect) return
        this.aspect = aspect
        d = 2f * min(aspect, 1f)
        tall = aspect < 1f
        val angle: Float
        if (!tall) {
            centreX = (0.615f - 0.5f) * 2f * aspect
            centreY = (0.49f - 0.5f) * 2f
            radiusA = 0.37f * d
            radiusB = 0.235f * d
            angle = -22f
        } else {
            centreX = (0.56f - 0.5f) * 2f * aspect
            centreY = (0.47f - 0.5f) * 2f
            radiusA = 0.17f * d
            radiusB = 0.38f * d
            angle = 20f
        }
        val radians = angle / 180f * PI
        tiltCos = cos(radians)
        tiltSin = sin(radians)
        for (i in 0..SAMPLES) {
            val a = i.toFloat() / SAMPLES * TAU
            val nx = cos(a) / radiusA
            val ny = sin(a) / radiusB
            val n = sqrt(nx * nx + ny * ny)
            normalX[i] = (nx * tiltCos - ny * tiltSin) / n
            normalY[i] = (nx * tiltSin + ny * tiltCos) / n
        }
    }

    /**
     * Evaluates the rim for this step. [phase] is the slow integrated phase of the eddy, [scope] the
     * gained waveform from -1 to 1, [bands] the relative band heights, [swell] the low hit envelope
     * and [folds] the gene that deepens the harmonics. [live] scales the waveform and the bands, and
     * reduced motion lowers it. [ease] is the share by which the eased band pressure moves this step.
     */
    fun evaluate(phase: Float, scope: FloatArray, gain: Float, bands: FloatArray, swell: Float, folds: Float, live: Float = 1f, ease: Float = 1f) {
        // The bands, folded round the rim with no seam and smoothed over neighbours, as a pressure.
        for (i in 0 until SAMPLES) {
            val t = i.toFloat() / SAMPLES
            bandsSmooth[i] = sampleFolded(bands, t)
        }
        for (i in 0 until SAMPLES) {
            val t = i.toFloat() / SAMPLES
            val a = t * TAU
            val pressure = (bandsSmooth[(i + SAMPLES - 3) % SAMPLES] + 2f * bandsSmooth[i] + bandsSmooth[(i + 3) % SAMPLES]) * 0.25f
            bandsHeard[i] += (pressure - bandsHeard[i]) * ease
            val harmonics = 0.021f * folds * sin(2f * a + 0.8f + 0.31f * phase) +
                0.009f * folds * sin(3f * a + 2.3f - 0.23f * phase) +
                0.008f * sin(a + 4.1f + 0.11f * phase) + 0.005f * folds * sin(5f * a + 0.4f + 0.17f * phase)
            val wave = loopedWave(scope, t) * gain.coerceIn(0f, 3f)
            val raw = d * (harmonics + live * (0.02f * wave + 0.065f * pressure) + 0.008f * swell)
            // The opening never closes: at most 45 percent of the short half axis goes inward.
            push[i] = raw.coerceIn(-0.45f * radiusB, 0.6f * radiusB)
            pushHeard[i] += (push[i] - pushHeard[i]) * ease
        }
        for (i in 0..SAMPLES) {
            val k = i % SAMPLES
            val a = i.toFloat() / SAMPLES * TAU
            val lx = radiusA * cos(a)
            val ly = radiusB * sin(a)
            xs[i] = centreX + lx * tiltCos - ly * tiltSin + normalX[i] * push[k]
            ys[i] = centreY + lx * tiltSin + ly * tiltCos + normalY[i] * push[k]
        }
        xs[SAMPLES] = xs[0]
        ys[SAMPLES] = ys[0]
    }

    /**
     * The waveform read over 90 percent of its length, with the first tenth crossfaded into the end,
     * so the closed rim has no step where the trace's two ends meet.
     */
    private fun loopedWave(scope: FloatArray, t: Float): Float {
        if (scope.isEmpty()) return 0f
        val span = 1f - WRAP
        val x = t * span
        val now = sample(scope, x)
        if (x >= WRAP) return now
        return sample(scope, x + span) * (1f - x / WRAP) + now * (x / WRAP)
    }

    private fun sampleFolded(values: FloatArray, t: Float): Float {
        if (values.isEmpty()) return 0f
        val f = if (t <= 0.5f) t * 2f else (1f - t) * 2f
        return sample(values, f).coerceIn(0f, 1f)
    }

    private fun sample(values: FloatArray, t: Float): Float {
        if (values.size == 1) return values[0]
        val at = t.coerceIn(0f, 1f) * (values.size - 1)
        val i = at.toInt().coerceAtMost(values.size - 2)
        val f = at - i
        return values[i] * (1f - f) + values[i + 1] * f
    }

    /** The rim point at a share [t] of the way round, read between samples. */
    fun pointAt(t: Float, out: FloatArray) {
        val w = t - kotlin.math.floor(t)
        val at = w * SAMPLES
        val i = at.toInt().coerceIn(0, SAMPLES - 1)
        val f = at - i
        out[0] = xs[i] * (1f - f) + xs[i + 1] * f
        out[1] = ys[i] * (1f - f) + ys[i + 1] * f
    }

    /** The share of the way round whose rim point lies furthest in the direction [dirX], [dirY]. */
    fun shareFacing(dirX: Float, dirY: Float): Float {
        var best = 0
        var bestDot = -Float.MAX_VALUE
        for (i in 0 until SAMPLES) {
            val dot = (xs[i] - centreX) * dirX + (ys[i] - centreY) * dirY
            if (dot > bestDot) {
                bestDot = dot
                best = i
            }
        }
        return best.toFloat() / SAMPLES
    }

    /**
     * The signed distance of a point outside the plain ellipse, in centred units, negative inside.
     * It is the elliptical radius over its gradient, exact on the ellipse and close near it.
     */
    fun ellipseDistance(x: Float, y: Float): Float {
        val dx = x - centreX
        val dy = y - centreY
        val qx = dx * tiltCos + dy * tiltSin
        val qy = -dx * tiltSin + dy * tiltCos
        val ux = qx / radiusA
        val uy = qy / radiusB
        val rho = sqrt(ux * ux + uy * uy).coerceAtLeast(1e-4f)
        val gx = ux / (radiusA * rho)
        val gy = uy / (radiusB * rho)
        return (rho - 1f) / sqrt(gx * gx + gy * gy).coerceAtLeast(1e-4f)
    }

    /** Forgets the eased band pressure, so a restarted drawing starts as a fresh one. */
    fun reset() {
        bandsHeard.fill(0f)
        pushHeard.fill(0f)
    }

    /** Hands the rim's push to [program] as `uRim`, one texel per sample, 0.5 for none. */
    fun bindTo(program: ShaderProgram) {
        for (i in 0 until SAMPLES + 2) {
            val k = (i - 1 + SAMPLES) % SAMPLES
            val v = ((push[k] / d - PUSH_LOW) / (PUSH_HIGH - PUSH_LOW)).coerceIn(0f, 1f)
            val r = (v * 255f + 0.5f).toInt()
            val g = (bandsHeard[k].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val b = (((pushHeard[k] / d - PUSH_LOW) / (PUSH_HIGH - PUSH_LOW)).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            texture.pixels[i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
        }
        texture.upload()
        program.child("uRim", texture.image)
    }

    companion object {
        /** Samples round the rim; the closed polyline has one more point. */
        const val SAMPLES = 256

        /** The share of the waveform crossfaded across the seam. */
        const val WRAP = 0.1f

        /** The push the texture can carry, in D. */
        const val PUSH_LOW = -0.1f
        const val PUSH_HIGH = 0.1f

        private const val PI = 3.1415927f
    }
}
