package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.internal.parseJsonText
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlElement
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlMini
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlSyntaxException
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlText

/**
 * Reads the caption files of YouTube that a tool saved beside a video: `srv3`, `srv2`, `srv1` and `json3` (#1835).
 * It reads a file that is there, and fetches nothing.
 *
 * The colours, the size, bold, italic and underline of a pen are read, and so is the place of a window. The font of a pen
 * is not. A caption shows whole from its start, also where the file times each word of it.
 *
 * Captions that speech recognition made roll: a new line comes in at the bottom and the one before it moves up. Such a
 * line ends when the window has no row left for it.
 */
public object YouTubeCaptionParser {

    /** Whether [text] is such a file. Its content decides, and a file name plays no part. */
    public fun isYouTube(text: String): Boolean {
        val start = text.indexOfFirst { !it.isWhitespace() && it != '\uFEFF' }
        if (start < 0) return false
        if (text[start] == '{') return "\"events\"" in text && "\"tStartMs\"" in text
        val root = rootTag(text, start) ?: return false
        return root == "timedtext" || root == "transcript" && "<text" in text
    }

    /**
     * The cues of [text], sorted by start time, or none for a file this reader cannot read. Never throws on malformed
     * input. A caption with a start that is no time is left out, and one with no length ends at the next, as in SubRip.
     * A file with more than 100,000 captions keeps the first 100,000.
     */
    public fun parse(text: String): List<SubtitleCue.Text> {
        val captions = try {
            if (text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith('{')) ofJson(parseJsonText(text.removePrefix("\uFEFF")))
            else ofXml(XmlMini.parse(text, XmlMini.Limits(keepContent = true)))
        } catch (_: XmlSyntaxException) {
            return emptyList()
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        return captions.cues().sortedBy { it.startMicros }.closingOpenEnds(SubRipParser.OPEN_CUE_DEFAULT_MICROS)
    }

    /** The name of the first element, past the declaration and the comments. */
    private fun rootTag(text: String, start: Int): String? {
        var at = start
        while (text.startsWith("<?", at) || text.startsWith("<!", at)) {
            val close = if (text.startsWith("<!--", at)) "-->" else ">"
            at = text.indexOf(close, at)
            if (at < 0) return null
            at += close.length
            while (at < text.length && text[at].isWhitespace()) at++
        }
        if (at >= text.length || text[at] != '<') return null
        return text.substring(at + 1, minOf(text.length, at + 1 + MAX_ROOT_NAME)).takeWhile { it.isLetterOrDigit() }
    }

    /** The place of a window: the point of it that is fixed, and where that point is, in percent of the picture. */
    private class Place(val anchor: Int, val across: Int, val down: Int, val rows: Int?)

    private class Window(val place: Place?, val rolls: Boolean)

    private class Caption(val startMs: Long, val lengthMs: Long, val windowId: String?, val window: Window?, val spans: List<StyledSpan>)

    private class Captions(val list: List<Caption>) {

        fun cues(): List<SubtitleCue.Text> {
            val ends = LongArray(list.size) { list[it].startMs + list[it].lengthMs }
            // A line of a rolling window goes when the window's rows are full of later ones.
            val rolling = list.indices.filter { list[it].window?.rolls == true }.groupBy { list[it].windowId }
            for (lines in rolling.values) {
                val sorted = lines.sortedBy { list[it].startMs }
                val rows = (list[sorted.first()].window?.place?.rows ?: ROLLING_ROWS).coerceIn(1, MAX_ROWS)
                for (at in 0 until sorted.size - rows) {
                    val full = list[sorted[at + rows]].startMs
                    if (full > list[sorted[at]].startMs) ends[sorted[at]] = minOf(ends[sorted[at]], full)
                }
            }
            return list.mapIndexed { at, caption ->
                SubtitleCue.Text(caption.startMs * 1000, ends[at] * 1000, caption.spans, layoutOf(caption.window))
            }
        }
    }

    private fun layoutOf(window: Window?): CueLayout {
        val stacking = if (window?.rolls == true) CueStacking.LastAtBottom else CueStacking.FirstAtBottom
        val place = window?.place ?: return CueLayout(stacking = stacking)
        // YouTube keeps two percent of the picture clear on each side.
        val across = 0.02f + 0.96f * place.across / 100
        val down = 0.02f + 0.96f * place.down / 100
        val alignment = ANCHORS[place.anchor]
        if (place.anchor >= BOTTOM_ANCHORS && place.down >= AT_THE_BOTTOM) {
            // At the bottom the cue stays in the common stack, which keeps lines apart and follows the viewer's position.
            return when (alignment) {
                CueAlignment.BottomLeft -> CueLayout(alignment, marginLeft = across.coerceAtMost(MOST_MARGIN), stacking = stacking)
                CueAlignment.BottomRight -> CueLayout(alignment, marginRight = (1 - across).coerceAtMost(MOST_MARGIN), stacking = stacking)
                else -> if (place.across == 50) CueLayout(stacking = stacking) else CueLayout(alignment, positionX = across, positionY = down)
            }
        }
        return CueLayout(alignment, positionX = across, positionY = down, stacking = stacking)
    }

    // The XML forms.

    private fun ofXml(root: XmlElement): Captions = when {
        root.name == "transcript" -> Captions(root.children("text").captions { plain(it, seconds(it.attr("start")), seconds(it.attr("dur"))) })
        root.name != "timedtext" -> Captions(emptyList())
        root.child("body") != null -> ofBody(root)
        else -> Captions(root.children("text").captions { plain(it, millis(it.attr("t")), millis(it.attr("d"))) })
    }

    /** A line of `srv1` or `srv2`, whose text holds references and tags that were written as references. */
    private fun plain(line: XmlElement, start: Long?, length: Long?): Caption? {
        val spans = trimmed(InlineMarkup.parse(line.text).decodeSpanEntities())
        return if (start == null || spans.isEmpty()) null else Caption(start, length ?: 0, null, null, spans)
    }

    private fun ofBody(root: XmlElement): Captions {
        val head = root.child("head")
        fun definitions(name: String) = head?.children(name).orEmpty().mapNotNull { element -> element.attr("id")?.let { it to element } }.toMap()
        val pens = definitions("pen").mapValues { (_, pen) -> styleOf { pen.attr(it)?.let(::number) } }
        val places = definitions("wp").mapValues { (_, place) -> placeOf { place.attr(it)?.toIntOrNull() } }
        val rolling = definitions("ws").filterValues { it.attr("mh") == ROLLS }.keys
        fun windowOf(element: XmlElement) = Window(places[element.attr("wp")], element.attr("ws") in rolling)
        val body = root.child("body")
        val windows = body?.children("w").orEmpty().mapNotNull { window -> window.attr("id")?.let { it to windowOf(window) } }.toMap()
        return Captions(
            body?.children("p").orEmpty().captions { line ->
                val pen = line.attr("p")
                val parts = line.content.mapNotNull { node ->
                    when {
                        node is XmlText -> StyledSpan(node.value, pens[pen] ?: CueStyle())
                        node is XmlElement && node.name == "s" -> StyledSpan(words(node), pens[node.attr("p") ?: pen] ?: CueStyle())
                        node is XmlElement && node.name == "br" -> StyledSpan("\n", pens[pen] ?: CueStyle())
                        else -> null
                    }
                }
                val spans = trimmed(parts)
                val start = millis(line.attr("t"))
                val id = line.attr("w")
                if (start == null || spans.isEmpty()) null
                else Caption(start, millis(line.attr("d")) ?: 0, id, id?.let(windows::get) ?: windowOf(line), spans)
            },
        )
    }

    /** The text of [part] with its spaces, which [XmlElement.text] trims. */
    private fun words(part: XmlElement): String = part.content.joinToString("") { (it as? XmlText)?.value.orEmpty() }

    // The JSON form, which has the same parts under longer names, and counts them in place of an id.

    private fun ofJson(document: Any?): Captions {
        val root = document as? Map<*, *> ?: return Captions(emptyList())
        fun definitions(name: String) = (root[name] as? List<*>).orEmpty().map { it as? Map<*, *> ?: emptyMap<Any?, Any?>() }
        val pens = definitions("pens").map { pen -> styleOf { name -> JSON_PEN[name]?.let { integer(pen[it]) } } }
        val places = definitions("wpWinPositions").map { place -> placeOf { name -> integer(place[JSON_PLACE[name]]) } }
        val styles = definitions("wsWinStyles").map { integer(it["mhModeHint"]) == ROLLS.toInt() }
        fun windowOf(event: Map<*, *>) = Window(
            integer(event["wpWinPosId"])?.let(places::getOrNull),
            integer(event["wsWinStyleId"])?.let(styles::getOrNull) == true,
        )
        val events = definitions("events")
        val windows = events.filter { "segs" !in it }.mapNotNull { event -> integer(event["id"])?.let { it to windowOf(event) } }.toMap()
        return Captions(
            events.captions { event ->
                val pen = integer(event["pPenId"])
                val parts = (event["segs"] as? List<*>).orEmpty().mapNotNull { part ->
                    val segment = part as? Map<*, *>
                    val style = (integer(segment?.get("pPenId")) ?: pen)?.let(pens::getOrNull) ?: CueStyle()
                    (segment?.get("utf8") as? String)?.let { StyledSpan(it, style) }
                }
                val spans = trimmed(parts)
                val start = millis(event["tStartMs"])
                val id = integer(event["wWinId"])
                if (start == null || spans.isEmpty()) null
                else Caption(start, millis(event["dDurationMs"]) ?: 0, id?.toString(), id?.let(windows::get) ?: windowOf(event), spans)
            },
        )
    }

    // What both have.

    private inline fun <T> List<T>.captions(read: (T) -> Caption?): List<Caption> {
        val out = ArrayList<Caption>()
        for (element in this) {
            if (out.size >= MAX_FILE_CUES) break
            read(element)?.let { out += it }
        }
        return out
    }

    private fun styleOf(value: (String) -> Int?): CueStyle {
        val plain = CueStyle()
        val edge = value("ec")?.let { it or OPAQUE }
        val box = if (value("bc") == null && value("bo") == null) null else argb(value("bc") ?: 0, value("bo") ?: BOX_ALPHA)
        return CueStyle(
            bold = value("b") == 1,
            italic = value("i") == 1,
            underline = value("u") == 1,
            primaryColor = argb(value("fc") ?: 0xFFFFFF, value("fo") ?: 255),
            outlineColor = edge?.takeIf { value("et") == GLOW } ?: plain.outlineColor,
            shadowColor = edge?.takeIf { value("et") != GLOW } ?: plain.shadowColor,
            backgroundColor = box ?: plain.backgroundColor,
            // YouTube takes a quarter of the step that the pen asks for.
            relativeSize = value("sz")?.let { 1 + (it.coerceIn(0, MAX_PEN_SIZE) - 100) / 400f } ?: 1f,
        )
    }

    /** YouTube's editor writes 254 for a colour that hides everything behind it. */
    private fun argb(rgb: Int, alpha: Int): Int = ((if (alpha >= 254) 255 else alpha.coerceAtLeast(0)) shl 24) or (rgb and 0xFFFFFF)

    private fun placeOf(value: (String) -> Int?): Place = Place(
        anchor = value("ap")?.takeIf { it in ANCHORS.indices } ?: ANCHORS.indexOf(CueAlignment.BottomCenter),
        across = (value("ah") ?: 50).coerceIn(0, 100),
        down = (value("av") ?: 100).coerceIn(0, 100),
        rows = value("rc"),
    )

    /** [spans] with no blank text at either end, or none when there is nothing to see in them. */
    private fun trimmed(spans: List<StyledSpan>): List<StyledSpan> {
        val first = spans.indexOfFirst { !it.text.all(::isBlank) }
        if (first < 0) return emptyList()
        val last = spans.indexOfLast { !it.text.all(::isBlank) }
        return spans.subList(first, last + 1).mapIndexed { at, span ->
            var text = span.text
            if (at == 0) text = text.trimStart(::isBlank)
            if (at == last - first) text = text.trimEnd(::isBlank)
            if (text == span.text) span else span.copy(text = text)
        }.filter { it.text.isNotEmpty() }
    }

    /** Caption editors pad a line with spaces that have no width. */
    private fun isBlank(char: Char): Boolean = char.isWhitespace() || char == '\u200B'

    private fun number(text: String): Int? = if (text.startsWith('#')) text.drop(1).toIntOrNull(16) else text.toIntOrNull()

    private fun integer(value: Any?): Int? = (value as? Double)?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()

    private fun millis(text: String?): Long? = text?.trim()?.toLongOrNull()?.takeIf { it in 0..MAX_MILLIS }

    private fun millis(value: Any?): Long? = (value as? Double)?.takeIf { it >= 0 && it <= MAX_MILLIS }?.toLong()

    private fun seconds(text: String?): Long? =
        text?.trim()?.toDoubleOrNull()?.times(1000)?.takeIf { it >= 0 && it <= MAX_MILLIS }?.let { (it + 0.5).toLong() }

    private val ANCHORS = listOf(
        CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight,
        CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight,
        CueAlignment.BottomLeft, CueAlignment.BottomCenter, CueAlignment.BottomRight,
    )
    private const val BOTTOM_ANCHORS = 6

    /** From here down, in percent, a window counts as one at the bottom. */
    private const val AT_THE_BOTTOM = 95
    private const val MOST_MARGIN = 0.6f

    private val JSON_PEN = mapOf(
        "b" to "bAttr", "i" to "iAttr", "u" to "uAttr", "fc" to "fcForeColor", "fo" to "foForeAlpha", "bc" to "bcBackColor",
        "bo" to "boBackAlpha", "ec" to "ecEdgeColor", "et" to "etEdgeType", "sz" to "szPenSize",
    )
    private val JSON_PLACE = mapOf("ap" to "apPoint", "ah" to "ahHorPos", "av" to "avVerPos", "rc" to "rcRows")

    /** The mode of a window whose lines roll up. */
    private const val ROLLS = "2"
    private const val ROLLING_ROWS = 2
    private const val MAX_ROWS = 15
    private const val GLOW = 3
    private const val BOX_ALPHA = 191
    private const val OPAQUE = 0xFF shl 24
    private const val MAX_PEN_SIZE = 1000
    private const val MAX_ROOT_NAME = 16

    /** Longer than any video, and far from the end of a [Long] of microseconds. */
    private const val MAX_MILLIS = 1_000_000_000_000L
}
