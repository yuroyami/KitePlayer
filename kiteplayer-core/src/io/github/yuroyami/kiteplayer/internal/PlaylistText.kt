@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlin.time.Duration.Companion.microseconds

/** The text work of [io.github.yuroyami.kiteplayer.Playlists] (#490), with no I/O. */
internal object PlaylistText {

    fun parse(text: String, base: String): List<MediaItem>? = entries(text, base)?.map { it.item }

    /** [parse] with the attributes an M3U list gives each item (#1258). No other list has any. */
    fun entries(text: String, base: String): List<PlaylistEntry>? {
        val body = text.removePrefix("\uFEFF")
        val start = body.trimStart()
        return when {
            start.startsWith("[playlist]", ignoreCase = true) -> pls(body, base).map { PlaylistEntry(it) }
            // Markup is XSPF or nothing, whatever prefix its elements carry (#490).
            start.startsWith("<") -> XspfReader.read(body, base)?.map { PlaylistEntry(it) }
            isCueSheet(body) -> cueSheet(body, base).map { PlaylistEntry(it) }
            else -> m3u(body, base)
        }
    }

    /**
     * An M3U list, or null for an HLS playlist, which always carries `#EXT-X-` tags, and for text
     * that is no list, such as a page of markup.
     */
    private fun m3u(text: String, base: String): List<PlaylistEntry>? {
        val entries = mutableListOf<PlaylistEntry>()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        val headers = mutableMapOf<String, String>()
        val attributes = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-", ignoreCase = true) -> return null
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    title = extinfTitle(line)
                    extinfAttributes(line, attributes)
                }
                line.startsWith("#EXTART:", ignoreCase = true) -> artist = line.substringAfter(':').trim().ifEmpty { null }
                line.startsWith("#EXTALB:", ignoreCase = true) -> album = line.substringAfter(':').trim().ifEmpty { null }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> vlcOption(line.substringAfter(':'))?.let { (key, value) -> headers[key] = value }
                line.startsWith("#EXTGRP:", ignoreCase = true) ->
                    line.substringAfter(':').trim().takeIf { it.isNotEmpty() && "group-title" !in attributes }?.let { attributes["group-title"] = it }
                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val name = line.substringAfter(':').substringBefore('=').trim().lowercase()
                    if (name.isNotEmpty() && '=' in line) attributes[name] = line.substringAfter('=').trim()
                }
                line.startsWith("#") -> Unit
                line.startsWith("<") -> return null
                else -> {
                    val (address, barred) = splitAtBar(line, base)
                    entries += PlaylistEntry(
                        MediaItem(
                            uri = playlistAddress(base, address),
                            title = title,
                            artist = artist,
                            album = album,
                            headers = headers + barred,
                        ),
                        attributes.toMap(),
                    )
                    attributes.clear()
                    title = null
                    artist = null
                    album = null
                    headers.clear()
                }
            }
        }
        return entries.takeIf { it.isNotEmpty() }
    }

    /**
     * [line] as its address and the request headers behind a bar, `address|Name=value&Name=value`
     * with percent-encoded values, as Kodi writes them (#1258). Only a server's address is split, and
     * only when what follows the bar has that form, because a file name may hold a bar.
     */
    private fun splitAtBar(line: String, base: String): Pair<String, Map<String, String>> {
        val bar = line.lastIndexOf('|')
        if (bar <= 0) return line to emptyMap()
        val address = line.substring(0, bar)
        val resolved = playlistAddress(base, address)
        if (!resolved.startsWith("http://", ignoreCase = true) && !resolved.startsWith("https://", ignoreCase = true)) {
            return line to emptyMap()
        }
        val headers = LinkedHashMap<String, String>()
        for (pair in line.substring(bar + 1).split('&')) {
            val name = pair.substringBefore('=').trim()
            if ('=' !in pair || name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return line to emptyMap()
            headers[name] = percentDecoded(pair.substringAfter('=')).filter { it >= ' ' }
        }
        return address to headers
    }

    /** [text] with its percent escapes read as UTF-8. An escape that is none stays as it is. */
    private fun percentDecoded(text: String): String {
        if ('%' !in text) return text
        val bytes = text.encodeToByteArray()
        val into = ByteArray(bytes.size)
        var length = 0
        var at = 0
        while (at < bytes.size) {
            val code = if (bytes[at] == '%'.code.toByte() && at + 2 < bytes.size) {
                val high = bytes[at + 1].toInt().toChar().digitToIntOrNull(16)
                val low = bytes[at + 2].toInt().toChar().digitToIntOrNull(16)
                if (high != null && low != null) high * 16 + low else null
            } else {
                null
            }
            into[length++] = code?.toByte() ?: bytes[at]
            at += if (code != null) 3 else 1
        }
        return into.decodeToString(0, length)
    }

    /** Adds the `name="value"` attributes of an `#EXTINF` line, before its title, to [into]. */
    private fun extinfAttributes(line: String, into: MutableMap<String, String>) {
        var at = line.indexOf(':') + 1
        while (at < line.length && line[at] != ',') {
            if (!line[at].isLetter()) {
                at++
                continue
            }
            val start = at
            while (at < line.length && (line[at].isLetterOrDigit() || line[at] == '-' || line[at] == '_')) at++
            val name = line.substring(start, at).lowercase()
            if (at >= line.length || line[at] != '=') continue
            at++
            val quoted = at < line.length && line[at] == '"'
            if (quoted) at++
            val from = at
            while (at < line.length && (if (quoted) line[at] != '"' else line[at] != ' ' && line[at] != ',')) at++
            into[name] = line.substring(from, at)
            if (quoted && at < line.length) at++
        }
    }

    /** The title of an `#EXTINF` line: what follows its first comma outside quotes, or null. */
    private fun extinfTitle(line: String): String? {
        var quoted = false
        for (at in line.indices) {
            when (line[at]) {
                '"' -> quoted = !quoted
                ',' -> if (!quoted) return line.substring(at + 1).trim().ifEmpty { null }
            }
        }
        return null
    }

    /** The header an `#EXTVLCOPT` option names, for the two that IPTV lists carry, or null. */
    private fun vlcOption(option: String): Pair<String, String>? {
        val key = option.substringBefore('=').trim().lowercase()
        val value = option.substringAfter('=', "").trim().removeSurrounding("\"").ifEmpty { return null }
        return when (key) {
            "http-referrer", "http-referer" -> "Referer" to value
            "http-user-agent" -> "User-Agent" to value
            else -> null
        }
    }

    /** The `FileN` entries of a PLS list in their number order, with their `TitleN`, keys read without regard to case. */
    private fun pls(text: String, base: String): List<MediaItem> {
        val files = mutableMapOf<Int, String>()
        val titles = mutableMapOf<Int, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val equals = line.indexOf('=')
            if (equals <= 0) continue
            val key = line.substring(0, equals).trim().lowercase()
            val value = line.substring(equals + 1).trim()
            if (value.isEmpty()) continue
            when {
                key.startsWith("file") -> key.removePrefix("file").toIntOrNull()?.let { files[it] = value }
                key.startsWith("title") -> key.removePrefix("title").toIntOrNull()?.let { titles[it] = value }
            }
        }
        return files.keys.sorted().map { n -> MediaItem(uri = playlistAddress(base, files.getValue(n)), title = titles[n]) }
    }

    /** A cue sheet names a file, and a track in it, on lines of their own. */
    private fun isCueSheet(text: String): Boolean {
        var file = false
        var track = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("FILE ", ignoreCase = true)) file = true
            if (file && line.startsWith("TRACK ", ignoreCase = true)) track = true
            if (track) return true
        }
        return false
    }

    /**
     * The tracks of a cue sheet (#456), each its file's part from its `INDEX 01` to the `INDEX 01`
     * of the next track of the same file. A pregap, from a track's `INDEX 00` to its `INDEX 01`,
     * therefore plays at the end of the track before it, as foobar2000 plays it, and two tracks of
     * one file meet at one boundary, so they join with no gap. The first track starts at its own
     * `INDEX 01`, past any pregap before it. The last track of a file runs to the file's end. A sheet
     * with a file for each track may put a track's line and pregap under the file before; the track is
     * then the file its `INDEX 01` stands in (#1149). A track takes its own `TITLE` and `PERFORMER`, the
     * sheet's `PERFORMER` when it names none, and the sheet's `TITLE` as its album. Times are
     * minutes, seconds and frames of a compact disc, 75 to the second.
     */
    private fun cueSheet(text: String, base: String): List<MediaItem> {
        class Track(var file: String, var title: String? = null, var performer: String? = null, var start: Long? = null)
        var albumTitle: String? = null
        var albumPerformer: String? = null
        var file: String? = null
        val tracks = mutableListOf<Track>()
        var current: Track? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val keyword = line.substringBefore(' ').uppercase()
            val rest = line.substringAfter(' ', "").trim()
            when (keyword) {
                "FILE" -> {
                    // FILE "name" WAVE, or the name unquoted before its type.
                    file = if (rest.startsWith('"')) cueValue(rest) else cueValue(rest.substringBeforeLast(' '))
                    // The track stays open: with a file for each track, a track's line may stand under
                    // the file before its own, where its pregap is (#1149).
                }
                "TRACK" -> {
                    val name = file ?: continue
                    // Only the tracks a player can play: a data track of a mixed disc is not one.
                    current = if (rest.substringAfter(' ').trim().uppercase() == "AUDIO") Track(name).also { tracks += it } else null
                }
                "TITLE" -> if (current == null) albumTitle = cueValue(rest) else current.title = cueValue(rest)
                "PERFORMER" -> if (current == null) albumPerformer = cueValue(rest) else current.performer = cueValue(rest)
                "INDEX" -> {
                    val track = current ?: continue
                    // INDEX 00, a pregap, needs no note: it plays at the end of the track before.
                    val number = rest.substringBefore(' ').toIntOrNull() ?: continue
                    val time = cueTime(rest.substringAfter(' ').trim()) ?: continue
                    if (number == 1 && track.start == null) {
                        track.start = time
                        // The file its music is in, which can be another than its line stood under.
                        file?.let { track.file = it }
                    }
                }
            }
        }
        val playable = tracks.filter { it.start != null }
        return playable.mapIndexed { index, track ->
            val next = playable.getOrNull(index + 1)?.takeIf { it.file == track.file }
            val start = track.start!!
            // The next track's pregap is this track's end, so no second of the file is left out.
            val end = next?.start?.takeIf { it > start }
            MediaItem(
                uri = playlistAddress(base, track.file),
                clip = MediaClip(start = start.microseconds, end = end?.microseconds),
                title = track.title,
                artist = track.performer ?: albumPerformer,
                album = albumTitle,
            )
        }
    }

    /** A cue sheet's value: inside its quotes when it has them, as written otherwise. */
    private fun cueValue(value: String): String? {
        val trimmed = value.trim()
        val inner = if (trimmed.startsWith('"')) trimmed.drop(1).substringBefore('"') else trimmed
        return inner.ifEmpty { null }
    }

    /**
     * `mm:ss:ff`, in microseconds, or null for anything else. Minutes past [MAX_CUE_MINUTES] are
     * refused too: unchecked, a long run of digits overflowed into a start the clip refuses, and
     * the whole parse threw instead of skipping one track (#874).
     */
    private fun cueTime(text: String): Long? {
        val parts = text.split(':')
        if (parts.size != 3) return null
        val minutes = parts[0].toLongOrNull() ?: return null
        val seconds = parts[1].toLongOrNull() ?: return null
        val frames = parts[2].toLongOrNull() ?: return null
        if (minutes !in 0..MAX_CUE_MINUTES || seconds !in 0..59 || frames !in 0..74) return null
        return (minutes * 60 + seconds) * 1_000_000 + frames * 1_000_000 / 75
    }

    /** About 69 days: far past any disc, and far below what a microsecond count can hold. */
    private const val MAX_CUE_MINUTES = 100_000L
}

