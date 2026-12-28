package io.github.yuroyami.kiteplayer

import kotlin.math.absoluteValue
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

/**
 * When the lines of a subtitle file show in a film that they were not made for (#1762): each at its own time multiplied by
 * [stretch], and [delay] later.
 *
 * A file made for a version with 25 pictures a second runs ahead of a film with 23.976, by two and a half minutes after an
 * hour. [SubtitleRates.From25To23976] has the stretch for that. Without the rates, [fromTwoLines] finds both values from
 * one line near the start of the film and one near its end.
 *
 * [SubtitleSource.timing] takes this for one file. [KitePlayer.setSubtitleStretch] and [KitePlayer.setSubtitleDelay]
 * take the two values for what shows.
 */
public class SubtitleTiming(
    /** How much later the lines show, or earlier when negative. Within [KitePlayer.DELAY_MAX] either way. */
    public val delay: Duration = Duration.ZERO,
    /** What the time of each line is multiplied by, from [STRETCH_MIN] to [STRETCH_MAX]. Above 1, the lines drift later. */
    public val stretch: Double = 1.0,
) {
    init {
        checkDelay("delay", delay)
        checkStretch(stretch)
    }

    /** [delay] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val delayMillis: Long get() = delay.inWholeMilliseconds

    /** When a line that its file has at [lineTime] shows in the film. */
    public fun shownAt(lineTime: Duration): Duration = shownAtMicros(lineTime.inWholeMicroseconds).microseconds

    internal val isNone: Boolean get() = stretch == 1.0 && delay == Duration.ZERO

    internal fun shownAtMicros(lineUs: Long): Long = stretched(lineUs) + delay.inWholeMicroseconds

    /**
     * The time in the file of the lines that show at [filmUs]: the last one for which [shownAtMicros] is not after it, so a
     * line has started exactly from the time that [shownAtMicros] gives for its start. A plain division can end a
     * microsecond before the line.
     */
    internal fun lineAtMicros(filmUs: Long): Long {
        val at = filmUs - delay.inWholeMicroseconds
        if (stretch == 1.0) return at
        val line = ceil((at + 0.5) / stretch).toLong() - 1
        // The division itself is rounded too.
        return if (stretched(line) > at) line - 1 else if (stretched(line + 1) <= at) line + 1 else line
    }

    private fun stretched(us: Long): Long = if (stretch == 1.0) us else (us * stretch).roundToLong()

    public companion object {
        /** The least that a line's time is multiplied by. */
        public const val STRETCH_MIN: Double = 0.1

        /** The most that a line's time is multiplied by. */
        public const val STRETCH_MAX: Double = 10.0

        /** How far apart the two lines of [fromTwoLines] are at least, in the file and in the film. */
        private val LEAST_APART = 1_000_000L

        /**
         * The timing that shows the line at [firstLine] in the film at [firstShown], and the one at [lastLine] at [lastShown].
         * The times of the lines are those of the file, as [KitePlayer.subtitleLines] gives them. The further the
         * two are apart, the better the result: a mark that is 0.2 seconds off matters little an hour later.
         *
         * A stretch counts from the start of the file. So for an item with a [MediaClip], add the start of the clip to all
         * four times.
         *
         * @throws IllegalArgumentException when the two lines or the two moments are less than a second apart or
         *   not in the same order, or when the result is out of the range of a [SubtitleTiming].
         */
        @Throws(IllegalArgumentException::class)
        public fun fromTwoLines(firstLine: Duration, firstShown: Duration, lastLine: Duration, lastShown: Duration): SubtitleTiming {
            val lines = lastLine.inWholeMicroseconds - firstLine.inWholeMicroseconds
            val shown = lastShown.inWholeMicroseconds - firstShown.inWholeMicroseconds
            require(lines.absoluteValue >= LEAST_APART && shown.absoluteValue >= LEAST_APART) {
                "the two lines must be a second or more apart, and are $firstLine and $lastLine, shown at $firstShown and $lastShown"
            }
            val stretch = shown.toDouble() / lines
            val delay = firstShown.inWholeMicroseconds - (firstLine.inWholeMicroseconds * stretch).roundToLong()
            return SubtitleTiming(delay.microseconds, stretch)
        }

        /** [fromTwoLines] in milliseconds. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun fromTwoLinesMillis(firstLine: Long, firstShown: Long, lastLine: Long, lastShown: Long): SubtitleTiming =
            fromTwoLines(firstLine.milliseconds, firstShown.milliseconds, lastLine.milliseconds, lastShown.milliseconds)

        /** A timing with a delay of [delayMillis] milliseconds. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(delayMillis: Long, stretch: Double = 1.0): SubtitleTiming = SubtitleTiming(delayMillis.milliseconds, stretch)

        internal fun checkStretch(value: Double) = require(value.isFinite() && value in STRETCH_MIN..STRETCH_MAX) {
            "a subtitle stretch must be within $STRETCH_MIN..$STRETCH_MAX, was $value"
        }

        private fun checkDelay(name: String, value: Duration) =
            require(value.isFinite() && value.absoluteValue <= KitePlayer.DELAY_MAX) {
                "$name must be within ${KitePlayer.DELAY_MAX} either way, was $value"
            }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is SubtitleTiming && delay == other.delay && stretch == other.stretch

    override fun hashCode(): Int = 31 * delay.hashCode() + stretch.hashCode()

    override fun toString(): String = "SubtitleTiming(delay=$delay, stretch=$stretch)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(delay: Duration = this.delay, stretch: Double = this.stretch): SubtitleTiming =
        SubtitleTiming(delay = delay, stretch = stretch)
}

/**
 * The usual pairs of picture rates of a film that was released twice (#1762), with the [stretch] that fits subtitles made
 * for the one to the other.
 */
public enum class SubtitleRates(
    /** The pictures a second of the version that the subtitles were made for. */
    public val madeFor: Double,
    /** The pictures a second of the film that plays. */
    public val film: Double,
) {
    /** Made for television at 25, and the film plays at 23.976, as most discs and streams do. */
    From25To23976(25.0, NTSC_FILM),
    From23976To25(NTSC_FILM, 25.0),
    From25To24(25.0, 24.0),
    From24To25(24.0, 25.0),
    From24To23976(24.0, NTSC_FILM),
    From23976To24(NTSC_FILM, 24.0),
    ;

    /** What [KitePlayer.setSubtitleStretch] and [SubtitleTiming.stretch] take for this pair. */
    public val stretch: Double get() = madeFor / film
}

private const val NTSC_FILM = 24_000.0 / 1001
