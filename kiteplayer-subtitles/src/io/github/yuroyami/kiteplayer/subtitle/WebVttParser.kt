@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/**
 * Reads WebVTT (`.vtt`) subtitles, the caption format the web standardised out of SubRip.
 *
 * The same philosophy as [SubRipParser]: accept what real files contain. The differences that
 * matter here, and only these, are handled:
 *
 * - The `WEBVTT` signature line, optionally after a byte order mark, optionally with a trailing
 *   description. A file without it is still read, because files without it exist.
 * - `NOTE` blocks are skipped whole. A `REGION` block names a box of rows, and the cues with its name in
 *   `region:` stand in it, the newest at the bottom (#1641). `STYLE` blocks are read for the `::cue` rules a
 *   cue here can carry (#498). A declaration it cannot carry is dropped alone, and a rule whose
 *   selector it cannot read is ignored whole (#1487).
 * - The millisecond separator is a full stop and hours are optional, which the shared timestamp
 *   grammar already accepts.
 * - A cue's identifier (the line before its timing line) is kept only for `::cue(#id)` rules.
 * - The cue settings `line:`, `position:`, `size:` and `align:` after the timing place the cue, a
 *   `line:` as a percentage or as a row number. `vertical:` is not drawn, and a vertical cue keeps the
 *   default place, because its other settings count along another axis.
 * - Inline `<b>`, `<i>`, `<u>`, `<c>` classes, `<v Speaker>` voices, `<lang>` and `<ruby>`: bold,
 *   italic and underline map to styles, the standard's colour classes such as `<c.yellow>` and
 *   `<c.bg_blue>` colour the text and its background, and the file's rules style classes and
 *   voices. Ruby keeps its reading after the base text in parentheses. Timestamp tags
 *   (`<00:00:01.000>`) give the words after them their time in [StyledSpan.wordOffsetMicros], and the
 *   colours of `::cue(:past)` and `::cue(:future)` show it (#1639).
 */
public object WebVttParser {

    /**
     * Parses [text] into cues, sorted by start time. Never throws on malformed input. A file with
     * more than 100,000 cues keeps the first 100,000 in file order.
     */
    public fun parse(text: String): List<SubtitleCue.Text> = parse(text, MAX_FILE_CUES)

    internal fun parse(text: String, maxCues: Int): List<SubtitleCue.Text> {
        val cues = mutableListOf<SubtitleCue.Text>()
        read(text.removePrefix("\uFEFF").split(LINE_BREAK), maxCues) { _, cue, _ -> cues += cue }

        // The same open-end resolution SubRip applies: a clamped backwards or
        // zero-length cue closes at the next cue's start, or after the shared default.
        return cues.sortedBy { it.startMicros }.closingOpenEnds(SubRipParser.OPEN_CUE_DEFAULT_MICROS)
    }

    /**
     * [text] with each cue that a `STYLE` or `REGION` block of the file changes carried whole beside its settings
     * (#1641), or null when no block changes one. FFmpeg gives a decoder the cues of a file and drops its blocks.
     */
    @KitePlayerInternalApi
    @HiddenFromObjC
    public fun carrying(text: String): String? {
        if ("REGION" !in text && "STYLE" !in text) return null
        val lines = text.split(LINE_BREAK).toMutableList()
        lines[0] = lines[0].removePrefix("\uFEFF")
        var carried = false
        read(lines.toList(), MAX_FILE_CUES) { at, cue, styled ->
            if (styled || cue.layout.region != null) {
                lines[at] = lines[at].trimEnd() + " " + CarriedCue.write(cue)
                carried = true
            }
        }
        return if (carried) lines.joinToString("\n") else null
    }