/**
 * [entry] as an address to open, resolved against [base], the address of the list naming it (#490).
 *
 * An address with a scheme of its own stands, except a `file://` one, which becomes the path it
 * names. Beside a list on a server, a relative entry resolves as RFC 3986 says. Beside a list on
 * disk it is a path in the list's folder, and a list written on Windows separates with backslashes,
 * which on any other system are read as separators too. A path that is already whole stands.
 */
internal fun playlistAddress(base: String, entry: String): String {
    val reference = entry.trim()
    if (reference.startsWith("file:", ignoreCase = true)) return filePath(reference)
    if (hasScheme(reference)) return reference
    if (hasScheme(base) && !base.startsWith("file:", ignoreCase = true)) return resolveUriReference(base, reference)
    val baseFile = if (base.startsWith("file:", ignoreCase = true)) filePath(base) else base
    val windows = isWindowsPath(baseFile)
    if (windows) {
        if (isWindowsPath(reference) || reference.startsWith("\\\\")) return reference
        if (reference.startsWith("\\") || reference.startsWith("/")) return baseFile.take(2) + reference.replace('/', '\\')
        return joinPath(baseFile.replace('\\', '/').substringBeforeLast('/', ""), reference.replace('\\', '/')).replace('/', '\\')
    }
    // A Windows path in a list read elsewhere names nothing here, and is kept as it was written.
    if (isWindowsPath(reference)) return reference
    val path = reference.replace('\\', '/')
    if (path.startsWith("/")) return path
    return joinPath(baseFile.substringBeforeLast('/', ""), path)
}

