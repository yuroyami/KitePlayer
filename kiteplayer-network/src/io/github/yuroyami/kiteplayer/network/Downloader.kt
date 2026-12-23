@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.network.dash.DashAdaptationSet
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.github.yuroyami.kiteplayer.network.dash.DashRepresentation
import io.ktor.client.HttpClient

/**
 * One run of [KiteDownloads.download] (#680). It reads the playlist or the manifest, keeps the
 * chosen rendition in it, lists every resource that rendition needs, and stores each one that
 * [downloads] does not hold yet, whole, through the same readers a player uses. A resource is
 * fetched through the item's root reader, so it carries the headers and the login a player's
 * request would, and is named as the player will look for it.
 */
internal class Downloader(
    private val item: MediaItem,
    private val selection: DownloadSelection,
    private val store: SegmentStore,
    private val downloads: Downloads,
) {
    private var done = 0
    private var total = 0
    private var bytes = 0L

    /** A resource read whole while the download is planned: a playlist or a manifest. */
    private class Body(val name: String, val location: String, val contentType: String?, val bytes: ByteArray)

    /** What a download needs: the [bodies] already read, the root first, and the address of every other resource by its name. */
    private class Plan(val bodies: List<Body>, val addresses: Map<String, String>)

    suspend fun run(client: HttpClient, progress: suspend (DownloadProgress) -> Unit) {
        val root = KtorMediaIo.open(item.uri, client, item.headers, HttpReaderPolicy(), redirects = null, downloads = downloads)
        root.use {
            val plan = plan(root)
            store.open(downloads.listName).use { it.putRecord(Downloads.encodeList(plan.bodies.map { body -> body.name } + plan.addresses.keys)) }
            total = plan.bodies.size + plan.addresses.size
            for (body in plan.bodies) {
                if (!holds(body.name)) put(body)
                done++
                bytes += body.bytes.size
            }
            // Every resource is looked up before the first request, so a status in between never
            // tells of fewer than are stored.
            val missing = LinkedHashMap<String, String>()
            for ((name, address) in plan.addresses) {
                val stored = store.open(name).use(Downloads::completeRecord)
                if (stored == null) {
                    missing[name] = address
                } else {
                    done++
                    bytes += stored.size
                }
            }
            report(progress)
            for ((name, address) in missing) {
                bytes += fetch(root, name, address)
                done++
                report(progress)
            }
        }
    }

    /** Writes how far the download has come where [KiteDownloads.status] reads it, and tells [progress]. */
    private suspend fun report(progress: suspend (DownloadProgress) -> Unit) {
        store.open(downloads.stateName).use { it.putRecord(DownloadState(done, total, bytes).encode()) }
        progress(DownloadProgress(done, total, bytes))
    }

    /** Reads the root and the playlists it names, and lists what the chosen rendition needs. Stores nothing. */
    private suspend fun plan(root: KtorMediaIo): Plan {
        val rootName = downloads.name(root.uri, root.requestHeaders)
        val text = readText(root)
        val resources = LinkedHashMap<String, String>()
        val bodies = ArrayList<Body>()
        when {
            text.trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("#EXTM3U") -> {
                val master = if ("#EXT-X-STREAM-INF:" in text) keepRendition(text) else null
                bodies += Body(rootName, root.location, root.contentType, (master ?: text).encodeToByteArray())
                if (master == null) {
                    mediaResources(text, root.location).forEach { resources[nameOf(root, it)] = it }
                } else {
                    for (child in masterChildren(master, root.location)) {
                        val playlist = root.openRelated(child, null) ?: throw unreachable(child)
                        val body = playlist.use { readText(it) }
                        bodies += Body(nameOf(root, child), playlist.location, playlist.contentType, body.encodeToByteArray())
                        mediaResources(body, playlist.location).forEach { resources[nameOf(root, it)] = it }
                    }
                }
            }
            "<MPD" in text -> {
                val (manifest, urls) = keepRepresentations(text, root.location)
                bodies += Body(rootName, root.location, root.contentType, manifest.encodeToByteArray())
                urls.forEach { resources[nameOf(root, it)] = it }
            }
            else -> throw PlaybackException(PlaybackError.NotMedia(item.uri, "not an HLS playlist or a DASH manifest"))
        }
        bodies.forEach { resources.remove(it.name) }
        return Plan(bodies, resources)
    }

    /** The name the player's reader looks [address] up by: without a login, with the headers it sends there. */
    private fun nameOf(root: KtorMediaIo, address: String): String {
        val login = basicLogin(address)
        val requested = login?.uri ?: address
        val own = root.related.headersFor(address)
        return downloads.name(requested, login?.let { withLogin(own, it) } ?: own)
    }

    private fun holds(name: String): Boolean = store.open(name).use { Downloads.completeRecord(it) != null }

    private fun unreachable(address: String) =
        PlaybackException(PlaybackError.SchemeUnsupported(address, address.substringBefore(':'), "a download reads http and https only"))

    /** Fetches [address] and stores it whole under [name]. Returns its size. */
    private suspend fun fetch(root: KtorMediaIo, name: String, address: String): Long {
        val reader = root.openRelated(address, null) ?: throw unreachable(address)
        return reader.use { io ->
            store.open(name).use { entry ->
                var size = 0L
                entry.write(0).use { writer ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = io.read(buffer, 0, buffer.size)
                        if (read < 0) break
                        writer.write(buffer, 0, read)
                        size += read
                    }
                    writer.publish()
                }
                entry.putRecord(recordOf(io.location, io.contentType, size).encode())
                size
            }
        }
    }

    /** Stores [body] whole. */
    private fun put(body: Body) {
        store.open(body.name).use { entry ->
            entry.write(0).use { writer ->
                writer.write(body.bytes, 0, body.bytes.size)
                writer.publish()
            }
            entry.putRecord(recordOf(body.location, body.contentType, body.bytes.size.toLong()).encode())
        }
    }

    private fun recordOf(location: String, contentType: String?, size: Long) = StoredResponse(
        location = location,
        size = size,
        ranged = true,
        contentType = contentType,
        entityTag = null,
        lastModified = null,
        date = null,
        responseSeconds = wallClockSeconds(),
        initialAgeSeconds = 0,
        statedLifetimeSeconds = null,
        noCache = false,
    )

    private suspend fun readText(io: KtorMediaIo): String {
        val out = ByteArrayBuilder()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = io.read(buffer, 0, buffer.size)
            if (read < 0) break
            out.append(buffer, read)
            if (out.size > MAX_PLAYLIST_BYTES) throw PlaybackException(PlaybackError.NotMedia(item.uri, "a playlist passed $MAX_PLAYLIST_BYTES bytes"))
        }
        return out.toByteArray().decodeToString()
    }

    private fun live(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("${shownUri(item.uri)} is live, and only a finished stream can be downloaded"))

    // HLS

    /** The master [text] with one variant, and the audio and subtitle renditions [selection] asks for. */
    private fun keepRendition(text: String): String? {
        val master = keepOneHlsVariant(text, selection.maxBitrate, selection.maxVideoHeight) ?: return null
        val lines = master.playlist.split('\n')
        val dropped = HashSet<Int>()
        lines.forEachIndexed { at, line -> if (line.startsWith("#EXT-X-IMAGE-STREAM-INF:")) dropped += at }
        dropped += renditionsLeftOut(lines, "AUDIO", selection.audioLanguages, keepOne = true)
        dropped += renditionsLeftOut(lines, "SUBTITLES", selection.subtitleLanguages, keepOne = false)
        return lines.filterIndexed { at, _ -> at !in dropped }.joinToString("\n")
    }

    /** The lines of the renditions of [type] with an address of their own that [languages] leaves out. */
    private fun renditionsLeftOut(lines: List<String>, type: String, languages: List<String>, keepOne: Boolean): Set<Int> {
        val renditions = lines.withIndex()
            .filter { it.value.startsWith("#EXT-X-MEDIA:") }
            .map { it.index to parseHlsAttributes(it.value.substringAfter(':')) }
            .filter { (_, attributes) -> attributes["TYPE"] == type && attributes["URI"] != null }
        if (renditions.isEmpty()) return emptySet()
        val wanted = renditions.filter { (_, attributes) -> languageMatches(attributes["LANGUAGE"], languages) }
            .ifEmpty { renditions.filter { (_, attributes) -> attributes["DEFAULT"] == "YES" } }
            .ifEmpty { if (keepOne) listOf(renditions.first()) else emptyList() }
        val kept = wanted.map { it.first }.toSet()
        return renditions.map { it.first }.filter { it !in kept }.toSet()
    }

    /** The media playlists [master] names, resolved against [base]. */
    private fun masterChildren(master: String, base: String): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in master.split('\n')) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA:") -> parseHlsAttributes(line.substringAfter(':'))["URI"]?.let { out += resolve(base, it) }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> out += resolve(base, line)
            }
        }
        return out.toList()
    }

    /** The segments, maps and keys of the media playlist [text] at [base]. A playlist that has not ended is refused. */
    private fun mediaResources(text: String, base: String): List<String> {
        if ("#EXT-X-ENDLIST" !in text) live()
        val out = LinkedHashSet<String>()
        for (raw in text.split('\n')) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MAP:") -> parseHlsAttributes(line.substringAfter(':'))["URI"]?.let { out += resolve(base, it) }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attributes = parseHlsAttributes(line.substringAfter(':'))
                    val key = attributes["URI"]?.let { resolve(base, it) }
                    if (attributes["METHOD"] != "NONE" && key != null && key.isHttpUri()) out += key
                }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> out += resolve(base, line)
            }
        }
        return out.toList()
    }

    private fun resolve(base: String, reference: String): String =
        resolveReference(base, reference).firstOrNull() ?: base

    // DASH

    /** The manifest [text] with only the chosen representations, and every address they need. */
    private fun keepRepresentations(text: String, location: String): Pair<String, List<String>> {
        val manifest = DashManifestParser.parse(text, location)
        if (manifest.isDynamic) live()
        val urls = LinkedHashSet<String>()
        val keptPerPeriod = manifest.periods.map { period ->
            val chosen = ArrayList<DashRepresentation>()
            val sets = period.adaptationSets.groupBy(::kindOf)
            sets["video"]?.firstOrNull()?.let { chosen += pickVideo(it.representations) }
            sets["audio"]?.let { audio ->
                val wanted = audio.filter { languageMatches(it.lang, selection.audioLanguages) }
                    .ifEmpty { audio.filter { "main" in it.roles } }
                    .ifEmpty { listOf(audio.first()) }
                    .let { if (selection.audioLanguages.isEmpty()) it.take(1) else it }
                wanted.forEach { chosen += pickByBandwidth(it.representations) }
            }
            sets["text"]?.filter { languageMatches(it.lang, selection.subtitleLanguages) }?.forEach { chosen += pickByBandwidth(it.representations) }
            for (representation in chosen) {
                val plan = DashManifestParser.segmentPlan(manifest, period, representation)
                plan.initializationUrl?.let { urls += it }
                urls += plan.mediaUrls
            }
            chosen.mapNotNull { it.id }.toSet()
        }
        return keepOnly(text, keptPerPeriod) to urls.toList()
    }

    private fun kindOf(set: DashAdaptationSet): String {
        val representation = set.representations.firstOrNull()
        val type = set.contentType ?: set.mimeType?.substringBefore('/') ?: representation?.mimeType?.substringBefore('/')
        val codecs = representation?.codecs.orEmpty()
        return when {
            type == "text" || set.mimeType == "application/ttml+xml" || codecs.startsWith("stpp") || codecs.startsWith("wvtt") -> "text"
            else -> type ?: "other"
        }
    }

    /** The video representation with the highest bandwidth within the limits, or the lowest when none is. */
    private fun pickVideo(representations: List<DashRepresentation>): DashRepresentation {
        val fitting = representations.filter { representation ->
            (selection.maxVideoHeight == null || (representation.height ?: 0) <= selection.maxVideoHeight) &&
                (selection.maxBitrate == null || representation.bandwidth <= selection.maxBitrate)
        }
        return fitting.maxByOrNull { it.bandwidth } ?: representations.minBy { it.bandwidth }
    }

    private fun pickByBandwidth(representations: List<DashRepresentation>): DashRepresentation {
        val fitting = representations.filter { selection.maxBitrate == null || it.bandwidth <= selection.maxBitrate }
        return fitting.maxByOrNull { it.bandwidth } ?: representations.minBy { it.bandwidth }
    }

    /**
     * [text] with each Period's representations cut down to the ids in [kept], and every
     * adaptation set left with none taken out, so the player can only choose what was downloaded.
     */
    private fun keepOnly(text: String, kept: List<Set<String>>): String {
        val starts = PERIOD.findAll(text).map { it.range.first }.toList()
        if (starts.size != kept.size) throw PlaybackException(PlaybackError.NotMedia(item.uri, "its Periods could not be matched to its text"))
        val out = StringBuilder(text.length)
        out.append(text, 0, starts.firstOrNull() ?: text.length)
        starts.forEachIndexed { index, start ->
            val end = starts.getOrNull(index + 1) ?: text.length
            val ids = kept[index]
            val trimmed = REPRESENTATION.replace(text.substring(start, end)) { match ->
                val tag = match.value.substringBefore('>')
                val id = ID.find(tag)?.groupValues?.get(1)
                if (id != null && id in ids) match.value else ""
            }
            out.append(ADAPTATION_SET.replace(trimmed) { match -> if ("<Representation" in match.value) match.value else "" })
        }
        return out.toString()
    }

    private companion object {
        const val MAX_PLAYLIST_BYTES = 16 * 1024 * 1024
        val PERIOD = Regex("""<Period[\s>]""")
        val REPRESENTATION = Regex("""<Representation\b(?:[^>]*?/>|[^>]*>[\s\S]*?</Representation>)""")
        val ADAPTATION_SET = Regex("""<AdaptationSet\b[^>]*>[\s\S]*?</AdaptationSet>""")
        val ID = Regex("""\sid="([^"]*)"""")
    }
}

/** True when [language] is one of [wanted], or a region of one, ignoring case. */
private fun languageMatches(language: String?, wanted: List<String>): Boolean =
    language != null && wanted.any { language.equals(it, ignoreCase = true) || language.startsWith("$it-", ignoreCase = true) }

/** A growing byte array. */
private class ByteArrayBuilder {
    private var bytes = ByteArray(64 * 1024)
    var size = 0
        private set

    fun append(from: ByteArray, count: Int) {
        if (size + count > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + count))
        from.copyInto(bytes, size, 0, count)
        size += count
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)
}
