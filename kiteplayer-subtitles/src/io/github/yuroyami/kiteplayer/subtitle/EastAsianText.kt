package io.github.yuroyami.kiteplayer.subtitle

/**
 * Decodes the multi-byte East Asian encodings that subtitle files still arrive in.
 *
 * Shift_JIS, EUC-JP, GBK, Big5 and EUC-KR, each decoded the way the WHATWG Encoding Standard says a
 * browser decodes it. On the web the browser's own decoder reads them, and the tables stay out of the
 * download (#1923). Everywhere else they come from tables generated out of the standard's own index
 * files, because most targets have no decoder of their own for these, and the platforms that have one
 * disagree with each other on some codes. So a file reads the same on every target, except in Node,
 * whose decoders of Big5 and EUC-KR lack the codes that the standard adds to them.
 *
 * GBK is read with the standard's gb18030 decoder, which also reads the four-byte sequences of
 * GB18030. Big5 includes the Hong Kong supplementary characters. A byte sequence that the encoding
 * cannot read becomes U+FFFD.
 */
public object EastAsianText {

    /**
     * Decodes [bytes] as [encoding], or answers null when [encoding] is not one of the five.
     *
     * The names are `Shift_JIS`, `EUC-JP`, `GBK`, `Big5` and `EUC-KR`, as the standard spells them,
     * in any letter case. The engine's detector names the encoding with one of them.
     */
    public fun decode(bytes: ByteArray, encoding: String): String? {
        val label = encoding.lowercase()
        return if (label in ENCODINGS) decodeEastAsian(bytes, label) else null
    }
}

private val ENCODINGS = setOf("shift_jis", "euc-jp", "gbk", "big5", "euc-kr")

/** Decodes [bytes] as [label], one of the five names in small letters. */
internal expect fun decodeEastAsian(bytes: ByteArray, label: String): String