/** [folder] and the relative [path] joined with `/`, its `.` and `..` segments taken out. */
private fun joinPath(folder: String, path: String): String {
    val absolute = folder.startsWith("/")
    val segments = ArrayList<String>()
    for (segment in (if (folder.isEmpty()) path else "$folder/$path").split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                val last = segments.lastOrNull()
                val isDrive = last != null && last.length == 2 && last[1] == ':'
                when {
                    last != null && last != ".." && !isDrive -> segments.removeAt(segments.lastIndex)
                    last == null && !absolute || last == ".." -> segments += segment
                }
            }
            else -> segments += segment
        }
    }
    val drive = segments.firstOrNull()?.takeIf { it.length == 2 && it[1] == ':' }
    val joined = segments.joinToString("/")
    return if (absolute && drive == null) "/$joined" else joined
}

/** The path a `file:` address names, its percent escapes decoded, `file:///C:/x` as `C:/x`. */
private fun filePath(uri: String): String = FileUri.localPath(uri).orEmpty()

private fun hasScheme(text: String): Boolean {
    val colon = text.indexOf(':')
    if (colon < 2) return false
    return text[0].isLetter() && text.substring(0, colon).all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
}

private fun isWindowsPath(text: String): Boolean =
    text.length >= 3 && text[0].isLetter() && text[1] == ':' && (text[2] == '\\' || text[2] == '/')

