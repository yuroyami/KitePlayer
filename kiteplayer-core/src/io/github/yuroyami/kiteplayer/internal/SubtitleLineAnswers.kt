package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SubtitleLineFilter
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.subtitle.CueIndex
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job

/**
 * What an app's [filter] made of the lines of one item (#1638), kept while the player keeps the item. The
 * actor asks and reads; an answer arrives from any thread.
 */
internal class SubtitleLineAnswers(val filter: SubtitleLineFilter) {
    private val questions = HashMap<TrackId, LinkedHashMap<SubtitleCue.Text, Question>>()

    /** Goes up with each answer. */
    val revision = atomic(0)

    /** The calls that run now. */
    val running = atomic(0)
    private val jobs = HashSet<Job>()

    /** One line of a track, in the item's time, and what the app made of it. */
    class Question(val line: SubtitleCue.Text) {
        var asked = false
        val answer = atomic<List<SubtitleCue.Text>?>(null)
    }

    fun of(track: TrackId, line: SubtitleCue.Text): Question {
        val known = questions.getOrPut(track) { LinkedHashMap() }
        // The oldest lines of a channel that plays for days.
        if (known.size > SubtitleLineBooks.MOST_LINES) {
            val oldest = known.entries.iterator()
            repeat(SubtitleLineBooks.MOST_LINES / 10) {
                val _ = oldest.next()
                oldest.remove()
            }
        }
        // An open line gets its end from the next one, and is the same line then.
        return known.getOrPut(line.copy(endMicros = SubtitleCue.OPEN_END)) { Question(line) }
    }

    fun started(job: Job) {
        jobs.removeAll { it.isCompleted }
        jobs += job
    }

    /** Another filter took its place, so nobody waits for these answers. */
    fun cancel() {
        jobs.forEach { it.cancel() }
    }

    companion object {
        /** How many calls run at once. */
        const val MOST_AT_ONCE = 4

        /** The most lines that one line becomes. */
        const val MOST_LINES = AssEvent.MOST_LINES
    }
}

/**
 * The lines of one lane around the position, as an app's filter made them (#1638). Only the actor uses it.
 * It reads a part of the lane's table at a time, because a typeset track can hold 70,000 lines.
 */
internal class FilteredLines {
    /** A cue of the lane, with its question when it is text. */
    class Near(val cue: SubtitleCue, val question: SubtitleLineAnswers.Question?) {
        /** What to show for the cue, or null while no answer is there. */
        fun answered(originUs: Long): List<SubtitleCue.Text>? {
            val asked = question ?: return null
            val answer = asked.answer.value ?: return null
            // A time that the app left alone stays the cue's own: its end can have come later, from the next line.
            return answer.map { line ->
                line.copy(
                    startMicros = if (line.startMicros == asked.line.startMicros) cue.startMicros else line.startMicros + originUs,
                    endMicros = when (line.endMicros) {
                        asked.line.endMicros -> cue.endMicros
                        SubtitleCue.OPEN_END -> SubtitleCue.OPEN_END
                        else -> line.endMicros + originUs
                    },
                )
            }
        }
    }

    private var madeOf: List<Any?>? = null
    private var madeAtUs = 0L
    private var answersSeen = -1

    var near: List<Near> = emptyList()
        private set
    var originUs = 0L
        private set

    /** The part of the track that [near] covers. */
    var fromUs = 0L
        private set
    var untilUs = 0L
        private set
    val index = CueIndex()

    /** Goes up each time what shows can be another. */
    var generation = 0
        private set

    /**
     * Follows [cues], the table of [track], to [positionUs]. [aheadUs] is how early the app is asked. True
     * when an answer arrived since the last call.
     */
    fun follow(
        cues: List<SubtitleCue>,
        merges: Long,
        track: TrackId,
        answers: SubtitleLineAnswers,
        positionUs: Long,
        aheadUs: Long,
        originUs: Long,
    ): Boolean {
        // The table grows, shrinks and is replaced, and each of the three shows in one of these.
        val source = listOf(track, answers, originUs, cues.size, merges, IdentityOf(cues), IdentityOf(cues.lastOrNull()))
        val moved = source != madeOf || positionUs < madeAtUs - AGAIN_BEHIND_US || positionUs > madeAtUs + aheadUs
        val seen = answers.revision.value
        val answered = seen != answersSeen
        if (moved) {
            madeOf = source
            madeAtUs = positionUs
            this.originUs = originUs
            fromUs = positionUs - BEHIND_US
            untilUs = positionUs + 2 * aheadUs
            near = cues.filter { it.endMicros > fromUs && it.startMicros <= untilUs }.map { cue ->
                Near(cue, (cue as? SubtitleCue.Text)?.let { answers.of(track, it.copy(startMicros = (it.startMicros - originUs).coerceAtLeast(0), endMicros = if (it.endMicros == SubtitleCue.OPEN_END) it.endMicros else it.endMicros - originUs)) })
            }
        }
        if (moved || answered) {
            answersSeen = seen
            generation++
            index.syncTo(emptyList())
            index.syncTo(near.flatMap { it.answered(originUs) ?: listOf(it.cue) }.sortedBy { it.startMicros })
        }
        return answered
    }

    /** The lines to ask about, the nearest first: those that show, and those that start within [aheadUs]. */
    fun unasked(positionUs: Long, aheadUs: Long): Sequence<SubtitleLineAnswers.Question> =
        near.asSequence().filter { it.cue.endMicros > positionUs && it.cue.startMicros <= positionUs + aheadUs }
            .mapNotNull { it.question }.filterNot { it.asked }

    private class IdentityOf(private val value: Any?) {
        override fun equals(other: Any?): Boolean = other is IdentityOf && other.value === value
        override fun hashCode(): Int = 0
    }

    private companion object {
        /** Lines that ended this long ago are kept, because an answer can hold one longer. */
        const val BEHIND_US = 30_000_000L
        const val AGAIN_BEHIND_US = 5_000_000L
    }
}
