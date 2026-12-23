package io.github.yuroyami.kiteplayer.audioviz.viz

import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import kotlin.math.pow

/**
 * Holds the light of a picture to a flash limit, whatever asked for the light.
 *
 * WCAG 2.2 calls one flash a pair of opposing changes in relative luminance of at least 0.10,
 * where the darker of the two states is below 0.80. A red flash is the same pattern in saturated
 * red. This guard watches one light value that the caller supplies each frame, and not the flashes
 * a drawing asks for, because feedback, a palette change, a transition and a shader can all flash
 * without asking. The built-in surface supplies the light its drawings are told to give and scales
 * them by [allowance]. It does not read the composed frame back.
 *
 * Call [limit] once a frame with the light the picture is about to show. It answers the light the
 * picture may show, which is never above the light asked for. The caller scales by the ratio of
 * the two, so a held frame is dimmer rather than dropped, and the picture keeps moving.
 *
 * The policy is the project's own and is stricter than WCAG's: at most [mostPerSecond] flashes in
 * any rolling second, no area exception, and no saturated red flashing at all.
 */
@AudioVizAuthoringApi
public class FlashGuard(
    /** How many flashes may land inside any one second. */
    mostPerSecond: Int = 3,
) {
    private val light = Channel(mostPerSecond, STEP, DARK)
    private val red = Channel(0, RED_STEP, 1f)

    /**
     * The guard's own clock. A Double, as the surface clocks have been since #349: a Float stops
     * adding an 8.33 ms step correctly after 36 hours, which shrank the guard's second to half a
     * real one and let five flashes a second through, and then stopped the clock (#656).
     */
    private var seconds = 0.0

    /** How many flashes are inside the last second of what was shown. Diagnostics. */
    public val recent: Int get() = light.recent(seconds)

    /** How many red flashes are inside the last second. Always 0 while the guard is in the path. */
    public val recentRed: Int get() = red.recent(seconds)

    /**
     * The light this frame may show, given [wanted], the light it is about to show.
     *
     * [redShare] is how much of the picture is a saturated red, 0 to 1, which may not flash at
     * all. [deltaSeconds] is the time since the last frame.
     */
    public fun limit(wanted: Float, redShare: Float, deltaSeconds: Float): Float {
        seconds += deltaSeconds.takeIf { it.isFinite() && it > 0f }?.coerceAtMost(0.5f)?.toDouble() ?: 0.0
        val allowed = light.allow(wanted.coerceIn(0f, 1f), seconds)
        // A red flash is never allowed, so the red channel can only hold the picture back further.
        // The whole frame is dimmed by how much of the red had to go, and never below [DARKEST]:
        // the red cannot be separated from the rest without reading the frame back, and a picture
        // that drops to black is its own kind of flash.
        val share = redShare.coerceIn(0f, 1f)
        val byRed = red.allow(share, seconds)
        val scale = if (share <= 0f) 1f else (byRed / share).coerceAtLeast(DARKEST)
        return if (scale >= 1f) allowed else allowed * scale
    }

    /**
     * How much of [wanted] the picture may give this frame, 0 to 1.
     *
     * The same decision as [limit], as a factor, for a caller that scales the light the drawings
     * are told to give rather than dimming a finished frame.
     *
     * It passes a red share of zero, so the red rule does not run here: the visualiser surface
     * calls this, and at run time nothing watches its picture for saturated red flashing. That
     * part of the policy is held by the drawings themselves and checked by the captured red trace
     * of every drawing in the tests (#784).
     */
    public fun allowance(wanted: Float, deltaSeconds: Float): Float {
        val asked = wanted.coerceIn(0f, 1f)
        if (asked <= 0f) return 1f
        return (limit(asked, 0f, deltaSeconds) / asked).coerceIn(0f, 1f)
    }

    /** Forgets the history. Call it when the picture is replaced rather than changed. */
    public fun reset() {
        seconds = 0.0
        light.reset()
        red.reset()
    }

    /**
     * One measure watched for opposing swings.
     *
     * [step] is the swing that makes a leg, [dark] the state below which a leg counts, and [most]
     * how many completed pairs are allowed in a second. A channel with [most] of zero allows none.
     */
    private class Channel(private val most: Int, private val step: Float, private val dark: Float) {
        private var extreme = Float.NaN
        private var rising = true
        private var halfway = false

        /** A held rise is on its way out as a slow ramp, [ramped] is the last value of it shown. */
        private var holding = false
        private var ramped = 0f
        private var rampedAt = 0.0
        private var rampTop = 0f
        private val flashes = ArrayDeque<Double>()

        fun recent(now: Double): Int {
            forget(now)
            return flashes.size
        }

        fun reset() {
            extreme = Float.NaN
            halfway = false
            holding = false
            flashes.clear()
            shownCount = 0
        }

        /**
         * What was shown in the last [QUICK] seconds, newest last, in fixed arrays because this runs
         * every frame. A change is a flash when the light crossed the step within that time, which
         * these say, and not when the last extreme was recent (#946): a trough above the stored low
         * left that extreme old, and a quick flash, or a held rise, then passed at full light.
         */
        private val shownAt = DoubleArray(HISTORY)
        private val shownValue = FloatArray(HISTORY)
        private var shownHead = 0
        private var shownCount = 0

        private fun remember(now: Double, value: Float) {
            shownAt[shownHead] = now
            shownValue[shownHead] = value
            shownHead = (shownHead + 1) % HISTORY
            if (shownCount < HISTORY) shownCount++
        }

        /** The lowest, or with [highest] the highest, light shown in the last [QUICK] seconds, or null. */
        private fun shownWithin(now: Double, highest: Boolean): Float? {
            var found: Float? = null
            for (back in 1..shownCount) {
                val at = (shownHead - back + HISTORY) % HISTORY
                if (now - shownAt[at] > QUICK) break
                val value = shownValue[at]
                found = when {
                    found == null -> value
                    highest -> maxOf(found, value)
                    else -> minOf(found, value)
                }
            }
            return found
        }

        /** The value that may be shown, and the state updated to what will be shown. */
        fun allow(wanted: Float, now: Double): Float = decide(wanted, now).also { remember(now, it) }

        private fun decide(wanted: Float, now: Double): Float {
            forget(now)
            if (extreme.isNaN()) {
                extreme = wanted
                return wanted
            }
            if (holding && wanted <= ramped) return fallFromRamp(wanted, now)
            val swing = wanted - extreme
            val away = if (rising) swing >= 0f else swing <= 0f
            if (away) {
                extreme = wanted
                return wanted
            }
            val back = if (rising) extreme - wanted else wanted - extreme
            if (back < step || minOf(wanted, extreme) >= dark) {
                if (holding) rampTo(wanted, now)
                return wanted
            }
            // A flash is a fast change. A picture that takes longer than this to cross the step is
            // fading, and holding a fade would stop the picture rather than protect anyone. It
            // crossed quickly when the light shown within QUICK lies a whole step away, on the side
            // it comes from: below a rise, above a fall (#946).
            val from = shownWithin(now, highest = rising)
            val quick = from != null && (if (rising) from - wanted else wanted - from) >= step
            if (!quick) {
                halfway = false
                holding = false
                rising = !rising
                extreme = wanted
                return wanted
            }
            // This swing completes a leg. Two legs are one flash, so only the second one counts.
            // Light can only be taken away, so the leg that can be held is a rise, and at the limit
            // every rise is held whichever leg it is. A slow fade turns the guard round, and a pair
            // that starts with a rise would then complete on a fall, which cannot be held.
            if (!rising && flashes.size >= most) {
                // Held just inside the step until the oldest flash leaves the second.
                if (most > 0) return extreme + step * HOLD
                // No flash ever leaves to make room under a limit of 0. The rise comes out as a ramp that stays inside the step for any [QUICK] seconds,
                // so it is no flash and yet it ends. Held at one value, the light never came
                // back, because each later frame was a quick rise again (#1452).
                if (!holding) {
                    holding = true
                    rampTop = 0f
                    rampTo(lastShown(), now)
                }
                rampTo(minOf(wanted, ramped + (step * HOLD / QUICK * (now - rampedAt)).toFloat()), now)
                return ramped
            }
            holding = false
            if (halfway) {
                flashes.addLast(now)
                halfway = false
            } else {
                halfway = true
            }
            rising = !rising
            extreme = wanted
            return wanted
        }

        /**
         * The light asked for less than the ramp shows. Light may always fall, so it does. A fall of
         * a whole step from the top of the ramp is a leg, as from any other height.
         */
        private fun fallFromRamp(wanted: Float, now: Double): Float {
            ramped = wanted
            rampedAt = now
            if (rampTop - wanted >= step && minOf(rampTop, wanted) < dark) {
                if (halfway) flashes.addLast(now)
                halfway = !halfway
                rampTop = wanted
            }
            extreme = wanted
            return wanted
        }

        private fun rampTo(value: Float, now: Double) {
            ramped = value
            rampedAt = now
            rampTop = maxOf(rampTop, value)
        }

        private fun lastShown(): Float = shownValue[(shownHead - 1 + HISTORY) % HISTORY]

        private fun forget(now: Double) {
            while (flashes.isNotEmpty() && now - flashes.first() > 1.0) flashes.removeFirst()
        }
    }

    private companion object {
        /** The opposing change that makes a leg of a general flash. WCAG 2.2. */
        const val STEP = 0.10f

        /** The state below which a change of [STEP] counts. WCAG 2.2. */
        const val DARK = 0.80f

        /** How much of the picture in saturated red makes a leg of a red flash. *Judgement.* */
        const val RED_STEP = 0.06f

        /** How much of the step a held frame may still move. *Judgement.* */
        const val HOLD = 0.8f

        /** The dimmest a held red frame is drawn, as a share of the light it asked for. *Judgement.* */
        const val DARKEST = 0.4f

        /**
         * How quickly a change has to cross the step to be a flash rather than a fade, in seconds.
         *
         * Three flashes a second is six crossings a second, so a crossing that takes longer than
         * this is slower than anything the policy counts. *Judgement.*
         */
        const val QUICK = 0.3

        /** How many shown values a channel keeps, which covers [QUICK] at 480 Hz. */
        const val HISTORY = 160
    }
}

