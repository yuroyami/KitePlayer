@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.subtitle

/** The browser's decoder is the one the standard describes, and it has the tables already. */
internal actual fun decodeEastAsian(bytes: ByteArray, label: String): String {
    val text = decodeLatin1As(label, CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString())
    return if (label == "big5") text.withLettersAndMarks() else text
}

/**
 * Four codes of Big5 are a letter and a combining mark. Chrome gives a control character and half a surrogate pair for
 * them, which no other code gives.
 */
private fun String.withLettersAndMarks(): String {
    var text = this
    for ((wrongLetter, letter) in listOf('\u0093' to '\u00CA', '\u00B3' to '\u00EA')) {
        for ((wrongMark, mark) in listOf('\uDF04' to '\u0304', '\uDF0C' to '\u030C')) text = text.replace("$wrongLetter$wrongMark", "$letter$mark")
    }
    return text
}

/** Decodes a text that holds one byte in each character. */
private fun decodeLatin1As(label: String, bytes: String): String =
    js("new TextDecoder(label).decode(Uint8Array.from(bytes, function (c) { return c.charCodeAt(0); }))")
