@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.CmcdKey
import io.github.yuroyami.kiteplayer.CmcdPlacement
import io.github.yuroyami.kiteplayer.spi.CmcdSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The four headers of CTA-5004, by how often what they carry changes. */
private enum class CmcdHeader(val headerName: String, vararg val keys: CmcdKey) {
    Object("CMCD-Object", CmcdKey.BitRate, CmcdKey.ObjectDuration, CmcdKey.ObjectType, CmcdKey.TopBitRate),
    Request(
        "CMCD-Request",
        CmcdKey.BufferLength, CmcdKey.Deadline, CmcdKey.MeasuredThroughput, CmcdKey.NextObject, CmcdKey.NextRange, CmcdKey.Startup,
    ),
    Session("CMCD-Session", CmcdKey.ContentId, CmcdKey.PlaybackRate, CmcdKey.StreamingFormat, CmcdKey.SessionId, CmcdKey.StreamType),
    Status("CMCD-Status", CmcdKey.BufferStarvation),
}

/** What one request carries: an address to ask for, and headers to send. */
internal class CmcdData(val uri: String, private val headers: Map<String, String>) {
    fun send(request: HttpRequestBuilder) = headers.forEach { (name, value) -> request.header(name, value) }
}

/**
 * The CTA-5004 data of the requests of one item (#1578), shared by its reader and every reader it opens. It reads each HLS
 * playlist as it passes, and hears of the addresses of a DASH or Smooth presentation, so it knows what a request is for.
 */
internal class CmcdRequests(private val session: CmcdSession) : RequestNotes {
    /** [kind] is the `ot` of the track's segments, or null when the playlist did not say. */
    private class Track(val kind: String?, val bits: Long?, val topBits: Long?)

    private class Listed(val kind: String?, val range: LongRange?, val micros: Long?, var next: Listed?, val address: String, val track: String)

    private val lock = StoreLock()
    private val tracks = HashMap<String, Track>()
    private val segments = HashMap<String, Map<String, List<Listed>>>()
    private val aliases = LinkedHashMap<String, String>()
    private var format: String? = null
    private var type: String? = null
    // A reader that opens the item again tells nothing of the stalls before it.
    private var stallsTold = session.playback()?.stalls ?: 0L

    private val inQuery = when (session.config.placement) {
        CmcdPlacement.Automatic -> headersMayBeHidden
        CmcdPlacement.Headers -> false
        CmcdPlacement.Query -> true
    }

    override fun format(format: String) = lock.withLock { this.format = format }

    override fun same(url: String, listed: String) = lock.withLock {
        if (url == listed) return@withLock
        aliases.remove(url)
        aliases[url] = listed
        if (aliases.size > MAX_ALIASES) aliases.remove(aliases.keys.first())
    }

    override fun playlist(address: String, text: String, kind: String, bits: Long, topBits: Long) {
        lock.withLock { tracks[address] = Track(kind, bits, topBits) }
        playlist(address, address, text)
    }

    /** Learns from the HLS playlist [text] that the request of [address] was answered with, from [base]. */
    fun playlist(address: String, base: String, text: String) = learn(withoutReload(address), base, text)

