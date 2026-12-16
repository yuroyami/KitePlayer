package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The view down Pipe's bent tunnel, worked out on the processor: the reference that
 * [CeramicShader] must match.
 *
 * A point of the view is moved into the bend's own frame as q = S · R(φ) · (p − O) / D, where O is
 * the far bend in pixels, D the shorter side of the view, R a turn by φ and S a squash of the
 * second axis by [SQUASH]. In that frame the ring of the tunnel at radius r is the circle
 * q = b·r + r·(cos θ, sin θ). Because |b| < 1, every ring holds all the smaller ones, so each point
 * of the view belongs to exactly one ring: the inverse gives its r and θ in closed form.
 *
 * The radius is a depth in perspective: r = [K] / z, with z from [Z_FAR] at the far end to
 * [Z_NEAR] at the viewer. A hoop of light born now sits at [Z_FAR] and reaches [Z_NEAR] after
 * [TRAVEL] seconds of heard time. z falls by the same ratio in each second, so hoops an equal time
 * apart keep an equal ratio of radii: they crowd toward the far end, and past [Z_NEAR] they grow
 * out of the frame instead of stopping.
 */
internal class BendProjection {

    /** The far bend, in pixels, and the shorter side of the view. */
    var originX = 0f
        private set
    var originY = 0f
        private set
    var side = 1f
        private set
    var width = 1f
        private set
    var height = 1f
        private set

    /** The turn of the bend's frame, in radians, without the roll a section adds. */
    var baseTurn = TURN
        private set

    /** The roll a section adds to [baseTurn]. */
    var roll = 0f

    /** The bend vector b. Its length is held below [MAX_BEND]. */
    var bendX = BEND_X
        private set
    var bendY = BEND_Y
        private set

    /** The largest radius that any corner of the view reaches: a hoop past it has left the frame. */
    var radiusAtCorners = 2f
        private set

    /** True when the view is taller than wide, where the tunnel bends downward. */
    var portrait = false
        private set

    /** Sets the view size: the far bend and the turn follow the orientation. */
    fun layout(viewWidth: Float, viewHeight: Float) {
        width = max(viewWidth, 1e-3f)
        height = max(viewHeight, 1e-3f)
        side = min(width, height)
        portrait = height > width
        if (portrait) {
            originX = PORTRAIT_X * width
            originY = PORTRAIT_Y * height
            baseTurn = PORTRAIT_TURN
        } else {
            originX = LANDSCAPE_X * width
            originY = LANDSCAPE_Y * height
            baseTurn = TURN
        }
        radiusAtCorners = max(
            max(radiusAt(0f, 0f), radiusAt(width, 0f)),
            max(radiusAt(0f, height), radiusAt(width, height)),
        )
    }

    /** Sets b, shortened to [MAX_BEND] when it is longer. */
    fun bend(x: Float, y: Float) {
        val length = sqrt(x * x + y * y)
        val scale = if (length > MAX_BEND) MAX_BEND / length else 1f
        bendX = x * scale
        bendY = y * scale
    }

    /** The turn in use: the base turn and the roll. */
    val turn: Float get() = baseTurn + roll

    /** The point of the view in the bend's frame, written into [out] as q. */
    fun toBend(px: Float, py: Float, out: FloatArray) {
        val dx = (px - originX) / side
        val dy = (py - originY) / side
        val c = cos(turn)
        val s = sin(turn)
        out[0] = dx * c - dy * s
        out[1] = (dx * s + dy * c) / SQUASH
    }

    /** The radius of the ring through the point q of the bend's frame, from the closed form. */
    fun radiusOf(qx: Float, qy: Float): Float {
        val a = 1f - (bendX * bendX + bendY * bendY)
        val c = qx * bendX + qy * bendY
        val qq = qx * qx + qy * qy
        return (sqrt(c * c + a * qq) - c) / a
    }

    /** The angle round the ring of the point q, once its radius [r] is known. */
    fun angleOf(qx: Float, qy: Float, r: Float): Float =
        atan2(qy - bendY * r, qx - bendX * r)

    /** The radius of the ring through the view point (px, py). */
    fun radiusAt(px: Float, py: Float): Float {
        val dx = (px - originX) / side
        val dy = (py - originY) / side
        val c = cos(turn)
        val s = sin(turn)
        return radiusOf(dx * c - dy * s, (dx * s + dy * c) / SQUASH)
    }

