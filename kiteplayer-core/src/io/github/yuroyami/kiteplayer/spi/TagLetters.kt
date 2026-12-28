package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.internal.decodeSubtitleBytes
import io.github.yuroyami.kiteplayer.internal.decodeSubtitleBytesAs
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * Gives the tags of one file their right letters, or null when they have them (#1822).
 *
 * An old tagger wrote a title in the code page of its computer and marked it as Latin-1, and FFmpeg
 * then makes one character of each byte. So a text of [texts] whose characters all fit in a byte is
 * taken back to its bytes. Bytes that are valid UTF-8 are read as that. The others of the file are
 * read together, because one short title is often not enough to tell an alphabet: in [encoding] when
 * the app named one, and otherwise in the encoding the bytes are certainly in. When none is certain,
 * the texts stay as they are, except that a control character in the place of a quotation mark or a
 * dash of windows-1252 becomes that mark.
 *
 * [language] is what the file says of its language, and [eastAsian] reads the multi-byte tables, as
 * [SubtitleFileParser.decode] does.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun tagLettersOf(
    texts: Collection<String>,
    encoding: String?,
    language: String?,
    eastAsian: (ByteArray, String) -> String?,
): ((String) -> String)? {
    val legacy = texts.distinct().filter { text -> text.legacyBytes()?.let { it.utf8OrNull() == null } == true }
    val named = encoding ?: legacy.takeIf { it.isNotEmpty() }?.let { charsetOf(it, language, eastAsian) }
    val read: (String) -> String = { text ->
        val bytes = text.legacyBytes()
        when {
            bytes == null -> text
            else -> bytes.utf8OrNull()
                ?: named?.let { decodeSubtitleBytesAs(bytes, it, eastAsian)?.text }
                ?: text.withMarksOfWindows()
        }
    }
    return read.takeIf { texts.any { text -> read(text) != text } }
}

/**
 * The cue sheet [text] of a tag in its right letters (#1882). A ripper put it there as the bytes of the file on disk, also
 * where the tags are UTF-8 by rule, and FFmpeg's reader then made one character of each byte. So it is read as a sheet
 * on disk is: in [encoding] when the app named one, else in the most likely one, certain or not.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun cueSheetLettersOf(
    text: String,
    encoding: String?,
    language: String?,
    eastAsian: (ByteArray, String) -> String?,
): String {
    val bytes = text.legacyBytes() ?: return text
    return encoding?.let { decodeSubtitleBytesAs(bytes, it, eastAsian)?.text }
        ?: decodeSubtitleBytes(bytes, language, eastAsian = eastAsian).text
}

/** The encoding that [texts] are certainly in, or null. */
private fun charsetOf(texts: List<String>, language: String?, eastAsian: (ByteArray, String) -> String?): String? {
    // "Sinfonia nº 9" and "© 1996" say nothing of the alphabet, and their signs are letters in another one.
    val together = texts.joinToString("\n").replace(NUMBER_SIGN, "$1o").withoutSigns()
    val guess = decodeSubtitleBytes(together.legacyBytes() ?: return null, language, eastAsian = eastAsian)
    if (!guess.confident || guess.charset.startsWith("UTF")) return null
    if (guess.charset in CENTRAL_EUROPEAN && language == null && restsOnONordic(together, guess.text)) return null
    // No language has both the Romanian letter and one of the two Hungarian ones. Portuguese and Estonian have what they were.
    if (guess.charset in CENTRAL_EUROPEAN && guess.text.any { it in "\u0102\u0103" } && guess.text.any { it in "\u0150\u0151\u0170\u0171" }) return null
    return guess.charset
}

/**
 * Whether [read], the Central European reading of [text], changes nothing but the letter of "Jørn" into the one
 * of "Dvořák". An acute vowel in the same word speaks for Czech, and Danish and Norwegian have no such words.
 */
private fun restsOnONordic(text: String, read: String): Boolean {
    if (read.length != text.length) return false
    if (text.indices.any { text[it] != read[it] && text[it] !in "øØ" }) return false
    return text.split(WORD_END).none { word -> word.any { it in "øØ" } && word.any { it in "áéíýÁÉÍÝ" } }
}

private val WORD_END = Regex("[^\\p{L}]+")

/** The sign of "nº 9" and "1ª", which no letter follows. No lookbehind, which Safari has only from 16.4. */
private val NUMBER_SIGN = Regex("([nN0-9])[\u00BA\u00AA](?![\\p{L}])")

/** Signs that a title uses on their own, where no letter of any alphabet stands: © ® £ § ° ± · « » and more. */
private const val SIGNS = "\u00A2\u00A3\u00A5\u00A7\u00A9\u00AB\u00AC\u00AE\u00B0\u00B1\u00B6\u00B7\u00BB\u00D7\u00F7"

/** This text with a full stop for each of [SIGNS] that touches no letter and no other byte above ASCII. */
private fun String.withoutSigns(): String {
    fun touches(at: Int) = getOrNull(at)?.let { it.isLetter() || it.code >= 0x40 } == true
    return CharArray(length) { if (this[it] in SIGNS && !touches(it - 1) && !touches(it + 1)) '.' else this[it] }.concatToString()
}

private val CENTRAL_EUROPEAN = setOf("windows-1250", "ISO-8859-2")

/** The bytes this text was made of, one for each character, or null when it is ASCII or was not made so. */
private fun String.legacyBytes(): ByteArray? =
    if (all { it.code < 0x100 } && any { it.code > 0x7F }) ByteArray(length) { this[it].code.toByte() } else null

private fun ByteArray.utf8OrNull(): String? =
    try {
        decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }

/** The characters from U+0080 to U+009F as windows-1252 has them. No title holds the control characters of Latin-1. */
private fun String.withMarksOfWindows(): String {
    if (none { it.code in 0x80..0x9F }) return this
    return buildString(length) {
        for (char in this@withMarksOfWindows) {
            append(if (char.code in 0x80..0x9F) WINDOWS_MARKS[char.code - 0x80] else char)
        }
    }
}

private const val WINDOWS_MARKS =
    "\u20AC\u0081\u201A\u0192\u201E\u2026\u2020\u2021\u02C6\u2030\u0160\u2039\u0152\u008D\u017D\u008F" +
        "\u0090\u2018\u2019\u201C\u201D\u2022\u2013\u2014\u02DC\u2122\u0161\u203A\u0153\u009D\u017E\u0178"
