package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import io.github.yuroyami.kiteplayer.audioviz.viz.SongJump
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The clean signal of [Glitch] as numbers: the two scan field histories, the trace, and the faults
 * that break the fields for a moment.
 *
 * The fields are written by [GlitchFields] on heard time. The trace is the newest mono scope window,
 * smoothed into a few points and eased from frame to frame so that its shape can be followed.
 * A body hit tears a run of narrow groups of tracks sideways past a slanted cut, and the groups
 * snap back within 0.09 s. A drop rolls the outer rows through one full height. Neither fault touches the
 * centre band or the trace.
 *
 * Nothing here draws, so the rules of the picture can be checked without a canvas.
 */
internal class GlitchScene {

    /** The two scan field histories. */
    val fields = GlitchFields()

    /** The trace across the width, already scaled by the shared gain and held inside [-1, 1]. */
    val trace = FloatArray(POINTS)
    private val raw = FloatArray(POINTS)
    private val target = FloatArray(POINTS)

    /** Where the trace was a moment ago, twice: slow copies that hang behind it like phosphor. */
    val echo = FloatArray(POINTS)
    val lateEcho = FloatArray(POINTS)

    /** How many points of [trace] hold the shown shape. */
    val points: Int get() = POINTS

    /** The low-hit envelope that thickens the trace, 0 to 1. */
    var lowHit: Float = 0f
        private set

    /** Seconds since the last tear began, or a large number when none is showing. */
    var tearAge: Float = NO_TEAR
        private set

    /** The tear's strength, 0 to 1, which sets its shift and whether it steps. */
    var tearStrength: Float = 0f
        private set

    /** Where the torn run of groups is centred across each field, 0 at the inner edge, 1 at the outer edge. */
    var tearAt: Float = 0.5f
        private set

    /** The height of one torn group, as a share of the view height. */
    var tearHeight: Float = 0f
        private set

    /** The share of each field's height that the run of torn groups covers. */
    var tearSpan: Float = 0f
        private set

    /** How many tears have begun, for tests and the readout. */
    var tears: Int = 0
        private set

    private var lockout = 0f

    /** Seconds into a roll, or -1 when none runs. */
    var rollAge: Float = -1f
        private set

    /** How many rolls have begun. */
    var rolls: Int = 0
        private set

    /** The form now and the one a morph moves toward, indices into [FORMS], and how far the morph is. */
    var formFrom: Int = BROADCAST
        private set
    var formTo: Int = BROADCAST
        private set
    var morph: Float = 1f
        private set
    private var morphSeconds = 1f

    /** The heard time of the newest birth's family of lines, or NaN when none travels. */
    var familyHeard: Double = Double.NaN
        private set

    /** The live groups at the moment of the newest birth, both histories. */
    val family = FloatArray(GlitchFields.CHANNELS)

    private val jump = SongJump()

    /** The form a viewer sees now. */
    val form: Int get() = if (morph < 0.5f) formFrom else formTo

    /**
     * The sideways shift of the torn group at this moment, as a share of the view width, before the
     * fault depth and the motion scale. It holds full for 18 ms, then eases back to 0 by 78 ms.
     */
    val tearShift: Float
        get() {
            if (tearAge >= TEAR_SECONDS) return 0f
            val most = SHIFT_LEAST + (SHIFT_MOST - SHIFT_LEAST) * tearStrength
            return most * (1f - smooth(TEAR_HOLD, TEAR_EASED, tearAge))
        }

    /** True when the strongest hits tear: the stair-step of the groups is then at its deepest. */
    val tearSteps: Boolean get() = tearStrength >= STEP_STRENGTH

    /** How far group [index] of the current tear shifts, as a share of [tearShift]: a seeded stair. */
    fun tearStep(index: Int): Float {
        val depth = if (tearSteps) STAGGER_STRONG else STAGGER
        return 1f - depth * (0.5f + 0.5f * GlitchFields.hash(tears * 64L + index, STAGGER_SEED))
    }

