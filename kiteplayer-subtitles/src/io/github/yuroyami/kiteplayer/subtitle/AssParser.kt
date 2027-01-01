package io.github.yuroyami.kiteplayer.subtitle

/**
 * The Kotlin ASS dialogue tier: SubStation Alpha (.ssa) and Advanced
 * SubStation Alpha (.ass) parsed in pure commonMain onto the engine's own cue model.
 *
 * What it maps: styles and the dialogue-grade override subset. Fonts,
 * colours, outline and shadow, positioning (`\pos`, and `\move`'s start point), alignment
 * (`\an` and legacy `\a`), margins, bold, italic, underline, strike-out, and basic fades
 * (`\fad`). Line breaks are honoured as libass reads them: `\N` always breaks, `\n` breaks only
 * in wrap style 2 and is a space in every other, and `\h` is a space that never wraps. The wrap
 * style starts from the script's `WrapStyle:` and `\q` changes it. Style resets (`\r`) are
 * honoured, and a tag with no value goes back to the style of the line; karaoke tags give each syllable its time and its colour before that (#1639); vector drawings (`\p`) are
 * dropped whole, and an animated `\t` is skipped whole, so the line shows its start state. The
 * first `\an` or `\a` and the first `\pos` or `\move` of a line win, as in libass. Everything
 * beyond that (rotation, shear, clipping, the animation of `\t`, `\fade`'s seven-argument form) is
 * the optional libass module's job, and unknown override tags are ignored rather than shown.
 *
 * Two entries, one grammar. [parse] takes a whole document, the external-file case.
 * [trackParser] takes just the header (a container's codec extradata carries exactly that)
 * and returns a parser for the per-packet event lines FFmpeg-normalised containers ship.
 */
public object AssParser {

    /** Parses a whole .ass/.ssa document into timed cues, event order preserved. */
    public fun parse(text: String): List<SubtitleCue> {
        val document = AssDocument(text)
        return document.dialogueLines.mapNotNull { line ->
            val fields = line.fields()
            val start = parseAssTime(fields["start"] ?: return@mapNotNull null) ?: return@mapNotNull null
            val end = parseAssTime(fields["end"] ?: return@mapNotNull null) ?: return@mapNotNull null
            if (end <= start) return@mapNotNull null
            document.buildCue(fields, start, end)
        }
    }

    /**
     * Builds a per-event parser from an ASS HEADER (everything before `[Events]`' Dialogue
     * lines; a Matroska ass track's codec extradata is exactly this). Malformed headers
     * yield a parser with default styles rather than failing: an unstyled subtitle beats none.
     */
    public fun trackParser(header: String): AssTrackParser = AssTrackParser(AssDocument(header))
}

/** Parses the FFmpeg-normalised embedded event form against one track's parsed header. */
public class AssTrackParser internal constructor(private val document: AssDocument) {

    /**
     * One embedded event: `ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text`.
     * Timing comes from the packet, which is where containers keep it. Returns null for a
     * line with no visible text (a drawing, an empty event, a malformed payload).
     */
    public fun parseEvent(line: String, startMicros: Long, endMicros: Long): SubtitleCue.Text? {
        val parts = line.split(',', limit = 9)
        if (parts.size < 9) return null
        val fields = mapOf(
            "layer" to parts[1],
            "style" to parts[2],
            "name" to parts[3],
            "marginl" to parts[4],
            "marginr" to parts[5],
            "marginv" to parts[6],
            "text" to parts[8],
        )
        return document.buildCue(fields, startMicros, endMicros)
    }
}

/** One parsed ASS style, already in the cue model's vocabulary. */
internal class AssStyle(
    val style: CueStyle,
    val alignment: CueAlignment,
    val marginL: Int,
    val marginR: Int,
    val marginV: Int,
    /** `BorderStyle: 3`: an opaque box behind the text, in the outline's colour, in place of an outline. */
    val opaqueBox: Boolean = false,
    /** The secondary colour, in which a karaoke syllable waits (#1639). */
    val secondary: Int = 0xFF00FFFF.toInt(),
)

