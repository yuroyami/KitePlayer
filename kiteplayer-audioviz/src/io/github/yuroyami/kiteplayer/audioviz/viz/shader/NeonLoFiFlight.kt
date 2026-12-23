package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import kotlin.math.*

/**
 * The car on the coastal road: how far it has driven, how fast, and the one projection that every
 * part of Night Drive draws with.
 *
 * The camera never banks, bobs or lifts. It sits [EYE] above the road at [CAMERA_X] right of the
 * centre line, and looks straight along the road's tangent where the car is. A point `d` ahead at
 * road-local x lands at
 * `px = W / 2 + Fx (delta(d) + x - CAMERA_X) / d` and `py = H horizon + Fy (EYE - y) / d`,
 * where `delta(d) = road(t + d) - road(t) - slope(t) d` is how far the road has turned away from
 * the tangent `d` ahead. The shader, the canvas path and every mesh use this one equation.
 *
 * The route is a steady right-hand [BEND] plus two broad arcs. The bend keeps the far road on the
 * sun's side of the frame; the arcs make it sharper and gentler as the car drives on. [delta] is
 * exact and uses only the phase of each arc at the car, taken from the Double [travel] before any
 * Float sine, so 30 minutes of driving draw the same road as the first second.
 */
internal class NeonLoFiFlight {
    /** World distance driven, in a Double so a long session keeps its precision. */
    var travel = 0.0; private set
    var velocity = 0f; private set
    /** The route variation, 0 to 1. It sets the phase of each arc. */
    var layout = 0.37f
    /** The surface's motion allowance, 0 to 1. Reduced motion scales the speed with it. */
    var motion = 1f
    /** Extra curvature a morph steers in, eased, in 1 / world units. */
    var steer = 0f
    private var steerTarget = 0f
    /** Each arc's phase at the car, as a sine and a cosine. */
    val arcSin = FloatArray(ARCS)
    val arcCos = FloatArray(ARCS)

    init { updateRoute() }

    /**
     * With a usable pulse, the road passes one lane dash a beat, and so one lamp every [LAMP_EVERY]
     * beats. Without one, the mood sets the pace. Flight speed 0 and zero motion stop at once.
     */
    fun advance(dt: Float, audible: Float, mood: Float, speed: Float, beatSeconds: Float = 0f) {
        val cruise = if (beatSeconds > 0.15f) DASH / beatSeconds else 2f + (MOST_SPEED - 2f) * mood
        val target = if (audible > 0f) cruise * speed * motion else 0f
        velocity = if (speed == 0f || motion == 0f) 0f else approach(velocity, target.coerceIn(0f, MOST_SPEED), dt, 0.7f)
        // In a silence the car rolls to a stop, then stands exactly still.
        if (audible <= 0f && velocity < 0.05f) velocity = 0f
        travel += (velocity * dt).toDouble()
        steer = approach(steer, steerTarget, dt * audible, STEER_SECONDS)
        updateRoute()
    }

    /** A morph turns the bend a little tighter or looser, in turn. */
    fun morph(count: Int) { steerTarget = if (count % 2 == 0) STEER else -STEER * 0.5f }

    fun reset() {
        travel = 0.0; velocity = 0f; steer = 0f; steerTarget = 0f
        updateRoute()
    }

    /** Refreshes the arcs' phases at the car. The remainder is taken in Double before any Float sine. */
    fun updateRoute() {
        for (i in 0 until ARCS) {
            val phase = ((travel * OMEGA[i] + layout * PHASE[i]) % (2.0 * PI))
            arcSin[i] = sin(phase).toFloat(); arcCos[i] = cos(phase).toFloat()
        }
    }

    /** How far the road centre [d] ahead lies right of the car's tangent line, in world units. */
    fun delta(d: Float): Float {
        var sum = (BEND + steer) * d * d * 0.5f
        for (i in 0 until ARCS) {
            val w = OMEGA[i].toFloat()
            sum += AMPLITUDE[i] * (arcSin[i] * (cos(w * d) - 1f) + arcCos[i] * (sin(w * d) - w * d))
        }
        return sum
    }

    /** The road's curvature [d] ahead, in 1 / world units. */
    fun curvature(d: Float): Float {
        var sum = BEND + steer
        for (i in 0 until ARCS) {
            val w = OMEGA[i].toFloat()
            sum -= AMPLITUDE[i] * w * w * (arcSin[i] * cos(w * d) + arcCos[i] * sin(w * d))
        }
        return sum
    }

    /**
     * Projects the road-local point ([x], [y]) [d] ahead of the car into pixels of a [width] by
     * [heightPx] view. A point nearer than [NEAR] is held at [NEAR]; clip before projecting.
     */
    fun projectLocal(x: Float, y: Float, d: Float, width: Float, heightPx: Float, into: FloatArray, offset: Int = 0) {
        val at = max(d, NEAR)
        into[offset] = width * 0.5f + horizontalFocal(width, heightPx) * (delta(at) + x - CAMERA_X) / at
        into[offset + 1] = heightPx * horizonFor(width, heightPx) + heightPx * FOCAL * (EYE - y) / at
    }

    /** The distance of the ground under screen row [py], or infinity at and above the horizon. */
    fun groundDistance(py: Float, width: Float, heightPx: Float): Float {
        val below = py - heightPx * horizonFor(width, heightPx)
        return if (below <= 0f) Float.POSITIVE_INFINITY else heightPx * FOCAL * EYE / below
    }

    /** The road-local x of the ground under screen column [px] at distance [d]. */
    fun groundLocal(px: Float, d: Float, width: Float, heightPx: Float): Float =
        (px - width * 0.5f) * d / horizontalFocal(width, heightPx) - delta(d) + CAMERA_X

