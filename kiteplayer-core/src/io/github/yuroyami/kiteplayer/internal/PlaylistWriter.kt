@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PlaylistContents
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.PlaylistFormat
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlin.time.Duration

/**
 * The text of a playlist file (#1684), the partner of [PlaylistText].
 *
 * Every address is written the shortest way that [PlaylistText] and [XspfReader] read back as the same one, so a
 * name that a format cannot hold as it is, such as one with a line break, becomes a `file:` address.
 */
internal class PlaylistWriter(private val base: String?, private val withSecrets: Boolean) {

    fun write(contents: PlaylistContents, format: PlaylistFormat): String = when (format) {
        PlaylistFormat.M3u8 -> m3u(contents)
        PlaylistFormat.Xspf -> xspf(contents)
        PlaylistFormat.Pls -> pls(contents)
    }

    private fun m3u(list: PlaylistContents): String = buildString {
        append("#EXTM3U")
        // A comma stands between two guides, so one inside an address is escaped.
        if (list.guides.isNotEmpty()) append(" url-tvg=\"").append(list.guides.joinToString(",") { quoted(plain(it)).replace(",", "%2C") }).append('"')
        append('\n')
        list.title?.let { tag("#PLAYLIST:", it) }
        list.artwork?.let { tag("#EXTIMG:", picture(it)) }
        for (entry in list.entries) m3uEntry(entry)
    }

    private fun StringBuilder.m3uEntry(entry: PlaylistEntry) {
        val item = entry.item
        val address = plain(item.uri)
        // An item with no address, such as one with a reader of its own, would give its lines to the next one.
        if (address.isBlank()) return
        val attributes = LinkedHashMap<String, String>()
        val properties = LinkedHashMap<String, String>()
        for ((name, value) in entry.attributes) {
            if (name.isEmpty() || name.any { it <= ' ' || it == '=' }) continue
            if (!withSecrets && isSecret(name)) continue
            // Kodi reads its own names only from lines of their own.
            val fits = name[0].isLetter() && !name.startsWith("inputstream") && name != "mimetype" && name.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            (if (fits) attributes else properties)[name] = withoutUser(value)
        }
        val artwork = entry.artwork?.let(::picture)
        // The logo of a TV list is the picture, so it is written against the new place of the list.
        val asLogo = artwork != null && "tvg-logo" in attributes && '"' !in artwork
        if (asLogo) attributes["tvg-logo"] = artwork.orEmpty()
        if (item.title != null || entry.length != null || attributes.isNotEmpty() || artwork != null) {
            append("#EXTINF:").append(entry.length?.let(::seconds) ?: "-1")
            for ((name, value) in attributes) append(' ').append(name).append("=\"").append(quoted(oneLine(value))).append('"')
            append(',').append(line(item.title.orEmpty())).append('\n')
        }
        if (artwork != null && !asLogo) tag("#EXTIMG:", artwork)
        item.artist?.let { tag("#EXTART:", it) }
        item.album?.let { tag("#EXTALB:", it) }
        for ((name, value) in properties) tag("#KODIPROP:$name=", value)
        item.clip?.let { clip ->
            if (clip.start > Duration.ZERO) tag("#EXTVLCOPT:start-time=", seconds(clip.start))
            clip.end?.let { tag("#EXTVLCOPT:stop-time=", seconds(it)) }
        }
        val barred = LinkedHashMap<String, String>()
        if (withSecrets) {
            for ((name, value) in item.headers) when (name.lowercase()) {
                "referer" -> tag("#EXTVLCOPT:http-referrer=", value)
                "user-agent" -> tag("#EXTVLCOPT:http-user-agent=", value)
                else -> if (name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) barred[name] = value
            }
        }
        append(address)
        if (barred.isNotEmpty() && isWeb(item.uri)) {
            append('|').append(barred.entries.joinToString("&") { (name, value) -> "$name=${escaped(value, HEADER_SAFE)}" })
        }
        append('\n')
    }

    private fun pls(list: PlaylistContents): String = buildString {
        append("[playlist]\n")
        list.entries.forEachIndexed { index, entry ->
            val n = index + 1
            tag("File$n=", plain(entry.item.uri))
            entry.item.title?.let { tag("Title$n=", it) }
            tag("Length$n=", entry.length?.let(::seconds) ?: "-1")
        }
        append("NumberOfEntries=").append(list.entries.size).append("\nVersion=2\n")
    }

