package io.github.yuroyami.kiteplayer.subtitle

/**
 * Reads EBU STL subtitle files, the binary format of EBU Tech 3264 that European broadcasters exchange (#1647). Another
 * format has the same ending, the text format Spruce STL, which this does not read.
 *
 * It reads the text in the five character tables of the format, with italics, underline and the colours of teletext, the
 * side it is aligned to, and whether it stands at the top, in the middle or at the bottom of the picture. The exact row is
 * not kept, so the text stays clear of the edge and follows the viewer's position. Comments and user data are left out.
 * Subtitles that build up show as one that grows.
 */
public object EbuStlParser {

    /** Whether [bytes] are such a file: their header names its format, as `STL25.01` does. */
    public fun isEbuStl(bytes: ByteArray): Boolean =
        bytes.size >= HEADER_BYTES && bytes.ascii(3, 3) == "STL" && bytes.ascii(6, 2).all { it in '0'..'9' }

    /**
     * The cues of [bytes], sorted by start time, or none for a file that is not EBU STL. Never throws on malformed input.
     *
     * The times of the file are those of the programme's tape, which often starts at ten hours. The start that the header
     * names is taken off, unless most of the subtitles come before it, which means that the header is wrong.
     * A file with more than 100,000 blocks keeps the first 100,000.
     */
    public fun parse(bytes: ByteArray): List<SubtitleCue.Text> {
        if (!isEbuStl(bytes)) return emptyList()
        val header = Header(bytes)
        val subtitles = subtitles(bytes, header).sortedBy { it.start }
        if (subtitles.isEmpty()) return emptyList()
        val origin = header.start.takeIf { it <= subtitles[subtitles.size / 2].start } ?: 0L
        // A title card for the operators often stands at zero, before the programme.
        return subtitles.filter { it.start >= origin }.map { subtitle ->
            SubtitleCue.Text(subtitle.start - origin, maxOf(subtitle.start, subtitle.end) - origin, subtitle.spans, subtitle.layout)
        }.closingOpenEnds(SubRipParser.OPEN_CUE_DEFAULT_MICROS)
    }

    private class Header(bytes: ByteArray) {
        val rate: Int = bytes.ascii(6, 2).toInt().takeIf { it in 23..60 } ?: 25
        val letters: String = when (bytes.ascii(12, 2)) {
            "01" -> CYRILLIC
            "02" -> ARABIC
            "03" -> GREEK
            "04" -> HEBREW
            else -> LATIN
        }
        private val teletext: Boolean = bytes.ascii(11, 1).let { it == "1" || it == "2" }

        /** How many rows the places of the text count. */
        val rows: Int = if (teletext) TELETEXT_ROWS else bytes.ascii(253, 2).trim().toIntOrNull()?.takeIf { it > 0 } ?: TELETEXT_ROWS

        /** The start of the programme, in microseconds. */
        val start: Long = bytes.ascii(256, 8).takeIf { it.length == 8 && it.all { digit -> digit in '0'..'9' } }
            ?.chunked(2)?.map { it.toInt() }?.let { (h, m, s, f) -> micros(h, m, s, f, rate) } ?: 0L
    }

    private class Subtitle(val start: Long, val end: Long, val spans: List<StyledSpan>, val layout: CueLayout, val row: Int, val builds: Int)

    /** The blocks of the file as subtitles. A long text takes more than one block, and the last of them says so. */
    private fun subtitles(bytes: ByteArray, header: Header): List<Subtitle> {
        val out = ArrayList<Subtitle>()
        var at = HEADER_BYTES
        var blocks = 0
        var first = -1
        var text = ArrayList<Byte>()
        while (at + BLOCK_BYTES <= bytes.size && blocks++ < MAX_FILE_CUES) {
            val part = bytes.at(at + 3)
            val isComment = bytes.at(at + 15) == 1
            if (part != USER_DATA && !isComment) {
                // A block of another subtitle means that the last one of this was lost.
                if (first >= 0 && !sameSubtitle(bytes, first, at)) {
                    subtitle(bytes, first, text, header)?.let { out += it }
                    first = -1
                }
                if (first < 0) {
                    first = at
                    text = ArrayList()
                }
                if (text.size < MOST_TEXT) for (byte in at + TEXT_AT until at + BLOCK_BYTES) text += bytes[byte]
                if (part == LAST_BLOCK) {
                    subtitle(bytes, first, text, header)?.let { out += it }
                    first = -1
                }
            }
            at += BLOCK_BYTES
        }
        if (first >= 0) subtitle(bytes, first, text, header)?.let { out += it }
        return built(out)
    }

