package io.github.yuroyami.kiteplayer

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One step of [PlayerConfig.resumeRewind]: how far playback goes back when it plays on after a long pause (#1809).
 *
 * @property after how long the pause was at least.
 * @property back how far playback goes back then. Zero is no step.
 *
 * @throws IllegalArgumentException when [after] is not positive, or when [back] is negative or not finite.
 */
public class ResumeRewind @Throws(IllegalArgumentException::class) constructor(
    public val after: Duration,
    public val back: Duration,
) {
    init {
        require(after > Duration.ZERO) { "after must be positive, was $after" }
        require(!back.isNegative() && back.isFinite()) { "back must be zero or a finite positive duration, was $back" }
    }

    /** [after] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val afterMillis: Long get() = after.inWholeMilliseconds

    /** [back] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val backMillis: Long get() = back.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is ResumeRewind && after == other.after && back == other.back

    override fun hashCode(): Int = 31 * after.hashCode() + back.hashCode()

    override fun toString(): String = "ResumeRewind(after=$after, back=$back)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(after: Duration = this.after, back: Duration = this.back): ResumeRewind = ResumeRewind(after, back)

    public companion object {
        /**
         * Steps for a podcast or an audiobook: 5 seconds back after a minute, 15 after ten minutes and 30 after
         * a day.
         */
        public val Speech: List<ResumeRewind> = listOf(
            ResumeRewind(60.seconds, 5.seconds),
            ResumeRewind(600.seconds, 15.seconds),
            ResumeRewind(86_400.seconds, 30.seconds),
        )

        /** A step with both times in milliseconds. For Java, which cannot make a [Duration]. */
        @kotlin.jvm.JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(afterMillis: Long, backMillis: Long): ResumeRewind = ResumeRewind(afterMillis.milliseconds, backMillis.milliseconds)
    }
}