/** The parsed header plus the raw Dialogue lines when the text carried an `[Events]` section. */
internal class AssDocument(text: String) {

    var playResX: Int = 0
        private set
    var playResY: Int = 0
        private set
    var stacking: CueStacking = CueStacking.FirstAtBottom
        private set

    /** The `WrapStyle:` header, 0 to 3, which every event's wrap style starts from (#629). */
    var wrapStyle: Int = 0
        private set

    /** The `YCbCr Matrix` header, which the engine matches every cue's colours through (#499). */
    var colorMatrix: ScriptColorMatrix = ScriptColorMatrix.Default
        private set
    private val styles = mutableMapOf<String, AssStyle>()
    /** The events as written. Their fields are read one event at a time, because a map of them takes many times the text. */
    val dialogueLines = mutableListOf<DialogueLine>()

    /** One `Dialogue:` line, whose [value] has the columns of [format]. */
    class DialogueLine(private val format: List<String>, private val value: String) {
        fun fields(): Map<String, String> {
            val parts = value.split(',', limit = format.size)
            return format.indices.associate { format[it] to parts[it].trim() }.plus("text" to parts.last())
        }
    }

    /** The style of a line whose style the script does not have: the script's `Default`, else a plain one. */
    private val fallbackStyle: AssStyle
        get() = styles["default"] ?: PLAIN_STYLE

    /** The style called [name], without the stars that old files put in front of one (#1364). */
    private fun styleNamed(name: String?): AssStyle? = styles[styleKey(name ?: return null)]

    private fun styleKey(name: String): String = name.trim().trimStart('*').lowercase()