    /** Gives [onCue] each cue of [lines] with the number of its timing line, and whether a `STYLE` block stood before it. */
    private inline fun read(lines: List<String>, maxCues: Int, onCue: (at: Int, cue: SubtitleCue.Text, styled: Boolean) -> Unit) {
        val blocks = Blocks()
        // The line before a timing line names its cue.
        var identifier: String? = null
        var count = 0

        var i = 0
        while (i < lines.size && count < maxCues) {
            val line = lines[i]
            // Blocks first: NOTE/STYLE/REGION run to the next empty line, and only an empty one: a line
            // with a space belongs to its block or its cue (#1486). The keyword must
            // stand alone or be followed by whitespace: an identifier that merely
            // BEGINS with one of these words is a cue's own name, not a block.
            if (isBlockKeyword(line)) {
                i = blocks.read(lines, i)
                identifier = null
                continue
            }
            val timing = parseTiming(line)
            if (timing == null) {
                identifier = line.trim().ifEmpty { null }
                i++
                continue
            }
            val at = i++

            val body = StringBuilder()
            while (i < lines.size && lines[i].isNotEmpty() && parseTiming(lines[i]) == null) {
                if (body.isNotEmpty()) body.append('\n')
                body.append(lines[i])
                i++
            }

            val spans = bodySpans(body.toString(), blocks.sheet, identifier) { time ->
                // A time outside of its cue is no time (WebVTT, 4.2.2).
                (time - timing.start).takeIf { time >= timing.start && (timing.end == timing.start || time <= timing.end) }
            }
            identifier = null
            if (spans.isNotEmpty()) {
                count++
                val cue = SubtitleCue.Text(
                    startMicros = timing.start,
                    endMicros = timing.end,
                    spans = spans,
                    layout = layoutOf(timing.settings, spans.joinToString("") { it.text }, blocks.regions),
                    voice = vttVoice(body.toString()),
                )
                onCue(at, cue, blocks.sheet !== VttStyleSheet.EMPTY)
            }
        }
    }

    /** What the `STYLE` and `REGION` blocks of a file say so far. */
    private class Blocks {
        var sheet = VttStyleSheet.EMPTY
            private set
        val regions = HashMap<String, CueRegion>()

        /** Reads the block that starts at line [from] of [lines], and answers the line after it. */
        fun read(lines: List<String>, from: Int): Int {
            var end = from + 1
            while (end < lines.size && lines[end].isNotEmpty()) end++
            val body = lines.subList(from + 1, end)
            when {
                lines[from].startsWith("STYLE") -> sheet = sheet.plus(body.joinTo(StringBuilder(), "") { it + "\n" })
                lines[from].startsWith("REGION") -> regionOf(body).let { regions[it.id] = it }
            }
            return end
        }
    }

    /** The region that the [lines] of a `REGION` block describe, as the W3C text reads them (WebVTT, 6.2). */
    private fun regionOf(lines: List<String>): CueRegion {
        var id = ""
        var width = 1f
        var rows = 3
        var anchor = 0f to 1f
        var viewport = 0f to 1f
        var scroll = false
        for (setting in lines.flatMap { it.split(' ', '\t') }) {
            val value = setting.substringAfter(':', "").ifEmpty { continue }
            when (setting.substringBefore(':')) {
                "id" -> id = value
                "width" -> share(value)?.let { width = it }
                "lines" -> if (value.all { it in '0'..'9' }) rows = (value.toIntOrNull() ?: MAX_REGION_ROWS).coerceAtMost(MAX_REGION_ROWS)
                "regionanchor" -> point(value)?.let { anchor = it }
                "viewportanchor" -> point(value)?.let { viewport = it }
                "scroll" -> if (value == "up") scroll = true
            }
        }
        // A row is 6 percent of the picture's height, and the text in it 5.
        val height = rows * 0.06f
        return CueRegion(
            id = id,
            left = viewport.first - anchor.first * width,
            top = viewport.second - anchor.second * height,
            width = width,
            height = height,
            displayAlign = CueDisplayAlign.After,
            lines = rows,
            anchorY = anchor.second,
            scrollsUp = scroll,
        )
    }

    private fun point(value: String): Pair<Float, Float>? {
        val x = share(value.substringBefore(',')) ?: return null
        val y = share(value.substringAfter(',', "")) ?: return null
        return x to y
    }

    /** A percentage such as `40%` as a 0 to 1 fraction. */
    private fun share(value: String): Float? =
        PERCENTAGE.matchEntire(value)?.groupValues?.get(1)?.toFloatOrNull()?.let { it / 100f }?.takeIf { it in 0f..1f }

    /** One cue's body from a container track, timing already on the packet, with no stylesheet. */
    public fun parseCueBody(body: String): List<StyledSpan> = bodySpans(body, VttStyleSheet.EMPTY, null)

    /**
     * A parser for the cues of one container track whose [header] is the start of a WebVTT file,
     * up to its first cue, as Matroska keeps it in the track's private data. Its `STYLE` blocks
     * style every cue of the track, and its `REGION` blocks place those that name one. A header with
     * none, or none that reads, changes nothing.
     */
    public fun trackParser(header: String): WebVttTrackParser {
        val blocks = Blocks()
        val lines = header.split(LINE_BREAK)
        var i = 0
        while (i < lines.size) if (isBlockKeyword(lines[i])) i = blocks.read(lines, i) else i++
        return WebVttTrackParser(blocks.sheet, blocks.regions)
    }

    private class Timing(val start: Long, val end: Long, val settings: String)

