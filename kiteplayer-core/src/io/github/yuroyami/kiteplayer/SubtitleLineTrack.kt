package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.closeOpenCues
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * A subtitle track whose lines come from the app, such as those of a speech recogniser, a translator or
 * live captions (#1637). [KitePlayer.addSubtitleTrack] makes one.
 *
 * ```kotlin
 * val captions = player.addSubtitleTrack("Live captions", language = "en")
 * val line = captions.add(SubtitleCue.Text("Hello", start = 12.seconds, end = 14.seconds))
 * captions.change(line, SubtitleCue.Text("Hello there", start = 12.seconds, end = 14.seconds))
 * ```
 *
 * Every call can come from any thread, returns at once, and can come before, during or after the time of
 * the line: a line that is on the screen changes there. The lines stay, so one whose time has passed
 * shows after a seek back.
 *
 * The times of a line are times of the item, as [KitePlayer.position] gives them. A line whose end is
 * [SubtitleCue.OPEN_END] shows until the next line starts, which suits a sentence that is still being
 * spoken. Two lines at one time stack, as two speakers in a film do.
 *
 * The track belongs to its item. It is there again, with its lines, when the queue comes back to the item
 * in the same player, and a [PlayerMemento] leaves it out, because it has no file to read again.
 */
public class SubtitleLineTrack internal constructor() {
    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<Int, SubtitleCue.Text>()
    private var nextLine = 1
    private var sorted: List<SubtitleCue.Text>? = emptyList()

    /** The address the item lists the track under. No two tracks share one. */
    internal val uri: String = "$SCHEME${made.incrementAndGet()}"

    /** Goes up with each change of the lines. */
    internal val revision = atomic(0)

    /** The id now, and whom to tell of a change. The player that holds the item sets both. */
    internal val place = atomic(Place(-1) {})

    internal class Place(val id: Int, val changed: () -> Unit)

    /**
     * The track in [Tracks.subtitles] and in every call that takes one. An item that opens again can number
     * it anew. Where two players hold the item, this is the track in the player that opened it last.
     */
    public val id: TrackId get() = TrackId(place.value.id)

    /** The lines, sorted by start. */
    public val lines: List<SubtitleCue.Text>
        get() = synchronized(lock) { sorted ?: entries.values.sortedBy { it.startMicros }.also { sorted = it } }

    /**
     * Adds [line], and answers the number that [change] and [remove] name it by.
     *
     * @throws IllegalArgumentException when the line does not end after it starts, or starts before zero.
     */
    @Throws(IllegalArgumentException::class)
    public fun add(line: SubtitleCue.Text): Int = addAll(listOf(line)).single()

    /** Adds [lines] in one step, and answers their numbers in the same order. Refuses what [add] refuses, and then adds none. */
    @Throws(IllegalArgumentException::class)
    public fun addAll(lines: List<SubtitleCue.Text>): List<Int> {
        lines.forEach(::check)
        return edit { lines.map { line -> nextLine++.also { entries[it] = line } } }
    }

    /**
     * Puts [to] in the place of the line numbered [line], text, times and all. False when that line was
     * removed or never was.
     *
     * @throws IllegalArgumentException for a line that [add] refuses.
     */
    @Throws(IllegalArgumentException::class)
    public fun change(line: Int, to: SubtitleCue.Text): Boolean {
        check(to)
        return edit { (line in entries).also { if (it) entries[line] = to } }
    }

    /** Takes the line numbered [line] out. False when it was not there. */
    public fun remove(line: Int): Boolean = edit { entries.remove(line) != null }

    /** Takes every line out. */
    public fun clear() {
        edit { entries.clear() }
    }

    override fun toString(): String = "SubtitleLineTrack(id=$id, lines=${synchronized(lock) { entries.size }})"

    /** The lines as the engine times them, each open one ended at the start of the next. */
    internal fun cues(): List<SubtitleCue> = ArrayList<SubtitleCue>(lines).also { closeOpenCues(it) }

    private fun <T> edit(change: () -> T): T {
        val result = synchronized(lock) {
            change().also { sorted = null }
        }
        revision.incrementAndGet()
        place.value.changed()
        return result
    }

    private fun check(line: SubtitleCue.Text) {
        require(line.startMicros >= 0) { "a subtitle line starts at or after zero, not at ${line.startMicros} microseconds" }
        require(line.endMicros > line.startMicros) { "a subtitle line ends after it starts, and this one runs from ${line.startMicros} to ${line.endMicros} microseconds" }
    }

    internal companion object {
        private const val SCHEME = "app-subtitle-lines:"
        private val made = atomic(0)
    }
}