    init {
        var section = ""
        var styleFormat: List<String> = emptyList()
        var eventFormat: List<String> = emptyList()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().removePrefix("﻿").trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            when (section) {
                "script info" -> when (key) {
                    "playresx" -> playResX = value.toIntOrNull() ?: playResX
                    "playresy" -> playResY = value.toIntOrNull() ?: playResY
                    "wrapstyle" -> wrapStyle = value.toIntOrNull()?.takeIf { it in 0..3 } ?: wrapStyle
                    // Anything that is not "reverse" means Normal, including a typo: ASS's own
                    // readers treat the field as a switch with one interesting value.
                    "ycbcr matrix" -> colorMatrix = scriptColorMatrixOf(value)
                    "collisions" -> stacking = if (value.equals("reverse", ignoreCase = true)) {
                        CueStacking.LastAtBottom
                    } else {
                        CueStacking.FirstAtBottom
                    }
                }
                "v4+ styles", "v4 styles", "v4++ styles" -> when (key) {
                    "format" -> styleFormat = value.split(',').map { it.trim().lowercase() }
                    "style" -> parseStyle(value, styleFormat, legacy = section == "v4 styles")
                }
                "events" -> when (key) {
                    "format" -> eventFormat = value.split(',').map { it.trim().lowercase() }
                    "dialogue" -> {
                        val format = eventFormat.ifEmpty { DEFAULT_EVENT_FORMAT }
                        if (dialogueLines.size < MAX_FILE_CUES && hasColumns(value, format.size)) {
                            dialogueLines += DialogueLine(format, value)
                        }
                    }
                }
            }
        }
        // ASS defaults when the script declares only one axis, or neither (the SSA default).
        if (playResX <= 0 && playResY <= 0) { playResX = 384; playResY = 288 }
        else if (playResX <= 0) playResX = playResY * 4 / 3
        else if (playResY <= 0) playResY = playResX * 3 / 4
    }

    /** Whether [value] has [count] columns, the last of which may hold commas. */
    private fun hasColumns(value: String, count: Int): Boolean {
        var found = 1
        var at = 0
        while (found < count && at < value.length) if (value[at++] == ',') found++
        return found >= count
    }

    private fun parseStyle(value: String, format: List<String>, legacy: Boolean) {
        if (format.isEmpty()) return
        val parts = value.split(',', limit = format.size)
        if (parts.size != format.size) return
        val f = format.indices.associate { format[it] to parts[it].trim() }
        val name = f["name"] ?: return
        val alignmentRaw = f["alignment"]?.toIntOrNull() ?: 2
        val alignment = if (legacy) legacyAlignment(alignmentRaw) else numpadAlignment(alignmentRaw)
        val back = assColor(f["backcolour"])
        // SSA has no outline colour: libass gives its outline the shadow's, and leaves the tertiary
        // colour, which is karaoke's, alone (#1364).
        val outline = if (legacy) back else assColor(f["outlinecolour"] ?: f["tertiarycolour"])
        styles[styleKey(name)] = AssStyle(
            style = CueStyle(
                fontFamily = f["fontname"]?.takeIf { it.isNotEmpty() },
                fontSizePx = f["fontsize"]?.toFloatOrNull(),
                bold = assBool(f["bold"]),
                italic = assBool(f["italic"]),
                underline = assBool(f["underline"]),
                strikeThrough = assBool(f["strikeout"]),
                primaryColor = assColor(f["primarycolour"]) ?: 0xFFFFFFFF.toInt(),
                outlineColor = outline ?: 0xFF000000.toInt(),
                shadowColor = back ?: 0x80000000.toInt(),
                outlineWidthPx = f["outline"]?.toFloatOrNull() ?: 2f,
                shadowOffsetPx = f["shadow"]?.toFloatOrNull() ?: 1f,
            ),
            alignment = alignment,
            marginL = f["marginl"]?.toIntOrNull() ?: 0,
            marginR = f["marginr"]?.toIntOrNull() ?: 0,
            marginV = f["marginv"]?.toIntOrNull() ?: 0,
            opaqueBox = f["borderstyle"]?.toIntOrNull() == 3,
            secondary = assColor(f["secondarycolour"]) ?: 0xFF00FFFF.toInt(),
        )
    }

    /** Builds one cue from an event's fields; shared by the document and embedded forms. */
    fun buildCue(fields: Map<String, String>, startMicros: Long, endMicros: Long): SubtitleCue.Text? {
        val base = styleNamed(fields["style"]) ?: fallbackStyle
        val parsed = parseOverrideText(fields["text"] ?: return null, base, ::styleNamed, wrapStyle)
        if (parsed.spans.isEmpty() || parsed.spans.all { it.text.isBlank() }) return null

        val marginL = fields["marginl"]?.toIntOrNull()?.takeIf { it > 0 } ?: base.marginL
        val marginR = fields["marginr"]?.toIntOrNull()?.takeIf { it > 0 } ?: base.marginR
        val marginV = fields["marginv"]?.toIntOrNull()?.takeIf { it > 0 } ?: base.marginV
        val layout = CueLayout(
            alignment = parsed.alignment ?: base.alignment,
            marginLeft = if (marginL > 0) marginL.toFloat() / playResX else 0.05f,
            marginRight = if (marginR > 0) marginR.toFloat() / playResX else 0.05f,
            marginVertical = if (marginV > 0) marginV.toFloat() / playResY else 0.05f,
            positionX = parsed.posX?.let { it / playResX },
            positionY = parsed.posY?.let { it / playResY },
            authoredHeight = playResY,
            wrap = parsed.wrap,
            stacking = stacking,
            fadeInMicros = parsed.fadeInMillis * 1000L,
            fadeOutMicros = parsed.fadeOutMillis * 1000L,
            scriptColorMatrix = colorMatrix,
        )
        return SubtitleCue.Text(
            startMicros = startMicros,
            endMicros = endMicros,
            spans = parsed.spans,
            layout = layout,
            layer = fields["layer"]?.toIntOrNull() ?: 0,
            voice = fields["name"]?.trim()?.ifEmpty { null },
        )
    }

    private companion object {
        val PLAIN_STYLE = AssStyle(
            style = CueStyle(),
            alignment = CueAlignment.BottomCenter,
            marginL = 0, marginR = 0, marginV = 0,
        )

        val DEFAULT_EVENT_FORMAT = listOf(
            "layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text",
        )
    }
}