    private fun sameSubtitle(bytes: ByteArray, one: Int, other: Int): Boolean = (0..2).all { bytes[one + it] == bytes[other + it] }

    private fun subtitle(bytes: ByteArray, at: Int, text: List<Byte>, header: Header): Subtitle? {
        val start = time(bytes, at + 5, header.rate) ?: return null
        val rows = rows(text, header.letters)
        val spans = rows.flatMapIndexed { row, spans -> if (row == 0) spans else listOf(spans.first().copy(text = "\n" + spans.first().text)) + spans.drop(1) }
        if (spans.isEmpty()) return null
        val row = bytes.at(at + 13)
        val side = when (bytes.at(at + 14)) {
            1 -> 0
            3 -> 2
            else -> 1
        }
        // The row is that of the first line, and the middle of the text says where it stands.
        val middle = (row - 1 + rows.size / 2f) / header.rows
        val alignment = when {
            middle < 0.35f -> TOP[side]
            middle < 0.6f -> MIDDLE[side]
            else -> BOTTOM[side]
        }
        return Subtitle(start, time(bytes, at + 9, header.rate) ?: start, spans, CueLayout(alignment), row, bytes.at(at + 4))
    }

    /** The subtitles of one that builds up, each with the words before it, and each until the next one adds to it. */
    private fun built(all: List<Subtitle>): List<Subtitle> {
        val out = ArrayList<Subtitle>()
        var before: Subtitle? = null
        for (next in all) {
            val last = before
            if (last == null || next.builds !in BUILDS_ON || next.start < last.start || last.spans.size > MOST_SPANS) {
                out += next
                before = next.takeIf { it.builds == BUILDS_FIRST }
                continue
            }
            val whole = next.spans.joinToString("") { it.text }.startsWith(last.spans.joinToString("") { it.text })
            val spans = if (whole) next.spans else last.spans + StyledSpan(if (next.row > last.row) "\n" else " ") + next.spans
            out[out.lastIndex] = Subtitle(last.start, next.start, last.spans, last.layout, last.row, last.builds)
            val grown = Subtitle(next.start, next.end, spans, last.layout, maxOf(last.row, next.row), next.builds)
            // Two that start at once are one.
            if (next.start == last.start) out[out.lastIndex] = grown else out += grown
            before = grown.takeIf { next.builds != BUILDS_LAST }
        }
        return out
    }

    /** The rows of [text] that hold something to see, each as its runs of one style. */
    private fun rows(text: List<Byte>, letters: String): List<List<StyledSpan>> {
        val rows = ArrayList<List<StyledSpan>>()
        var row = ArrayList<StyledSpan>()
        val run = StringBuilder()
        var style = CueStyle()

        fun endRun() {
            if (run.isNotEmpty()) row += StyledSpan(run.toString(), style)
            run.clear()
        }

        fun space() {
            if (run.isNotEmpty() && run.last() != ' ' || run.isEmpty() && row.isNotEmpty() && !row.last().text.endsWith(' ')) run.append(' ')
        }

        fun restyle(next: CueStyle) {
            if (next == style) return
            endRun()
            style = next
        }

        fun endRow() {
            endRun()
            while (row.isNotEmpty() && row.last().text.isBlank()) row.removeAt(row.lastIndex)
            if (row.isNotEmpty()) {
                row[row.lastIndex] = row.last().let { it.copy(text = it.text.trimEnd()) }
                rows += row
            }
            row = ArrayList()
            // A colour lasts until the end of its row.
            style = style.copy(primaryColor = CueStyle().primaryColor)
        }

        var at = 0
        while (at < text.size) {
            val code = text[at++].toInt() and 0xFF
            when (code) {
                in 0x00..0x07 -> {
                    space()
                    restyle(style.copy(primaryColor = COLOURS[code]))
                }
                // The other marks of teletext, such as double height, take the room of a letter.
                in 0x08..0x1F -> space()
                0x80 -> restyle(style.copy(italic = true))
                0x81 -> restyle(style.copy(italic = false))
                0x82 -> restyle(style.copy(underline = true))
                0x83 -> restyle(style.copy(underline = false))
                0x8A -> endRow()
                END_OF_TEXT -> at = text.size
                in 0x7F..0x9F -> Unit
                ' '.code -> space()
                in 0x21..0x7E -> run.append(code.toChar())
                else -> {
                    val accent = if (letters == LATIN) ACCENTS[code] else null
                    val letter = text.getOrNull(at)?.toInt()?.and(0xFF)
                    when {
                        accent == null -> if (letters[code - FIRST_LETTER] != UNKNOWN) run.append(letters[code - FIRST_LETTER])
                        letter != null && letter in 0x21..0x7E -> {
                            at++
                            accent.appendTo(run, letter.toChar())
                        }
                        // An accent with no letter shows as nothing.
                        else -> Unit
                    }
                }
            }
        }
        endRow()
        return rows
    }

