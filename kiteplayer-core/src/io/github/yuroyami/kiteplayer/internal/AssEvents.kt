package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue

/**
 * One event of an ASS track in the form a container keeps it, `ReadOrder,Layer,Style,Name,MarginL,MarginR,
 * MarginV,Effect,Text`, with its times in milliseconds of the file. The player holds the events itself
 * while an app's filter can change the lines (#1638), because a typesetter can only be given an event, and
 * never have one taken back.
 */
internal class AssEvent(val payload: ByteArray, val startMillis: Long, val durationMillis: Long) {
    val endMillis: Long get() = startMillis + durationMillis

    private val hash by lazy(LazyThreadSafetyMode.NONE) { payload.contentHashCode() * 31 + startMillis.hashCode() }

    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        other is AssEvent && startMillis == other.startMillis && durationMillis == other.durationMillis && payload.contentEquals(other.payload)

    private val fields: List<String> by lazy(LazyThreadSafetyMode.NONE) { payload.decodeToString().split(',', limit = FIELDS) }

    /** Its number in the script, by which a typesetter knows an event that it has and orders those of one time. */
    private val readOrder: Long? get() = fields[0].trim().toLongOrNull()?.takeIf { it in 0..MOST_NUMBERED }
    private val text: String get() = fields.getOrElse(FIELDS - 1) { "" }

    /** The words without tags and white space, to find the cue that was read from the same event. */
    val words: String by lazy(LazyThreadSafetyMode.NONE) { assPieces(text).filterIsInstance<AssPiece.Words>().joinToString("") { it.plain }.withoutSpace() }

    /**
     * This event with the words of [line], which the app made of [cue], the cue of this event. Its tags stay,
     * so the line keeps its place, its look and its movement. A part that the app styled another way gets tags
     * for the difference. [index] is its place among the lines made of this event.
     */
    fun with(line: SubtitleCue.Text, cue: SubtitleCue.Text, index: Int): AssEvent {
        val changed = numbered(index, retold(line, cue))
        // Times that the app left alone stay the event's own, to the millisecond.
        val start = if (line.startMicros == cue.startMicros) startMillis else line.startMicros / 1000
        val end = if (line.endMicros == cue.endMicros) endMillis else line.endMicros / 1000
        return AssEvent(changed, start, (end - start).coerceAtLeast(1))
    }

    /** This event as it is, numbered as the changed ones are, so all keep their order. */
    fun unchanged(): AssEvent = AssEvent(numbered(0, text), startMillis, durationMillis)

    private fun numbered(index: Int, words: String): ByteArray {
        val order = readOrder
        if (fields.size < FIELDS || order == null) return payload
        return (listOf((order * MOST_LINES + index).toString()) + fields.subList(1, FIELDS - 1) + words).joinToString(",").encodeToByteArray()
    }

    private fun retold(line: SubtitleCue.Text, cue: SubtitleCue.Text): String {
        if (line.spans == cue.spans) return text
        val pieces = assPieces(text)
        val words = pieces.filterIsInstance<AssPiece.Words>()
        val sameParts = line.spans.size == cue.spans.size &&
            words.joinToString("") { it.plain }.withoutSpace() == cue.plainText.withoutSpace()
        return if (sameParts) partByPart(pieces, line, cue) else anew(pieces, line, cue)
    }

    /** Each part of the line keeps the tags around it, and the words of a changed part stand where its first ones did. */
    private fun partByPart(pieces: List<AssPiece>, line: SubtitleCue.Text, cue: SubtitleCue.Text): String {
        // Where each part ends, counted in letters that are no space, because a row break can be read as one.
        var letters = 0
        val ends = cue.spans.map { span -> letters.also { letters += span.text.withoutSpace().length } + span.text.withoutSpace().length }
        var at = 0
        var part = -1
        return buildString {
            fun closePart() {
                if (part >= 0) append(styleTags(line.spans[part].style, cue.spans[part].style))
            }
            for (piece in pieces) {
                if (piece !is AssPiece.Words) {
                    append(piece.raw)
                    continue
                }
                val size = piece.plain.withoutSpace().length
                // White space alone goes with the part it is in or follows.
                val now = if (size == 0) part.coerceAtLeast(0) else ends.indexOfFirst { at < it }.let { if (it < 0) ends.lastIndex else it }
                at += size
                val same = line.spans[now].text == cue.spans[now].text
                if (now != part) {
                    closePart()
                    part = now
                    append(styleTags(cue.spans[now].style, line.spans[now].style))
                    if (!same) append(assWords(line.spans[now].text))
                }
                if (same) append(piece.raw)
            }
            closePart()
        }
    }