/**
 * Resolves [reference] against [base] as RFC 3986, section 5.2, defines it. A reference with a
 * scheme of its own, such as `https:` or `data:`, comes back with its dot segments removed.
 */
internal fun resolveUriReference(base: String, reference: String): String {
    if (SCHEME.matchesAt(reference, 0)) {
        val scheme = reference.substringBefore(':')
        if (!reference.startsWith("$scheme://")) return reference
        val parts = splitUri(reference)
        return compose(parts.scheme, parts.authority, removeDotSegments(parts.path), parts.query, parts.fragment)
    }
    val baseParts = splitUri(base)
    val ref = splitUri(reference, hasScheme = false)
    return when {
        ref.authority != null ->
            compose(baseParts.scheme, ref.authority, removeDotSegments(ref.path), ref.query, ref.fragment)
        ref.path.isEmpty() ->
            compose(baseParts.scheme, baseParts.authority, baseParts.path, ref.query ?: baseParts.query, ref.fragment)
        ref.path.startsWith("/") ->
            compose(baseParts.scheme, baseParts.authority, removeDotSegments(ref.path), ref.query, ref.fragment)
        else -> {
            // RFC 3986, section 5.2.3.
            val slash = baseParts.path.lastIndexOf('/')
            val merged = when {
                baseParts.authority != null && baseParts.path.isEmpty() -> "/" + ref.path
                slash < 0 -> ref.path
                else -> baseParts.path.substring(0, slash + 1) + ref.path
            }
            compose(baseParts.scheme, baseParts.authority, removeDotSegments(merged), ref.query, ref.fragment)
        }
    }
}

