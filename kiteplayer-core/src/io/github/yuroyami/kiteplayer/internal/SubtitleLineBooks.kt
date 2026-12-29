@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SubtitleLineFilter
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.mapWordOffsets
import io.github.yuroyami.kiteplayer.subtitle.whenCueStartsLater
import io.github.yuroyami.kiteplayer.subtitle.closeOpenCues
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The lines known of each subtitle track of one item (#1636), on the item's timeline. Only the actor
 * touches it, except for [Book.revision], which a caller of the list watches.
 *
 * The lanes throw away what is 30 seconds behind and start again at a seek, so this keeps the lines on
 * its own. An external file's lines are not here: its track has them all.
 */
internal class SubtitleLineBooks {
    private val books = HashMap<TrackId, Book>()

    private var answers: SubtitleLineAnswers? = null

    /** What [filter] made of the lines of this item so far (#1638). Another filter starts from nothing. */
    fun answersOf(filter: SubtitleLineFilter): SubtitleLineAnswers =
        answers?.takeIf { it.filter === filter } ?: SubtitleLineAnswers(filter).also {
            answers?.cancel()
            answers = it
        }

    fun of(track: TrackId): Book = books.getOrPut(track) { Book() }

    private val languages = HashMap<TrackId, String?>()

    /** Says that [track] is in [language] now. Another file of the item can list its tracks in another order. */
    fun isIn(track: TrackId, language: String?) {
        if (track in languages && languages[track] != language) books[track]?.startAgain()
        languages[track] = language
    }

    /** Says that the lines of [track], which are kept elsewhere, changed. */
    fun changed(track: TrackId) {
        books[track]?.let { it.revision.value++ }
    }

    /** The track is gone. */
    fun forget(track: TrackId) {
        books.remove(track)?.end()
    }

    /** The item is gone, so nothing is added any more, and whoever watches a list is told. */
    fun end() {
        answers?.cancel()
        answers = null
        books.values.forEach { it.end() }
        books.clear()
        languages.clear()
    }

    class Book {
        private var lines: MutableList<SubtitleCue.Text> = ArrayList()

        /** True once the whole track was read, after which nothing is new. */
        var isComplete = false
            private set

        /** Goes up with each change, and is [ENDED] once there will be none. */
        val revision = MutableStateFlow(0)

        /** Adds [found], which can hold lines that are here already: a seek back reads them again. */
        fun add(found: List<SubtitleCue.Text>) {
            if (isComplete) return
            var grew = false
            for (line in found) {
                val at = placeAfter(line.startMicros)
                if (holds(line, at)) continue
                lines.add(at, line)
                grew = true
            }
            if (!grew) return
            // The oldest lines of a channel that plays for days.
            if (lines.size > MOST_LINES) lines = lines.subList(MOST_LINES / 10, lines.size).toMutableList()
            revision.value++
        }

        /** The lines so far are those of another track. */
        fun startAgain() {
            lines = ArrayList()
            isComplete = false
            revision.value++
        }

        /** Takes [all] as the whole track. */
        fun complete(all: List<SubtitleCue.Text>) {
            lines = all.toMutableList()
            isComplete = true
            revision.value++
        }

        /** The lines as they stand. With [cutAtSegments], the parts that a stream cut a line into are one line. */
        fun snapshot(cutAtSegments: Boolean = false): List<SubtitleCue.Text> = closedLines(lines).let { if (cutAtSegments) joinCutLines(it) else it }

        fun end() {
            revision.value = ENDED
        }

        /** The index past every line that starts at or before [startMicros]. */
        private fun placeAfter(startMicros: Long): Int {
            var low = 0
            var high = lines.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (lines[middle].startMicros <= startMicros) low = middle + 1 else high = middle
            }
            return low
        }

        private fun holds(line: SubtitleCue.Text, after: Int): Boolean {
            var at = after - 1
            while (at >= 0 && lines[at].startMicros == line.startMicros) {
                if (lines[at] == line) return true
                at--
            }
            return false
        }
    }

    companion object {
        const val ENDED = -1

        /** The most lines kept of one track. The densest typeset track measured has 70,000. */
        const val MOST_LINES = 200_000
    }
}

/**
 * [lines], sorted by start, with a line that goes on where the same one stops made one with it (#1585). The segments
 * of a stream cut a line that runs over their border, and each segment then has its own part of it.
 */
internal fun joinCutLines(lines: List<SubtitleCue.Text>): List<SubtitleCue.Text> {
    val out = ArrayList<SubtitleCue.Text>(lines.size)
    val going = HashMap<SubtitleCue.Text, Int>()
    for (line in lines) {
        val what = line.copy(startMicros = 0, endMicros = 0)
        val at = going[what]
        val before = at?.let { out[it] }
        // WebVTT times have milliseconds, so two parts can miss each other by one.
        if (before != null && line.startMicros - before.endMicros in -1_000L..1_000L) {
            out[at] = before.copy(endMicros = maxOf(before.endMicros, line.endMicros))
        } else {
            going[what] = out.size
            out += line
        }
    }
    return out
}

/** [lines], sorted by start, with each open one ended at the start of the next. */
internal fun closedLines(lines: List<SubtitleCue.Text>): List<SubtitleCue.Text> {
    val closed = ArrayList<SubtitleCue>(lines)
    closeOpenCues(closed)
    return closed.map { it as SubtitleCue.Text }
}

/**
 * This line, which counts from [originUs] on the item's timeline, in the item's time, or null when it
 * is over before the item starts or starts at or after [untilUs] of its own time.
 */
internal fun SubtitleCue.Text.onItemTime(originUs: Long, untilUs: Long = NO_CLIP_END): SubtitleCue.Text? {
    val open = endMicros == SubtitleCue.OPEN_END
    if (startMicros >= untilUs || !open && endMicros <= originUs) return null
    if (originUs == 0L) return this
    return copy(
        startMicros = (startMicros - originUs).coerceAtLeast(0L),
        endMicros = if (open) endMicros else endMicros - originUs,
        spans = spans.whenCueStartsLater((originUs - startMicros).coerceAtLeast(0L)),
    )
}

/** The line where the timing that the app gave its file puts it (#1762). */
internal fun SubtitleCue.Text.timedBy(timing: io.github.yuroyami.kiteplayer.SubtitleTiming): SubtitleCue.Text = if (timing.isNone) this else copy(
    startMicros = timing.shownAtMicros(startMicros),
    endMicros = if (endMicros == SubtitleCue.OPEN_END) endMicros else timing.shownAtMicros(endMicros),
    spans = spans.mapWordOffsets { timing.shownAtMicros(startMicros + it) - timing.shownAtMicros(startMicros) },
)

/** The lines of an item's main file that [timeline] plays, each at its place on it (#501). */
internal fun linesOnTimeline(lines: List<SubtitleCue.Text>, timeline: EditionTimeline): List<SubtitleCue.Text> =
    timeline.runs.filter { it.segmentUid == null }.flatMap { run ->
        lines.mapNotNull { line ->
            line.takeIf { it.endMicros > run.startUs }?.onItemTime(run.originUs, untilUs = run.endUs)
                ?.let { if (it.startMicros < run.atUs) it.copy(startMicros = run.atUs, spans = it.spans.whenCueStartsLater(run.atUs - it.startMicros)) else it }
        }
    }.sortedBy { it.startMicros }
