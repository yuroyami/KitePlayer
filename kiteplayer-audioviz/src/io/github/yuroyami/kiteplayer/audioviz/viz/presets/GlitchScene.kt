package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * The clean signal of [Glitch] as numbers: the two scan field histories, the trace, and the faults
 * that break the fields for a moment.
 *
 * The fields are written by [GlitchFields] on heard time. The trace is the newest mono scope window.
 * A body hit tears a run of narrow groups of tracks sideways past a slanted cut, and the groups
 * snap back within 0.09 s. A drop rolls the outer rows through one full height. Neither fault touches the
 * centre band or the trace.
 *
 * Nothing here draws, so the rules of the picture can be checked without a canvas.
 */
internal class GlitchScene {

    /** The two scan field histories. */
    val fields = GlitchFields()

    /** The trace across the width, already scaled by the shared gain and clamped to [-1, 1]. */
    val trace = FloatArray(MOST_POINTS)
    private val raw = FloatArray(MOST_POINTS)

    /** How many points of [trace] hold the newest window. */
    var points: Int = LEAST_POINTS
        private set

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

    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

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
        readTrace(frame.scope, frame.waveformGain)

        lowHit *= exp(-dt / LOW_HIT_TAU)
        if (gestures.kicks > 0) lowHit = max(lowHit, gestures.kick.within(0f, 1f))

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
        points = LEAST_POINTS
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
        lastGeneration = null
        lastPts = Long.MIN_VALUE
    }

    /** Sets how many trace points the view resolves, from its width. */
    fun fitTrace(width: Float) {
        points = width.toInt().coerceIn(LEAST_POINTS, MOST_POINTS)
    }

    /**
     * The newest scope window, oldest sample on the left, with the shared gain applied once. A window
     * longer than the trace is decimated in time order, and each point keeps its bucket's extreme.
     */
    private fun readTrace(scope: FloatArray, waveformGain: Float) {
        val gain = waveformGain.within(0f, MOST_GAIN)
        val count = points
        val size = scope.size
        if (size == 0) {
            trace.fill(0f, 0, count)
            return
        }
        if (size >= count) {
            for (point in 0 until count) {
                val from = (point.toLong() * size / count).toInt()
                val to = (((point + 1).toLong() * size / count).toInt()).coerceAtLeast(from + 1).coerceAtMost(size)
                var extreme = 0f
                for (index in from until to) {
                    val value = scope[index]
                    if (abs(value) > abs(extreme)) extreme = value
                }
                raw[point] = extreme * gain
            }
        } else {
            for (point in 0 until count) {
                val at = point * (size - 1f) / (count - 1)
                val low = at.toInt().coerceIn(0, size - 1)
                val high = min(low + 1, size - 1)
                val value = scope[low] + (scope[high] - scope[low]) * (at - low)
                raw[point] = value * gain
            }
        }
        // The slow part of the window (bass and offset) is taken out, so the trace shows the detail
        // of the signal as a zigzag around a zero axis that never moves.
        val reach = max(1, count / SLOW_SHARE)
        for (point in 0 until count) {
            var sum = 0f
            // The window repeats its end samples, so both ends keep the same axis as the middle.
            for (k in point - reach..point + reach) sum += raw[k.coerceIn(0, count - 1)]
            // Both ends ease onto the axis over the same reach, so the slow part cannot curl them.
            val edge = smooth(0f, reach.toFloat(), min(point, count - 1 - point).toFloat())
            trace[point] = ((raw[point] - sum / (2 * reach + 1)) * TRACE_RANGE * edge).within(-1f, 1f)
        }
    }

    /** Clears past rows, the tear and the roll on a new song, a new analysis or a jump back in time. */
    private fun followDiscontinuity(state: VizRenderState) {
        val frame = state.frame
        val jumpedBack = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - BACKWARD_MICROS
        val changed = lastGeneration != null && (frame.generation != lastGeneration || frame.analysisRevision != lastRevision)
        if (jumpedBack || changed) {
            fields.clear()
            lowHit = 0f
            tearAge = NO_TEAR
            lockout = 0f
            rollAge = -1f
            familyHeard = Double.NaN
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros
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

        const val LEAST_POINTS = 256
        const val MOST_POINTS = 768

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
        const val TRACE_RANGE = 10f

        /** The slow part of the trace is the mean over this fraction of the window, either side. */
        const val SLOW_SHARE = 24
        const val MOST_STEP = 0.25f
        const val BACKWARD_MICROS = 250_000L

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun Float.within(low: Float, high: Float): Float = if (isFinite()) coerceIn(low, high) else low
    }
}
