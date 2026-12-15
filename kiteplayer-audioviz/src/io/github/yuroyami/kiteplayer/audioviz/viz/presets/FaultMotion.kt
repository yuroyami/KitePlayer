package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * What the music does to Fracture's crack: how far it opens at each point, how much light comes
 * through it, which facets a body hit turns, and the short glints.
 *
 * Everything here moves on heard time, so a pause holds it. A low hit opens the crack from its
 * middle, and the opening travels to both ends in [FRONT_SECONDS]. A drop opens the whole crack at
 * once, holds and closes again over about a second. A breakdown fuses it into a dim hairline.
 */
internal class FaultMotion {
    /** The low hit's strength and the heard seconds since the hit that started the front. */
    var low = 0f
        private set
    private var frontAge = FRONT_SECONDS

    /** Heard seconds since the last drop, or past the end of its envelope when there was none. */
    var dropAge = DROP_END
        private set

    /** How fused the crack is, 0 open to 1 a hairline. */
    var fuse = 0f
        private set
    private var fusing = false

    /** A body hit's turn of one facet group, 0 to 1, and the group it turns. */
    var tilt = 0f
        private set
    var tiltGroup = 0
        private set

    /** The treble's glint along one bevel, and the station it sits on. */
    var glint = 0f
        private set
    var glintStation = ObsidianTopology.STATIONS / 2
        private set
    private var hatGlint = 0f

    /** The eased lower band energy that keeps the crack breathing. */
    var bass = 0f
        private set

    /** The eased treble, which brightens the sheen on the glass. */
    var treble = 0f
        private set

    /** The band energy at each crack point, eased, low bands at the crack's start. */
    val bands = FloatArray(ObsidianTopology.STATIONS)

    /** The direction of the reflected studio strip, in radians, and where a morph sends it. */
    var stripAngle = STRIP_START
        private set
    private var stripTarget = STRIP_START
    private var morphSign = 1f

    /** How many latent branch facets a birth has revealed, and how far the newest has come in. */
    var revealed = 0
        private set
    var reveal = 0f
        private set

    /** The drop's envelope now: up in 0.12 s, held 0.08 s, then a monotonic close over 1 s. */
    val drop: Float get() = dropEnvelope(dropAge)

    /** Where the low hit's front is, as a distance from the crack's middle in shares of its length. */
    val front: Float get() = 0.5f * (frontAge / FRONT_SECONDS).coerceIn(0f, 1f)

    /**
     * Moves everything on by [step] heard seconds and takes this frame's readings: [bassLevel] and
     * [trebleLevel] are 0 to 1, [columns] the band energy at each crack point.
     */
    fun advance(step: Float, bassLevel: Float, trebleLevel: Float, columns: FloatArray) {
        if (step > 0f) {
            low = settle(low * exp(-step / LOW_SECONDS))
            frontAge = (frontAge + step).coerceAtMost(FRONT_SECONDS)
            dropAge = (dropAge + step).coerceAtMost(DROP_END)
            tilt = settle(tilt * exp(-step / TILT_SECONDS))
            hatGlint = settle(hatGlint * exp(-step / GLINT_SECONDS))
            fuse += ((if (fusing) 1f else 0f) - fuse) * ease(step, FUSE_SECONDS)
            if (!fusing) fuse = settle(fuse)
            stripAngle += (stripTarget - stripAngle) * ease(step, STRIP_SECONDS)
            reveal += (1f - reveal) * ease(step, REVEAL_SECONDS)
            val keep = ease(step, BAND_SECONDS)
            bass += (bassLevel - bass) * ease(step, BASS_SECONDS)
            treble += (trebleLevel - treble) * ease(step, BASS_SECONDS)
            for (k in bands.indices) bands[k] += (columns[k] - bands[k]) * keep
            glint = (F(trebleLevel, TREBLE_FULL) * TREBLE_GLINT + hatGlint).coerceIn(0f, 1f)
        }
    }

    /** A low hit of [strength]: the front starts again from the middle. */
    fun lowHit(strength: Float) {
        low = maxOf(low, strength.coerceIn(0f, 1f))
        frontAge = 0f
    }

    /** A body hit of [strength] turns the next group of facets. */
    fun bodyHit(strength: Float) {
        tiltGroup = (tiltGroup + 1) % ObsidianTopology.GROUPS
        tilt = maxOf(tilt, strength.coerceIn(0f, 1f))
    }

    /** Turns the studio light by [radians] at once, as the music plays on. */
    fun drift(radians: Float) {
        stripTarget += radians
        stripAngle += radians
    }

    /** A high hit glints a bevel at [station]. */
    fun highHit(strength: Float, station: Int) {
        hatGlint = maxOf(hatGlint, HAT_GLINT * strength.coerceIn(0f, 1f))
        glintStation = station.coerceIn(2, ObsidianTopology.STATIONS - 3)
    }

    /** A drop: the whole crack opens at once. It ends a breakdown. */
    fun drop() {
        dropAge = 0f
        fusing = false
    }