    /** A line of other parts: the tags before its first word, those that place the whole line, and its own styles. */
    private fun anew(pieces: List<AssPiece>, line: SubtitleCue.Text, cue: SubtitleCue.Text): String = buildString {
        val firstWord = pieces.indexOfFirst { it is AssPiece.Words }.let { if (it < 0) pieces.size else it }
        pieces.take(firstWord).forEach { append(it.raw) }
        val placing = pieces.drop(firstWord).filterIsInstance<AssPiece.Tags>().flatMap { tags -> PLACING.findAll(tags.raw).map { it.value } }
        if (placing.isNotEmpty()) append(placing.joinToString("", "{", "}"))
        var style = cue.spans.firstOrNull()?.style ?: CueStyle()
        for (span in line.spans) {
            append(styleTags(style, span.style))
            append(assWords(span.text))
            style = span.style
        }
    }

    companion object {
        /** The most lines that one event becomes. Its number leaves room for them. */
        const val MOST_LINES = 16

        /** The largest number taken: a typesetter keeps a bit for each number up to the largest. */
        private const val MOST_NUMBERED = 10_000_000L
        private const val FIELDS = 9

        /** The tags that hold for a whole line, wherever in it they stand. */
        private val PLACING = Regex("""\\(?:pos|move|org|i?clip|fade?)\([^)]*\)|\\an?\d+""")
    }
}

/** Whether this line was read from [event]. */
internal fun SubtitleCue.Text.isSaidBy(event: AssEvent): Boolean = plainText.withoutSpace() == event.words

private fun String.withoutSpace(): String = filterNot { it.isWhitespace() || it == '\u00A0' }

/** A piece of an event's text: a block of tags in braces, words, or the path of a drawing. */
private sealed class AssPiece(val raw: String) {
    class Tags(raw: String) : AssPiece(raw)
    class Words(raw: String) : AssPiece(raw) {
        val plain: String get() = raw.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", "\u00A0")
    }
    class Drawing(raw: String) : AssPiece(raw)
}

private val DRAWING = Regex("""\\p(\d+)""")

private fun assPieces(text: String): List<AssPiece> = buildList {
    var at = 0
    var drawing = false
    while (at < text.length) {
        val close = if (text[at] == '{') text.indexOf('}', at + 1) else -1
        if (close >= 0) {
            val raw = text.substring(at, close + 1)
            add(AssPiece.Tags(raw))
            DRAWING.findAll(raw).lastOrNull()?.let { drawing = it.groupValues[1].toIntOrNull() != 0 }
            at = close + 1
            continue
        }
        // A brace that nothing closes is a letter.
        var end = text.indexOf('{', at + 1).let { if (it < 0) text.length else it }
        if (end < text.length && text.indexOf('}', end) < 0) end = text.length
        val raw = text.substring(at, end)
        add(if (drawing) AssPiece.Drawing(raw) else AssPiece.Words(raw))
        at = end
    }
}

/** [words] as an event writes them: a row break as `\N`, and nothing in them read as a tag. */
private fun assWords(words: String): String = buildString {
    for (letter in words) when (letter) {
        '\n' -> append("\\N")
        '\r' -> Unit
        '{', '}' -> append('\\').append(letter)
        // An invisible joiner keeps a backslash from making a tag of the letter after it.
        '\\' -> append("\\\u2060")
        '\u00A0' -> append("\\h")
        else -> append(letter)
    }
}

/** The tags that turn text of the look [from] into the look [to], in braces, or nothing when they are alike. */
private fun styleTags(from: CueStyle, to: CueStyle): String {
    if (from == to) return ""
    val tags = buildString {
        fun on(tag: String, before: Boolean, now: Boolean) {
            if (before != now) append(tag).append(if (now) '1' else '0')
        }
        fun color(tag: Char, before: Int, now: Int) {
            if (before == now) return
            // Blue comes first, and the alpha says how much shows through.
            val bgr = (now and 0xFF shl 16) or (now and 0xFF00) or (now shr 16 and 0xFF)
            append("\\${tag}c&H${bgr.toString(16).uppercase().padStart(6, '0')}&")
            append("\\${tag}a&H${(255 - (now ushr 24)).toString(16).uppercase().padStart(2, '0')}&")
        }
        on("\\b", from.bold, to.bold)
        on("\\i", from.italic, to.italic)
        on("\\u", from.underline, to.underline)
        on("\\s", from.strikeThrough, to.strikeThrough)
        color('1', from.primaryColor, to.primaryColor)
        color('3', from.outlineColor, to.outlineColor)
        color('4', from.shadowColor, to.shadowColor)
        if (from.fontFamily != to.fontFamily) append("\\fn").append(to.fontFamily.orEmpty())
        if (from.fontSizePx != to.fontSizePx) append("\\fs").append(to.fontSizePx?.toString().orEmpty())
        if (from.outlineWidthPx != to.outlineWidthPx) append("\\bord").append(to.outlineWidthPx)
        if (from.shadowOffsetPx != to.shadowOffsetPx) append("\\shad").append(to.shadowOffsetPx)
    }
    return if (tags.isEmpty()) "" else "{$tags}"
}

/** A whole ASS or SSA script as a container would hold it: the header, and the events in their order. */
internal class AssScript(val header: String, val events: List<AssEvent>)