    /**
     * The vertical offset of the outer rows, as a share of one field's height. A roll eases from 0
     * to one full height, which wraps back onto the same picture, and ends at exactly 0.
     */
    val rollOffset: Float
        get() {
            if (rollAge < 0f) return 0f
            val t = (rollAge / ROLL_SECONDS).coerceIn(0f, 1f)
            // An eased start and a steady finish, so the picture leaves its hold slowly.
            val eased = t * t * (3f - 2f * t)
            return if (t >= 1f) 0f else eased
        }

    /** The share of a track a foreground mark fills at the strongest level, for the form now. */
    fun markShare(): Float = blend(MARK_SHARE)

    /** How many seeded gaps break a track, for the form now. Not whole while a morph runs. */
    fun gapCount(): Float = blend(GAPS)

    /** How far below the foreground threshold the dim carrier still shows, for the form now. */
    fun carrierReach(): Float = blend(CARRIER_REACH)

    private fun blend(values: FloatArray): Float {
        val shown = smooth(0f, 1f, morph)
        return values[formFrom] + (values[formTo] - values[formFrom]) * shown
    }

    /**
     * Moves the signal on by one step. [gestures] and [evolution] must already have read it.
     * [faultDepth] scales the tear, 0 turning it off.
     */
    fun advance(state: VizRenderState, gestures: Gestures, evolution: Evolution, random: Rng, faultDepth: Float) {
        val frame = state.frame
        followDiscontinuity(state)
        // A pause holds every visible state. A silence lets the live row fall but writes no rows.
        val dt = if (frame.held) 0f else state.deltaSeconds.within(0f, MOST_STEP)
        val heard = if (frame.held) 0f else state.stepSeconds.within(0f, MOST_STEP)
        val motion = state.motionScale.within(0f, 1f)
        fields.advance(frame.bands, dt, heard)
        lowHit *= exp(-dt / LOW_HIT_TAU)
        if (gestures.kicks > 0) lowHit = max(lowHit, gestures.kick.within(0f, 1f))
        readTrace(frame.scope, frame.waveformGain, dt)

        tearAge = min(tearAge + dt, NO_TEAR)
        lockout = max(0f, lockout - dt)
        if (gestures.snares > 0 && !frame.held && faultDepth > 0f && lockout <= 0f) {
            val strength = gestures.snare.within(0f, 1f)
            if (strength >= TEAR_THRESHOLD) tear(strength, random)
        }

        if (rollAge >= 0f) {
            rollAge += heard
            if (rollAge >= ROLL_SECONDS) rollAge = -1f
        }
        // Reduced motion keeps only the local registration of a tear, with no roll.
        if ((gestures.drop || gestures.surge) && rollAge < 0f && motion >= 1f) {
            rollAge = 0f
            rolls++
        }

        if (evolution.morph) morphTo((formTo + 1) % FORMS.size, gestures.cycleSeconds)
        morph = (morph + state.stepSeconds / morphSeconds).coerceAtMost(1f)
        if (evolution.birth) {
            fields.live.copyInto(family)
            familyHeard = fields.heard
        }
        if (!familyHeard.isNaN() && fields.heard - familyHeard > FAMILY_SECONDS) familyHeard = Double.NaN
    }

    /** Starts a tear of [strength], as a body hit does. */
    internal fun tear(strength: Float, random: Rng) {
        tearAge = 0f
        tearStrength = strength.within(0f, 1f)
        // A run of adjacent groups through both fields, longer on a harder hit, so the break reads small.
        tearAt = 0.35f + 0.3f * random.next()
        tearHeight = GROUP_LEAST + (GROUP_MOST - GROUP_LEAST) * tearStrength
        tearSpan = SPAN_LEAST + (SPAN_MOST - SPAN_LEAST) * tearStrength
        lockout = LOCKOUT_SECONDS
        tears++
    }