private class ParsedText(
    val spans: List<StyledSpan>,
    val alignment: CueAlignment?,
    val posX: Float?,
    val posY: Float?,
    val wrap: CueWrap,
    val fadeInMillis: Long,
    val fadeOutMillis: Long,
)

/** Walks one event's text, applying override blocks to produce styled spans. */
private fun parseOverrideText(
    text: String,
    base: AssStyle,
    /** The script's style of a name, or null when it has none. */
    styleNamed: (String) -> AssStyle?,
    /** The script's `WrapStyle:`, which `\q` changes from here on. */
    scriptWrapStyle: Int,
): ParsedText {
    val spans = mutableListOf<StyledSpan>()
    val current = StringBuilder()
    var style = base.style
    var opaqueBox = base.opaqueBox
    var alignment: CueAlignment? = null
    var posX: Float? = null
    var posY: Float? = null
    var wrapStyle = scriptWrapStyle
    var fadeIn = 0L
    var fadeOut = 0L
    var drawing = false
    // The syllable of a karaoke line: when it is sung and when the next one is, in microseconds of the line.
    var secondary = base.secondary
    var sung: Long? = null
    var nextSyllable = 0L

    fun flushSpan() {
        if (current.isNotEmpty()) {
            val drawn = if (opaqueBox) style.asOpaqueBox() else style
            spans += StyledSpan(current.toString(), if (sung == null) drawn else drawn.copy(unsungColor = secondary), sung)
            current.clear()
        }
    }

    val lastClose = text.lastIndexOf('}')
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        when {
            // A brace with no closing brace after it is text, as libass draws it; ending the line
            // there dropped every word after it (#763).
            ch == '{' && i > lastClose -> { if (!drawing) current.append(ch); i++ }
            ch == '{' -> {
                val close = text.indexOf('}', i + 1)
                val block = text.substring(i + 1, close)
                // Only blocks that carry override tags are consumed; a plain {note} is shown
                // by every player as nothing, so it is dropped the same way here.
                var tagAt = block.indexOf('\\')
                while (tagAt >= 0) {
                    // An animated transform holds tags of its own, each with its backslash, and they
                    // describe where the line ends up, not where it starts: read as tags of the block,
                    // a colour that fades in showed its final value from the first frame (#631). The
                    // whole transform is skipped, so the line shows its start state.
                    if (block.startsWith("t(", tagAt + 1)) {
                        val closeAt = matchingParenthesis(block, tagAt + 3)
                        tagAt = if (closeAt < 0) -1 else block.indexOf('\\', closeAt + 1)
                        continue
                    }
                    val tagEnd = block.indexOf('\\', tagAt + 1).let { if (it < 0) block.length else it }
                    val tag = block.substring(tagAt + 1, tagEnd).trim()
                    var newStyle = style
                    var newBox = opaqueBox
                    var newSecondary = secondary
                    var newSung = sung
                    // A tag with no value goes back to the style of the line, as in libass (#1364).
                    val own = base.style
                    when {
                        // The first alignment and the first position of a line win, as in libass
                        // and VSFilter, which ignore the later ones.
                        tag.startsWith("an") -> if (alignment == null) tag.drop(2).toIntOrNull()?.let { alignment = numpadAlignment(it) }
                        tag.startsWith("a") && tag.getOrNull(1)?.isDigit() == true ->
                            if (alignment == null) tag.drop(1).toIntOrNull()?.let { alignment = legacyAlignment(it) }
                        tag.startsWith("pos(") -> if (posX == null) parsePair(tag, "pos(")?.let { (x, y) -> posX = x; posY = y }
                        tag.startsWith("move(") -> if (posX == null) parsePair(tag, "move(")?.let { (x, y) ->
                            // The dialogue tier shows the start point; motion is libass's job.
                            posX = x; posY = y
                        }
                        tag.startsWith("fad(") -> parsePair(tag, "fad(")?.let { (a, b) ->
                            fadeIn = a.toLong(); fadeOut = b.toLong()
                        }
                        tag.startsWith("fn") -> {
                            val family = tag.drop(2).trim()
                            newStyle = newStyle.copy(fontFamily = if (family.isEmpty() || family == "0") own.fontFamily else family)
                        }
                        // `\fscx`, `\fscy` and `\fsp` start the same way and are no sizes.
                        tag.startsWith("fs") && (tag.length == 2 || tag[2].isDigit() || tag[2] in "+-.") ->
                            newStyle = sized(newStyle, own, tag.drop(2))
                        // An alpha tag sets the alpha alone, of all four colours or of one (#765).
                        tag == "alpha" -> {
                            newStyle = newStyle.copy(
                                primaryColor = withAlpha(newStyle.primaryColor, own.primaryColor ushr 24),
                                outlineColor = withAlpha(newStyle.outlineColor, own.outlineColor ushr 24),
                                shadowColor = withAlpha(newStyle.shadowColor, own.shadowColor ushr 24),
                            )
                            newSecondary = withAlpha(newSecondary, base.secondary ushr 24)
                        }
                        tag.startsWith("alpha") -> assAlpha(tag.drop(5))?.let { a ->
                            newStyle = newStyle.copy(
                                primaryColor = withAlpha(newStyle.primaryColor, a),
                                outlineColor = withAlpha(newStyle.outlineColor, a),
                                shadowColor = withAlpha(newStyle.shadowColor, a),
                            )
                            newSecondary = withAlpha(newSecondary, a)
                        }
                        tag.startsWith("1a") -> alphaOr(tag.drop(2), own.primaryColor)?.let { newStyle = newStyle.copy(primaryColor = withAlpha(newStyle.primaryColor, it)) }
                        tag.startsWith("2a") -> alphaOr(tag.drop(2), base.secondary)?.let { newSecondary = withAlpha(newSecondary, it) }
                        tag.startsWith("3a") -> alphaOr(tag.drop(2), own.outlineColor)?.let { newStyle = newStyle.copy(outlineColor = withAlpha(newStyle.outlineColor, it)) }
                        tag.startsWith("4a") -> alphaOr(tag.drop(2), own.shadowColor)?.let { newStyle = newStyle.copy(shadowColor = withAlpha(newStyle.shadowColor, it)) }
                        // A colour tag changes the colour and keeps its alpha, as in libass: a
                        // six-digit value has no alpha digits and used to make the text opaque (#765).
                        tag.startsWith("1c") || (tag.startsWith("c") && !tag.startsWith("clip")) ->
                            colorOr(tag.substringAfter("c"), own.primaryColor)?.let { newStyle = newStyle.copy(primaryColor = withColor(newStyle.primaryColor, it)) }
                        tag.startsWith("2c") -> colorOr(tag.drop(2), base.secondary)?.let { newSecondary = withColor(newSecondary, it) }
                        tag.startsWith("3c") -> colorOr(tag.drop(2), own.outlineColor)?.let { newStyle = newStyle.copy(outlineColor = withColor(newStyle.outlineColor, it)) }
                        tag.startsWith("4c") -> colorOr(tag.drop(2), own.shadowColor)?.let { newStyle = newStyle.copy(shadowColor = withColor(newStyle.shadowColor, it)) }
                        tag.startsWith("bord") -> numberOr(tag.drop(4), own.outlineWidthPx)?.let { newStyle = newStyle.copy(outlineWidthPx = it) }
                        tag.startsWith("shad") -> numberOr(tag.drop(4), own.shadowOffsetPx)?.let { newStyle = newStyle.copy(shadowOffsetPx = it) }
                        FLAG_TAG.matches(tag) -> {
                            val value = tag.drop(1).trim().toIntOrNull()
                            // Only 0 and 1 are values, and a font weight for `\b`: anything else is the style's own.
                            fun flag(of: Boolean) = when (value) {
                                0 -> false
                                1 -> true
                                else -> of
                            }
                            newStyle = when (tag[0]) {
                                'b' -> newStyle.copy(bold = if (value != null && value >= 100) value >= BOLD_WEIGHT else flag(own.bold))
                                'i' -> newStyle.copy(italic = flag(own.italic))
                                'u' -> newStyle.copy(underline = flag(own.underline))
                                else -> newStyle.copy(strikeThrough = flag(own.strikeThrough))
                            }
                        }
                        tag.startsWith("q") -> tag.drop(1).toIntOrNull()?.takeIf { it in 0..3 }?.let { wrapStyle = it }
                        tag.startsWith("p") && tag.getOrNull(1)?.isDigit() == true ->
                            drawing = (tag.drop(1).toIntOrNull() ?: 0) > 0
                        tag.startsWith("r") -> {
                            // No name, or one the script does not have, is the style of the line.
                            val named = styleNamed(tag.drop(1)) ?: base
                            newStyle = named.style
                            newBox = named.opaqueBox
                            newSecondary = named.secondary
                        }
                        // The next syllable starts at this time of the line.
                        tag.startsWith("kt") -> tag.drop(2).toFloatOrNull()?.let { nextSyllable = (it * CENTISECOND).toLong().coerceAtLeast(0L) }
                        // A syllable, for as many hundredths of a second as it says and one second when it says none, as
                        // in libass. One that fills from the left (`\kf`, `\K`) changes whole here, at its start (#1639).
                        KARAOKE.matches(tag) -> {
                            newSung = nextSyllable
                            nextSyllable += ((KARAOKE.matchEntire(tag)?.groupValues?.get(1)?.toFloatOrNull() ?: 100f) * CENTISECOND).toLong().coerceIn(0L, LONGEST_SYLLABLE)
                        }
                        // Everything else: unknown tags are ignored, text kept.
                    }
                    if (newStyle != style || newBox != opaqueBox || newSung != sung || newSecondary != secondary) {
                        flushSpan()
                        secondary = newSecondary
                        sung = newSung
                        style = newStyle
                        opaqueBox = newBox
                    }
                    tagAt = if (tagEnd >= block.length) -1 else tagEnd
                }
                i = close + 1
            }
            ch == '\\' && i + 1 < text.length -> {
                when (text[i + 1]) {
                    'N' -> { if (!drawing) current.append('\n'); i += 2 }
                    // A soft break: a line break only in wrap style 2, a space in every other (#629).
                    'n' -> { if (!drawing) current.append(if (wrapStyle == 2) '\n' else ' '); i += 2 }
                    // An escaped brace is a brace, which is how FFmpeg writes one of a plain text (#1364).
                    '{', '}' -> { if (!drawing) current.append(text[i + 1]); i += 2 }
                    'h' -> { if (!drawing) current.append(' '); i += 2 }
                    else -> { if (!drawing) current.append(ch); i++ }
                }
            }
            else -> { if (!drawing) current.append(ch); i++ }
        }
    }
    flushSpan()
    val wrap = if (wrapStyle == 2) CueWrap.Never else CueWrap.Balanced
    return ParsedText(spans, alignment, posX, posY, wrap, fadeIn, fadeOut)
}