    /** An accent that stands before its letter in the file. [letters] are pairs of a plain letter and the one with the accent. */
    private class Accent(private val mark: Char, private val letters: String) {
        fun appendTo(out: StringBuilder, letter: Char) {
            val at = (letters.indices step 2).firstOrNull { letters[it] == letter }
            if (at != null) out.append(letters[at + 1]) else out.append(letter).append(mark)
        }
    }

    /** The time of four bytes at [at], or null for one that no clock shows. */
    private fun time(bytes: ByteArray, at: Int, rate: Int): Long? {
        val (h, m, s, f) = List(4) { bytes.at(at + it) }
        return if (h > 23 || m > 59 || s > 59 || f >= rate) null else micros(h, m, s, f, rate)
    }

    private fun micros(h: Int, m: Int, s: Int, f: Int, rate: Int): Long = (h * 3600L + m * 60 + s) * 1_000_000 + f * 1_000_000L / rate

    private fun ByteArray.at(index: Int): Int = this[index].toInt() and 0xFF

    private fun ByteArray.ascii(from: Int, count: Int): String = CharArray(count) { at(from + it).toChar() }.concatToString()

    private const val HEADER_BYTES = 1024
    private const val BLOCK_BYTES = 128
    private const val TEXT_AT = 16
    private const val LAST_BLOCK = 0xFF
    private const val USER_DATA = 0xFE
    private const val END_OF_TEXT = 0x8F
    private const val TELETEXT_ROWS = 23

    /** A subtitle may have 240 blocks, and nobody can read more than a few. */
    private const val MOST_TEXT = 8 * 1024
    private const val MOST_SPANS = 200

    /** The marks of a subtitle that starts to build up, adds to one, and ends one. */
    private const val BUILDS_FIRST = 1
    private const val BUILDS_LAST = 3
    private val BUILDS_ON = 2..3

    private val TOP = listOf(CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight)
    private val MIDDLE = listOf(CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight)
    private val BOTTOM = listOf(CueAlignment.BottomLeft, CueAlignment.BottomCenter, CueAlignment.BottomRight)

    /** The eight colours of teletext: black, red, green, yellow, blue, magenta, cyan and white. */
    private val COLOURS = IntArray(8) { code ->
        (0xFF shl 24) or (if (code and 1 != 0) 0xFF0000 else 0) or (if (code and 2 != 0) 0xFF00 else 0) or (if (code and 4 != 0) 0xFF else 0)
    }

    /** The first byte that the tables below hold. The bytes below it are ASCII in each of them. */
    private const val FIRST_LETTER = 0xA0
    private const val UNKNOWN = '\uFFFD'

