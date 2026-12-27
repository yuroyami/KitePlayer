package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue

/**
 * Changes the lines of subtitles before they show: a translation, words hidden for children, a reading
 * above a word (#1638). [KitePlayer.setSubtitleLineFilter] sets it.
 *
 * ```kotlin
 * player.setSubtitleLineFilter { track, line ->
 *     listOf(line.mapText { it.replace("damn", "****") })
 * }
 * ```
 */
public fun interface SubtitleLineFilter {
    /**
     * What to show for [line] of [track]: one line, several, or none for an empty list. Return
     * `listOf(line)` to leave it as it is.
     *
     * The player asks about ten seconds before the line shows, more at a higher speed, once for each line
     * while the item is open, and keeps the answer, so a seek back costs nothing. The call can take its
     * time, on the network for example. When the line's time comes first, the line shows as it is, and the
     * answer takes its place when it arrives. A call that fails, or that takes more than 30 seconds,
     * leaves the line as it is.
     *
     * The times of [line] are times of the item, without the subtitle delay, and the lines answered can
     * have others. [line] keeps the look and the place its author gave it, apart from the words: for an
     * ASS line the override tags are not in the text. [SubtitleCue.Text.mapText] and
     * [SubtitleCue.Text.withText] make a line that keeps both. Lines with the author's own place, such as
     * the sign of an ASS script, lie on each other when they have the same one, so add a row to such a
     * line with a line break in its text rather than as a line of its own.
     *
     * Up to four calls run at once, on a thread that the app does not own.
     */
    public suspend fun linesFor(track: TrackInfo, line: SubtitleCue.Text): List<SubtitleCue.Text>
}
