package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/** See [io.github.yuroyami.kiteplayer.Chapters.parse] (#1682). */
internal fun parseChapterText(text: String, base: String): List<Chapter>? {
    val whole = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    val chapters = when {
        whole.trimStart().startsWith("{") -> podcastChapters(whole, base)
        whole.startsWith("WEBVTT") -> vttChapters(whole.split('\n'))
        else -> whole.split('\n').mapNotNull(::lineChapter).takeIf { it.isNotEmpty() }
    }
    return chapters?.inOrder()
}

/**
 * This list as the player shows it: sorted by start and numbered, with one chapter for each start. A
 * chapter with no end, or with one that is not after its start, ends where the next one starts.
 */
internal fun List<Chapter>.inOrder(): List<Chapter> {
    val sorted = filter { it.start >= Duration.ZERO && it.start.isFinite() }.sortedBy { it.start }.distinctBy { it.start }
    return sorted.mapIndexed { index, chapter ->
        val end = chapter.end?.takeIf { it > chapter.start && it.isFinite() } ?: sorted.getOrNull(index + 1)?.start
        chapter.copy(index = index, end = end)
    }
}

/** The app's own chapters, and those of [file] too when [keepsFile]. The app's wins where both start at one time. */
internal fun List<Chapter>.over(file: List<Chapter>, keepsFile: Boolean): List<Chapter> = when {
    isEmpty() -> file
    keepsFile -> (this + file).inOrder()
    else -> inOrder()
}

@OptIn(KitePlayerInternalApi::class)
private fun podcastChapters(text: String, base: String): List<Chapter>? {
    val root = try {
        parseJsonText(text)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val entries = (root as? Map<*, *>)?.get("chapters") as? List<*> ?: return null
    return entries.mapNotNull { entry ->
        val fields = entry as? Map<*, *> ?: return@mapNotNull null
        if (fields["toc"] == false) return@mapNotNull null
        fun seconds(name: String): Duration? = when (val value = fields[name]) {
            is Double -> value.takeIf { it.isFinite() }?.seconds
            // The specification says a number, and some writers put it in quotes.
            is String -> value.toDoubleOrNull()?.takeIf { it.isFinite() }?.seconds
            else -> null
        }
        fun words(name: String): String? = (fields[name] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        fun address(name: String): String? = words(name)?.let { if (base.isEmpty()) it else Playlists.resolve(base, it) }
        Chapter(
            start = seconds("startTime") ?: return@mapNotNull null,
            end = seconds("endTime"),
            title = words("title"),
            imageUri = address("img"),
            link = address("url"),
        )
    }
}

private fun vttChapters(lines: List<String>): List<Chapter> {
    val chapters = ArrayList<Chapter>()
    var at = 1
    while (at < lines.size) {
        val line = lines[at++]
        val arrow = line.indexOf("-->")
        if (arrow < 0) continue
        val start = vttTime(line.substring(0, arrow).trim())
        val end = vttTime(line.substring(arrow + 3).trim().substringBefore(' ').substringBefore('\t'))
        val title = ArrayList<String>()
        while (at < lines.size && lines[at].isNotBlank()) title += lines[at++].trim()
        if (start == null) continue
        chapters += Chapter(
            start = start.microseconds,
            end = end?.microseconds,
            title = plainVtt(title.joinToString(" ")).takeIf { it.isNotEmpty() },
        )
    }
    return chapters
}

/** The words of a cue, with no tags and with its character references read. */
private fun plainVtt(text: String): String = text.replace(Regex("<[^>]*>"), "")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&lrm;", "").replace("&rlm;", "")
    .replace("&amp;", "&").trim()

private const val TIME = "(?:(\\d{1,3}):)?(\\d{1,3}):(\\d{2})(?:\\.(\\d{1,6}))?(?![\\w:])"

/** Marks people put around and after a time. The two after the hyphen are the longer dashes. */
private const val MARKS = "[\\s()\\[\\]\\-\u2012-\u2015*\u2022|:.,>]*"

private val CHAPTER_LINE = Regex("^[\\s(\\[*\u2022\\-]*$TIME(?:[\\s)\\]]*[\\-\u2012-\u2015][\\s(\\[]*$TIME)?$MARKS(.*)$")

/** The chapter that [line] names, or null for a line that does not begin with a time. */
private fun lineChapter(line: String): Chapter? {
    val parts = CHAPTER_LINE.find(line)?.groupValues ?: return null
    val start = lineTime(parts, 1) ?: return null
    return Chapter(
        start = start,
        end = lineTime(parts, 5),
        title = parts[9].trim().takeIf { it.isNotEmpty() },
    )
}

/** The time in four groups from [at]: hours, minutes, seconds and a fraction. Null when it is none. */
private fun lineTime(parts: List<String>, at: Int): Duration? {
    val seconds = parts[at + 2].toIntOrNull()?.takeIf { it < 60 } ?: return null
    val minutes = parts[at + 1].toInt()
    // An hour's minutes stay under sixty, and a time with no hour may count ninety of them.
    if (parts[at].isNotEmpty() && minutes >= 60) return null
    val whole = (parts[at].toIntOrNull() ?: 0) * 3600L + minutes * 60L + seconds
    return whole.seconds + parts[at + 3].padEnd(6, '0').toLong().microseconds
}