    /** Starts a roll, as a drop does. */
    internal fun roll() {
        if (rollAge >= 0f) return
        rollAge = 0f
        rolls++
    }

    /** Starts a morph to [to] over a few cycles. */
    internal fun morphTo(to: Int, cycleSeconds: Float) {
        formFrom = form
        formTo = to
        morph = 0f
        morphSeconds = (cycleSeconds * 2f).within(1f, 8f)
    }

    fun reset() {
        fields.clear()
        trace.fill(0f)
        echo.fill(0f)
        lateEcho.fill(0f)
        lowHit = 0f
        tearAge = NO_TEAR
        tearStrength = 0f
        tearHeight = 0f
        tearSpan = 0f
        tears = 0
        lockout = 0f
        rollAge = -1f
        rolls = 0
        formFrom = BROADCAST
        formTo = BROADCAST
        morph = 1f
        familyHeard = Double.NaN
        jump.reset()
    }

    /**
     * Eases the trace toward the newest scope window, oldest sample on the left. The window is
     * smoothed into [POINTS] points, its slow part is taken out, and each point moves toward its new
     * height with the time constant [TRACE_TAU], so a shape changes over several frames. A low hit
     * swells the shape and lands faster, so the kick is the clearest move.
     */
    private fun readTrace(scope: FloatArray, waveformGain: Float, dt: Float) {
        val gain = waveformGain.within(0f, MOST_GAIN)
        val size = scope.size
        if (size == 0) {
            target.fill(0f)
        } else {
            // A Gaussian a thirtieth of the window wide keeps the body of the sound and drops the hiss.
            val sigma = max(1f, size * SMOOTH_SHARE)
            val reach = (sigma * 2.5f).toInt()
            for (point in 0 until POINTS) {
                val at = point * (size - 1f) / (POINTS - 1)
                val centre = at.toInt()
                var sum = 0f
                var weights = 0f
                for (index in centre - reach..centre + reach + 1) {
                    val d = (index - at) / sigma
                    val w = exp(-0.5f * d * d)
                    sum += scope[index.coerceIn(0, size - 1)] * w
                    weights += w
                }
                raw[point] = sum / weights * gain
            }
            // The slow part of the window (offset and tilt) is taken out, so the axis never moves.
            val slow = POINTS / SLOW_SHARE
            val swell = 1f + LOW_HIT_SWELL * lowHit
            for (point in 0 until POINTS) {
                var sum = 0f
                for (k in point - slow..point + slow) sum += raw[k.coerceIn(0, POINTS - 1)]
                // Both ends ease onto the axis, so the trace always enters and leaves at the centre.
                val edge = smooth(0f, EDGE_POINTS, min(point, POINTS - 1 - point).toFloat())
                target[point] = soft((raw[point] - sum / (2 * slow + 1)) * TRACE_RANGE * swell) * edge
            }
        }
        // A pause gives dt = 0, so the shape holds.
        val tau = TRACE_TAU * (1f - LOW_HIT_QUICKEN * lowHit)
        val follow = 1f - exp(-dt / tau)
        val near = 1f - exp(-dt / ECHO_TAU)
        val far = 1f - exp(-dt / LATE_ECHO_TAU)
        for (point in 0 until POINTS) {
            trace[point] += (target[point] - trace[point]) * follow
            echo[point] += (trace[point] - echo[point]) * near
            lateEcho[point] += (echo[point] - lateEcho[point]) * far
        }
    }

    /** Clears past rows, the tear and the roll on a new song, a new analysis or a jump back in time. */
    private fun followDiscontinuity(state: VizRenderState) {
        jump.follow(state.frame) {
            fields.clear()
            trace.fill(0f)
            echo.fill(0f)
            lateEcho.fill(0f)
            lowHit = 0f
            tearAge = NO_TEAR
            lockout = 0f
            rollAge = -1f
            familyHeard = Double.NaN
        }
    }

