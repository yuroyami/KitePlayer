@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaylistContents
import io.github.yuroyami.kiteplayer.PlaylistEntry
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Whether [head], the first bytes of a file, begin a list of items in markup or JSON: XSPF, JSPF, ASX, WPL or ZPL
 * (#1880). M3U and PLS have first lines of their own, and an iTunes library is no address that anyone streams.
 */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun startsLikeMarkupList(head: ByteArray): Boolean {
    val text = head.decodeToString(0, minOf(head.size, WEB_PAGE_HEAD)).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
    if (text.startsWith("{") || text.startsWith("[") && text.drop(1).trimStart().startsWith("{")) return "\"playlist\"" in text
    if (text.startsWith("[Reference]", ignoreCase = true)) return true
    if (!text.startsWith("<")) return false
    return LIST_MARKS.any { text.contains(it, ignoreCase = true) } && !isWebPage(head)
}

private val LIST_MARKS = listOf("<asx", "<?wpl", "<?zpl", "xspf.org/ns/0")

/**
 * The lists of Windows Media Player and iTunes, and the JSON form of XSPF (#1880).
 *
 * The programs that wrote the markup of ASX and WPL were lenient, and so were its authors: names in any case,
 * `&` with no escape, values without quotes and tags that never close. So these are read as a run of tags
 * and not as a tree, which nesting cannot make deep.
 */
internal object OtherPlaylists {

    /** [text], which begins with `<`, as an ASX, WPL, ZPL or iTunes list, or null when it is none. */
    fun markup(text: String, base: String): PlaylistContents? {
        val tags = Tags(text)
        while (tags.next()) if (tags.kind == Kind.Open) return when (tags.name) {
            "asx" -> asx(tags, base)
            "smil" -> wpl(tags, base)
            "plist" -> itunes(tags, base)
            else -> null
        }
        return null
    }

    /** The older form of ASX: `Ref1=` lines under `[Reference]`. */
    fun references(text: String, base: String): PlaylistContents {
        val found = text.lineSequence().map { it.trim() }.filter { it.startsWith("ref", ignoreCase = true) && '=' in it }
            .mapNotNull { line -> line.substring(3).substringBefore('=').trim().toIntOrNull()?.let { it to line.substringAfter('=').trim() } }
            .filter { it.second.isNotEmpty() }.sortedBy { it.first }
        return PlaylistContents(found.map { PlaylistEntry(MediaItem(playlistAddress(base, it.second))) }.toList())
    }

    private fun asx(tags: Tags, base: String): PlaylistContents {
        val entries = mutableListOf<PlaylistEntry>()
        var listTitle: String? = null
        var listAuthor: String? = null
        var folder = base
        // The folder that an entry names for itself alone.
        var ownFolder: String? = null
        var inEntry = false
        var address: String? = null
        var title: String? = null
        var author: String? = null
        var length: Duration? = null
        var start: Duration? = null
        // The tag whose text comes next, and that text, which a lone bracket or a CDATA part splits.
        var naming: String? = null
        val words = StringBuilder()

        fun named() {
            val text = words.trim().toString().ifEmpty { null }
            when (naming) {
                "title" -> if (inEntry) title = title ?: text else listTitle = listTitle ?: text
                "author" -> if (inEntry) author = author ?: text else listAuthor = listAuthor ?: text
            }
            naming = null
            words.clear()
        }

        fun finish() {
            address?.let {
                val clip = start?.let { from -> MediaClip(from) }
                entries += PlaylistEntry(MediaItem(playlistAddress(ownFolder ?: folder, it), title = title, artist = author, clip = clip), length = length)
            }
            inEntry = false
            ownFolder = null
            address = null
            title = null
            author = null
            length = null
            start = null
        }

        while (tags.next()) when (tags.kind) {
            Kind.Open -> {
                named()
                when (tags.name) {
                    "entry" -> {
                        // One that never closed ends where the next begins.
                        finish()
                        inEntry = true
                    }
                    // The others are the same item from other servers.
                    "ref" -> if (address == null) address = tags["href"]
                    // Another list, which the player reads when it gets there.
                    "entryref" -> {
                        // An entry before it that never closed comes first.
                        finish()
                        tags["href"]?.let { entries += PlaylistEntry(MediaItem(playlistAddress(folder, it))) }
                    }
                    "base" -> tags["href"]?.let { if (inEntry) ownFolder = playlistAddress(folder, it) else folder = playlistAddress(base, it) }
                    "duration" -> if (inEntry) length = time(tags["value"])
                    "starttime" -> if (inEntry) start = time(tags["value"])
                    "title", "author" -> naming = tags.name
                }
            }
            Kind.Close -> {
                named()
                if (tags.name == "entry") finish()
            }
            Kind.Text -> if (naming != null) words.append(tags.value)
        }
        named()
        finish()
        return PlaylistContents(entries, title = listTitle, author = listAuthor)
    }

    /** `hh:mm:ss.fract`, with any part before the seconds left out. */
    private fun time(text: String?): Duration? {
        var total = 0.0
        for (part in text?.trim()?.split(':')?.takeIf { it.size <= 3 } ?: return null) {
            total = total * 60 + (part.toDoubleOrNull()?.takeIf { it >= 0.0 && it <= MAX_SECONDS } ?: return null)
        }
        return total.takeIf { it > 0.0 && it <= MAX_SECONDS }?.seconds
    }

    /** WPL, and the ZPL of Groove and Zune, which names more of each song. */
    private fun wpl(tags: Tags, base: String): PlaylistContents? {
        val entries = mutableListOf<PlaylistEntry>()
        var title: String? = null
        var titled = false
        var ofWindows = tags.declared == "wpl" || tags.declared == "zpl"
        while (tags.next()) when (tags.kind) {
            Kind.Open -> {
                titled = tags.name == "title" && title == null
                if (tags.name == "media") tags["src"]?.let { src ->
                    ofWindows = true
                    entries += PlaylistEntry(
                        MediaItem(playlistAddress(base, src), title = tags["tracktitle"], artist = tags["trackartist"], album = tags["albumtitle"]),
                        length = millis(tags["duration"]?.toDoubleOrNull()),
                    )
                }
            }
            Kind.Close -> titled = false
            Kind.Text -> if (titled) title = title.orEmpty() + tags.value
        }
        // SMIL is a language of its own, and a file without these is no list.
        return if (ofWindows) PlaylistContents(entries, title = title?.trim()?.ifEmpty { null }) else null
    }

    /**
     * The library or the list that iTunes and Music export. The order is that of the first list in it, which is the whole
     * library where that was exported. Songs that are only on Apple's servers have no address and are left out.
     */
    private fun itunes(tags: Tags, base: String): PlaylistContents? {
        val root = Properties(tags).root() as? Map<*, *> ?: return null
        val songs = root["Tracks"] as? Map<*, *> ?: return null
        val list = (root["Playlists"] as? List<*>)?.firstNotNullOfOrNull { it as? Map<*, *> }
        val order = (list?.get("Playlist Items") as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.get("Track ID") as? String }
        val entries = (order?.map { songs[it] } ?: songs.values).mapNotNull { song ->
            val fields = song as? Map<*, *> ?: return@mapNotNull null
            fun words(name: String) = (fields[name] as? String)?.trim()?.ifEmpty { null }
            val location = words("Location") ?: return@mapNotNull null
            val start = millis(words("Start Time")?.toDoubleOrNull()) ?: Duration.ZERO
            val end = millis(words("Stop Time")?.toDoubleOrNull())?.takeIf { it > start }
            PlaylistEntry(
                MediaItem(
                    playlistAddress(base, location),
                    title = words("Name"), artist = words("Artist"), album = words("Album"),
                    clip = if (start > Duration.ZERO || end != null) MediaClip(start, end) else null,
                ),
                length = millis(words("Total Time")?.toDoubleOrNull()),
            )
        }
        return PlaylistContents(entries, title = (list?.get("Name") as? String)?.trim()?.ifEmpty { null })
    }

    /** JSPF, which is XSPF as JSON, or null when [text] is another document or none. */
    fun jspf(text: String, base: String): PlaylistContents? {
        val document = try {
            parseJsonText(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val root = (if (document is List<*>) document.firstOrNull() else document) as? Map<*, *>
        val list = root?.get("playlist") as? Map<*, *> ?: return null
        val folder = XspfReader.baseUriOf(base)
        fun Map<*, *>.words(name: String) = (this[name] as? String)?.trim()?.ifEmpty { null }
        fun Map<*, *>.address(name: String): String? = when (val value = this[name]) {
            is List<*> -> value.firstNotNullOfOrNull { (it as? String)?.trim()?.ifEmpty { null } }
            else -> words(name)
        }?.let { XspfReader.address(folder, it) }
        val entries = (list["track"] as? List<*>).orEmpty().mapNotNull { each ->
            val track = each as? Map<*, *> ?: return@mapNotNull null
            PlaylistText.entry(
                MediaItem(track.address("location") ?: return@mapNotNull null, title = track.words("title"), artist = track.words("creator"), album = track.words("album")),
                track.words("annotation")?.let { mapOf("annotation" to it) }.orEmpty(),
                millis(track["duration"] as? Double),
                track.address("image"),
            )
        }
        return PlaylistContents(entries, list.words("title"), list.words("creator"), list.address("image"))
    }

    private fun millis(value: Double?): Duration? = value?.takeIf { it > 0.0 && it <= MAX_SECONDS * 1000 }?.milliseconds

    /** Ten years, far past any track. */
    private const val MAX_SECONDS = 315_360_000.0

    private enum class Kind { Open, Close, Text }

    /** The tags and the texts of a document one after another, with names in lower case. Nothing in it is an error. */
    private class Tags(private val text: String) {
        private var at = 0
        private var quoteless = false
        private val attributes = HashMap<String, String>()

        var kind = Kind.Text
            private set
        var name = ""
            private set
        var value = ""
            private set

        /** Whether the open tag closes itself. */
        var empty = false
            private set

        /** The first processing instruction, such as `wpl`. */
        var declared: String? = null
            private set

        operator fun get(attribute: String): String? = attributes[attribute]?.trim()?.ifEmpty { null }

        fun next(): Boolean {
            while (at < text.length) {
                if (text[at] != '<') return words(text.indexOf('<', at).orEnd())
                val after = text.getOrElse(at + 1) { ' ' }
                when {
                    text.startsWith("<!--", at) -> at = text.indexOf("-->", at).let { if (it < 0) text.length else it + 3 }
                    text.startsWith("<![CDATA[", at) -> {
                        val end = text.indexOf("]]>", at).orEnd()
                        kind = Kind.Text
                        value = text.substring(at + 9, maxOf(end, at + 9))
                        at = minOf(end + 3, text.length)
                        return true
                    }
                    after == '?' || after == '!' -> {
                        val start = at + 2
                        at = minOf(text.indexOf('>', at).orEnd() + 1, text.length)
                        if (after == '?' && declared == null) {
                            declared = text.substring(start, at).takeWhile { it.isLetterOrDigit() }.lowercase().takeIf { it != "xml" }
                        }
                    }
                    after == '/' -> {
                        val end = text.indexOf('>', at).orEnd()
                        kind = Kind.Close
                        name = text.substring(at + 2, end).trim().lowercase()
                        at = minOf(end + 1, text.length)
                        return true
                    }
                    after.isLetter() -> return tag()
                    // A lone bracket in a text.
                    else -> return words(text.indexOf('<', at + 1).orEnd())
                }
            }
            return false
        }

        private fun words(end: Int): Boolean {
            kind = Kind.Text
            value = XspfReader.decodeReferences(text.substring(at, end))
            at = end
            return true
        }

        private fun tag(): Boolean {
            kind = Kind.Open
            attributes.clear()
            empty = false
            at++
            name = word()
            while (at < text.length && text[at] != '>') {
                if (text[at].isWhitespace() || text[at] == '=') {
                    at++
                    continue
                }
                if (text[at] == '/') {
                    empty = text.getOrNull(at + 1) == '>'
                    at++
                    continue
                }
                // The next tag begins where this one was never finished.
                if (text[at] == '<') return true
                val key = word()
                if (key.isEmpty()) {
                    at++
                    continue
                }
                spaces()
                if (at < text.length && text[at] == '=') {
                    at++
                    spaces()
                    val written = attribute()
                    if (key !in attributes) attributes[key] = XspfReader.decodeReferences(written)
                }
            }
            at = minOf(at + 1, text.length)
            return true
        }

        private fun attribute(): String {
            val quote = text.getOrNull(at)
            if ((quote == '"' || quote == '\'') && !quoteless) {
                val end = text.indexOf(quote, at + 1)
                if (end >= 0) return text.substring(at + 1, end).also { at = end + 1 }
                // Searched to the end once, and not again for each value after it.
                quoteless = true
            }
            if (quote == '"' || quote == '\'') at++
            val start = at
            while (at < text.length && !text[at].isWhitespace() && text[at] != '>') at++
            // `href=a.mp3/>` closes the tag.
            if (at < text.length && text[at] == '>' && at > start && text[at - 1] == '/') at--
            return text.substring(start, at)
        }

        private fun word(): String {
            val start = at
            while (at < text.length && !text[at].isWhitespace() && text[at] !in "/>=<\"'") at++
            return text.substring(start, at).lowercase()
        }

        private fun spaces() {
            while (at < text.length && text[at].isWhitespace()) at++
        }

        private fun Int.orEnd(): Int = if (this < 0) text.length else this
    }

    /** The property list in [tags] as maps, lists and texts. Numbers stay as they are written. */
    private class Properties(private val tags: Tags) {

        fun root(): Any? {
            while (tags.next()) if (tags.kind == Kind.Open) return value(0)
            return null
        }

        /** The value whose tag is open now. */
        private fun value(depth: Int): Any? {
            val name = tags.name
            if (tags.empty) return if (name == "dict") emptyMap<String, Any?>() else if (name == "array") emptyList<Any?>() else ""
            if (depth > MAX_DEPTH) return null
            return when (name) {
                "dict" -> buildMap {
                    var key: String? = null
                    each { inner ->
                        if (inner == "key") {
                            key = words()
                        } else {
                            val read = value(depth + 1)
                            key?.let { put(it, read) }
                        }
                    }
                }
                "array" -> buildList { each { add(value(depth + 1)) } }
                else -> words()
            }
        }

        private inline fun each(use: (String) -> Unit) {
            while (tags.next()) when (tags.kind) {
                Kind.Open -> use(tags.name)
                Kind.Close -> return
                Kind.Text -> Unit
            }
        }

        private fun words(): String {
            val found = StringBuilder()
            if (!tags.empty) while (tags.next() && tags.kind != Kind.Close) if (tags.kind == Kind.Text) found.append(tags.value)
            return found.toString()
        }

        private companion object {
            /** An exported library is six deep. */
            const val MAX_DEPTH = 32
        }
    }
}