/** A karaoke tag with its hundredths of a second: `\k`, `\K`, `\kf` or `\ko`. */
private val KARAOKE = Regex("""(?:k[fo]?|K)\s*(-?[\d.]+)?""")

/** A hundredth of a second, in microseconds. */
private const val CENTISECOND = 10_000f
private const val LONGEST_SYLLABLE = 3_600_000_000L

/** A bold, italic, underline or strike tag, with its value or without one. */
private val FLAG_TAG = Regex("""[bius]\s*(?:-?\d+)?""")

/** The font weight from which text draws bold: libass thickens a normal face from here on. */
private const val BOLD_WEIGHT = 600

/** [style] at the size that `\fs` gives in [value]: a size, a step of tenths after a sign, or [own]'s for none. */
private fun sized(style: CueStyle, own: CueStyle, value: String): CueStyle {
    val number = value.trim().toFloatOrNull() ?: if (value.isBlank()) 0f else return style
    val relative = value.trim().let { it.startsWith('+') || it.startsWith('-') }
    val factor = 1f + number / 10f
    val size = if (relative) style.fontSizePx?.times(factor) else number
    return when {
        relative && size == null && factor > 0f -> style.copy(relativeSize = style.relativeSize * factor)
        size == null || size <= 0f -> style.copy(fontSizePx = own.fontSizePx, relativeSize = own.relativeSize)
        else -> style.copy(fontSizePx = size)
    }
}

