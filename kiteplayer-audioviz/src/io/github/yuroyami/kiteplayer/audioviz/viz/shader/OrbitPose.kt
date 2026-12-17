package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Odyssey's fixed view, worked out on the processor: where the planet and its ring sit in the
 * camera's space for one aspect ratio, and the same ray tests the shader runs.
 *
 * The camera sits at the origin and looks down -z, with y up and one unit of the image plane being
 * half the view's height. The planet is placed so that its limb passes through three chosen points
 * of the screen: the three rays through them span one cone, and the planet is the sphere that
 * fills that cone. The ring plane passes through the planet's centre, square to its pole.
 *
 * The shader reads [centre], [radius], [pole] and [focal]; the tests read the ray tests below, so
 * the picture and its reference cannot drift apart.
 */
internal class OrbitPose {

    /** The planet's centre in the camera's space. */
    val centre: FloatArray = FloatArray(3)

    /** The planet's radius, in the same units as [centre]. */
    var radius: Float = 1f
        private set

    /** The planet's pole and the ring plane's normal, a unit vector. */
    val pole: FloatArray = FloatArray(3)

    /** The unit direction from the camera to the planet's centre. */
    val toPlanet: FloatArray = FloatArray(3)

    /** The unit direction, square to [toPlanet], toward the bright limb point on screen. */
    val toLimb: FloatArray = FloatArray(3)

    /** The image plane's distance in half-heights. A long lens keeps the planet round off axis. */
    val focal: Float get() = FOCAL

    /** The ring's inner and outer edge in planet radii, fitted with the pose. */
    var ringIn: Float = 0f
        private set
    var ringOut: Float = 0f
        private set

    /** The aspect ratio this pose was last fitted for. */
    var aspect: Float = Float.NaN
        private set

    // The screen points the limb passes through, as shares of the width and height from the top left.
    private val limb = FloatArray(6)
    private var major = 0f
    private var tilt = 0f
    private var lean = 0f

    private val a = FloatArray(3)
    private val b = FloatArray(3)
    private val c = FloatArray(3)
    private val right = FloatArray(3)
    private val up = FloatArray(3)

