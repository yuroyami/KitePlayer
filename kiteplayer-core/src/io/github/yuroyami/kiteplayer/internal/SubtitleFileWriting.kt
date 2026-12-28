@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SubtitleFileFormat
import io.github.yuroyami.kiteplayer.SubtitleTiming
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.whenCueStartsLater
import kotlin.math.roundToInt

/** A track as the container holds it (#1635): each of [lines] says when, and has in its layer the place of its bytes in [payloads]. */
internal class RawLines(val lines: List<SubtitleCue.Text>, val payloads: List<ByteArray>)

/** A line that stands for the packet at [index]. */
internal fun rawLine(startUs: Long, endUs: Long, index: Int): SubtitleCue.Text =
    SubtitleCue.Text(startMicros = startUs, endMicros = endUs, spans = emptyList(), layer = index)

/** [lines] with each open one ended where the next later one starts. The parts of one picture start together. */
internal fun closedRawLines(lines: List<SubtitleCue.Text>): List<SubtitleCue.Text> {
    val out = lines.sortedBy { it.startMicros }.toMutableList()
    var next = SubtitleCue.OPEN_END
    for (at in out.indices.reversed()) {
        val line = out[at]
        if (at + 1 < out.size && out[at + 1].startMicros > line.startMicros) next = out[at + 1].startMicros
        if (line.endMicros == SubtitleCue.OPEN_END) out[at] = line.copy(endMicros = next)
    }
    return out
}

/** How the codec of a track is written when the app names no format. */
internal fun ownFormatOf(codec: String): SubtitleFileFormat? = when (codec.lowercase()) {
    in ASS_CODECS -> SubtitleFileFormat.Ass
    SUP_CODEC -> SubtitleFileFormat.Sup
    in PICTURE_SUBTITLE_CODECS -> null
    "webvtt" -> SubtitleFileFormat.WebVtt
    else -> SubtitleFileFormat.SubRip
}

/**
 * The format to write a track of [codec] in, for an app that asked for [wanted].
 *
 * @throws UnsupportedOperationException when a track of pictures would have to become text, or the other way round.
 */
internal fun formatToWrite(codec: String, wanted: SubtitleFileFormat?): SubtitleFileFormat {
    val own = ownFormatOf(codec) ?: throw UnsupportedOperationException("subtitles of $codec are pictures, and only those of a Blu-ray can be written")
    if (wanted == null || wanted == own) return own
    if (own == SubtitleFileFormat.Sup) throw UnsupportedOperationException("these subtitles are pictures and can only be written as Sup, not as $wanted")
    if (wanted == SubtitleFileFormat.Sup) throw UnsupportedOperationException("these subtitles are text, which Sup cannot hold")
    return wanted
}

/** [lines] where [timing] shows them, with those left out that would be over before the film starts. Their times count from [fileStartUs] of the file. */
internal fun timedForFile(lines: List<SubtitleCue.Text>, timing: SubtitleTiming, fileStartUs: Long): List<SubtitleCue.Text> = lines.mapNotNull { line ->
    val moved = if (timing.isNone) line else line.moved(fileStartUs).timedBy(timing).moved(-fileStartUs)
    val end = if (moved.endMicros == SubtitleCue.OPEN_END) moved.startMicros.coerceAtLeast(0) + LAST_LINE_US else moved.endMicros
    when {
        // A picture that takes the one before away has no length.
        end <= 0 -> null
        moved.startMicros < 0 -> moved.copy(startMicros = 0, endMicros = end, spans = moved.spans.whenCueStartsLater(-moved.startMicros))
        else -> moved.copy(endMicros = end)
    }
}

private fun SubtitleCue.Text.moved(byUs: Long): SubtitleCue.Text =
    if (byUs == 0L) this else copy(startMicros = startMicros + byUs, endMicros = if (endMicros == SubtitleCue.OPEN_END) endMicros else endMicros + byUs)

/** [lines] as a text file. */
internal fun writeSubtitleText(lines: List<SubtitleCue.Text>, format: SubtitleFileFormat): String {
    val shown = lines.filter { line -> line.plainText.isNotBlank() }
    return when (format) {
        SubtitleFileFormat.SubRip -> subRipOf(shown)
        SubtitleFileFormat.WebVtt -> webVttOf(shown)
        SubtitleFileFormat.Ass -> assOf(shown)
        SubtitleFileFormat.Sup -> error("a text has no pictures")
    }
}

private fun subRipOf(lines: List<SubtitleCue.Text>): String = buildString {
    lines.forEachIndexed { index, line ->
        append(index + 1).append('\n')
        append(clock(line.startMicros, ',')).append(" --> ").append(clock(line.endMicros, ',')).append('\n')
        val alignment = line.layout.alignment
        if (alignment != CueAlignment.BottomCenter) append("{\\an").append(alignment.ordinal + 1).append('}')
        val body = StringBuilder()
        for (span in line.spans) {
            val color = span.style.primaryColor.takeIf { it != WHITE }?.let { hex(it) }
            // A bare sign would read as the start of a tag.
            body.append(tagged(span.style, span.text.replace(LIKE_A_TAG, "&lt;"), color?.let { "<font color=\"#$it\">" }, "</font>", strike = true))
        }
        append(withoutEmptyRows(body.toString())).append("\n\n")
    }
}

