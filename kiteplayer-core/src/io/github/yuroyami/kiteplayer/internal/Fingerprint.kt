package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaFingerprint
import io.github.yuroyami.kiteplayer.MediaIo

/** How much of each end of a file the hash of the subtitle sites covers. */
internal const val FINGERPRINT_PART: Int = 64 * 1024

/**
 * The fingerprint of the file behind this reader (#1633), or null for one that has none: a stream, a file that cannot be
 * sought or is smaller than two parts, and a playlist, whose bytes say nothing about the film. A file whose ends are
 * filled with one pattern is one that is not downloaded yet. The sites refuse the hash of such a file, because it would
 * match the wrong films.
 *
 * [read] reads as [MediaIo.read] does, and may bound the wait.
 */
internal suspend fun MediaIo.fingerprint(read: suspend (into: ByteArray, offset: Int) -> Int): MediaFingerprint? {
    val size = size ?: return null
    if (!seekable || size < 2 * FINGERPRINT_PART) return null
    var sum = 0L
    for (from in longArrayOf(0, size - FINGERPRINT_PART)) {
        seek(from)
        val part = ByteArray(FINGERPRINT_PART)
        var filled = 0
        while (filled < part.size) {
            val count = read(part, filled)
            if (count < 0) return null
            filled += count
        }
        if (repeatsOneWord(part) || from == 0L && listsAStream(part)) return null
        sum += sumOfWords(part)
    }
    if (sum == 0L) return null
    return MediaFingerprint((sum + size).toULong().toString(16).padStart(16, '0'), size)
}

/** The sum of [bytes] as little endian 64 bit numbers, without the carry. */
private fun sumOfWords(bytes: ByteArray): Long {
    var sum = 0L
    for (at in bytes.indices step 8) {
        var word = 0L
        for (byte in 7 downTo 0) word = (word shl 8) or (bytes[at + byte].toLong() and 0xFF)
        sum += word
    }
    return sum
}

/** Whether [bytes] are the same eight bytes again and again. */
private fun repeatsOneWord(bytes: ByteArray): Boolean = (8 until bytes.size).all { bytes[it] == bytes[it - 8] }

/** Whether a file that begins with [head] is an HLS playlist or an XML manifest. */
private fun listsAStream(head: ByteArray): Boolean {
    val start = head.decodeToString(0, 64).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return start.startsWith("#EXTM3U") || start.startsWith("<?xml") || start.startsWith("<MPD") || start.startsWith("<SmoothStreamingMedia")
}

/** The last part of the address [uri] without its ending, as a title for a film that has none, or null. */
internal fun titleFromName(uri: String): String? =
    (localPathOf(uri) ?: uri.substringBefore('?').substringBefore('#')).replace('\\', '/').trimEnd('/').substringAfterLast('/')
        .substringBeforeLast('.').takeIf { it.isNotBlank() }

/** The season and the episode that a name such as `Show.S02E05.mkv` or `Show 2x05` says, or null. */
internal fun episodeIn(name: String): Pair<Int, Int>? {
    val found = SEASON_EPISODE.find(name) ?: CROSS_EPISODE.find(name) ?: return null
    return found.groupValues[1].toInt() to found.groupValues[2].toInt()
}

private val SEASON_EPISODE = Regex("(?:^|[^A-Za-z0-9])[Ss]([0-9]{1,2})[ ._-]?[Ee]([0-9]{1,4})(?![0-9])")

/** Two digits for the episode, so the shape of a picture such as `16x9` is none. */
private val CROSS_EPISODE = Regex("(?:^|[^A-Za-z0-9])([0-9]{1,2})x([0-9]{2,3})(?![A-Za-z0-9])")