    private fun parseTiming(line: String): Timing? {
        val match = findTiming(line, allowComma = false) ?: return null
        val start = timestampToMicros(match.start) ?: return null
        val end = timestampToMicros(match.end) ?: return null
        return Timing(
            start = start,
            end = if (end > start) end else start,
            settings = line.substring(match.endIndex),
        )
    }

    /**
     * Where a cue of [text] with [settings], what follows its times such as `align:start line:10%`,
     * sits on the picture. [regions] are those that the file names. A file cue and a container cue, whose settings come beside the packet,
     * share it.
     */
    internal fun layoutOf(settings: String, text: String, regions: Map<String, CueRegion> = emptyMap()): CueLayout {
        // A vertical cue is drawn along the picture here, and its settings count across it (#1488).
        if (VERTICAL.containsMatchIn(settings)) return CueLayout()
        // `start` and `end` are the sides of the text, so they change places in Arabic and Hebrew.
        val startIsRight = readsRightToLeft(text)
        val column = when (ALIGN.find(settings)?.groupValues?.get(1)) {
            "left" -> LEFT
            "right" -> RIGHT
            "start" -> if (startIsRight) RIGHT else LEFT
            "end" -> if (startIsRight) LEFT else RIGHT
            "center", "middle" -> CENTRE
            else -> null
        }
        // A cue with a line or a size of its own drops out of its region.
        val region = REGION.find(settings)?.groupValues?.get(1)?.let(regions::get)
        if (region != null && !LINE_ANY.containsMatchIn(settings) && (percentSetting(settings, SIZE) ?: 1f) == 1f) {
            return CueLayout(alignment = ALIGNMENTS[2][column ?: CENTRE], region = region)
        }
        // Where the cue sits across the picture and how far down it is. The specification writes
        // both as percentages of the video, which is the same 0 to 1 fraction CueLayout carries.
        val position = POSITION.find(settings)
        val positionX = position?.groupValues?.get(1)?.toFloatOrNull()?.let { it / 100f }?.takeIf { it in 0f..1f }
        val line = LINE.find(settings)
        val positionY = line?.groupValues?.get(1)?.toFloatOrNull()?.let { it / 100f }?.takeIf { it in 0f..1f }
        // Without a percentage it counts rows: from the top at 0 and above, from the bottom below 0.
        val lineNumber = if (positionY != null) null else LINE_NUMBER.find(settings)?.groupValues?.get(1)?.toIntOrNull()
        // The row. A percentage line anchors the edge that its line alignment names, and that is the
        // top unless the cue says otherwise, so `line:0%` is the top of the picture. Without a line
        // the cue stays in the bottom row.
        val lineAlign = line?.groupValues?.get(2)
        val row = when {
            lineNumber != null -> if (lineNumber >= 0) 0 else 2
            positionY == null -> 2
            lineAlign == "center" -> 1
            lineAlign == "end" -> 2
            else -> 0
        }
        val inColumn = column ?: CENTRE
        var layout = CueLayout()
        if (column != null || row != 2 || positionY != null) layout = layout.copy(alignment = ALIGNMENTS[row][inColumn])
        if (positionY != null) layout = layout.copy(positionY = positionY)
        if (lineNumber != null) layout = layout.copy(lineNumber = lineNumber)

        // The edge of the box that the position names: its own word, or the side the text is on.
        val edge = when (position?.groupValues?.get(2)?.takeIf { positionX != null }) {
            "line-left", "start" -> LEFT
            "line-right", "end" -> RIGHT
            "center", "middle" -> CENTRE
            else -> inColumn
        }
        // CueLayout.positionX is an anchor of the text's own side, so a box held by another edge is
        // written as the margins it leaves clear instead.
        if (positionX != null && edge == inColumn) layout = layout.copy(positionX = positionX)
        val width = percentSetting(settings, SIZE)
        if (width == null && edge == inColumn) return layout
        val anchor = positionX ?: when (inColumn) {
            LEFT -> 0f
            RIGHT -> 1f
            else -> DEFAULT_POSITION
        }
        // The specification's rule: a box is never wider than what its anchor leaves.
        val most = when (edge) {
            LEFT -> 1f - anchor
            RIGHT -> anchor
            else -> 2f * minOf(anchor, 1f - anchor)
        }
        val box = if (edge == inColumn) width ?: most else minOf(width ?: 1f, most)
        val left = when (edge) {
            LEFT -> anchor
            RIGHT -> anchor - box
            else -> anchor - box / 2f
        }.coerceIn(0f, 1f - box)
        return layout.copy(marginLeft = left, marginRight = 1f - left - box)
    }

