package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * A clock the caller owns, which playback follows once it is set with
 * [KitePlayer.setExternalClock]. Synchronised playback across devices is the use: each player
 * follows the position that its group agreed on.
 *
 * While the player plays, it asks the clock about every 50 ms and compares the answer with the
 * position that is audible now:
 *
 * - A difference under 2 ms changes nothing.
 * - A difference up to 150 ms changes the speed slightly, by at most [ExternalClockPolicy.maxTrim],
 *   until the difference is gone. The pitch stays, because the change goes through the same stage
 *   as a speed change.
 * - A larger difference, such as a jump of the clock, is one precise seek to the clock's position.
 * - No answer, or an answer that has not moved since the question before, changes nothing. The
 *   player keeps playing on its own audio clock, and after 2 s of that it warns
 *   [PlaybackWarning.ExternalClockSilent] once. The warning is armed again when the answers move.
 * - A negative answer, from a clock that counts down to a common start, is not followed either and
 *   gives no warning. The player follows from the first answer at or after zero. To wait for the
 *   start in silence, pause the player and call [KitePlayer.play] when the start comes.
 *
 * Play and pause stay with the caller's commands. A clock that stops is never read as a pause.
 */
public fun interface ExternalClock {
    /**
     * The media position that should be audible at [atNanos], or null when this clock has no
     * answer now. A negative position says that the item has not begun for this clock.
     *
     * [atNanos] is the instant of the question on the player's own clock, the clock that
     * [AudioClockSnapshot.hostTimeNanos] reads. The player calls this on its session thread, so it
     * must return at once and must not call back into the player.
     */
    public fun positionAt(atNanos: Long): Duration?
}

/** How playback follows an [ExternalClock]. */
public class ExternalClockPolicy(
    /**
     * The largest speed change that closes a small difference, as a fraction of the speed:
     * 0.005 is 0.5 percent, about 9 cents of pitch if the pitch were not kept. At most 0.05.
     */
    public val maxTrim: Double = 0.005,
) {
    init {
        require(maxTrim.isFinite() && maxTrim > 0.0 && maxTrim <= 0.05) {
            "maxTrim must be above 0 and at most 0.05, was $maxTrim"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExternalClockPolicy) return false
        return maxTrim.compareTo(other.maxTrim) == 0
    }

    override fun hashCode(): Int = maxTrim.hashCode()

    override fun toString(): String =
        "ExternalClockPolicy(maxTrim=$maxTrim)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        maxTrim: Double = this.maxTrim,
    ): ExternalClockPolicy = ExternalClockPolicy(
        maxTrim = maxTrim,
    )
}