    /**
     * Fits the view for [aspect] (width over height), with the pole leaned by [poleLean] radians
     * about the line of sight. A wide view, a square and a portrait each have a key; the keys between
     * are blended by the logarithm of the aspect ratio.
     */
    fun fit(aspect: Float, poleLean: Float = 0f) {
        if (aspect == this.aspect && poleLean == lean) return
        this.aspect = aspect
        lean = poleLean
        val k = ln(aspect.coerceIn(PORTRAIT, ULTRA))
        val (from, to, t) = when {
            k <= 0f -> Triple(KEY_PORTRAIT, KEY_SQUARE, (k - ln(PORTRAIT)) / -ln(PORTRAIT))
            k <= ln(WIDE) -> Triple(KEY_SQUARE, KEY_WIDE, k / ln(WIDE))
            else -> Triple(KEY_WIDE, KEY_ULTRA, (k - ln(WIDE)) / (ln(ULTRA) - ln(WIDE)))
        }
        for (i in 0 until 6) limb[i] = from[i] + (to[i] - from[i]) * t
        major = from[6] + (to[6] - from[6]) * t
        tilt = from[7] + (to[7] - from[7]) * t
        ringIn = from[8] + (to[8] - from[8]) * t
        ringOut = from[9] + (to[9] - from[9]) * t

        rayThrough(limb[0], limb[1], a)
        rayThrough(limb[2], limb[3], b)
        rayThrough(limb[4], limb[5], c)
        // The cone through three rays: its axis is square to both chords between them.
        val ux = (b[1] - a[1]) * (c[2] - a[2]) - (b[2] - a[2]) * (c[1] - a[1])
        val uy = (b[2] - a[2]) * (c[0] - a[0]) - (b[0] - a[0]) * (c[2] - a[2])
        val uz = (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
        normalize(ux, uy, uz, toPlanet)
        if (toPlanet[2] > 0f) for (i in 0..2) toPlanet[i] = -toPlanet[i]
        val half = acos(dot(toPlanet, a).coerceIn(-1f, 1f))
        for (i in 0..2) centre[i] = toPlanet[i] * DISTANCE
        radius = DISTANCE * sin(half)

        // The screen's own right and up around the planet's direction.
        normalize(-toPlanet[2], 0f, toPlanet[0], right)
        up[0] = right[1] * toPlanet[2] - right[2] * toPlanet[1]
        up[1] = right[2] * toPlanet[0] - right[0] * toPlanet[2]
        up[2] = right[0] * toPlanet[1] - right[1] * toPlanet[0]
        // The pole leans so the ring's long axis falls [major] below the horizontal to the right,
        // and its open side shows [tilt] of a circle.
        val m = major + poleLean
        val across = sqrt(1f - tilt * tilt)
        normalize(
            (right[0] * sin(m) + up[0] * cos(m)) * across + toPlanet[0] * tilt,
            (right[1] * sin(m) + up[1] * cos(m)) * across + toPlanet[1] * tilt,
            (right[2] * sin(m) + up[2] * cos(m)) * across + toPlanet[2] * tilt,
            pole,
        )
        val along = dot(c, toPlanet)
        normalize(c[0] - toPlanet[0] * along, c[1] - toPlanet[1] * along, c[2] - toPlanet[2] * along, toLimb)
    }

    /**
     * The sun's direction for a [behind] angle in radians: 0 puts the sun straight behind the
     * planet, and a right angle puts it beside the planet toward the bright limb. Every angle gives a
     * unit vector, so an ease between two angles is a spherical one on a bounded arc.
     */
    fun sunAt(behind: Float, into: FloatArray) {
        normalize(
            toPlanet[0] * cos(behind) + toLimb[0] * sin(behind),
            toPlanet[1] * cos(behind) + toLimb[1] * sin(behind),
            toPlanet[2] * cos(behind) + toLimb[2] * sin(behind),
            into,
        )
    }

    /** The unit ray through the screen point at [x], [y], shares of the width and height from the top left. */
    fun rayThrough(x: Float, y: Float, into: FloatArray) {
        normalize((2f * x - 1f) * aspect, 1f - 2f * y, -FOCAL, into)
    }

    /** The distance along the unit ray [d] to the nearest hit on the planet, or -1 for a miss. */
    fun planetHit(d: FloatArray): Float = sphereHit(0f, 0f, 0f, d[0], d[1], d[2])

    /**
     * The distance along the unit ray [d] to the ring plane, or -1 when the ray runs along the plane
     * or meets it behind the camera.
     */
    fun planeHit(d: FloatArray): Float {
        val dn = dot(d, pole)
        if (abs(dn) < PARALLEL) return -1f
        val t = dot(centre, pole) / dn
        return if (t > 0f) t else -1f
    }

    /** Where the ray [d] meets the ring plane, in planet radii from the centre, or -1 for no meeting. */
    fun ringRadius(d: FloatArray): Float {
        val t = planeHit(d)
        if (t < 0f) return -1f
        val x = d[0] * t - centre[0]
        val y = d[1] * t - centre[1]
        val z = d[2] * t - centre[2]
        return sqrt(x * x + y * y + z * z) / radius
    }

    /** What the screen point at [x], [y] shows first, as one of the [SPACE], [PLANET], [RING_FRONT] and [RING_BEHIND] codes. */
    fun classify(x: Float, y: Float, scratch: FloatArray = FloatArray(3)): Int {
        rayThrough(x, y, scratch)
        val tP = planetHit(scratch)
        val tR = planeHit(scratch)
        val r = if (tR > 0f) ringRadius(scratch) else -1f
        val onRing = r in ringIn..ringOut
        return when {
            onRing && (tP < 0f || tR < tP) -> RING_FRONT
            tP > 0f && onRing -> RING_BEHIND
            tP > 0f -> PLANET
            else -> SPACE
        }
    }

    /**
     * How much of the sun the planet leaves to the ring point at [x], [y], [z], from 0 in the full
     * shadow to 1 in full light, with a soft edge of [PENUMBRA] planet radii.
     */
    fun sunOnRing(x: Float, y: Float, z: Float, sun: FloatArray): Float {
        val ox = centre[0] - x
        val oy = centre[1] - y
        val oz = centre[2] - z
        val along = ox * sun[0] + oy * sun[1] + oz * sun[2]
        if (along <= 0f) return 1f
        val sx = ox - sun[0] * along
        val sy = oy - sun[1] * along
        val sz = oz - sun[2] * along
        val miss = sqrt(sx * sx + sy * sy + sz * sz) / radius
        return smooth(1f - PENUMBRA, 1f + PENUMBRA, miss)
    }

    /** The planet's normal where the ray [d] meets it, or false for a miss. */
    fun normalAt(d: FloatArray, into: FloatArray): Boolean {
        val t = planetHit(d)
        if (t < 0f) return false
        for (i in 0..2) into[i] = (d[i] * t - centre[i]) / radius
        return true
    }

    /** The longitude of the unit planet normal [n] about [pole], from [east] toward [north]. */
    fun longitude(n: FloatArray, east: FloatArray, north: FloatArray): Float = atan2(dot(n, north), dot(n, east))

    private fun sphereHit(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Float {
        val cx = ox - centre[0]
        val cy = oy - centre[1]
        val cz = oz - centre[2]
        val bb = cx * dx + cy * dy + cz * dz
        val h = bb * bb - (cx * cx + cy * cy + cz * cz - radius * radius)
        if (h < 0f) return -1f
        val t = -bb - sqrt(h)
        return if (t > 0f) t else -1f
    }

    internal companion object {
        const val SPACE = 0
        const val PLANET = 1
        const val RING_FRONT = 2
        const val RING_BEHIND = 3

        const val FOCAL = 12f
        const val DISTANCE = 12f
        /** Below this cosine the ray runs along the ring plane and meets nothing. */
        const val PARALLEL = 1e-4f
        /** The half width of the planet's shadow edge on the ring, in planet radii. */
        const val PENUMBRA = 0.06f
        const val WIDE = 16f / 9f
        const val ULTRA = 20f / 9f
        const val PORTRAIT = 9f / 16f

        // Three limb points (x, y shares from the top left), the ring's long axis below the
        // horizontal, the share of a circle its open side shows, and its inner and outer edge in
        // planet radii. A negative share shows the ring from above: its far side runs along the
        // top of the view behind the planet, and its near side crosses in front lower down.
        val KEY_ULTRA = floatArrayOf(0.98f, 1.0f, 1.0f, 0.056f, 0.612f, 0.342f, rad(7.4f), -0.271f, 1.33f, 2.96f)
        val KEY_WIDE = floatArrayOf(0.98f, 1.0f, 1.0f, 0.22f, 0.579f, 0.355f, rad(17.8f), -0.341f, 1.39f, 2.96f)
        val KEY_SQUARE = floatArrayOf(0.917f, 1.0f, 1.0f, 0.058f, 0.519f, 0.485f, rad(18.1f), -0.484f, 1.26f, 2.07f)
        val KEY_PORTRAIT = floatArrayOf(0.892f, 1.0f, 1.0f, 0.167f, 0.412f, 0.614f, rad(38.7f), -0.537f, 1.1f, 1.68f)

        /** The crest of a low hit's wave at ring share [q], [age] seconds after the hit, before its strength. */
        fun waveAt(q: Float, age: Float): Float {
            val front = age / WAVE_SECONDS
            val crest = gauss(q - front, WAVE_WIDTH)
            val trough = gauss(q - front + TROUGH_LAG, TROUGH_WIDTH)
            return crest - TROUGH_DEPTH * trough
        }

        /** Seconds for a wave to cross the ring, inner edge to outer. */
        const val WAVE_SECONDS = 0.7f
        const val WAVE_WIDTH = 0.042f
        const val TROUGH_LAG = 0.14f
        const val TROUGH_WIDTH = 0.05f
        const val TROUGH_DEPTH = 0.35f

        private fun gauss(d: Float, s: Float): Float = exp(-0.5f * (d / s) * (d / s))
        private fun rad(degrees: Float): Float = degrees * PI.toFloat() / 180f
        private fun smooth(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        private fun dot(u: FloatArray, v: FloatArray): Float = u[0] * v[0] + u[1] * v[1] + u[2] * v[2]
        private fun normalize(x: Float, y: Float, z: Float, into: FloatArray) {
            val l = sqrt(x * x + y * y + z * z).coerceAtLeast(1e-6f)
            into[0] = x / l; into[1] = y / l; into[2] = z / l
        }
    }
}