    private fun learn(address: String, base: String, text: String) {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) master(base, lines) else media(address, base, lines)
    }

    private fun master(base: String, lines: List<String>) {
        val found = HashMap<String, Track>()
        val renditions = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map(::attributes)
        val ownSound = renditions.filter { it["TYPE"] == "AUDIO" && it["URI"] != null }.mapNotNull { it["GROUP-ID"] }.toSet()
        val variants = lines.withIndex().filter { it.value.startsWith("#EXT-X-STREAM-INF:") }.mapNotNull { (at, line) ->
            val address = lines.drop(at + 1).firstOrNull { !it.startsWith("#") } ?: return@mapNotNull null
            attributes(line) to address
        }
        val top = variants.mapNotNull { it.first["BANDWIDTH"]?.toLongOrNull() }.maxOrNull()
        for ((attributes, reference) in variants) {
            val codecs = attributes["CODECS"]?.split(',')?.map { it.trim() }
            val kind = when {
                attributes["RESOLUTION"] == null && codecs != null && codecs.all { codec -> SOUND_CODECS.any { codec.startsWith(it) } } -> "a"
                attributes["AUDIO"] in ownSound -> "v"
                else -> "av"
            }
            val address = resolved(base, reference) ?: continue
            found[address] = Track(kind, attributes["BANDWIDTH"]?.toLongOrNull(), top)
        }
        for (rendition in renditions) {
            val address = rendition["URI"]?.let { resolved(base, it) } ?: continue
            val kind = when (rendition["TYPE"]) { "AUDIO" -> "a"; "VIDEO" -> "v"; "SUBTITLES" -> "tt"; else -> continue }
            if (address !in found) found[address] = Track(kind, null, null)
        }
        lock.withLock {
            if (format == null) format = "h"
            tracks += found
        }
    }

    private fun media(address: String, base: String, lines: List<String>) {
        val found = HashMap<String, MutableList<Listed>>()
        var micros: Long? = null
        var range: LongRange? = null
        var last: Listed? = null
        var ends = HashMap<String, Long>()
        fun list(reference: String, kind: String?, bytes: String?, length: Long?): Listed? {
            val url = resolved(base, reference) ?: return null
            val part = bytes?.let { text ->
                val count = text.substringBefore('@').toLongOrNull() ?: return@let null
                val from = text.substringAfter('@', "").toLongOrNull() ?: ends[url] ?: 0L
                from until from + count
            }
            if (part != null) ends[url] = part.last + 1
            return Listed(kind, part, length, null, url, address).also { found.getOrPut(url) { ArrayList(1) } += it }
        }
        var bytes: String? = null
        for (line in lines) {
            when {
                line.startsWith("#EXTINF:") -> micros = line.substring(8).substringBefore(',').trim().toDoubleOrNull()?.let { (it * 1_000_000).roundToLong() }
                line.startsWith("#EXT-X-BYTERANGE:") -> bytes = line.substringAfter(':').trim()
                line.startsWith("#EXT-X-MAP:") -> attributes(line).let { map -> map["URI"]?.let { list(it, "i", map["BYTERANGE"], null) } }
                line.startsWith("#EXT-X-KEY:") -> attributes(line)["URI"]?.let { list(it, "k", null, null) }
                line.startsWith("#EXT-X-PART:") -> attributes(line).let { part ->
                    part["URI"]?.let { list(it, null, part["BYTERANGE"], part["DURATION"]?.toDoubleOrNull()?.let { s -> (s * 1_000_000).roundToLong() }) }
                }
                !line.startsWith("#") -> {
                    val now = list(line, null, bytes, micros)
                    last?.next = now
                    last = now
                    micros = null
                    bytes = null
                }
            }
        }
        lock.withLock {
            if (format == null) format = "h"
            type = if (lines.any { it.startsWith("#EXT-X-ENDLIST") }) "v" else type?.takeIf { it == "v" } ?: "l"
            if (address !in tracks) tracks[address] = Track(null, null, null)
            segments[address] = found
        }
    }

    /**
     * The data of a request of [uri] from byte [from], over a network of [bitsPerSecond]. [isItem] says that it is the
     * address of the item itself.
     */
    fun data(uri: String, from: Long, isItem: Boolean, bitsPerSecond: Long?): CmcdData {
        val values = values(uri, from, isItem, bitsPerSecond)
        if (inQuery) {
            val all = values.entries.sortedBy { it.key.wireName }.joinToString(",") { it.value }
            return CmcdData(if (all.isEmpty() || hasOwn(uri)) uri else withParameter(uri, encoded(all)), emptyMap())
        }
        val headers = CmcdHeader.entries.associate { header ->
            header.headerName to header.keys.sortedBy { it.wireName }.mapNotNull { values[it] }.joinToString(",")
        }
        return CmcdData(uri, headers.filterValues { it.isNotEmpty() })
    }

    /** [address] without what [data] added to it, for an answer that names the address it came from. */
    fun plain(address: String): String {
        if (!inQuery) return address
        val at = address.indexOf(PARAMETER)
        if (at < 1 || address[at - 1] !in "?&") return address
        val end = address.indexOfAny(charArrayOf('&', '#'), at).takeIf { it >= 0 } ?: address.length
        val rest = address.substring(end)
        // The parameter goes with the sign before it, unless others follow the question mark.
        return if (rest.startsWith("&")) address.substring(0, at) + rest.drop(1) else address.substring(0, at - 1) + rest
    }

    /** [address] without the part that a low-latency playlist is asked for, which changes with every request. */
    private fun withoutReload(address: String): String {
        val at = address.indexOf('?')
        if (at < 0 || "_HLS_" !in address) return address
        val kept = address.substring(at + 1).split('&').filterNot { it.startsWith("_HLS_msn=") || it.startsWith("_HLS_part=") }
        return address.substring(0, at) + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    }

    private fun values(uri: String, from: Long, isItem: Boolean, bitsPerSecond: Long?): Map<CmcdKey, String> = lock.withLock {
        val address = withoutReload(aliases[uri] ?: uri)
        val track = tracks[address]
        val listed = if (track != null) null else segments.values.firstNotNullOfOrNull { it[address] }
            ?.let { all -> all.firstOrNull { it.range == null || from in it.range } ?: all.first() }
        val owner = listed?.let { tracks[it.track] }
        val path = uri.substringBefore('#').substringBefore('?').lowercase()
        val kind = when {
            track != null -> "m"
            listed != null -> listed.kind ?: owner?.kind ?: "av"
            path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".ism/manifest") || path.endsWith(".isml/manifest") -> "m"
            isItem && format != null -> "m"
            isItem && SOUND_FILES.any { path.endsWith(it) } -> "a"
            isItem && FILM_FILES.any { path.endsWith(it) } -> "av"
            else -> null
        }
        val isMedia = kind == "a" || kind == "v" || kind == "av"
        val sf = format ?: when {
            path.endsWith(".m3u8") -> "h"
            path.endsWith(".mpd") -> "d"
            path.endsWith("/manifest") -> "s"
            else -> null
        }
        val config = session.config
        val out = LinkedHashMap<CmcdKey, String>()
        fun put(key: CmcdKey, value: String?) {
            if (value != null && key in config.keys) out[key] = "${key.wireName}=$value"
        }
        fun flag(key: CmcdKey, set: Boolean) {
            if (set && key in config.keys) out[key] = key.wireName
        }
        if (isMedia && listed != null) {
            put(CmcdKey.BitRate, owner?.bits?.let(::kilo))
            put(CmcdKey.TopBitRate, owner?.topBits?.let(::kilo))
        }
        put(CmcdKey.ObjectDuration, listed?.micros?.let { (it / 1000.0).roundToLong().toString() })
        put(CmcdKey.ObjectType, kind)
        put(CmcdKey.MeasuredThroughput, bitsPerSecond?.let { hundreds(it / 1000.0) }?.takeIf { it != "0" })
        val next = listed?.takeIf { it.kind == null }?.next
        if (next != null) {
            if (next.address != listed.address) put(CmcdKey.NextObject, relative(uri, next.address)?.let { quoted(encoded(it)) })
            // A next object that cannot be named leaves the range without a meaning.
            if (next.address == listed.address || CmcdKey.NextObject in out) {
                put(CmcdKey.NextRange, next.range?.let { quoted("${it.first}-${it.last}") })
            }
        }
        session.playback()?.let { now ->
            if (isMedia) {
                put(CmcdKey.BufferLength, hundreds(now.bufferedMicros / 1000.0))
                if (now.speed > 0) put(CmcdKey.Deadline, hundreds(now.bufferedMicros / 1000.0 / now.speed))
            }
            flag(CmcdKey.Startup, now.isWaiting)
            flag(CmcdKey.BufferStarvation, now.stalls > stallsTold)
            stallsTold = now.stalls
            if (now.speed != 1.0) put(CmcdKey.PlaybackRate, decimal(now.speed))
        }
        put(CmcdKey.ContentId, session.contentId?.let(::quoted))
        put(CmcdKey.SessionId, quoted(session.sessionId))
        put(CmcdKey.StreamingFormat, sf)
        put(CmcdKey.StreamType, type)
        out
    }

    private fun kilo(bits: Long): String = (bits / 1000.0).roundToLong().toString()

    /** [value] to the nearest hundred, as CTA-5004 asks for times and rates that change all the time. */
    private fun hundreds(value: Double): String = ((value / 100).roundToLong() * 100).toString()

    private fun decimal(value: Double): String {
        val hundredths = (value * 100).roundToInt()
        val fraction = (hundredths % 100).toString().padStart(2, '0').trimEnd('0')
        return (hundredths / 100).toString() + if (fraction.isEmpty()) "" else ".$fraction"
    }

    private fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun resolved(base: String, reference: String): String? =
        if ("{$" in reference) null else resolveReference(base, reference).firstOrNull()

    private fun hasOwn(uri: String): Boolean = "?$PARAMETER" in uri || "&$PARAMETER" in uri

    private fun withParameter(uri: String, value: String): String {
        val address = uri.substringBefore('#')
        val fragment = uri.substring(address.length)
        val sign = if ('?' !in address) "?" else if (address.endsWith("?") || address.endsWith("&")) "" else "&"
        return "$address$sign$PARAMETER$value$fragment"
    }

    private companion object {
        const val PARAMETER = "CMCD="
        const val MAX_ALIASES = 1_000
        val SOUND_CODECS = listOf("mp4a", "ac-3", "ec-3", "ac-4", "opus", "Opus", "flac", "fLaC", "alac", "mp3", "dts", "vorbis")
        val SOUND_FILES = listOf(".mp3", ".m4a", ".aac", ".flac", ".ogg", ".oga", ".opus", ".wav", ".wma", ".mka")
        val FILM_FILES = listOf(".mp4", ".m4v", ".mov", ".mkv", ".webm", ".ts", ".m2ts", ".avi", ".ogv", ".mpg", ".mpeg", ".wmv", ".flv")
    }
}