    private fun xspf(list: PlaylistContents): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<playlist version=\"1\" xmlns=\"").append(XspfReader.NAMESPACE).append("\">\n")
        element("  ", "title", list.title)
        element("  ", "creator", list.author)
        element("  ", "image", list.artwork?.let(::reference))
        append("  <trackList>\n")
        for (entry in list.entries) {
            append("    <track>\n")
            element("      ", "location", reference(entry.item.uri))
            element("      ", "title", entry.item.title)
            element("      ", "creator", entry.item.artist)
            element("      ", "annotation", entry.attributes["annotation"])
            element("      ", "image", entry.artwork?.let(::reference))
            element("      ", "album", entry.item.album)
            element("      ", "duration", entry.length?.inWholeMilliseconds?.takeIf { it > 0 }?.toString())
            append("    </track>\n")
        }
        append("  </trackList>\n</playlist>\n")
    }

    /** One line: [name] and then [value] with its line breaks as spaces. */
    private fun StringBuilder.tag(name: String, value: String) {
        append(name).append(line(value)).append('\n')
    }

    private fun StringBuilder.element(indent: String, name: String, value: String?) {
        if (value.isNullOrBlank()) return
        append(indent).append('<').append(name).append('>')
        var at = 0
        while (at < value.length) {
            val char = value[at++]
            when {
                char == '&' -> append("&amp;")
                char == '<' -> append("&lt;")
                char == '>' -> append("&gt;")
                char == '\r' -> append("&#13;")
                // XML 1.0 has no way to write the other control characters, nor half a pair.
                char < ' ' && char != '\n' && char != '\t' || char == '\uFFFE' || char == '\uFFFF' -> Unit
                char.isHighSurrogate() && at < value.length && value[at].isLowSurrogate() -> append(char).append(value[at++])
                char.isSurrogate() -> Unit
                else -> append(char)
            }
        }
        append("</").append(name).append(">\n")
    }

    /** [uri] for a list whose lines hold plain addresses: M3U and PLS. */
    private fun plain(uri: String): String {
        val address = open(uri)
        if (!isDisk(address)) return webLine(address)
        // VLC reads a line as an address, where these begin another part, and mpv as a path. Both read `file:`.
        if (address.any { it in "%#?" }) fileUri(address)?.let { return it }
        val whole = if (isPlainLine(address) && !(base != null && isOnServer(base))) address else fileUri(address) ?: line(address)
        if (base == null) return if (reads("list.m3u", whole, address)) whole else fileUri(address) ?: whole
        // A name that begins as a comment, as markup or as a scheme does is told apart by its folder.
        return relative(address)?.let { listOf(it, "./$it") }.orEmpty()
            .firstOrNull { isPlainLine(it) && reads(base, it, address) }
            // Beside a list on a Windows disk, `//nas/films` would be a folder of that disk.
            ?: whole.takeIf { isWindows(it) || reads(base, it, address) } ?: fileUri(address) ?: whole
    }

    /** [uri] of a picture for M3U, whose reader takes a name with no ending of a picture only as a whole address. */
    private fun picture(uri: String): String {
        val near = plain(uri)
        if (base == null || PlaylistText.namesPicture(near)) return near
        val address = open(uri)
        return if (isDisk(address)) fileUri(address) ?: near else webLine(address, near = false)
    }

    /** Whether [written] in a list at [list] names [address]. */
    private fun reads(list: String, written: String, address: String): Boolean = playlistAddress(list, written) == address

    private fun isPlainLine(text: String): Boolean =
        text == text.trim() && text.none { it < ' ' } && !text.startsWith("#") && !text.startsWith("<") && (isWindows(text) || '\\' !in text)

    /** An address on a server, against [base] when they share a folder. What would end or split the line is escaped. */
    private fun webLine(address: String, near: Boolean = true): String {
        val clean = address.trim().map { if (it <= ' ') escaped(it.toString(), "") else it.toString() }.joinToString("")
        val written = if (isWeb(clean)) clean.replace("|", "%7C") else clean
        val list = base?.takeIf { near } ?: return written
        return relative(written)?.let { listOf(it, "./$it") }.orEmpty().firstOrNull { isPlainLine(it) && reads(list, it, written) } ?: written
    }

    /** [uri] as the URI reference that XSPF holds. */
    private fun reference(uri: String): String {
        val address = open(uri)
        val list = base
        if (!isDisk(address)) {
            return relative(address)?.let { listOf(it, "./$it") }.orEmpty()
                .firstOrNull { list != null && XspfReader.address(XspfReader.baseUriOf(list), it) == address } ?: address
        }
        val near = relative(address) ?: address.takeIf { !isWhole(it) }
        return near?.replace('\\', '/')?.let { escaped(it, PATH_SAFE) }?.let { listOf(it, "./$it") }.orEmpty()
            .firstOrNull { list == null || XspfReader.address(XspfReader.baseUriOf(list), it) == address }
            ?: fileUri(address) ?: escaped(address, PATH_SAFE)
    }

    /** [uri] without the name and the password in it, and a `file:` address as the path it names. */
    private fun open(uri: String): String =
        if (uri.startsWith("file:", ignoreCase = true)) FileUri.localPath(uri) ?: uri else withoutUser(uri)

    /** [text] with no name and no password in an address it holds, unless the app asked for the secrets. */
    private fun withoutUser(text: String): String {
        if (withSecrets) return text
        val out = StringBuilder()
        var from = 0
        while (true) {
            val start = text.indexOf("://", from)
            if (start < 0) return out.append(text.substring(from)).toString()
            out.append(text.substring(from, start + 3))
            val end = text.indexOfAny(charArrayOf('/', '?', '#'), start + 3).let { if (it < 0) text.length else it }
            val at = text.substring(start + 3, end).lastIndexOf('@')
            // `udp://@239.0.0.1:1234` is how VLC writes a group to listen to, with a sender or nothing before the sign.
            val group = text.substring(from, start).takeLastWhile { it.isLetterOrDigit() }.lowercase() in GROUP_SCHEMES
            from = if (at < 0 || group) start + 3 else start + 3 + at + 1
        }
    }

    /** The way from the folder of [base] to [address] when they share one, or null. The caller checks that it reads back. */
    private fun relative(address: String): String? {
        val list = base?.let { if (it.startsWith("file:", ignoreCase = true)) FileUri.localPath(it) ?: it else it } ?: return null
        if (isOnServer(list) == isDisk(address)) return null
        val windows = isWindows(list)
        fun parts(text: String) = (if (windows) text.replace('\\', '/') else text).split('/')
        // What follows a question mark is no part of the way there.
        val way = if (isDisk(address)) address else address.substringBefore('?').substringBefore('#')
        val from = parts(if (isDisk(address)) list else list.substringBefore('?').substringBefore('#')).dropLast(1)
        val to = parts(way)
        var shared = 0
        while (shared < from.size && shared < to.size - 1 && from[shared] == to[shared]) shared++
        // The root of a disk or a server is no folder to share: `scheme:`, nothing and the host lead an address.
        val root = if (isDisk(address)) 1 else 3
        if (isWhole(list) && shared < root || shared < from.size && shared <= root) return null
        val steps = List(from.size - shared) { ".." } + to.drop(shared)
        return steps.joinToString("/") + address.substring(way.length)
    }

    private fun isOnServer(text: String): Boolean = FileUri.localPath(text) == null

    private fun isDisk(address: String): Boolean = !isOnServer(address)

    private fun isWeb(address: String): Boolean =
        address.startsWith("http://", ignoreCase = true) || address.startsWith("https://", ignoreCase = true)

    private fun isWindows(path: String): Boolean = path.startsWith("\\\\") || path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "\\/"

    private fun isWhole(path: String): Boolean = path.startsWith("/") || isWindows(path) || isOnServer(path)

    /** The whole [path] as a `file:` address, or null for a relative one, which has none. */
    private fun fileUri(path: String): String? {
        val slashes = if (isWindows(path)) path.replace('\\', '/') else path
        return when {
            slashes.startsWith("//") -> "file:" + escaped(slashes, PATH_SAFE)
            slashes.startsWith("/") -> "file://" + escaped(slashes, PATH_SAFE)
            isWindows(path) -> "file:///" + slashes.take(2) + escaped(slashes.drop(2), PATH_SAFE)
            else -> null
        }
    }

    private companion object {
        const val PATH_SAFE = "-._~/!$'()*,;=@+"
        const val HEADER_SAFE = "-._~"

        /** The schemes with a multicast group, whose addresses hold no password. */
        val GROUP_SCHEMES = setOf("udp", "rtp")

        /** What the names of attributes with a request header or with a key for protected media have in them. */
        val SECRETS = listOf("license", "headers", "drm", "user-agent", "referer", "referrer", "cookie", "authorization")

        fun isSecret(name: String): Boolean = name.lowercase().let { lower -> SECRETS.any { it in lower } }

        /** [text] on one line. */
        fun line(text: String): String = oneLine(text).trim()

        /** [text] with its line breaks as spaces. */
        fun oneLine(text: String): String = text.map { if (it < ' ') ' ' else it }.joinToString("")

        /** [text] inside quotes that have no way to hold one. */
        fun quoted(text: String): String = text.replace('"', '\'')

        /** [text] with each character but plain letters, digits and [safe] as the escapes of its UTF-8 bytes. */
        fun escaped(text: String, safe: String): String = buildString {
            for (byte in text.encodeToByteArray()) {
                val char = (byte.toInt() and 0xFF).toChar()
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in safe) append(char)
                else append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }

        /** [length] in seconds, with a fraction only when it has one. */
        fun seconds(length: Duration): String {
            val micros = length.inWholeMicroseconds
            val part = (micros % 1_000_000).toString().padStart(6, '0').trimEnd('0')
            return "${micros / 1_000_000}" + if (part.isEmpty()) "" else ".$part"
        }
    }
}
