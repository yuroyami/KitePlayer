package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/** The option of FFmpeg's MP4 reader that takes the keys of [MediaItem.drm], by key id. */
internal const val DECRYPTION_KEYS: String = "decryption_keys"

/** Whether the app gave [MediaItem.drm] a key at all. Without one, FFmpeg names no missing key. */
internal val MediaItem.hasKeys: Boolean get() = drm?.keys?.isNotEmpty() == true

/**
 * The key ids that FFmpeg's MP4 reader said it has no key for (#1514).
 *
 * Its read fails with a bare "operation not permitted", and only its log line names the id. FFmpeg
 * logs on the thread that reads, before the read returns, so a caller takes a [mark] before a read
 * and asks [since] after one that failed. Another player can add a line in between, and two ids then
 * answer null rather than a guess.
 */
internal object MissingKeys {
    private class Heard(val count: Long, val last: List<String>)

    private val heard = atomic(Heard(0L, emptyList()))

    /** Takes in one log line of FFmpeg. */
    fun hear(line: String) {
        val id = keyIdIn(line) ?: return
        heard.update { Heard(it.count + 1, (it.last + id).takeLast(KEPT)) }
    }

    /** Where the lines are now, for [since]. */
    fun mark(): Long = heard.value.count

    /** The ids named after [mark]. */
    fun since(mark: Long): Set<String> = heard.value.let { now ->
        now.last.takeLast((now.count - mark).coerceIn(0L, KEPT.toLong()).toInt()).toSet()
    }

    /** The key id that [line] says is missing, or null for any other line. */
    fun keyIdIn(line: String): String? =
        line.substringAfter(LINE, "").trim().takeIf { it.length == 32 && it.all { digit -> digit in '0'..'9' || digit in 'a'..'f' } }

    private const val LINE = "unable to find KID "
    private const val KEPT = 16
}

/**
 * This failed open of [item] as the key it lacks, or null when a key is not what it lacks. Only
 * FFmpeg's own line says so, because a file that may not be read fails with the same error.
 */
internal fun FFmpegException.asMissingKey(item: MediaItem): PlaybackException? {
    if (!item.hasKeys) return null
    val ids = logged.mapNotNull { MissingKeys.keyIdIn(it.message) }.toSet()
    if (ids.isEmpty()) return null
    return PlaybackException(PlaybackError.DrmKeyMissing(item.uri, ids.singleOrNull()))
}