private fun webVttOf(lines: List<SubtitleCue.Text>): String = buildString {
    append("WEBVTT\n\n")
    val colors = lines.flatMap { line -> line.spans.map { it.style.primaryColor } }.filter { it != WHITE }.map { hex(it) }.distinct()
    if (colors.isNotEmpty()) {
        append("STYLE\n")
        for (color in colors) append("::cue(.c").append(color).append(") { color: #").append(color).append(" }\n")
        append('\n')
    }
    for (line in lines) {
        append(clock(line.startMicros, '.')).append(" --> ").append(clock(line.endMicros, '.')).append(webVttPlace(line)).append('\n')
        val body = StringBuilder()
        line.voice?.takeIf { it.isNotBlank() }?.let { body.append("<v ").append(escaped(it).replace('\n', ' ')).append('>') }
        for (span in line.spans) {
            val word = span.wordOffsetMicros
            if (word != null && word > 0 && line.startMicros + word < line.endMicros) body.append('<').append(clock(line.startMicros + word, '.')).append('>')
            val color = span.style.primaryColor.takeIf { it != WHITE }?.let { "<c.c${hex(it)}>" }
            body.append(tagged(span.style, escaped(span.text), color, "</c>", strike = false))
        }
        append(withoutEmptyRows(body.toString())).append("\n\n")
    }
}

/** The settings after the times of a WebVTT cue. */
private fun webVttPlace(line: SubtitleCue.Text): String = buildString {
    val layout = line.layout
    val row = layout.alignment.ordinal / COLUMNS
    val y = layout.positionY
    when {
        layout.lineNumber != null -> append(" line:").append(layout.lineNumber)
        y != null -> append(" line:").append(percent(y)).append(if (row == 0) ",end" else if (row == 1) ",center" else "")
        row == 1 -> append(" line:50%,center")
        row == 2 -> append(" line:0")
    }
    layout.positionX?.let { append(" position:").append(percent(it)) }
    when (layout.alignment.ordinal % COLUMNS) {
        0 -> append(" align:left")
        2 -> append(" align:right")
    }
}

private fun assOf(lines: List<SubtitleCue.Text>): String = buildString {
    append(ASS_HEADER)
    for (line in lines) {
        val text = StringBuilder()
        val layout = line.layout
        val alignment = layout.alignment
        if (alignment != CueAlignment.BottomCenter) text.append("{\\an").append(alignment.ordinal + 1).append('}')
        val x = layout.positionX
        val y = layout.positionY
        if (y != null) {
            val across = x ?: when (alignment.ordinal % COLUMNS) { 0 -> layout.marginLeft; 2 -> 1f - layout.marginRight; else -> 0.5f }
            text.append("{\\pos(").append((across * ASS_WIDTH).roundToInt()).append(',').append((y * ASS_HEIGHT).roundToInt()).append(")}")
        }
        var before = CueStyle()
        for (span in line.spans) {
            text.append(assChange(before, span.style)).append(span.text.replace("{", "\\{").replace("\n", "\\N"))
            before = span.style
        }
        // A comma would end the field of the name.
        val name = line.voice.orEmpty().replace(',', ' ').replace('\n', ' ')
        append(assDialogue(line.layer.toString(), line, "Default,$name,0,0,0,,$text"))
    }
}

/** The tags that turn the look [from] into [to]. */
private fun assChange(from: CueStyle, to: CueStyle): String {
    val tags = StringBuilder()
    if (from.bold != to.bold) tags.append(if (to.bold) "\\b1" else "\\b0")
    if (from.italic != to.italic) tags.append(if (to.italic) "\\i1" else "\\i0")
    if (from.underline != to.underline) tags.append(if (to.underline) "\\u1" else "\\u0")
    if (from.strikeThrough != to.strikeThrough) tags.append(if (to.strikeThrough) "\\s1" else "\\s0")
    if (from.primaryColor != to.primaryColor) {
        val rgb = hex(to.primaryColor)
        tags.append("\\c&H").append(rgb.substring(4)).append(rgb.substring(2, 4)).append(rgb.substring(0, 2)).append('&')
    }
    return if (tags.isEmpty()) "" else "{$tags}"
}