/** The alpha that [value] gives, that of [own] for a tag with no value, or null for one that cannot be read. */
private fun alphaOr(value: String, own: Int): Int? = if (value.isBlank()) own ushr 24 else assAlpha(value)

/** The colour that [value] gives, [own] for a tag with no value, or null for one that cannot be read. */
private fun colorOr(value: String, own: Int): Int? = if (value.isBlank()) own else assColor(value)

/** The number that [value] gives, [own] for a tag with no value, or null for one that cannot be read. */
private fun numberOr(value: String, own: Float): Float? = if (value.isBlank()) own else value.trim().toFloatOrNull()

/**
 * This style drawn with `BorderStyle: 3`: a box behind the text in the outline's colour, as much
 * larger than the text as the outline is wide, in place of the outline. The shadow is the box's in
 * libass, and a shadow of the letters on top of the box would be none.
 */
private fun CueStyle.asOpaqueBox(): CueStyle = copy(
    backgroundColor = outlineColor,
    backgroundPaddingPx = outlineWidthPx.coerceAtLeast(0f),
    outlineWidthPx = 0f,
    shadowOffsetPx = 0f,
)

/** The index of the `)` that closes the `(` just before [from] in [block], or -1 when none does. */
private fun matchingParenthesis(block: String, from: Int): Int {
    var depth = 1
    for (index in from until block.length) {
        when (block[index]) {
            '(' -> depth++
            ')' -> if (--depth == 0) return index
        }
    }
    return -1
}

