package io.github.yuroyami.kiteplayer.internal

/**
 * The text frames of the ID3 [tag], version 2.2, 2.3 or 2.4, by their identifier, a `TXXX` frame under
 * `TXXX:` and its description (#1416). A tag that is cut short gives the frames before the cut. A
 * compressed or encrypted frame is left out.
 */
internal fun id3Texts(tag: ByteArray): Map<String, String> {
    if (tag.size < 10 || tag[0] != 'I'.code.toByte() || tag[1] != 'D'.code.toByte() || tag[2] != '3'.code.toByte()) return emptyMap()
    val version = tag[3].toInt() and 0xFF
    if (version !in 2..4) return emptyMap()
    val flags = tag[5].toInt() and 0xFF
    val end = minOf(tag.size.toLong(), 10L + synchsafe(tag, 6)).toInt()
    var body = tag.copyOfRange(10, end)
    // Version 2.4 marks each frame instead of the whole tag.
    if (flags and 0x80 != 0 && version < 4) body = resynchronised(body)
    var at = 0
    if (flags and 0x40 != 0 && version > 2) {
        if (body.size < 4) return emptyMap()
        // The size of the extended header counts itself in version 2.4 only.
        at = if (version == 4) synchsafe(body, 0).toInt() else (big(body, 0, 4) + 4).coerceAtMost(body.size.toLong()).toInt()
    }
    val texts = LinkedHashMap<String, String>()
    val idSize = if (version == 2) 3 else 4
    val headerSize = if (version == 2) 6 else 10
    while (at in 0..body.size - headerSize && body[at] != 0.toByte()) {
        val id = body.decodeToString(at, at + idSize)
        if (id.any { it !in 'A'..'Z' && it !in '0'..'9' }) break
        val size = when (version) {
            2 -> big(body, at + 3, 3)
            3 -> big(body, at + 4, 4)
            else -> synchsafe(body, at + 4)
        }
        val from = at + headerSize
        if (size > body.size - from) break
        at = from + size.toInt()
        if (id[0] != 'T') continue
        val format = if (version == 2) 0 else body[from - 1].toInt() and 0xFF
        val text = when (version) {
            2 -> body.copyOfRange(from, at)
            3 -> if (format and 0xC0 != 0) continue else body.copyOfRange(minOf(from + if (format and 0x20 != 0) 1 else 0, at), at)
            else -> {
                if (format and 0x0C != 0) continue
                val skipped = (if (format and 0x40 != 0) 1 else 0) + if (format and 0x01 != 0) 4 else 0
                val raw = body.copyOfRange(minOf(from + skipped, at), at)
                if (format and 0x02 != 0) resynchronised(raw) else raw
            }
        }
        if (text.isEmpty()) continue
        val values = decoded(text)
        if (id == "TXXX" || id == "TXX") {
            val description = values.first()
            texts[if (description.isEmpty()) id else "$id:$description"] = values.drop(1).joinToString("; ")
        } else {
            texts[id] = values.joinToString("; ")
        }
    }
    return texts
}

/** The strings of a text frame's [body], whose first byte names their encoding, without the ends of the list. */
private fun decoded(body: ByteArray): List<String> {
    val text = when (body[0].toInt()) {
        0 -> CharArray(body.size - 1) { (body[it + 1].toInt() and 0xFF).toChar() }.concatToString()
        1, 2 -> return utf16(body)
        else -> body.decodeToString(1)
    }
    return text.trimEnd('\u0000').split('\u0000')
}

/** The UTF-16 strings after the first byte of [body]. Each one may have a byte order mark of its own. */
private fun utf16(body: ByteArray): List<String> {
    var little = false
    val text = StringBuilder()
    for (at in 1 until body.size - 1 step 2) {
        val first = body[at].toInt() and 0xFF
        val second = body[at + 1].toInt() and 0xFF
        when {
            first == 0xFF && second == 0xFE -> little = true
            first == 0xFE && second == 0xFF -> little = false
            else -> text.append((if (little) (second shl 8) or first else (first shl 8) or second).toChar())
        }
    }
    return text.trimEnd('\u0000').split('\u0000')
}

/** [bytes] without the zero that unsynchronisation puts after each 0xFF. */
private fun resynchronised(bytes: ByteArray): ByteArray {
    val out = ByteArray(bytes.size)
    var filled = 0
    for (index in bytes.indices) {
        if (bytes[index] == 0.toByte() && index > 0 && bytes[index - 1] == 0xFF.toByte()) continue
        out[filled++] = bytes[index]
    }
    return out.copyOf(filled)
}

/** Four bytes of seven bits each. */
private fun synchsafe(bytes: ByteArray, at: Int): Long =
    (0 until 4).fold(0L) { value, index -> (value shl 7) or (bytes[at + index].toLong() and 0x7F) }

private fun big(bytes: ByteArray, at: Int, count: Int): Long =
    (0 until count).fold(0L) { value, index -> (value shl 8) or (bytes[at + index].toLong() and 0xFF) }
