package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import io.github.yuroyami.kiteplayer.audioviz.viz.field.Flow
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where Alchemy 2's ink goes: outward from the opening of an [InkRim], round it with a shear, and
 * through a few small counter-eddies near the lip.
 *
 * The outward and turning speeds are set once a step by [prepare], in centred units a second. The
 * turning speed changes smoothly with the angle round the opening, with the distance from it and
 * with a slow phase whose sine and cosine are worked out here, so a cell costs one sine and one
 * exponential for each eddy. Ink and the gold filament move through this same function.
 */
internal class FoldFlow(private val rim: InkRim) : Flow {

    private var outward = 0f
    private var turning = 0f
    private var shearWaves = 9f
    private var phaseCos = 1f
    private var phaseSin = 0f
    private var phase2Cos = 1f
    private var phase2Sin = 0f
    private var phase = 0f

    /** The counter-eddies: centre, turning rate in radians a second, and radius. */
    val eddyX: FloatArray = FloatArray(MOST_EDDIES)
    val eddyY: FloatArray = FloatArray(MOST_EDDIES)
    val eddySpin: FloatArray = FloatArray(MOST_EDDIES)
    val eddyRadius: FloatArray = FloatArray(MOST_EDDIES)
    var eddies: Int = 0

    /** Sets this step's speeds. Call it before the field or the filament moves. */
    fun prepare(outwardSpeed: Float, turningSpeed: Float, shear: Float, phase: Float) {
        outward = outwardSpeed
        turning = turningSpeed
        shearWaves = 9f * shear
        this.phase = phase
        phaseCos = kotlin.math.cos(phase)
        phaseSin = sin(phase)
        phase2Cos = kotlin.math.cos(0.6f * phase)
        phase2Sin = sin(0.6f * phase)
    }

    override fun at(x: Float, y: Float, aspect: Float, out: FloatArray) {
        val tc = rim.tiltCos
        val ts = rim.tiltSin
        val a = rim.radiusA
        val b = rim.radiusB
        val dx = x - rim.centreX
        val dy = y - rim.centreY
        val qx = dx * tc + dy * ts
        val qy = -dx * ts + dy * tc
        val ux = qx / a
        val uy = qy / b
        val rho = sqrt(ux * ux + uy * uy).coerceAtLeast(1e-4f)
        val gx = ux / (a * rho)
        val gy = uy / (b * rho)
        val g = sqrt(gx * gx + gy * gy).coerceAtLeast(1e-4f)
        val distance = (rho - 1f) / g
        // The outward normal back on the screen, and the direction round the opening.
        val nqx = gx / g
        val nqy = gy / g
        val nx = nqx * tc - nqy * ts
        val ny = nqx * ts + nqy * tc
        val tx = -ny
        val ty = nx
        val c = ux / rho
        val s = uy / rho
        // sin(angle + phase) and sin(2 angle - 0.6 phase), from the angle's own cosine and sine.
        val first = s * phaseCos + c * phaseSin
        val second = 2f * s * c * phase2Cos - (c * c - s * s) * phase2Sin
        val across = distance / rim.d
        val shear = 0.65f + 0.35f * sin(across * shearWaves + phase)
        val round = turning * (1f + 0.35f * first + 0.2f * second) * shear
        val out0 = outward * (1f + 0.3f * across.coerceAtLeast(0f))
        var vx = nx * out0 + tx * round
        var vy = ny * out0 + ty * round
        // The counter-eddies fade out near the opening, so their inward side never closes it.
        val nearLip = smooth(0.02f * rim.d, 0.1f * rim.d, distance)
        if (nearLip > 0f) {
            for (e in 0 until eddies) {
                val ex = x - eddyX[e]
                val ey = y - eddyY[e]
                val r = eddyRadius[e]
                val fall = exp(-(ex * ex + ey * ey) / (2f * r * r)) * eddySpin[e] * nearLip
                vx -= ey * fall
                vy += ex * fall
            }
        }
        // Near the lip the ink always leaves the opening at some speed.
        if (distance < 0.12f * rim.d) {
            val radial = vx * nx + vy * ny
            val least = 0.4f * outward
            if (radial < least) {
                vx += nx * (least - radial)
                vy += ny * (least - radial)
            }
        }
        out[0] = vx
        out[1] = vy
    }

    private fun smooth(from: Float, to: Float, x: Float): Float {
        val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    companion object {
        const val MOST_EDDIES = 3
    }
}
