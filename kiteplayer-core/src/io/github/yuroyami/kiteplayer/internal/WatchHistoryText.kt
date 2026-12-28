package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KeptTrack
import io.github.yuroyami.kiteplayer.KeptTracks
import io.github.yuroyami.kiteplayer.WatchEntry
import kotlin.time.Duration.Companion.milliseconds

/**
 * The text of a [io.github.yuroyami.kiteplayer.WatchHistory] (#1683): a first line with its version, and a line for each
 * entry with its fields behind tabs, as `name=value`. A reader leaves out a field and a line that it does not know, so a file
 * of a later version is no error.
 */
internal object WatchHistoryText {
    private const val HEAD = "kite-history 1"

    fun write(entries: List<WatchEntry>): String = buildString {
        append(HEAD).append('\n')
        for (entry in entries) {
            val fields = listOfNotNull(
                "key" to entry.key,
                "at" to entry.position.inWholeMilliseconds.toString(),
                "of" to entry.duration.inWholeMilliseconds.toString(),
                "when" to entry.watchedAtMillis.toString(),
                ("seen" to "1").takeIf { entry.isSeen },
                ("speed" to entry.speed.toString()).takeIf { entry.speed != 1.0 },
                entry.title?.let { "title" to it },
                ("tracks" to "1").takeIf { entry.tracks != null },
                entry.tracks?.audio?.let { "audio" to it.text() },
                entry.tracks?.subtitle?.let { "subtitle" to it.text() },
                ("off" to "1").takeIf { entry.tracks?.subtitlesOff == true },
            )
            fields.joinTo(this, "\t") { (name, value) -> "$name=${escaped(value)}" }
            append('\n')
        }
    }

    fun read(text: String): List<WatchEntry> = text.lineSequence().drop(1).mapNotNull(::entry).toList()

    private fun entry(line: String): WatchEntry? {
        val fields = line.split('\t').associate { it.substringBefore('=') to plain(it.substringAfter('=', "")) }
        val audio = fields["audio"]?.let(::track)
        val subtitle = fields["subtitle"]?.let(::track)
        return WatchEntry(
            key = fields["key"] ?: return null,
            position = (fields["at"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null).milliseconds,
            duration = (fields["of"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null).milliseconds,
            watchedAtMillis = fields["when"]?.toLongOrNull() ?: return null,
            isSeen = "seen" in fields,
            tracks = if ("tracks" in fields) KeptTracks(audio, subtitle, "off" in fields && subtitle == null) else null,
            speed = fields["speed"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0,
            title = fields["title"],
        )
    }

    /** The marks of a track, then a colon, then its language. */
    private fun KeptTrack.text(): String = buildString {
        if (isCommentary) append('c')
        if (isAccessibility) append('a')
        if (isForced) append('f')
        append(':').append(language.orEmpty())
    }

    private fun track(text: String): KeptTrack {
        val marks = text.substringBefore(':')
        return KeptTrack(text.substringAfter(':', "").ifEmpty { null }, 'c' in marks, 'a' in marks, 'f' in marks)
    }

    private fun escaped(value: String): String =
        value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun plain(value: String): String = buildString {
        var at = 0
        while (at < value.length) {
            val char = value[at++]
            if (char != '\\' || at == value.length) append(char) else when (val next = value[at++]) {
                't' -> append('\t')
                'n' -> append('\n')
                'r' -> append('\r')
                else -> append(next)
            }
        }
    }
}
