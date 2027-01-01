package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.unit.IntSize

/**
 * Whether the picture in [bytes] is small enough to decode and draw. Android throws in the drawing pass for a
 * bitmap over 100 MB, and a file of a few kilobytes can hold one. A picture whose size cannot be read does not fit.
 */
internal fun fitsInMemory(bytes: ByteArray): Boolean {
    val size = pictureSize(bytes) ?: return false
    return size.width > 0 && size.height > 0 && size.width.toLong() * size.height <= MAX_PIXELS
}

/** 100 MB at four bytes for each pixel, the limit of Android before version 16. */
private const val MAX_PIXELS = 25L * 1024 * 1024

/** The size in pixels that the header of a PNG, JPEG, GIF, WebP, BMP, AVIF or HEIC file states, or null. */
internal fun pictureSize(bytes: ByteArray): IntSize? = when {
    bytes.has(0, "\u0089PNG") -> sized(bytes, 24) { IntSize(big32(16), big32(20)) }
    bytes.has(0, "\u00FF\u00D8") -> jpegSize(bytes)
    bytes.has(0, "GIF8") -> sized(bytes, 10) { IntSize(little16(6), little16(8)) }
    bytes.has(0, "RIFF") && bytes.has(8, "WEBP") -> webpSize(bytes)
    // The height of a BMP is negative when its rows go down.
    bytes.has(0, "BM") -> sized(bytes, 26) { IntSize(little32(18), little32(22).let { if (it < 0) -it else it }) }
    bytes.has(4, "ftyp") -> heifSize(bytes)
    else -> null
}

private fun jpegSize(bytes: ByteArray): IntSize? {
    var at = 2
    while (at + 9 < bytes.size) {
        if (bytes.byte(at) != 0xFF) return null
        val marker = bytes.byte(at + 1)
        when {
            marker == 0xFF -> at++
            // A frame header: C0 to CF, without the three that are tables.
            marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC ->
                return IntSize(bytes.big16(at + 7), bytes.big16(at + 5))
            marker == 0x01 || marker in 0xD0..0xD8 -> at += 2
            else -> at += 2 + bytes.big16(at + 2).coerceAtLeast(2)
        }
    }
    return null
}

private fun webpSize(bytes: ByteArray): IntSize? = sized(bytes, 30) {
    when {
        has(12, "VP8 ") -> IntSize(little16(26) and 0x3FFF, little16(28) and 0x3FFF)
        has(12, "VP8L") -> little32(21).let { IntSize((it and 0x3FFF) + 1, (it ushr 14 and 0x3FFF) + 1) }
        has(12, "VP8X") -> IntSize((little32(24) and 0xFFFFFF) + 1, (little32(26) ushr 8) + 1)
        else -> null
    }
}

/** The largest `ispe` property of the file: a picture made of tiles states the size of a tile too. */
private fun heifSize(bytes: ByteArray): IntSize? {
    var largest: IntSize? = null
    for (at in 0..minOf(bytes.size - 16, HEIF_HEADER_BYTES)) {
        if (!bytes.has(at, "ispe")) continue
        val size = IntSize(bytes.big32(at + 8), bytes.big32(at + 12))
        if (size.width <= 0 || size.height <= 0) return null
        val known = largest
        if (known == null || size.width.toLong() * size.height > known.width.toLong() * known.height) largest = size
    }
    return largest
}

/** The properties stand in front of the picture data. */
private const val HEIF_HEADER_BYTES = 1 shl 20

private inline fun sized(bytes: ByteArray, needed: Int, read: ByteArray.() -> IntSize?): IntSize? =
    if (bytes.size < needed) null else bytes.read()

/** Whether the characters of [text], each one byte, stand at [at]. */
private fun ByteArray.has(at: Int, text: String): Boolean =
    at + text.length <= size && text.indices.all { byte(at + it) == text[it].code }

private fun ByteArray.byte(at: Int): Int = this[at].toInt() and 0xFF
private fun ByteArray.big16(at: Int): Int = (byte(at) shl 8) or byte(at + 1)
private fun ByteArray.big32(at: Int): Int = (big16(at) shl 16) or big16(at + 2)
private fun ByteArray.little16(at: Int): Int = byte(at) or (byte(at + 1) shl 8)
private fun ByteArray.little32(at: Int): Int = little16(at) or (little16(at + 2) shl 16)