/** The attributes of an HLS tag, by name, with their quotes taken off. */
private fun attributes(line: String): Map<String, String> {
    val out = HashMap<String, String>()
    var at = line.indexOf(':') + 1
    while (at in 1..<line.length) {
        val equals = line.indexOf('=', at)
        if (equals < 0) break
        val name = line.substring(at, equals).trim(' ', ',')
        if (line.getOrNull(equals + 1) == '"') {
            val end = line.indexOf('"', equals + 2).takeIf { it >= 0 } ?: break
            out[name] = line.substring(equals + 2, end)
            at = end + 1
        } else {
            val end = line.indexOf(',', equals).takeIf { it >= 0 } ?: line.length
            out[name] = line.substring(equals + 1, end).trim()
            at = end + 1
        }
    }
    return out
}

/** [to] as a path relative to [from], or null when it is on another server. */
internal fun relative(from: String, to: String): String? {
    fun split(uri: String): Pair<String, String>? {
        val start = uri.indexOf("://").takeIf { it > 0 } ?: return null
        val slash = uri.indexOfAny(charArrayOf('/', '?', '#'), start + 3).takeIf { it >= 0 } ?: return uri to "/"
        return uri.substring(0, slash) to uri.substring(slash).substringBefore('#')
    }
    val (server, path) = split(from) ?: return null
    val (otherServer, target) = split(to) ?: return null
    if (!server.equals(otherServer, ignoreCase = true)) return null
    val folders = path.substringBefore('?').substringBeforeLast('/').split('/')
    val query = target.substring(target.substringBefore('?').length)
    val parts = target.substringBefore('?').split('/')
    var shared = 0
    while (shared < folders.size && shared < parts.size - 1 && folders[shared] == parts[shared]) shared++
    val up = "../".repeat(folders.size - shared)
    val down = parts.drop(shared).joinToString("/") + query
    // A name with a colon in it would read as a scheme.
    return if (up.isEmpty() && ':' in down.substringBefore('/')) "./$down" else up + down
}

/** [value] with every byte that is no unreserved character of RFC 3986 as `%XX`. */
private fun encoded(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val char = (byte.toInt() and 0xFF).toChar()
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
            append(char)
        } else {
            append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
    }
}

/** Collects the bytes of a response that begins as an HLS playlist, and hands its text over at the end. */
internal class PlaylistText(private val take: (String) -> Unit) {
    private var bytes: ByteArray? = ByteArray(4_096)
    private var count = 0

    fun feed(position: Long, from: ByteArray, offset: Int, length: Int) {
        var held = bytes ?: return
        if (position != count.toLong() || count + length > MAX_BYTES) {
            bytes = null
            return
        }
        if (count + length > held.size) held = held.copyOf(maxOf(held.size * 2, count + length)).also { bytes = it }
        from.copyInto(held, count, offset, offset + length)
        count += length
        if (count >= HEAD && !held.decodeToString(0, HEAD).trimStart('\uFEFF').startsWith("#EXT")) bytes = null
    }

    fun end() {
        val held = bytes ?: return
        bytes = null
        val text = held.decodeToString(0, count).trimStart('\uFEFF')
        if (text.startsWith("#EXTM3U")) take(text)
    }

    private companion object {
        const val HEAD = 7
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