/** Two comma-separated numbers out of `name(x,y[,...])`. */
private fun parsePair(tag: String, prefix: String): Pair<Float, Float>? {
    val body = tag.removePrefix(prefix).substringBefore(')')
    val parts = body.split(',')
    if (parts.size < 2) return null
    val x = parts[0].trim().toFloatOrNull() ?: return null
    val y = parts[1].trim().toFloatOrNull() ?: return null
    return x to y
}

/** ASS `&HAABBGGRR&` (alpha inverted, blue first) to the cue model's ARGB. */
internal fun assColor(raw: String?): Int? {
    if (raw.isNullOrEmpty()) return null
    val trimmed = raw.trim()
    // Hex ONLY behind the &H prefix: a bare "16777215" is SSA's decimal form, and reading it
    // as hex silently miscolours every legacy script.
    val value = if (trimmed.startsWith("&") || trimmed.startsWith("H", ignoreCase = true)) {
        trimmed.removePrefix("&").removePrefix("H").removePrefix("h").trimEnd('&').toLongOrNull(16)
    } else {
        trimmed.toLongOrNull()
    } ?: return null
    val blue = (value shr 16 and 0xFF).toInt()
    val green = (value shr 8 and 0xFF).toInt()
    val red = (value and 0xFF).toInt()
    val alpha = 255 - (value shr 24 and 0xFF).toInt()
    return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
}