private val SCHEME = Regex("[A-Za-z][A-Za-z0-9+.-]*:")

private class UriParts(val scheme: String?, val authority: String?, val path: String, val query: String?, val fragment: String?)

private fun splitUri(uri: String, hasScheme: Boolean = true): UriParts {
    var rest = uri
    val fragment = rest.substringAfter('#', "").takeIf { '#' in rest }
    rest = rest.substringBefore('#')
    val query = rest.substringAfter('?', "").takeIf { '?' in rest }
    rest = rest.substringBefore('?')
    val scheme = if (hasScheme && SCHEME.matchesAt(rest, 0)) rest.substringBefore(':') else null
    if (scheme != null) rest = rest.substringAfter(':')
    val authority = if (rest.startsWith("//")) rest.substring(2).substringBefore('/') else null
    if (authority != null) rest = rest.substring(2 + authority.length)
    return UriParts(scheme, authority, rest, query, fragment)
}

private fun compose(scheme: String?, authority: String?, path: String, query: String?, fragment: String?): String = buildString {
    if (scheme != null) append(scheme).append(':')
    if (authority != null) append("//").append(authority)
    append(path)
    if (query != null) append('?').append(query)
    if (fragment != null) append('#').append(fragment)
}

/** RFC 3986, section 5.2.4, step by step. */
private fun removeDotSegments(path: String): String {
    // Walked with an index, as the DASH resolver is. Cutting the front off the input with
    // substring copied what was left at every step, so a long segment line cost the square of its
    // length: minutes for a few megabytes, in a playlist that may hold 16 MiB (#854).
    val output = StringBuilder(path.length)
    fun dropLastSegment() = output.setLength(output.lastIndexOf('/').coerceAtLeast(0))
    val n = path.length
    var i = 0
    while (i < n) {
        when {
            path.startsWith("../", i) -> i += 3
            path.startsWith("./", i) -> i += 2
            path.startsWith("/./", i) -> i += 2
            i + 2 == n && path.startsWith("/.", i) -> {
                output.append('/')
                i = n
            }
            path.startsWith("/../", i) -> {
                i += 3
                dropLastSegment()
            }
            i + 3 == n && path.startsWith("/..", i) -> {
                dropLastSegment()
                output.append('/')
                i = n
            }
            (i + 1 == n && path[i] == '.') || (i + 2 == n && path.startsWith("..", i)) -> i = n
            else -> {
                val end = path.indexOf('/', i + 1).let { if (it < 0) n else it }
                // Not append(path, i, end): on the web that converts all of [path] each time.
                output.append(path.substring(i, end))
                i = end
            }
        }
    }
    return output.toString()
}