    // ISO 6937 for Latin, and parts 5 to 8 of ISO 8859.
    private const val LATIN = "\u00A0¡¢£\u0024¥#§¤‘“«←↑→↓°±²³×µ¶·÷’”»¼½¾¿" +
        "\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\u2014¹®©™♪¬¦\uFFFD\uFFFD\uFFFD\uFFFD⅛⅜⅝⅞" +
        "ΩÆÐªĦ\uFFFDĲĿŁØŒºÞŦŊŉĸæđðħıĳŀłøœßþŧŋ\u00AD"
    private const val CYRILLIC = "\u00A0ЁЂЃЄЅІЇЈЉЊЋЌ\u00ADЎЏАБВГДЕЖЗИЙКЛМНОП" +
        "РСТУФХЦЧШЩЪЫЬЭЮЯабвгдежзийклмноп" +
        "рстуфхцчшщъыьэюя№ёђѓєѕіїјљњћќ§ўџ"
    private const val ARABIC = "\u00A0\uFFFD\uFFFD\uFFFD¤\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD،\u00AD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\u061B\uFFFD\uFFFD\uFFFD\u061F" +
        "\uFFFD\u0621\u0622\u0623\u0624\u0625\u0626\u0627\u0628\u0629\u062A\u062B\u062C\u062D\u062E\u062F\u0630\u0631\u0632\u0633\u0634\u0635\u0636\u0637\u0638\u0639\u063A\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD" +
        "\u0640\u0641\u0642\u0643\u0644\u0645\u0646\u0647\u0648\u0649\u064A\u064B\u064C\u064D\u064E\u064F\u0650\u0651\u0652\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD"
    private const val GREEK = "\u00A0‘’£€₯¦§¨©ͺ«¬\u00AD\uFFFD―°±²³΄΅Ά·ΈΉΊ»Ό½ΎΏ" +
        "ΐΑΒΓΔΕΖΗΘΙΚΛΜΝΞΟΠΡ\uFFFDΣΤΥΦΧΨΩΪΫάέήί" +
        "ΰαβγδεζηθικλμνξοπρςστυφχψωϊϋόύώ\uFFFD"
    private const val HEBREW = "\u00A0\uFFFD¢£¤¥¦§¨©×«¬\u00AD®¯°±²³´µ¶·¸¹÷»¼½¾\uFFFD" +
        "\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD‗" +
        "\u05D0\u05D1\u05D2\u05D3\u05D4\u05D5\u05D6\u05D7\u05D8\u05D9\u05DA\u05DB\u05DC\u05DD\u05DE\u05DF\u05E0\u05E1\u05E2\u05E3\u05E4\u05E5\u05E6\u05E7\u05E8\u05E9\u05EA\uFFFD\uFFFD\u200E\u200F\uFFFD"

    private val ACCENTS: Map<Int, Accent> = mapOf(
        0xC1 to Accent('\u0300', "AÀEÈIÌOÒUÙaàeèiìoòuù"),
        0xC2 to Accent('\u0301', "AÁCĆEÉIÍLĹNŃOÓRŔSŚUÚYÝZŹaácćeéiílĺnńoórŕsśuúyýzźgģ"),
        0xC3 to Accent('\u0302', "AÂCĈEÊGĜHĤIÎJĴOÔSŜUÛWŴYŶaâcĉeêgĝhĥiîjĵoôsŝuûwŵyŷ"),
        0xC4 to Accent('\u0303', "AÃIĨNÑOÕUŨaãiĩnñoõuũ"),
        0xC5 to Accent('\u0304', "AĀEĒIĪOŌUŪaāeēiīoōuū"),
        0xC6 to Accent('\u0306', "AĂEĔGĞIĬOŎUŬaăeĕgğiĭoŏuŭ"),
        0xC7 to Accent('\u0307', "CĊEĖGĠIİZŻcċeėgġzż"),
        0xC8 to Accent('\u0308', "AÄEËIÏOÖUÜYŸaäeëiïoöuüyÿ"),
        0xCA to Accent('\u030A', "AÅUŮaåuů"),
        0xCB to Accent('\u0327', "CÇGĢKĶLĻNŅRŖSŞTŢcçgģkķlļnņrŗsştţ"),
        0xCD to Accent('\u030B', "OŐUŰoőuű"),
        0xCE to Accent('\u0328', "AĄEĘIĮUŲaąeęiįuų"),
        0xCF to Accent('\u030C', "CČDĎEĚLĽNŇRŘSŠTŤZŽcčdďeělľnňrřsštťzž"),
    )
}