internal fun assScriptOf(script: String): AssScript {
    val header = StringBuilder()
    val events = ArrayList<AssEvent>()
    var inEvents = false
    var format = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
    for (line in script.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("[")) inEvents = trimmed.equals("[Events]", ignoreCase = true)
        if (inEvents && trimmed.startsWith("Dialogue:", ignoreCase = true)) {
            // The text is the last field, and holds commas of its own.
            val values = trimmed.substringAfter(':').trimStart().split(',', limit = format.size)
            val fields = format.zip(values).toMap()
            val start = assMillis(fields["start"]) ?: continue
            val end = assMillis(fields["end"]) ?: continue
            if (values.size < format.size || end <= start) continue
            val payload = listOf("layer", "style", "name", "marginl", "marginr", "marginv", "effect", "text").joinToString(",", "${events.size},") { name ->
                // SSA has a mark in the place of the layer.
                fields[name]?.let { if (name == "text") it else it.trim() } ?: if (name == "layer" || name.startsWith("margin")) "0" else ""
            }
            events += AssEvent(payload.encodeToByteArray(), start, end - start)
            continue
        }
        if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
            format = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
            // The events go on in the container's order of fields, whatever the script's is.
            header.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            continue
        }
        header.append(line).append('\n')
    }
    return AssScript(header.toString(), events)
}

/** `1:02:03.45` in milliseconds, or null. */
private fun assMillis(time: String?): Long? {
    val parts = time?.trim()?.split(':') ?: return null
    if (parts.size != 3) return null
    val hours = parts[0].trim().toLongOrNull() ?: return null
    val minutes = parts[1].toLongOrNull() ?: return null
    val seconds = parts[2].substringBefore('.').toLongOrNull() ?: return null
    val fraction = parts[2].substringAfter('.', "").take(3).padEnd(3, '0').toLongOrNull() ?: return null
    return ((hours * 60 + minutes) * 60 + seconds) * 1000 + fraction
}

/**
 * The events of the ASS track that shows, sorted by start (#1638). A container's are what was read of late,
 * so a filter that an app sets while the film plays has them; a script's are all.
 */
internal class AssEventTable(val key: String) {
    private val events = ArrayList<AssEvent>()

    /** Goes up with each change. */
    var revision = 0
        private set

    /** Adds [event], unless it is here: a seek back reads the events again. */
    fun add(event: AssEvent) {
        var at = events.size
        while (at > 0 && events[at - 1].startMillis > event.startMillis) at--
        var same = at - 1
        while (same >= 0 && events[same].startMillis == event.startMillis) if (events[same--] == event) return
        events.add(at, event)
        revision++
    }

    fun addAll(sorted: List<AssEvent>, shiftMillis: Long) {
        events += if (shiftMillis == 0L) sorted else sorted.map { AssEvent(it.payload, it.startMillis + shiftMillis, it.durationMillis) }
        events.sortBy { it.startMillis }
        revision++
    }

    /** Drops what is over before [millis], as the table of cues does. */
    fun prune(millis: Long) {
        if (events.isNotEmpty() && events[0].endMillis < millis) events.removeAll { it.endMillis < millis }
    }

    fun between(fromMillis: Long, untilMillis: Long): List<AssEvent> =
        events.filter { it.endMillis > fromMillis && it.startMillis <= untilMillis }

    fun all(): List<AssEvent> = events
}

/** Which events a typesetter has now, and which it is to get, while an app's filter can change them (#1638). */
internal class HeldEvents {
    private val given = HashSet<AssEvent>()
    private var waiting = ArrayDeque<AssEvent>()
    private var lastMillis = Long.MIN_VALUE

    /** What [plan] was made of. */
    var madeOf: Pair<Int, Int>? = null

    /** The lines that the app gave another place, which the typesetter does not draw. */
    var elsewhere: List<SubtitleCue.Text> = emptyList()

    /** The typesetter has nothing any more. */
    fun forget() {
        given.clear()
        madeOf = null
    }

    /** Takes [events] as what is to show around [nowMillis], and answers whether the typesetter must forget what it has first. */
    fun plan(events: List<AssEvent>, nowMillis: Long): Boolean {
        val wanted = events.toHashSet()
        val stale = given.any { it.endMillis > nowMillis && it !in wanted }
        if (stale) given.clear()
        waiting = ArrayDeque(events.filter { it !in given }.sortedBy { it.startMillis })
        return stale
    }

    /** True when the time went back, past events that the typesetter can have dropped. */
    fun wentBack(nowMillis: Long): Boolean = (nowMillis < lastMillis).also { lastMillis = nowMillis }

    /** The events that start by [untilMillis] and were not given yet. */
    fun due(untilMillis: Long): List<AssEvent> = buildList {
        while (waiting.isNotEmpty() && waiting.first().startMillis <= untilMillis) add(waiting.removeFirst().also { given += it })
    }
}
