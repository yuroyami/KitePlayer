package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The lines of one subtitle track as a list, for a transcript, a search or a study screen (#1636).
 *
 * The times of the lines are times of the item, as [KitePlayer.position] gives them, without the
 * viewer's subtitle delay and stretch. A line that states no end stops at the start of the next one, and the last
 * such line ends at [SubtitleCue.OPEN_END].
 *
 * [KitePlayer.subtitleLines] gives a new value each time the player knows more, and
 * [KitePlayer.readSubtitleLines] reads the whole track.
 */
public class SubtitleLines internal constructor(
    /** The track the lines are of. */
    public val track: TrackId,
    /** The lines, sorted by their start. */
    public val lines: List<SubtitleCue.Text>,
    /** True when these are all lines of the track, and false when more can come, as into a track that the app writes. */
    public val isComplete: Boolean,
    /** Where the times of [lines] start in the file, from whose own start a stretch counts (#1762). */
    private val fileStartUs: Long,
) {
    /** A list that an app makes itself, for example in a test. Its times count from the start of the file. */
    public constructor(track: TrackId, lines: List<SubtitleCue.Text>, isComplete: Boolean) : this(track, lines, isComplete, fileStartUs = 0)

    /**
     * The place in [lines] of the present line at [position]: the last one that has started, which can
     * be over already, so a list has a row to keep in view between two lines. -1 before the first line.
     *
     * [delay] is the subtitle delay, [PlayerSnapshot.subtitleDelay], with which a line shows that much
     * later than its time.
     */
    public fun indexAt(position: Duration, delay: Duration = Duration.ZERO): Int = indexOf((position - delay).inWholeMicroseconds)

    /** [indexAt] with the whole timing of the viewer, [PlayerSnapshot.subtitleTiming] (#1762). */
    public fun indexAt(position: Duration, timing: SubtitleTiming): Int =
        indexOf(timing.lineAtMicros(position.inWholeMicroseconds + fileStartUs) - fileStartUs)

    private fun indexOf(at: Long): Int {
        var low = 0
        var high = lines.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (lines[middle].startMicros <= at) low = middle + 1 else high = middle
        }
        return low - 1
    }

    /** [indexAt] in milliseconds, for Java, which cannot call one that takes a [Duration]. */
    public fun indexAtMillis(positionMillis: Long, delayMillis: Long): Int = indexAt(positionMillis.milliseconds, delayMillis.milliseconds)

    /** [indexAt] in milliseconds, for Java, which cannot call one that takes a [Duration]. */
    public fun indexAtMillis(positionMillis: Long, timing: SubtitleTiming): Int = indexAt(positionMillis.milliseconds, timing)

    /**
     * The lines whose text holds [text], in order, with upper and lower case taken as the same. A line
     * break in a line counts as a space. Empty for an empty [text].
     */
    public fun search(text: String): List<SubtitleCue.Text> {
        val wanted = text.onOneLine()
        if (wanted.isEmpty()) return emptyList()
        return lines.filter { it.plainText.onOneLine().contains(wanted, ignoreCase = true) }
    }

    private fun String.onOneLine(): String = split(' ', '\n', '\r', '\t').filter { it.isNotEmpty() }.joinToString(" ")

    override fun equals(other: Any?): Boolean =
        this === other || other is SubtitleLines && track == other.track && isComplete == other.isComplete && lines == other.lines

    override fun hashCode(): Int = 31 * (31 * track.hashCode() + lines.hashCode()) + isComplete.hashCode()

    override fun toString(): String = "SubtitleLines(track=$track, lines=${lines.size}, isComplete=$isComplete)"
}
