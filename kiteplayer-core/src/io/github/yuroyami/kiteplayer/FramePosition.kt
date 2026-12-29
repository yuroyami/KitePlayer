package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/** Which picture of a film is on the screen, from [KitePlayer.framePosition] (#1788). */
public class FramePosition internal constructor(
    /** The exact time of the picture, which [KitePlayer.seek] takes. */
    public val time: Duration,
    /**
     * The number of the picture in its file, counted from 0. A clip of a film keeps the numbers of the film. Null when the
     * pictures cannot be counted: a stream without a fixed rate, a live one, or an item made of several parts.
     */
    public val number: Long?,
    /**
     * The timecode of the picture, such as `01:00:12:08`, counted on from the one that the file states for its first
     * picture. A `;` before the last number says that numbers are skipped to follow the clock, as at 29.97 and
     * 59.94 pictures a second. Null when the file states none, or when [number] is null.
     */
    public val timecode: String?,
) {
    /** [time] in microseconds. For Java, which cannot read a [Duration]. */
    public val timeMicros: Long get() = time.inWholeMicroseconds

    override fun toString(): String = "FramePosition(time=$time, number=$number, timecode=$timecode)"
}