    /** Square pixels while the view is wide enough; a narrow view keeps both sides of the road in frame. */
    fun horizontalFocal(width: Float, height: Float): Float = min(height * FOCAL, width * 0.45f)

    companion object {
        const val FOCAL = 0.714074f // 70 degree vertical field of view.
        /** The eye's height over the road, in world units: low, as from a sports car, so the road fills the foreground. */
        const val EYE = 0.9f
        /** The near plane: nothing is drawn closer than this. */
        const val NEAR = 0.8f
        /** How far right of the centre line the car drives, so the dashes start a little left of centre. */
        const val CAMERA_X = 0.3f
        /** The horizon's height as a share of the view, in landscape and in portrait. */
        const val HORIZON_WIDE = 0.615f
        const val HORIZON_TALL = 0.50f
        /** One lane dash in world distance; a lamp stands every [LAMP_EVERY] of them. */
        const val DASH = 7f

        /** The most distance in a second. A dash passes the car under three times a second at it, inside the flash policy (#1456). */
        const val MOST_SPEED = 20f
        const val LAMP_EVERY = 2
        const val CORRIDOR = 3.6f // 7.2-wide swept clearance, in road-local coordinates.
        /** The steady right-hand bend, in 1 / world units. */
        const val BEND = 0.001f
        /** How far a morph turns the bend, and how slowly, in heard seconds. */
        const val STEER = 0.0006f
        const val STEER_SECONDS = 2.5f
        const val ARCS = 2
        /** The two arcs: amplitude in world units, angular frequency per world unit, and phase per layout. */
        val AMPLITUDE = floatArrayOf(2.5f, 0.6f)
        val OMEGA = doubleArrayOf(2.0 * PI / 300.0, 2.0 * PI / 120.0)
        val PHASE = doubleArrayOf(4.0, 9.0)

        /** The horizon's height as a share of a [width] by [height] view: eased from portrait to landscape. */
        fun horizonFor(width: Float, height: Float): Float {
            val aspect = if (height > 0f) width / height else 1f
            val t = ((aspect - 0.5625f) / (1.7778f - 0.5625f)).coerceIn(0f, 1f)
            return HORIZON_TALL + (HORIZON_WIDE - HORIZON_TALL) * t * t * (3f - 2f * t)
        }

        fun approach(value: Float, target: Float, dt: Float, seconds: Float): Float =
            value + (target - value) * (1f - exp(-dt / seconds))
    }
}

/** Evidence admits a region change; elapsed time alone never does. Retargeting preserves velocity. */
internal class NeonLoFiRegions {
    val weights = floatArrayOf(0f, 0f, 0f, 1f)
    private val velocity = FloatArray(4)
    var target = COAST; private set
    var starts = 0; private set
    /** Heard seconds, in a Double so a 144 Hz step still adds after days of play (#960). */
    var clock = 0.0; private set
    var lastStart = -60.0; private set
    private var recent = -1
    private var previousManual = -1
    private var initialized = false
    private val baseline = FloatArray(3)
    private var contrastTime = 0f
    private var decisions = 0
    fun advance(dt: Float, audible: Float, manual: Int, pace: Float, seed: Float,
        level: Float, density: Float, centroid: Float, structure: Boolean) {
        if (!initialized) {
            // Auto starts on the coast, where the target still stands.
            target = if (manual >= 0) manual else COAST
            weights.fill(0f); weights[target] = 1f
            baseline[0] = level; baseline[1] = density; baseline[2] = centroid
            initialized = true; previousManual = manual
        }
        clock += (dt * audible).toDouble()
        val contrast = abs(level - baseline[0]) > 0.19f &&
            (abs(density - baseline[1]) > 0.17f || abs(centroid - baseline[2]) > 0.16f)
        contrastTime = if (contrast && audible > 0f) contrastTime + dt else max(0f, contrastTime - dt * 2f)
        val eligible = manual < 0 && clock - lastStart >= 60.0 && (structure || contrastTime >= 8f / pace)
        if ((manual >= 0 && manual != previousManual && manual != target) || eligible) {
            var next = manual
            if (next < 0) {
                val hint = (seed * 997 + density * 31 + centroid * 17 + decisions * 1.618f).toInt()
                next = (target + 1 + (abs(hint) % 3)) % 4
                if (next == recent) next = (next + 1) % 4
                if (next == target) next = (next + 1) % 4
            }
            recent = target; target = next; decisions++; starts++; lastStart = clock
            contrastTime = 0f; baseline[0] = level; baseline[1] = density; baseline[2] = centroid
        }
        previousManual = manual
        // Critically damped closed form; 99% convergence in 8-16 s, even when retargeted midway.
        val omega = 6.64f / (12f / pace).coerceIn(8f, 16f)
        val damping = exp(-omega * dt)
        for (i in 0..3) {
            val goal = if (i == target) 1f else 0f
            val x = weights[i] - goal
            val c = velocity[i] + omega * x
            weights[i] = goal + (x + c * dt) * damping
            velocity[i] = (velocity[i] - omega * c * dt) * damping
        }
    }
    fun reset() {
        weights.fill(0f); weights[COAST] = 1f; velocity.fill(0f); target = COAST; starts = 0; clock = 0.0
        lastStart = -60.0; recent = -1; previousManual = -1; initialized = false; contrastTime = 0f; decisions = 0
    }
    companion object {
        const val HIGHWAY = 0; const val MOUNTAIN = 1; const val CITY = 2; const val COAST = 3
    }
}