    /** Whether the first strong character of [text] is a Hebrew, Arabic or other right-to-left letter. */
    private fun readsRightToLeft(text: String): Boolean {
        val strong = text.firstOrNull { it.isLetter() } ?: return false
        return strong in '\u0590'..'\u08FF' || strong in '\uFB1D'..'\uFDFF' || strong in '\uFE70'..'\uFEFF'
    }

    /** A cue setting written as a percentage, as a 0 to 1 fraction. */
    private fun percentSetting(settings: String, pattern: Regex): Float? =
        pattern.find(settings)?.groupValues?.get(1)?.toFloatOrNull()?.let { it / 100f }?.takeIf {
            it in 0f..1f
        }

    internal fun timestampToMicros(raw: String): Long? {
        if (raw.length > MAX_TIMESTAMP_LENGTH) return null
        val match = TIMESTAMP.matchEntire(raw) ?: return null
        val hours = match.groupValues[1].ifEmpty { "0" }.toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val fraction = match.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((hours * 3600 + minutes * 60 + seconds) * 1000 + fraction) * 1000
    }

    /** NOTE, STYLE or REGION starts a block only when the word stands alone or before space. */
    private fun isBlockKeyword(line: String): Boolean =
        listOf("NOTE", "STYLE", "REGION").any { keyword ->
            line == keyword || line.startsWith("$keyword ") || line.startsWith("$keyword\t")
        }

    // A program that writes Windows line ends twice makes `\r\r\n`, which is one line end (#1486).
    private val LINE_BREAK = Regex("\r{1,2}\n|\n|\r")
    private val TIMESTAMP = Regex("""(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})\.(\d{1,3})""")
    private val ALIGN = Regex("""align:(\S+)""")
    private val POSITION = Regex("""position:(-?[\d.]+)%(?:,([a-z-]+))?""")
    private val LINE = Regex("""line:(-?[\d.]+)%(?:,(start|center|end))?""")
    private val LINE_NUMBER = Regex("""line:(-?\d+)(?![\d.%])""")
    private val VERTICAL = Regex("""vertical:(?:rl|lr)""")
    private val LINE_ANY = Regex("""line:-?\d""")
    private val REGION = Regex("""region:(\S+)""")
    private val PERCENTAGE = Regex("""(\d+(?:\.\d+)?)%""")

    /** More rows than any picture holds. */
    private const val MAX_REGION_ROWS = 100
    private val SIZE = Regex("""size:(-?[\d.]+)%""")

    /** Where a cue sits across the picture when it says nothing: the middle, as the specification says. */
    private const val DEFAULT_POSITION = 0.5f

    private const val LEFT = 0
    private const val CENTRE = 1
    private const val RIGHT = 2

    /** The alignment for a row (top, middle, bottom) and a column (left, centre, right). */
    private val ALIGNMENTS = arrayOf(
        arrayOf(CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight),
        arrayOf(CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight),
        arrayOf(CueAlignment.BottomLeft, CueAlignment.BottomCenter, CueAlignment.BottomRight),
    )
}

/** The spans of a cue's [body] without the white space at its ends, or none for a body with no text. */
private fun bodySpans(body: String, sheet: VttStyleSheet, id: String?, wordAt: (Long) -> Long? = { null }): List<StyledSpan> =
    if (body.isBlank()) emptyList() else vttSpans(body.trim(::isXmlSpace).replace("\r\n", "\n").replace('\r', '\n'), sheet, id, wordAt)

/** The cues of one WebVTT container track, styled by the `STYLE` blocks of its header (#498) and placed by its `REGION` blocks (#1641). */
public class WebVttTrackParser internal constructor(private val sheet: VttStyleSheet, private val regions: Map<String, CueRegion>) {

    /** One cue's body, timing already on the packet. */
    public fun parseCueBody(body: String): List<StyledSpan> = bodySpans(body, sheet, null)

    /**
     * One cue of the track, or null when its [body] holds no text. A container keeps a cue's
     * [settings], such as `align:start line:10%`, and its [identifier] beside the packet rather
     * than in the body, and they place and style the cue as they do in a file (#890).
     */
    public fun parseCue(
        body: String,
        startMicros: Long,
        endMicros: Long,
        settings: String = "",
        identifier: String? = null,
    ): SubtitleCue.Text? {
        val spans = bodySpans(body, sheet, identifier?.trim()?.ifEmpty { null }, vttWordTimes(body, startMicros, endMicros))
        if (spans.isEmpty()) return null
        return SubtitleCue.Text(startMicros, endMicros, spans, layout = WebVttParser.layoutOf(settings, spans.joinToString("") { it.text }, regions), voice = vttVoice(body))
    }
}