    internal companion object {
        /** The forms: a morph changes the mark lengths and the carrier density. */
        val FORMS = listOf("Broadcast", "Fine", "Long")
        const val BROADCAST = 0
        const val FINE = 1
        const val LONG = 2

        /** The share of a track a mark fills at the strongest level, per form. */
        val MARK_SHARE = floatArrayOf(0.85f, 0.75f, 0.9f)

        /** Seeded gaps along a track, per form: more gaps make shorter marks. */
        val GAPS = floatArrayOf(1.5f, 3f, 0.5f)

        /** How far under the foreground threshold the carrier shows, per form. */
        val CARRIER_REACH = floatArrayOf(0.14f, 0.2f, 0.08f)

        /** The trace's points across the width, at any view size. Few, so the line reads as a shape. */
        const val POINTS = 48

        /** The trace eases toward each new window with this time constant, in seconds. *Judgement.* */
        const val TRACE_TAU = 0.1f

        /** How far the two echoes hang behind the trace, in seconds. */
        const val ECHO_TAU = 0.16f
        const val LATE_ECHO_TAU = 0.2f

        /** A full low hit shortens [TRACE_TAU] by this share and swells the shape by [LOW_HIT_SWELL]. */
        const val LOW_HIT_QUICKEN = 0.5f
        const val LOW_HIT_SWELL = 0.8f

        /** The smoothing's spread, as a share of the scope window. */
        const val SMOOTH_SHARE = 1f / 30f

        /** How many points at each end ease onto the axis. */
        const val EDGE_POINTS = 4f

        /** The low-hit envelope's time constant, in seconds. */
        const val LOW_HIT_TAU = 0.052f

        /** A body hit at or above this strength tears. *Judgement*, calibrated on the drum loop. */
        const val TEAR_THRESHOLD = 0.3f

        /** The tear holds full for [TEAR_HOLD] and has eased back by [TEAR_EASED]; it is gone by [TEAR_SECONDS]. */
        const val TEAR_HOLD = 0.018f
        const val TEAR_EASED = 0.078f
        const val TEAR_SECONDS = 0.09f
        const val NO_TEAR = 10f

        /** The least time from one tear to the next, so a fast drum fill stays legible. */
        const val LOCKOUT_SECONDS = 0.22f

        /** The shift of the torn group, as a share of the width, for the softest and strongest tear. */
        const val SHIFT_LEAST = 0.035f
        const val SHIFT_MOST = 0.13f

        /** The torn group's height, as a share of the view height. */
        const val GROUP_LEAST = 0.02f
        const val GROUP_MOST = 0.045f

        /** The share of each field a tear's run of groups covers, for the softest and strongest tear. */
        const val SPAN_LEAST = 0.45f
        const val SPAN_MOST = 0.95f

        /** How far a group's shift may fall below the full shift, on an ordinary and a strong tear. */
        const val STAGGER = 0.35f
        const val STAGGER_STRONG = 0.55f
        const val STAGGER_SEED = 271

        /** A tear this strong shows a stair-step edge. */
        const val STEP_STRENGTH = 0.75f

        /** A drop's roll takes this long in heard seconds. */
        const val ROLL_SECONDS = 0.46f

        /** How long a birth's family of lines travels before it leaves the fields. */
        const val FAMILY_SECONDS = 2.6

        const val MOST_GAIN = 16f

        /** The trace's fixed display range: a tenth of full scale after the shared gain reaches the band's reach. *Judgement.* */
        const val TRACE_RANGE = 16f

        /** The slow part of the trace is the mean over this fraction of the points, either side. */
        const val SLOW_SHARE = 3
        const val MOST_STEP = 0.25f

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** A soft limit that keeps small values as they are and holds large ones inside [-1, 1]. */
        fun soft(x: Float): Float = x / sqrt(1f + x * x)

        private fun Float.within(low: Float, high: Float): Float = if (isFinite()) coerceIn(low, high) else low
    }
}