/** An ASS alpha `&HAA&`, 00 opaque and FF clear, as the cue model's alpha, 255 opaque. */
internal fun assAlpha(raw: String): Int? {
    val digits = raw.trim().removePrefix("&").removePrefix("H").removePrefix("h").trimEnd('&')
    val value = digits.toLongOrNull(16) ?: return null
    return 255 - (value and 0xFF).toInt()
}

/** [color] with its alpha replaced by [alpha]. */
private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

/** [color] with its red, green and blue taken from [rgb] and its alpha kept. */
private fun withColor(color: Int, rgb: Int): Int = (color and 0xFF000000.toInt()) or (rgb and 0x00FFFFFF)

/** ASS booleans: -1 (and any nonzero) is true, 0 false. */
private fun assBool(raw: String?): Boolean = (raw?.toIntOrNull() ?: 0) != 0

/** V4+ numpad alignment: 1..3 bottom, 4..6 middle, 7..9 top, left to right within each row. */
internal fun numpadAlignment(value: Int): CueAlignment = when (value) {
    1 -> CueAlignment.BottomLeft
    2 -> CueAlignment.BottomCenter
    3 -> CueAlignment.BottomRight
    4 -> CueAlignment.MiddleLeft
    5 -> CueAlignment.MiddleCenter
    6 -> CueAlignment.MiddleRight
    7 -> CueAlignment.TopLeft
    8 -> CueAlignment.TopCenter
    9 -> CueAlignment.TopRight
    else -> CueAlignment.BottomCenter
}

/** Legacy SSA `\a`: 1..3 bottom, +4 top, +8 middle, same left/centre/right order. */
internal fun legacyAlignment(value: Int): CueAlignment = when (value) {
    1 -> CueAlignment.BottomLeft
    2 -> CueAlignment.BottomCenter
    3 -> CueAlignment.BottomRight
    5 -> CueAlignment.TopLeft
    6 -> CueAlignment.TopCenter
    7 -> CueAlignment.TopRight
    9 -> CueAlignment.MiddleLeft
    10 -> CueAlignment.MiddleCenter
    11 -> CueAlignment.MiddleRight
    else -> CueAlignment.BottomCenter
}

/** `H:MM:SS.CC` (centiseconds) to microseconds, tolerant of extra digits. */
internal fun parseAssTime(raw: String): Long? {
    val parts = raw.trim().split(':')
    if (parts.size != 3) return null
    val hours = parts[0].toLongOrNull() ?: return null
    val minutes = parts[1].toLongOrNull() ?: return null
    val secondsParts = parts[2].split('.')
    val seconds = secondsParts[0].toLongOrNull() ?: return null
    val centis = secondsParts.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toLongOrNull() ?: 0L
    return ((hours * 3600 + minutes * 60 + seconds) * 100 + centis) * 10_000
}

/**
 * A `YCbCr Matrix` value as libass reads it (#499): one of nine words, in any case, and anything
 * else is [ScriptColorMatrix.Unknown], which converts nothing.
 */
internal fun scriptColorMatrixOf(value: String): ScriptColorMatrix = when (value.trim().lowercase()) {
    "none" -> ScriptColorMatrix.None
    "tv.601" -> ScriptColorMatrix.Bt601Tv
    "pc.601" -> ScriptColorMatrix.Bt601Pc
    "tv.709" -> ScriptColorMatrix.Bt709Tv
    "pc.709" -> ScriptColorMatrix.Bt709Pc
    "tv.240m" -> ScriptColorMatrix.Smpte240mTv
    "pc.240m" -> ScriptColorMatrix.Smpte240mPc
    "tv.fcc" -> ScriptColorMatrix.FccTv
    "pc.fcc" -> ScriptColorMatrix.FccPc
    else -> ScriptColorMatrix.Unknown
}
