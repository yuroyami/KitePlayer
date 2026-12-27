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

/** The encoding that [texts] are certainly in, or null. */
private fun charsetOf(texts: List<String>, language: String?, eastAsian: (ByteArray, String) -> String?): String? {
    val together = texts.joinToString("\n")
    val guess = decodeSubtitleBytes(checkNotNull(together.legacyBytes()), language, eastAsian = eastAsian)
    return guess.charset.takeIf { guess.confident && !it.startsWith("UTF") }
}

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
