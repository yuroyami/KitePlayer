@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.network.dash.DashAdaptationSet
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.github.yuroyami.kiteplayer.network.dash.DashRepresentation
import io.ktor.client.HttpClient

/**
 * One run of [KiteDownloads.download] (#680). A file that is no playlist and no manifest is one
 * resource, stored as it is (#1185). Otherwise it reads the playlist or the manifest, keeps the
 * chosen rendition in it, lists every resource that rendition needs, and stores each one that
 * [downloads] does not hold yet, whole, through the same readers a player uses. A resource is
 * fetched through the item's root reader, so it carries the headers and the login a player's
 * request would. Its name is its address without the login.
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

    /**
     * What a download needs: the [bodies] already read, the root first, and the address of every
     * other resource by its name. [file] is true for an item that is one file, with no body.
     */
    private class Plan(val bodies: List<Body>, val addresses: Map<String, String>, val file: Boolean = false)

    /** The choice that the stored root was cut down to, or null when none is stored. */
    private var stored: String? = null

    /**
     * The stored root names only what an earlier choice took. So another choice reads the root from
     * the server, and leaves the stored one until everything the new one names is there. An item
     * that was finished still plays offline while its quality or its languages change (#1118).
     */
    suspend fun run(client: HttpClient, progress: suspend (DownloadProgress) -> Unit) {
        val key = selection.key()
        if (holds(downloads.name(item.uri))) stored = downloads.state()?.selection.orEmpty()
        // A file has nothing to choose from.
        var changes = stored != null && stored != key && stored != FILE
        if (changes) downloads.refetched = item.uri
        val root = KtorMediaIo.open(item.uri, client, item.headers, HttpReaderPolicy(), redirects = null, downloads = downloads)
        root.use {
            val plan = plan(root)
            if (plan.file && changes) {
                // The address held a playlist when it was stored.
                changes = false
                store.remove(downloads.name(item.uri))
            }
            val names = plan.bodies.mapTo(LinkedHashSet()) { it.name } + plan.addresses.keys
            downloads.list((names + downloads.listed()).toList())
            total = plan.bodies.size + plan.addresses.size
            for (body in plan.bodies) {
                if (changes && body === plan.bodies.first()) continue
                if (!holds(body.name)) put(body)
                done++
                bytes += body.bytes.size
            }
            // Every resource is looked up before the first request, so a status in between never
            // tells of fewer than are stored.
            val missing = LinkedHashMap<String, String>()
            for ((name, address) in plan.addresses) {
                val part = store.open(name).use(::partOf)
                bytes += part?.end ?: 0
                if (part != null && part.end >= part.record.size) done++ else missing[name] = address
            }
            if (!changes) stored = if (plan.file) FILE else key
            fun finishWhenWhole() {
                if (changes && done == total - 1) {
                    put(plan.bodies.first())
                    stored = key
                    done++
                    bytes += plan.bodies.first().bytes.size
                }
                if (done == total) {
                    downloads.keepOnly(names)
                    expected = bytes
                }
            }
            finishWhenWhole()
            report(progress)
            for ((name, address) in missing) {
                val moved: suspend (Long) -> Unit = {
                    bytes += it
                    report(progress)
                }
                bytes += if (plan.file) fetchFile(root, name, moved) else fetch(root, name, address, moved)
                done++
                finishWhenWhole()
                report(progress)
            }
        }
    }

    /** Writes how far the download has come where [KiteDownloads.status] reads it, and tells [progress]. */
    private suspend fun report(progress: suspend (DownloadProgress) -> Unit) {
        store.open(downloads.stateName).use { it.putRecord(DownloadState(done, total, bytes, stored.orEmpty(), expected).encode()) }
        progress(DownloadProgress(done, total, bytes, expected))
    }

    /** Reads the root and the playlists it names, and lists what the chosen rendition needs. Stores nothing. */
    private suspend fun plan(root: KtorMediaIo): Plan {
        val rootName = downloads.name(item.uri)
        val head = root.peek(HEAD_BYTES).decodeToString().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (!head.startsWith("#EXTM3U") && !head.startsWith("<")) {
            if (root.live) live()
            expected = root.size
            return Plan(emptyList(), mapOf(rootName to item.uri), file = true)
        }
        val text = readText(root)
        val resources = LinkedHashMap<String, String>()
        val bodies = ArrayList<Body>()
        when {
            head.startsWith("#EXTM3U") -> {
                val master = if ("#EXT-X-STREAM-INF:" in text) keepRendition(text) else null
                bodies += Body(rootName, root.location, root.contentType, (master ?: text).encodeToByteArray())
                if (master == null) {
                    mediaResources(text, root.location, HlsVariables.of(text, root.location)).forEach { resources[downloads.name(it)] = it }
                } else {
                    var seconds = 0.0
                    // The cut-down playlist keeps every tag of its own, these too.
                    val variables = HlsVariables.of(text, root.location)
                    for (child in masterChildren(master, root.location, variables)) {
                        val playlist = root.openRelated(child, null) ?: throw unreachable(child)
                        val body = playlist.use { readText(it) }
                        bodies += Body(downloads.name(child), playlist.location, playlist.contentType, body.encodeToByteArray())
                        mediaResources(body, playlist.location, HlsVariables.of(body, playlist.location, variables)).forEach { resources[downloads.name(it)] = it }
                        seconds = maxOf(seconds, secondsOf(body))
                    }
                    expected = bandwidthOf(master)?.let { (it / 8.0 * seconds).toLong() }
                }
            }
            "<MPD" in text -> {
                val (manifest, urls) = keepRepresentations(text, root.location)
                bodies += Body(rootName, root.location, root.contentType, manifest.encodeToByteArray())
                urls.forEach { resources[downloads.name(it)] = it }
            }
            else -> throw PlaybackException(PlaybackError.NotMedia(item.uri, "it is a page or a document, not media, an HLS playlist or a DASH manifest"))
        }
        bodies.forEach { resources.remove(it.name) }
        return Plan(bodies, resources)
    }

    /**
     * About how many bytes the download needs, from the size of the file or from the stated
     * bandwidth of what was chosen and its length, or null when neither is known (#1286).
     */
    private var expected: Long? = null

    /** The start of a resource that is stored: its record, and where its bytes from byte 0 end. */
    private class Part(val record: StoredResponse, val end: Long)

    /** What [entry] holds from its first byte on, or null when it holds nothing a request can go on from. */
    private fun partOf(entry: SegmentStoreEntry): Part? {
        val record = runCatching { entry.record?.let(StoredResponse::decode) }.getOrNull() ?: return null
        val end = endOfRun(entry.spans())
        return Part(record, end).takeIf { end > 0 || record.size == 0L }
    }

    private fun holds(name: String): Boolean = store.open(name).use { Downloads.completeRecord(it) != null }

    private fun unreachable(address: String) =
        PlaybackException(PlaybackError.SchemeUnsupported(address, address.substringBefore(':'), "a download reads http and https only"))

    /**
     * Fetches [address] into the entry [name], from the end of what is stored of it (#1100). [moved]
     * is told how many bytes the store gained, or lost, after each part of a few megabytes; the
     * last part is the answer.
     */
    private suspend fun fetch(root: KtorMediaIo, name: String, address: String, moved: suspend (Long) -> Unit): Long {
        var part = store.open(name).use(::partOf)
        while (true) {
            val from = part?.end ?: 0L
            val opened = try {
                root.openRelated(address, null, from = from) ?: throw unreachable(address)
            } catch (refused: KtorMediaIoException) {
                // A file that is shorter now has no byte to go on from, so it is read from its start.
                if (part == null || refused.retryable) throw refused
                null
            }
            val stored = opened?.use { io ->
                val goesOn = part?.takeIf { io.firstByte == it.end && isSameFile(it.record, io) }
                if (part != null && goesOn == null) moved(-from)
                if (goesOn != null || io.firstByte == 0L) keep(name, io, goesOn, moved) else null
            }
            if (stored != null) return stored
            part = null
        }
    }

    /** [fetch] for the item that is one file, which [root] already asked for. */
    private suspend fun fetchFile(root: KtorMediaIo, name: String, moved: suspend (Long) -> Unit): Long {
        val held = store.open(name).use(::partOf)
        val part = held?.takeIf { root.seekable && isSameFile(it.record, root) }
        if (part != null) root.seek(part.end) else if (held != null) moved(-held.end)
        return keep(name, root, part, moved)
    }

    /** True when [io] answers with the file that [record] describes: the same size, and the same tag or the same date. */
    private fun isSameFile(record: StoredResponse, io: KtorMediaIo): Boolean = record.size == io.size &&
        if (record.entityTag != null || io.entityTag != null) record.entityTag == io.entityTag else record.lastModified == io.lastModified

    /**
     * Stores what [io] answers under [name], after [part] when there is one. It is published in
     * parts, also when the read fails or is cancelled, so the next run goes on from there. A server
     * that gives no size or no ranges cannot be asked to go on, so such a file counts only whole.
     */
    private suspend fun keep(name: String, io: KtorMediaIo, part: Part?, moved: suspend (Long) -> Unit): Long {
        if (part == null) store.remove(name)
        store.open(name).use { entry ->
            val size = io.size.takeIf { io.seekable }
            if (part == null && size != null) entry.putRecord(recordOf(io, size).encode())
            val buffer = ByteArray(64 * 1024)
            var at = part?.end ?: 0L
            while (true) {
                var taken = 0L
                var ended = false
                var whole = true
                val writer = entry.write(at)
                try {
                    while (taken < PART_BYTES) {
                        val read = io.read(buffer, 0, buffer.size)
                        if (read < 0) {
                            ended = true
                            break
                        }
                        whole = false
                        writer.write(buffer, 0, read)
                        whole = true
                        taken += read
                    }
                } finally {
                    writer.use { if (whole && taken > 0) it.publish() }
                }
                at += taken
                if (ended) {
                    if (size == null) entry.putRecord(recordOf(io, at).encode())
                    return taken
                }
                moved(taken)
            }
        }
    }

    /** Stores [body] whole. */
    private fun put(body: Body) {
        store.remove(body.name)
        store.open(body.name).use { entry ->
            entry.write(0).use { writer ->
                writer.write(body.bytes, 0, body.bytes.size)
                writer.publish()
            }
            entry.putRecord(recordOf(body.location, body.contentType, body.bytes.size.toLong()).encode())
        }
    }

    private fun recordOf(io: KtorMediaIo, size: Long) = recordOf(io.location, io.contentType, size, io.entityTag, io.lastModified)

    private fun recordOf(
        location: String,
        contentType: String?,
        size: Long,
        entityTag: String? = null,
        lastModified: String? = null,
    ) = StoredResponse(
        location = location,
        size = size,
        ranged = true,
        contentType = contentType,
        entityTag = entityTag,
        lastModified = lastModified,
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

    /** The average bandwidth of the one variant of [master], or its peak when that is all it states, in bits per second. */
    private fun bandwidthOf(master: String): Long? {
        val tag = master.split('\n').firstOrNull { it.startsWith("#EXT-X-STREAM-INF:") } ?: return null
        val attributes = parseHlsAttributes(tag.substringAfter(':'))
        return (attributes["AVERAGE-BANDWIDTH"] ?: attributes["BANDWIDTH"])?.toLongOrNull()
    }

    /** The length of the media playlist [text] in seconds. */
    private fun secondsOf(text: String): Double = text.split('\n').sumOf { line ->
        if (line.startsWith("#EXTINF:")) line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0 else 0.0
    }

    /** The media playlists [master] names, resolved against [base]. */
    private fun masterChildren(master: String, base: String, variables: HlsVariables): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in master.split('\n')) {
            val line = variables.replaceIn(raw.trim())
            when {
                line.startsWith("#EXT-X-MEDIA:") -> parseHlsAttributes(line.substringAfter(':'))["URI"]?.let { out += resolve(base, it) }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> out += resolve(base, line)
            }
        }
        return out.toList()
    }

    /** The segments, maps and keys of the media playlist [text] at [base]. A playlist that has not ended is refused. */
    private fun mediaResources(text: String, base: String, variables: HlsVariables): List<String> {
        if ("#EXT-X-ENDLIST" !in text) live()
        val out = LinkedHashSet<String>()
        for (raw in text.split('\n')) {
            val line = variables.replaceIn(raw.trim())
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

        /** Enough of the first bytes to tell a playlist or a manifest from a media file. */
        const val HEAD_BYTES = 512

        /** The choice that the state of a plain file names. */
        const val FILE = "file"

        /** How much of a file is stored at a time. A stopped download loses less than this. */
        const val PART_BYTES = 4L * 1024 * 1024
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