/** The script that [header], the private data of an ASS track, and its events [raw] came from. */
internal fun writeAssScript(header: String, raw: RawLines): String = buildString {
    // The header can name the fields in an order of its own, and the events are written in the usual one.
    val top = assScriptOf(header.replace("\r\n", "\n").trimEnd('\u0000', '\n', ' ')).header.trimEnd('\n')
    append(top).append('\n')
    if (!top.lines().any { it.trim().equals("[Events]", ignoreCase = true) }) append("\n[Events]\n")
    if (top.lines().none { it.startsWith("Format: Layer, Start, End") }) append(ASS_EVENT_FORMAT)
    // Each event has its number in the script first. It comes back in that order, which decides what is drawn on top.
    val events = raw.lines.map { line -> line to raw.payloads[line.layer].decodeToString().trimEnd('\u0000', '\r', '\n').split(',', limit = 3) }
        .filter { it.second.size == 3 }
    val numbers = events.map { it.second[0].trim().toIntOrNull() }
    val inOrder = if (null in numbers || numbers.toSet().size != numbers.size) events else events.sortedBy { it.second[0].trim().toInt() }
    for ((line, fields) in inOrder) append(assDialogue(fields[1], line, fields[2].replace("\r\n", "\\N").replace("\n", "\\N")))
}

private fun assDialogue(layer: String, line: SubtitleCue.Text, rest: String): String =
    "Dialogue: $layer,${assClock(line.startMicros)},${assClock(line.endMicros)},$rest\n"

/** The packets [raw] of a Blu-ray track as a `.sup` file: each segment behind its own times. */
internal fun writeSup(raw: RawLines): ByteArray {
    val parts = ArrayList<ByteArray>()
    for (line in raw.lines) {
        val packet = raw.payloads[line.layer]
        // In units of a 90 kHz clock, of which the file holds 32 bits.
        val time = (line.startMicros * 9 / 100).toInt()
        var at = 0
        while (at + SEGMENT_HEAD <= packet.size) {
            val size = ((packet[at + 1].toInt() and 0xFF) shl 8) or (packet[at + 2].toInt() and 0xFF)
            val end = at + SEGMENT_HEAD + size
            if (end > packet.size) break
            val part = ByteArray(SUP_HEAD + end - at)
            part[0] = 'P'.code.toByte()
            part[1] = 'G'.code.toByte()
            for (byte in 0 until 4) part[2 + byte] = (time ushr (24 - 8 * byte)).toByte()
            packet.copyInto(part, SUP_HEAD, at, end)
            parts += part
            at = end
        }
    }
    val out = ByteArray(parts.sumOf { it.size })
    var at = 0
    for (part in parts) {
        part.copyInto(out, at)
        at += part.size
    }
    return out
}

/** [text] in the tags that SubRip and WebVTT share. */
private fun tagged(style: CueStyle, text: String, color: String?, colorEnd: String, strike: Boolean): String {
    if (text.isBlank()) return text
    var out = text
    if (strike && style.strikeThrough) out = "<s>$out</s>"
    if (style.underline) out = "<u>$out</u>"
    if (style.italic) out = "<i>$out</i>"
    if (style.bold) out = "<b>$out</b>"
    return if (color == null) out else "$color$out$colorEnd"
}

private fun escaped(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** An empty row would end the line of a file. */
private fun withoutEmptyRows(body: String): String = body.lines().filter { it.isNotBlank() }.joinToString("\n")

private fun hex(color: Int): String = (color and 0xFFFFFF).toString(16).padStart(6, '0')

private fun percent(part: Float): String {
    val hundredths = (part * 10_000).roundToInt()
    return if (hundredths % 100 == 0) "${hundredths / 100}%" else "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}%"
}

/** `01:02:03.456`. */
private fun clock(us: Long, point: Char): String {
    val millis = (us + 500) / 1000
    fun two(value: Long) = value.toString().padStart(2, '0')
    return "${two(millis / 3_600_000)}:${two(millis / 60_000 % 60)}:${two(millis / 1000 % 60)}$point${(millis % 1000).toString().padStart(3, '0')}"
}

/** `1:02:03.45`. */
private fun assClock(us: Long): String {
    val hundredths = (us + 5_000) / 10_000
    fun two(value: Long) = value.toString().padStart(2, '0')
    return "${hundredths / 360_000}:${two(hundredths / 6_000 % 60)}:${two(hundredths / 100 % 60)}.${two(hundredths % 100)}"
}

private const val SUP_CODEC = "hdmv_pgs_subtitle"
private const val WHITE = 0xFFFFFFFF.toInt()
private const val COLUMNS = 3

/** The kind and the size of a segment in a packet, and the two letters and two times before it in a file. */
private const val SEGMENT_HEAD = 3
private const val SUP_HEAD = 10

/** How long a last line with no end shows, as the readers of these files take it. */
private const val LAST_LINE_US = 3_000_000L
private val LIKE_A_TAG = Regex("<(?=[A-Za-z/])")

/** The size and the style that FFmpeg gives a text of another format, with which such a file looks alike everywhere. */
private const val ASS_WIDTH = 384
private const val ASS_HEIGHT = 288
private const val ASS_EVENT_FORMAT = "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
private const val ASS_HEADER = "[Script Info]\nScriptType: v4.00+\nPlayResX: $ASS_WIDTH\nPlayResY: $ASS_HEIGHT\nScaledBorderAndShadow: yes\n\n" +
    "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, " +
    "StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
    "Style: Default,Arial,16,&Hffffff,&Hffffff,&H0,&H0,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1\n\n[Events]\n" + ASS_EVENT_FORMAT