/**
 * The factor that every drawing scales its light by, worked out once a frame for the whole picture
 * (#1456).
 *
 * The drawings give [lightFor] of the level as an encoded colour, and the guard counts in linear
 * light, as WCAG does. So the guard is asked for the linear light, and the answer goes back as a
 * factor on the encoded colour.
 *
 * The factor falls at once and comes back slowly. A drawing whose light does not follow the level
 * multiplies a steady light by it, and a factor that jumped back would be a flash of its own there.
 */
internal class GuardedLight {
    private var share = 1f

    /** The factor on an encoded colour for a picture that wants the encoded light [wanted]. */
    fun next(guard: FlashGuard, wanted: Float, deltaSeconds: Float): Float {
        val passed = deltaSeconds.takeIf { it.isFinite() && it > 0f }?.coerceAtMost(0.5f) ?: 0f
        val open = (share + RISE * passed).coerceAtMost(1f)
        val asked = wanted.coerceIn(0f, 1f).pow(GAMMA)
        // The guard hears what is shown, which the slow return has lowered already.
        share = open * guard.allowance(asked * open, deltaSeconds)
        return share.pow(1f / GAMMA)
    }

    internal companion object {
        /** How much of the light may come back in a second: under one step of the policy in 0.3 seconds, on white. */
        const val RISE = 0.3f

        /** The power that stands for the sRGB curve. */
        const val GAMMA = 2.2f
    }
}

/** [VizRenderState.lightScale] for a drawing that scales linear light and not an encoded colour (#1456). */
internal val VizRenderState.linearScale: Float get() = lightScale.coerceIn(0f, 1f).pow(GuardedLight.GAMMA)
