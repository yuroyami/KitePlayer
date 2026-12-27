package io.github.yuroyami.kiteplayer

import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How many times a loop plays and what comes between its rounds (#1763), for [KitePlayer.setAbLoop] and for the
 * repeated item of [KitePlayer.setLoop].
 *
 * [count] is how many times the section plays in all, or null for no limit. [pause] is a silent moment after each
 * round but the last, for somebody who repeats a sentence. [speedStep] is added to the speed at the start of each
 * next round, and can be negative, until the speed reaches [endSpeed] or the end of what [KitePlayer.setSpeed] takes.
 * After the last round, playback goes on, or with [pausesAfterLast] pauses at the end of the section.
 *
 * [PlayerSnapshot.loopRound] says which round plays. The loop is over after its last round, and also when a seek
 * leaves the section, when another item opens and when the loop is set again. The speed then stays as it is.
 */
public class LoopRounds(
    public val count: Int? = null,
    public val pause: Duration = Duration.ZERO,
    public val speedStep: Double = 0.0,
    public val endSpeed: Double? = null,
    public val pausesAfterLast: Boolean = false,
) {
    init {
        require(count == null || count >= 1) { "count must be at least 1, was $count" }
        require(pause.isFinite() && pause >= Duration.ZERO) { "pause must be finite and not negative, was $pause" }
        require(speedStep.isFinite()) { "speedStep must be finite, was $speedStep" }
        require(endSpeed == null || endSpeed.isFinite() && endSpeed >= KitePlayer.SPEED_MIN && endSpeed <= KitePlayer.SPEED_MAX) {
            "endSpeed must be within ${KitePlayer.SPEED_MIN}..${KitePlayer.SPEED_MAX}, was $endSpeed"
        }
    }

    /** [pause] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val pauseMillis: Long get() = pause.inWholeMilliseconds

    /** The speed of the round after one at [speed]. A speed that is past the end already stays. */
    internal fun speedAfter(speed: Double): Double {
        if (speedStep == 0.0) return speed
        // Steps of 0.1 add up to 1.2 and not to a hair more.
        val next = round((speed + speedStep) * 1_000_000) / 1_000_000
        return if (speedStep > 0) {
            next.coerceAtMost(maxOf(speed, endSpeed ?: KitePlayer.SPEED_MAX))
        } else {
            next.coerceAtLeast(minOf(speed, endSpeed ?: KitePlayer.SPEED_MIN))
        }
    }

    public companion object {
        /** Rounds with a pause of [pauseMillis] milliseconds. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        public fun ofMillis(
            count: Int?,
            pauseMillis: Long = 0,
            speedStep: Double = 0.0,
            endSpeed: Double? = null,
            pausesAfterLast: Boolean = false,
        ): LoopRounds = LoopRounds(count, pauseMillis.milliseconds, speedStep, endSpeed, pausesAfterLast)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LoopRounds) return false
        return count == other.count &&
            pause == other.pause &&
            speedStep == other.speedStep &&
            endSpeed == other.endSpeed &&
            pausesAfterLast == other.pausesAfterLast
    }

    override fun hashCode(): Int {
        var result = count.hashCode()
        result = 31 * result + pause.hashCode()
        result = 31 * result + speedStep.hashCode()
        result = 31 * result + endSpeed.hashCode()
        result = 31 * result + pausesAfterLast.hashCode()
        return result
    }

    override fun toString(): String =
        "LoopRounds(count=$count, pause=$pause, speedStep=$speedStep, endSpeed=$endSpeed, pausesAfterLast=$pausesAfterLast)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        count: Int? = this.count,
        pause: Duration = this.pause,
        speedStep: Double = this.speedStep,
        endSpeed: Double? = this.endSpeed,
        pausesAfterLast: Boolean = this.pausesAfterLast,
    ): LoopRounds = LoopRounds(
        count = count,
        pause = pause,
        speedStep = speedStep,
        endSpeed = endSpeed,
        pausesAfterLast = pausesAfterLast,
    )
}