    /** The view point of the ring at radius [r] and angle [theta], written into [out] in pixels. */
    fun toView(r: Float, theta: Float, out: FloatArray) {
        val qx = bendX * r + r * cos(theta)
        val qy = (bendY * r + r * sin(theta)) * SQUASH
        // The inverse turn.
        val c = cos(turn)
        val s = sin(turn)
        out[0] = originX + side * (qx * c + qy * s)
        out[1] = originY + side * (-qx * s + qy * c)
    }

    /** The angle in the bend's frame that points the way [screenX], [screenY] points on the view. */
    fun angleOfDirection(screenX: Float, screenY: Float): Float {
        val c = cos(turn)
        val s = sin(turn)
        return atan2((screenX * s + screenY * c) / SQUASH, screenX * c - screenY * s)
    }

    /** Pixels of the view across one unit of radius, at angle [theta] round the ring. */
    fun pixelsPerRadius(theta: Float): Float {
        val ux = cos(theta)
        val uy = sin(theta)
        val stretched = sqrt(ux * ux + uy * uy / (SQUASH * SQUASH))
        return side * (1f + ux * bendX + uy * bendY) / stretched
    }

    internal companion object {
        /** The far bend as shares of a landscape view, and the turn of the bend's frame there. */
        const val LANDSCAPE_X = 0.68f
        const val LANDSCAPE_Y = 0.47f
        const val TURN = 0.48f

        /** The same in portrait: the bend's frame turns so the tunnel bends downward. */
        const val PORTRAIT_X = 0.56f
        const val PORTRAIT_Y = 0.39f
        const val PORTRAIT_TURN = 1.845f

        /** The squash of the frame's second axis: rings are ellipses this flat. */
        const val SQUASH = 0.69f

        /** The resting bend vector, and the longest one allowed. */
        const val BEND_X = -0.55f
        const val BEND_Y = -0.4f
        const val MAX_BEND = 0.77f

        /** Perspective: r = K / z, from the far end to the viewer. */
        const val K = 0.66f
        const val Z_FAR = 9f
        const val Z_NEAR = 0.24f

        /** Seconds of heard time a hoop takes from the far end to the viewer. */
        const val TRAVEL = 3.25f

        /** The oldest age any hoop is kept to: past it, z has fallen so far that the hoop is far outside any view. */
        const val LONGEST = 3.4f

        /** ln([Z_FAR] / [Z_NEAR]): how far the depth falls, on a log scale, over the travel. */
        val SPAN: Float = ln(Z_FAR / Z_NEAR)

        /** The depth at progress [a] of the travel: the same ratio in each step, before the viewer and after. */
        fun depthAt(a: Float): Float = Z_FAR * exp(-a * SPAN)

        /** The radius a hoop has [age] seconds after it was born. */
        fun radiusOfAge(age: Float): Float = K / depthAt(age / TRAVEL)

        /** The age whose hoop has radius [r]; the inverse of [radiusOfAge]. Negative beyond the far end. */
        fun ageOfRadius(r: Float): Float {
            val z = K / max(r, 1e-6f)
            return ln(Z_FAR / z) / SPAN * TRAVEL
        }

        /** How fast the radius grows at radius [r], in radius units per heard second. */
        fun radiusPerSecond(r: Float): Float {
            return max(r, 1e-6f) * SPAN / TRAVEL
        }

        /** The ribs of the tunnel: thirteen, at uneven depths that thin out toward the viewer. */
        const val RIBS = 13
        const val RIB_FIRST = 0.38f
        const val RIB_GROWTH = 1.3f
        const val RIB_JITTER = 0.25f

        /** The depth of rib [k]. The shader works out the same sum. */
        fun ribDepth(k: Int): Float = RIB_FIRST * RIB_GROWTH.pow(k + RIB_JITTER * sin(k * 2.39f + 0.7f))

        /** The radius of rib [k]. */
        fun ribRadius(k: Int): Float = K / ribDepth(k)

        /** The difference of two angles, from 0 to π. */
        fun angleBetween(a: Float, b: Float): Float {
            var d = (a - b) % TAU_F
            if (d < 0f) d += TAU_F
            return abs(if (d > PI_F) TAU_F - d else d)
        }

        private const val PI_F = 3.1415927f
        private const val TAU_F = 6.2831855f
    }
}
