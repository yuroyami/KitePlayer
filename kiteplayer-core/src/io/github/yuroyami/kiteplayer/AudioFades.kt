package io.github.yuroyami.kiteplayer

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long the sound fades at a pause, a play and a seek (#1759). Every one is zero by default, and the sound then
 * moves within a few milliseconds, which only avoids a click. See [AudioConfig.fades].
 *
 * @property pause how long the sound fades out at a pause. The player goes on until the fade ends, and the sound,
 *   the picture and the position then stop together, so a play goes on from the exact place. [PlayerSnapshot.playRequested]
 *   is false from the press on, and [PlayerSnapshot.status] becomes [PlaybackStatus.Paused] at the end. A play during the
 *   fade turns it round from the level it reached. Only a pause that somebody asked for fades: one for a call, for
 *   headphones that were pulled out or for an app that left the screen is immediate.
 * @property play how long the sound fades in when a paused player plays again.
 * @property seek how long the sound fades out before a seek of a playing player, and in after it. The seek waits for
 *   the first half, so a value above a fifth of a second makes the player feel slow.
 * @throws IllegalArgumentException when a time is negative or longer than 10 seconds.
 */
public class AudioFades @Throws(IllegalArgumentException::class) constructor(
    public val pause: Duration = Duration.ZERO,
    public val play: Duration = Duration.ZERO,
    public val seek: Duration = Duration.ZERO,
) {
    init {
        for ((name, time) in listOf("pause" to pause, "play" to play, "seek" to seek)) {
            require(time >= Duration.ZERO && time <= LONGEST) { "the fade of a $name must be between 0 and $LONGEST, was $time" }
        }
    }

    /** [pause] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val pauseMillis: Long get() = pause.inWholeMilliseconds

    /** [play] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val playMillis: Long get() = play.inWholeMilliseconds

    /** [seek] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val seekMillis: Long get() = seek.inWholeMilliseconds

    override fun equals(other: Any?): Boolean =
        this === other || other is AudioFades && pause == other.pause && play == other.play && seek == other.seek

    override fun hashCode(): Int = 31 * (31 * pause.hashCode() + play.hashCode()) + seek.hashCode()

    override fun toString(): String = "AudioFades(pause=$pause, play=$play, seek=$seek)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(pause: Duration = this.pause, play: Duration = this.play, seek: Duration = this.seek): AudioFades =
        AudioFades(pause, play, seek)

    public companion object {
        private val LONGEST = 10_000.milliseconds

        /** No fade, the default. */
        public val None: AudioFades = AudioFades()

        /** Fades given in milliseconds. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(pauseMillis: Long, playMillis: Long = 0, seekMillis: Long = 0): AudioFades =
            AudioFades(pauseMillis.milliseconds, playMillis.milliseconds, seekMillis.milliseconds)
    }
}