    /** A breakdown fuses the crack until [release]. */
    fun breakdown() {
        fusing = true
    }

    fun release() {
        fusing = false
    }

    val isFusing: Boolean get() = fusing

    /** A morph turns the studio strip the other way round, by a little more than half a radian. */
    fun morph(amount: Float) {
        morphSign = -morphSign
        stripTarget += morphSign * (STRIP_TURN + STRIP_TURN * amount)
    }

    /** A birth reveals the next latent branch facet. */
    fun birth() {
        if (revealed < ObsidianTopology.BRANCHES) {
            revealed++
            reveal = 0f
        }
    }

    /** The low hit's share at arc length [s]: the front travels from the middle to both ends. */
    fun hitAt(s: Float): Float = if (low <= 0f) 0f else low * G(abs(s - 0.5f) - front, FRONT_WIDTH)

    /** The total gap at arc length [s] in shares of D, before the Gap control and reduced motion. */
    fun gapAt(s: Float): Float =
        (REST_GAP + BREATH_GAP * F(bass, BASS_FULL) + HIT_GAP * hitAt(s) + DROP_GAP * drop) * (1f - fuse)

    /** The light coming through at crack point [k], whose arc length is [s], 0 to about 1. */
    fun lightAt(k: Int, s: Float): Float {
        val open = BASE_LIGHT + BASS_LIGHT * F(bass, BASS_FULL) + BAND_LIGHT * F(bands[k], BAND_FULL) +
            HIT_LIGHT * hitAt(s) + DROP_LIGHT * drop + BODY_LIGHT * tilt
        return open * (1f - FUSE_DIM * fuse)
    }

    /** Clears the hits, the glints and the bands, as a seek or a new song does. Fuse and strip stay. */
    fun clearPast() {
        low = 0f
        frontAge = FRONT_SECONDS
        dropAge = DROP_END
        tilt = 0f
        hatGlint = 0f
        glint = 0f
        bass = 0f
        treble = 0f
        bands.fill(0f)
    }

    fun reset() {
        clearPast()
        fuse = 0f
        fusing = false
        stripAngle = STRIP_START
        stripTarget = STRIP_START
        morphSign = 1f
        revealed = 0
        reveal = 0f
        tiltGroup = 0
        glintStation = ObsidianTopology.STATIONS / 2
    }

    internal companion object {
        // The gap's parts, in shares of D: rest, the bass breathing, a low hit and a drop.
        const val REST_GAP = 0.0015f
        const val BREATH_GAP = 0.008f
        const val HIT_GAP = 0.030f
        const val DROP_GAP = 0.055f

        // The light's parts. *Judgement*, tuned against the target still.
        const val BASE_LIGHT = 0.20f
        const val BASS_LIGHT = 0.30f
        const val BAND_LIGHT = 0.90f
        const val HIT_LIGHT = 0.5f
        const val BODY_LIGHT = 0.3f
        const val DROP_LIGHT = 0.45f
        const val FUSE_DIM = 0.8f

        const val BASS_FULL = 0.9f
        const val BAND_FULL = 0.45f
        const val TREBLE_FULL = 0.45f
        const val TREBLE_GLINT = 0.6f
        const val HAT_GLINT = 0.5f

        /** The low hit's decay, its front's travel time and the width of the opening around the front. */
        const val LOW_SECONDS = 0.22f
        const val FRONT_SECONDS = 0.28f
        const val FRONT_WIDTH = 0.23f

        /** A body hit settles in 0.12 s, so its time constant is a third of that. */
        const val TILT_SECONDS = 0.15f
        const val GLINT_SECONDS = 0.08f
        const val FUSE_SECONDS = 0.4f
        const val BASS_SECONDS = 0.12f
        const val BAND_SECONDS = 0.08f
        const val STRIP_SECONDS = 0.6f
        const val REVEAL_SECONDS = 0.3f

        /** The drop: rise, hold and close, in heard seconds. */
        const val DROP_RISE = 0.12f
        const val DROP_HOLD = 0.08f
        const val DROP_CLOSE = 1.0f
        const val DROP_END = DROP_RISE + DROP_HOLD + DROP_CLOSE

        const val STRIP_START = 0.7f
        const val STRIP_TURN = 0.6f

        /** A value this small counts as gone, so a healed crack returns to the exact rest geometry. */
        const val GONE = 1e-3f

        fun dropEnvelope(age: Float): Float = when {
            age >= DROP_END -> 0f
            age < DROP_RISE -> S(0f, DROP_RISE, age)
            age < DROP_RISE + DROP_HOLD -> 1f
            else -> 1f - S(0f, 1f, (age - DROP_RISE - DROP_HOLD) / DROP_CLOSE)
        }

        /** The cubic smoothstep from [a] to [b]. */
        fun S(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** exp(-0.5 (d / s)²). */
        fun G(d: Float, s: Float): Float = exp(-0.5f * (d / s) * (d / s))

        /** sat(x / k)^0.8, the fixed band curve. */
        fun F(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)

        private fun settle(value: Float): Float = if (value < GONE) 0f else value
    }
}
