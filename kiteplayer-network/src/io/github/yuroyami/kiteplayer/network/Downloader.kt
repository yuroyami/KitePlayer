@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.DownloadRefusal
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.internal.CodecChoice
import io.github.yuroyami.kiteplayer.internal.WEB_PAGE_HEAD
import io.github.yuroyami.kiteplayer.internal.isWebPage
import io.github.yuroyami.kiteplayer.internal.startsLikeMarkupList
import io.github.yuroyami.kiteplayer.internal.thumbnailImagesOf
import io.github.yuroyami.kiteplayer.internal.tracksInLanguages
import io.github.yuroyami.kiteplayer.network.dash.DashDownloads
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private class Plan(
        val bodies: List<Body>,
        val addresses: Map<String, String>,
        val file: Boolean = false,
        /** The names of the segments of each track, in their order. The film plays with a few of them missing. */
        val tracks: List<List<String>> = emptyList(),
    )

    /** The names of the files that the film plays without: those that the item brings, such as its cover (#1725), and the pictures of the seek bar (#1527). */
    private val brought = HashSet<String>()

    private var durationMicros: Long? = null

    /** The names of the segments that the server does not have (#1873). */
    private val gone = HashSet<String>()

    /** What the stream has of the languages that were asked for (#1883). */
    private var languages = DownloadLanguages()

    /** Whether the stream has a picture that this download leaves out (#1886). */
    private var pictureLeftOut = false

    /** What the state of a stored root that was cut to this very choice says, or null. The root itself no longer shows what it lost. */
    private var before: DownloadState? = null

    /** The choice that the stored root was cut down to, or null when none is stored. */
    private var stored: String? = null

    /**
     * The stored root names only what an earlier choice took. So another choice reads the root from
     * the server, and leaves the stored one until everything the new one names is there. An item
     * that was finished still plays offline while its quality or its languages change (#1118).
     */
    suspend fun run(client: HttpClient, progress: suspend (DownloadProgress) -> Unit) {
        if (item.parts.isNotEmpty()) refuse(DownloadRefusal.SeveralFiles)
        val key = selection.key()
        if (holds(downloads.name(item.uri))) stored = downloads.state()?.selection.orEmpty()
        // A file has nothing to choose from.
        var changes = stored != null && stored != key && stored != FILE
        if (changes) downloads.refetched = item.uri
        val state = downloads.state()
        // With signed addresses, those in the stored playlists no longer open, so what is missing needs new ones (#1761).
        val signs = store.addressRule != null && stored != null && stored != FILE && (changes || state?.let { it.done < it.total } != false)
        downloads.refetchesAll = signs
        if (stored == key && !signs) before = state
        val root = KtorMediaIo.open(item.uri, client, item.headers, HttpReaderPolicy(), redirects = null, meter = DownloadMeter(forPlayer = false), downloads = downloads)
        root.use {
            val details = detailsOf()
            val plan = withFiles(plan(root), details, root)
            if (plan.file && changes) {
                // The address held a playlist when it was stored.
                changes = false
                store.remove(downloads.name(item.uri))
            }
            val names = plan.bodies.mapTo(LinkedHashSet()) { it.name } + plan.addresses.keys
            downloads.list((names + downloads.listed()).toList())
            downloads.keep(details)
            total = plan.bodies.size + plan.addresses.size
            for (body in plan.bodies) {
                if (changes && body === plan.bodies.first()) continue
                if (signs || !holds(body.name)) put(body)
                done++
                bytes += body.bytes.size
            }
            // Every resource is looked up before the first request, so a status in between never
            // tells of fewer than are stored.
            val missing = LinkedHashMap<String, String>()
            val counted = HashMap<String, Long>()
            for ((name, address) in plan.addresses) {
                val part = store.open(name).use { entry ->
                    // An older version stored a login page like any segment, so it is asked for again (#1872).
                    if ((!plan.file || name in brought) && isWebPage(headOf(entry))) null else partOf(entry)
                }
                bytes += part?.end ?: 0
                if (part != null && part.end >= part.record.size) {
                    done++
                } else {
                    missing[name] = address
                    counted[name] = part?.end ?: 0L
                }
            }
            if (!changes) stored = if (plan.file) FILE else key
            fun finishWhenWhole() {
                if (changes && done + gone.size == total - 1) {
                    put(plan.bodies.first())
                    stored = key
                    done++
                    bytes += plan.bodies.first().bytes.size
                }
                if (done + gone.size == total) {
                    downloads.keepOnly(names)
                    expected = bytes
                }
            }
            finishWhenWhole()
            report(progress)
            val segments = plan.tracks.flatten().toSet()
            fetchAll(missing, { name, address, moved ->
                if (plan.file && name !in brought) fetchFile(root, name, moved) else fetch(root, name, address, counted[name] ?: 0L, moved)
            }, { name, failure -> (name in segments || name in brought) && failure.cause is ResourceGone }) { step ->
                bytes += step.bytes
                if (step.last) {
                    if (step.gone != null) {
                        downloads.putGone(step.gone)
                        gone += step.gone
                        if (step.gone in segments) refuseGaps(plan.tracks, segments.size)
                    } else {
                        done++
                    }
                    finishWhenWhole()
                }
                report(progress)
            }
        }
    }

    /**
     * Fails when so many segments are missing that the server, and not the stream, is at fault: more than
     * one in twenty, with two allowed in any film of two tracks, or the last three of a track, where playback ends with an error as well (#1827).
     */
    private fun refuseGaps(tracks: List<List<String>>, segments: Int) {
        val torn = tracks.any { track -> track.isNotEmpty() && track.takeLast(3).all { it in gone } }
        val lost = gone.count { it !in brought }
        if (!torn && lost <= maxOf(minOf(tracks.size, 2), segments / 20)) return
        throw PlaybackException(PlaybackError.SourceUnavailable(item.uri, null, "the server does not have $lost of the segments that it names", reason = SourceFailureReason.NotFound))
    }

    /** That the store gained [bytes], whether they are the [last] of a resource, and the name of one that the server does not have. */
    private class Step(val bytes: Long, val last: Boolean, val gone: String? = null)

    /**
     * Runs [fetch] for each of [missing], a few at a time, so the waits for the server overlap
     * (#1356). [step] is told in turn of what they stored. A failure of one ends all, unless [mayMiss]
     * says that the rest is worth having without it, and so does a cancel.
     */
    private suspend fun fetchAll(
        missing: Map<String, String>,
        fetch: suspend (name: String, address: String, moved: suspend (Long) -> Unit) -> Long,
        mayMiss: (name: String, failure: Exception) -> Boolean,
        step: suspend (Step) -> Unit,
    ) = coroutineScope {
        val waiting = Channel<Map.Entry<String, String>>(Channel.UNLIMITED)
        missing.entries.forEach { val _ = waiting.trySend(it) }
        waiting.close()
        val steps = Channel<Step>()
        launch {
            coroutineScope {
                repeat(REQUESTS) {
                    launch {
                        for ((name, address) in waiting) {
                            val rest = try {
                                fetch(name, address) { steps.send(Step(it, last = false)) }
                            } catch (failure: Exception) {
                                if (!mayMiss(name, failure)) throw failure
                                null
                            }
                            steps.send(Step(rest ?: 0, last = true, gone = name.takeIf { rest == null }))
                        }
                    }
                }
            }
            steps.close()
        }
        for (each in steps) step(each)
    }

    /** Writes how far the download has come where [KiteDownloads.status] reads it, and tells [progress]. */
    private suspend fun report(progress: suspend (DownloadProgress) -> Unit) {
        val state = DownloadState(done, total, bytes, stored.orEmpty(), expected, gone.size, languages, pictureLeftOut, durationMicros)
        store.open(downloads.stateName).use { it.putRecord(state.encode()) }
        progress(state.progress())
    }

    /** What the store keeps of the item. One that is nothing but an address, as for going on with a download, takes nothing away. */
    private fun detailsOf(): MediaItem {
        val given = item.asKept()
        return if (given == MediaItem(given.uri)) downloads.item() ?: given else given
    }

    /** [plan] with the files that [details] names on the network, unless the choice leaves them out (#1725). */
    private suspend fun withFiles(plan: Plan, details: MediaItem, root: KtorMediaIo): Plan {
        if (!selection.itemFiles) return plan
        val addresses = LinkedHashMap(plan.addresses)
        val bodies = plan.bodies.toMutableList()
        val held = plan.bodies.mapTo(HashSet()) { it.name } + addresses.keys
        // A login in one of these addresses is not kept with the details, and is still sent for the file.
        val login = (item.externalSubtitles.map { it.uri } + item.externalAudio.map { it.uri } + item.linkedFiles.map { it.uri } + listOfNotNull(item.cover?.uri, item.thumbnails?.uri, item.chaptersUri))
            .associateBy(::withoutLogin)
        fun take(uri: String): String? {
            val name = downloads.name(uri)
            if (!uri.isHttpUri() || name in held) return null
            addresses[name] = login[uri] ?: uri
            brought += name
            return addresses.getValue(name)
        }
        details.cover?.let { take(it.uri) }
        details.chaptersUri?.let { take(it) }
        details.externalSubtitles.forEach { take(it.uri) }
        val thumbnails = details.thumbnails?.uri?.takeIf { selection.thumbnails && !pictureLeftOut && it.isHttpUri() && downloads.name(it) !in held }
        if (thumbnails != null) {
            val list = fileOf(root, login[thumbnails] ?: thumbnails)
            if (list == null) {
                // Nothing there, or a file with its pictures inside it.
                val _ = take(thumbnails)
            } else {
                bodies += list
                // A bare name resolves against the place that the list is read from, as the player does.
                thumbnailImagesOf(list.bytes.decodeToString(), thumbnails).forEach { val _ = take(it) }
            }
        }
        // The others are small beside the film, and these are not.
        for (large in (details.externalAudio.map { it.uri } + details.linkedFiles.map { it.uri }).mapNotNull(::take)) {
            val size = sizeOf(root, large)
            expected = expected?.let { sum -> size?.plus(sum) }
        }
        return Plan(bodies, addresses, plan.file, plan.tracks)
    }

    /** The text file at [address], read whole, or null for one that the server does not have or that is no text (#1527). */
    private suspend fun fileOf(root: KtorMediaIo, address: String): Body? {
        val opened = try {
            root.openRelated(address, null) ?: throw unreachable(address)
        } catch (failure: Exception) {
            if (failure is ResourceGone || failure.cause is ResourceGone) return null
            throw failure
        }
        return opened.use { io ->
            val head = io.peek(WEB_PAGE_HEAD)
            if (isWebPage(head)) throw page(address)
            if (head.any { it.toInt() == 0 }) return null
            Body(downloads.name(address), io.location, io.contentType, readText(io).encodeToByteArray())
        }
    }

    /** What the server or the store says that [address] holds, in bytes, or null. */
    private suspend fun sizeOf(root: KtorMediaIo, address: String): Long? = try {
        root.openRelated(address, null)?.use { it.size }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The download itself says what is wrong with it.
        null
    }

    /** Reads the root and the playlists it names, and lists what the chosen rendition needs. Stores nothing. */
    private suspend fun plan(root: KtorMediaIo): Plan {
        val rootName = downloads.name(item.uri)
        val first = root.peek(HEAD_BYTES)
        if (startsLikeMarkupList(first)) refuse(DownloadRefusal.ListOfItems)
        val head = first.decodeToString().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (head.startsWith("[playlist]", ignoreCase = true)) refuse(DownloadRefusal.ListOfItems)
        if (!head.startsWith("#EXTM3U") && !head.startsWith("<")) {
            if (root.live) refuse(DownloadRefusal.LiveStream)
            if (selection.picture == DownloadPicture.Never && !isSoundFile(root.contentType, first)) refuse(DownloadRefusal.PictureInside)
            expected = root.size
            return Plan(emptyList(), mapOf(rootName to item.uri), file = true)
        }
        val text = readText(root)
        val resources = LinkedHashMap<String, String>()
        val bodies = ArrayList<Body>()
        val tracks = ArrayList<List<String>>()
        fun take(files: MediaFiles) {
            for (address in files.needed + files.segments) resources[downloads.name(address)] = address
            tracks += files.segments.map(downloads::name)
        }
        when {
            head.startsWith("#EXTM3U") -> {
                // Every HLS playlist has a tag of HLS. A list of songs has none (#1874).
                if ("#EXT-X-" !in text) refuse(DownloadRefusal.ListOfItems)
                hlsDrmRefusal(text, item.uri)?.let { throw it }
                val master = if ("#EXT-X-STREAM-INF:" in text) keepRendition(text) else null
                bodies += Body(rootName, root.location, root.contentType, (master ?: text).encodeToByteArray())
                if (master == null) {
                    // One playlist does not say what its segments hold.
                    if (selection.picture == DownloadPicture.Never && before == null && !isSoundPlaylist(text)) refuse(DownloadRefusal.PictureInside)
                    take(mediaFiles(text, root.location, HlsVariables.of(text, root.location)))
                    durationMicros = microsOf(secondsOf(text))
                } else {
                    var seconds = 0.0
                    var sound: Long? = 0
                    // The cut-down playlist keeps every tag of its own, these too.
                    val variables = HlsVariables.of(text, root.location)
                    for (child in masterChildren(master, root.location, variables)) {
                        val playlist = root.openRelated(child, null) ?: throw unreachable(child)
                        val body = playlist.use { readText(it) }
                        if (isWebPage(body.encodeToByteArray())) throw page(child)
                        hlsDrmRefusal(body, item.uri)?.let { throw it }
                        bodies += Body(downloads.name(child), playlist.location, playlist.contentType, body.encodeToByteArray())
                        take(mediaFiles(body, playlist.location, HlsVariables.of(body, playlist.location, variables)))
                        seconds = maxOf(seconds, secondsOf(body))
                        if (pictureLeftOut && before == null) sound = sound?.let { sum -> soundBytes(root, body, playlist.location, variables)?.plus(sum) }
                    }
                    durationMicros = microsOf(seconds)
                    val images = master.split('\n').firstOrNull { it.startsWith(IMAGE_STREAM) }?.let { parseHlsAttributes(it.substringAfter(':')) }
                    val imageList = images?.get("URI")?.let { resolve(root.location, variables.replaceIn(it)) }
                    val list = imageList?.let { fileOf(root, it) }
                    if (list != null) {
                        val text = list.bytes.decodeToString()
                        // One that has not ended is not that of a finished film, and the player shows none of it either.
                        if ("#EXT-X-ENDLIST" in text) {
                            bodies += list
                            for (address in mediaFiles(text, list.location, HlsVariables.of(text, list.location, variables)).segments) {
                                val name = downloads.name(address)
                                if (name !in resources) brought += name
                                resources[name] = address
                            }
                        }
                    }
                    val imageBytes = images?.get("BANDWIDTH")?.toLongOrNull()?.takeIf { list != null }?.let { (it / 8.0 * seconds).toLong() } ?: 0
                    expected = when {
                        !pictureLeftOut -> bandwidthOf(master)?.let { (it / 8.0 * seconds).toLong() + imageBytes }
                        before != null -> before?.expected
                        else -> sound
                    }
                    // The bandwidth that the playlist states counts the picture too.
                    val bandwidth = expected?.takeIf { pictureLeftOut && before == null && it > 0 && seconds > 0 }?.let { (it * 8 / seconds).toLong() }
                    if (bandwidth != null) {
                        val stated = master.replace(Regex("(#EXT-X-STREAM-INF:BANDWIDTH=)[0-9]+")) { it.groupValues[1] + bandwidth }
                        bodies[0] = Body(rootName, root.location, root.contentType, stated.encodeToByteArray())
                    }
                }
            }
            else -> {
                val dash = DashDownloads.plan(
                    text.encodeToByteArray(), root.location,
                    selection.maxVideoHeight, selection.maxBitrate, selection.audioLanguages, selection.subtitleLanguages,
                    selection.playsCodec, soundOnly = selection.picture != DownloadPicture.Wanted,
                    thumbnails = selection.thumbnails, maxThumbnailHeight = selection.maxThumbnailHeight,
                    codecs = codecs,
                ) ?: if ("<SmoothStreamingMedia" in text) refuse(DownloadRefusal.SmoothStreaming)
                else if ("<playlist" in text && "xspf" in text) refuse(DownloadRefusal.ListOfItems)
                else throw PlaybackException(
                    PlaybackError.NotMedia(item.uri, "it is a page or a document, not media, an HLS playlist or a DASH manifest"),
                )
                pictureLeftOut = dash.pictureLeftOut || before?.pictureLeftOut == true
                if (dash.hasPicture && selection.picture == DownloadPicture.Never) refuse(DownloadRefusal.PictureInside)
                bodies += Body(rootName, root.location, root.contentType, dash.manifest.encodeToByteArray())
                dash.addresses.forEach { resources[downloads.name(it)] = it }
                dash.thumbnails.mapTo(brought) { downloads.name(it) }
                dash.segments.mapTo(tracks) { track -> track.map(downloads::name) }
                languages = DownloadLanguages(dash.audioLanguages, dash.subtitleLanguages, dash.missingAudioLanguages, dash.missingSubtitleLanguages)
                expected = dash.expectedBytes
                durationMicros = dash.durationMicros
            }
        }
        bodies.forEach { resources.remove(it.name) }
        return Plan(bodies, resources, tracks = tracks)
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

    /** The first bytes that [entry] holds. */
    private fun headOf(entry: SegmentStoreEntry): ByteArray {
        val head = ByteArray(minOf(WEB_PAGE_HEAD.toLong(), endOfRun(entry.spans())).toInt())
        return if (head.isEmpty()) head else head.copyOf(entry.read(0, head, 0, head.size).coerceAtLeast(0))
    }

    /** The failure of a download that got a web page for [address], as from a network that asks for a login (#1872). */
    private fun page(address: String) =
        PlaybackException(PlaybackError.SourceUnavailable(item.uri, null, "a web page came in place of ${shownUri(address)}"))

    private fun unreachable(address: String) =
        PlaybackException(PlaybackError.SchemeUnsupported(address, address.substringBefore(':'), "a download reads http and https only"))

    /**
     * Fetches [address] into the entry [name], from the end of what is stored of it (#1100). [moved]
     * is told how many bytes the store gained, or lost, after each part of a few megabytes; the
     * last part is the answer. [counted] is how many bytes of it the caller has counted already.
     */
    private suspend fun fetch(root: KtorMediaIo, name: String, address: String, counted: Long, moved: suspend (Long) -> Unit): Long =
        SharedFetches.alone(name) { fetchAlone(root, name, address, counted, moved) }

    private suspend fun fetchAlone(root: KtorMediaIo, name: String, address: String, counted: Long, moved: suspend (Long) -> Unit): Long {
        // Nothing is removed before this turn, because another download may be storing it.
        if (store.open(name).use { isWebPage(headOf(it)) }) store.remove(name)
        var part = store.open(name).use(::partOf)
        // Another download that shares it stored it meanwhile.
        if (part != null && part.end >= part.record.size) return part.end - counted
        if ((part?.end ?: 0L) != counted) moved((part?.end ?: 0L) - counted)
        while (true) {
            val from = part?.end ?: 0L
            NetworkTurns.awaitTurn()
            val opened = try {
                root.openRelated(address, null, from = from) ?: throw unreachable(address)
            } catch (refused: KtorMediaIoException) {
                // A file that is shorter now has no byte to go on from, so it is read from its start.
                if (part == null || refused.retryable) throw refused
                null
            }
            val stored = opened?.use { io ->
                if (io.firstByte == 0L && isWebPage(io.peek(WEB_PAGE_HEAD))) throw page(address)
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
                        NetworkTurns.awaitTurn(io::letGo)
                        val read = io.read(buffer, 0, buffer.size)
                        if (read > 0) DownloadPace.after(read)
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

    private fun refuse(reason: DownloadRefusal): Nothing = throw PlaybackException(PlaybackError.DownloadRefused(item.uri, reason))

    /** The choice of the picture codec, or null when the app cannot tell what the device decodes in hardware. */
    private val codecs = selection.decodesInHardware?.let { CodecChoice(order = null, decodes = it) }

    // HLS

    /** The master [text] with one variant, and the audio and subtitle renditions [selection] asks for. */
    private suspend fun keepRendition(text: String): String? {
        val plays = selection.playsCodec ?: { true }
        // The network a steered stream starts on when it cannot ask, as an offline player cannot (#1426).
        val whole = hlsSteering(text)?.master ?: text
        pictureLeftOut = before?.pictureLeftOut == true
        if (selection.picture != DownloadPicture.Wanted && !pictureLeftOut) keepSound(whole, plays)?.let { return it }
        // With only the sound asked for, no bitrate fits, and then the smallest variant is taken.
        val rate = if (selection.picture == DownloadPicture.Wanted) selection.maxBitrate else 0
        val first = keepOneHlsVariant(whole, rate, selection.maxVideoHeight, decodable = plays) ?: return null
        val master = if (selection.picture == DownloadPicture.Wanted) inHardware(whole, first, plays) else first
        val one = master.variants[master.chosen]
        if (selection.picture == DownloadPicture.Never && !pictureLeftOut && !one.audioOnly) refuse(DownloadRefusal.PictureInside)
        if (!master.variants[master.chosen].codecs.all(plays)) {
            throw PlaybackException(
                PlaybackError.ConfigurationInvalid("no variant of ${shownUri(item.uri)} has only codecs that this device plays"),
            )
        }
        return keepRenditions(master.playlist.split('\n'))
    }

    /** The master [text] with the variant of [first], or with a better one that the device decodes in hardware (#1695). */
    private suspend fun inHardware(text: String, first: HlsMaster, plays: (String) -> Boolean): HlsMaster {
        val codecs = codecs ?: return first
        val known = playableHlsVariants(first.variants)
        val variants = first.variants.mapIndexed { at, variant -> variant.asStreamVariant(at) }
        val chosen = codecs.choose(variants, first.chosen) { variant ->
            variant.index in known && first.variants[variant.index].codecs.all(plays) && !first.variants[variant.index].dolbyVisionOnly &&
                variant.bitrate <= (selection.maxBitrate ?: Long.MAX_VALUE) && (variant.height ?: 0) <= (selection.maxVideoHeight ?: Int.MAX_VALUE)
        }
        return if (chosen == first.chosen) first else keepOneHlsVariant(text, null, null, wanted = chosen) ?: first
    }

    /**
     * The master [text] with the sound alone, or null when its sound is only inside the picture (#1886). The sound
     * renditions that the best variant names come, and the first of them takes the place of the variant. A master with
     * none gives its variant without a picture.
     */
    private fun keepSound(text: String, plays: (String) -> Boolean): String? {
        val best = keepOneHlsVariant(text, selection.maxBitrate, selection.maxVideoHeight, decodable = { hlsVideoCodecFamily(it) != null || plays(it) }) ?: return null
        val variant = best.variants[best.chosen]
        // With nothing but sound in the stream, the usual choice is right.
        if (best.variants.all { it.audioOnly }) return null
        val lines = best.playlist.split('\n').toMutableList()
        val sounds = renditions(lines, "AUDIO")
        val spoken = chosen(sounds, selection.audioLanguages).ifEmpty { sounds.filter { it.address }.take(1) }
        if (spoken.isNotEmpty() && spoken.all { it.address }) {
            val first = spoken.firstOrNull { it.default } ?: spoken.first()
            val tag = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
            val address = (tag + 1 until lines.size).first { lines[it].isNotBlank() && !lines[it].startsWith("#") }
            val codecs = variant.attributes["CODECS"]?.split(',')?.map { it.trim() }
                ?.filter { it.isNotEmpty() && hlsVideoCodecFamily(it) == null && it.substringBefore('.') !in SUBTITLE_CODECS }.orEmpty()
            lines[tag] = "#EXT-X-STREAM-INF:BANDWIDTH=${variant.bandwidth}" +
                (if (codecs.isEmpty()) "" else ",CODECS=\"${codecs.joinToString(",")}\"") +
                listOf("AUDIO", "SUBTITLES").mapNotNull { key -> variant.attributes[key]?.let { ",$key=\"$it\"" } }.joinToString("")
            lines[address] = parseHlsAttributes(lines[first.line].substringAfter(':')).getValue("URI")
            // A rendition with no address of its own is the one that the variant holds.
            lines[first.line] = lines[first.line].replace(Regex("([:,])URI=\"[^\"]*\",?")) { it.groupValues[1] }.trimEnd(',')
            for (one in sounds) if (!one.address) lines[one.line] = ""
            pictureLeftOut = true
            return keepRenditions(lines)
        }
        val alone = best.variants.withIndex().filter { it.value.audioOnly && it.value.codecs.all(plays) }
        val one = (alone.filter { it.value.bandwidth <= (selection.maxBitrate ?: Long.MAX_VALUE) }.maxByOrNull { it.value.bandwidth } ?: alone.minByOrNull { it.value.bandwidth })
            ?: return null
        pictureLeftOut = true
        return keepOneHlsVariant(text, null, null, wanted = one.index)?.let { keepRenditions(it.playlist.split('\n')) }
    }

    /**
     * About how many bytes the sound of the media playlist [text] has (#1886). A master states no size for a sound of its own.
     * So the size of one segment, from the middle, stands for all of them, unless the playlist says where each one lies.
     */
    private suspend fun soundBytes(root: KtorMediaIo, text: String, base: String, outer: HlsVariables): Long? {
        val variables = HlsVariables.of(text, base, outer)
        val segments = ArrayList<Triple<String, Double, Long?>>()
        var length = 0.0
        var range: Long? = null
        for (raw in text.split('\n')) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF:") -> length = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-BYTERANGE:") -> range = line.substringAfter(':').substringBefore('@').trim().toLongOrNull()
                line.isEmpty() || line.startsWith("#") -> {}
                else -> {
                    segments += Triple(resolve(base, variables.replaceIn(line)), length, range)
                    range = null
                }
            }
        }
        if (segments.isEmpty()) return null
        if (segments.all { it.third != null }) return segments.sumOf { it.third ?: 0 }
        val (address, seconds) = segments[segments.size / 2]
        if (seconds <= 0.0) return null
        return sizeOf(root, address)?.let { (it / seconds * secondsOf(text)).toLong() }
    }

    /** [lines] of a master with one variant, with the sounds and the subtitles that were asked for. */
    private fun keepRenditions(lines: List<String>): String {
        val dropped = HashSet<Int>()
        val images = lines.withIndex().filter { it.value.startsWith(IMAGE_STREAM) }
        val image = chosenImages(images)
        for (each in images) if (each.index != image) dropped += each.index
        val sounds = renditions(lines, "AUDIO")
        val spoken = chosen(sounds, selection.audioLanguages).ifEmpty { sounds.filter { it.address }.take(1) }
        // A rendition with no address of its own is in the variant, so it always comes along.
        val heard = (spoken + sounds.filter { !it.address }).mapNotNull { it.language }
        val texts = renditions(lines, "SUBTITLES")
        val forced = texts.filter { it.forced }.let { list -> tracksInLanguages(list.map { it.language to it.name }, heard).map(list::get) }
        val read = chosen(texts, selection.subtitleLanguages) + forced
        for (one in sounds + texts) if (one.address && one !in spoken && one !in read) dropped += one.line
        // Another camera is a film of its own, and only the first one comes (#1592).
        renditions(lines, "VIDEO").forEach { dropped += it.line }
        languages = DownloadLanguages(
            audio = heard.distinct(),
            subtitles = read.mapNotNull { it.language }.distinct(),
            missingAudio = missingIn(sounds, selection.audioLanguages),
            missingSubtitles = missingIn(texts, selection.subtitleLanguages),
        )
        return lines.filterIndexed { at, _ -> at !in dropped }.joinToString("\n")
    }

    /** The place of the one of [images] whose pictures come, by the height of a picture, or null for none (#1527). */
    private fun chosenImages(images: List<IndexedValue<String>>): Int? {
        if (!selection.thumbnails || pictureLeftOut) return null
        val heights = images.mapNotNull { (at, line) ->
            val attributes = parseHlsAttributes(line.substringAfter(':'))
            if (attributes["URI"].isNullOrBlank()) null else at to (attributes["RESOLUTION"]?.substringAfter('x', "")?.trim()?.toIntOrNull() ?: 0)
        }
        return (heights.filter { it.second <= (selection.maxThumbnailHeight ?: 0) }.maxByOrNull { it.second } ?: heights.minByOrNull { it.second })?.first
    }

    /** One `EXT-X-MEDIA` tag, on line [line] of the master. [address] is false for one that is part of the variant. */
    private class Rendition(val line: Int, val language: String?, val name: String?, val address: Boolean, val default: Boolean, val forced: Boolean)

    private fun renditions(lines: List<String>, type: String): List<Rendition> = lines.withIndex()
        .filter { it.value.startsWith("#EXT-X-MEDIA:") }
        .map { it.index to parseHlsAttributes(it.value.substringAfter(':')) }
        .filter { (_, attributes) -> attributes["TYPE"] == type }
        .map { (line, attributes) ->
            Rendition(
                line, attributes["LANGUAGE"], attributes["NAME"], attributes["URI"] != null,
                attributes["DEFAULT"] == "YES", attributes["FORCED"] == "YES",
            )
        }

    /** Those of [from] in [wanted], by the rule of playback (#1883), or else the default ones. */
    private fun chosen(from: List<Rendition>, wanted: List<String>): List<Rendition> =
        tracksInLanguages(from.map { it.language to it.name }, wanted).map(from::get).ifEmpty { from.filter { it.default } }

    private fun missingIn(from: List<Rendition>, wanted: List<String>): List<String> =
        wanted.filter { tracksInLanguages(from.map { one -> one.language to one.name }, listOf(it)).isEmpty() }

    /** The average bandwidth of the one variant of [master], or its peak when that is all it states, in bits per second. */
    private fun bandwidthOf(master: String): Long? {
        val tag = master.split('\n').firstOrNull { it.startsWith("#EXT-X-STREAM-INF:") } ?: return null
        val attributes = parseHlsAttributes(tag.substringAfter(':'))
        return (attributes["AVERAGE-BANDWIDTH"] ?: attributes["BANDWIDTH"])?.toLongOrNull()
    }

    private fun microsOf(seconds: Double): Long? = (seconds * 1_000_000).toLong().takeIf { it > 0 }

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

    /** The files of one track: its [segments] in their order, and the maps and keys that nothing plays without. */
    private class MediaFiles(val segments: List<String>, val needed: List<String>)

    /** The files of the media playlist [text] at [base]. A playlist that has not ended is refused. */
    private fun mediaFiles(text: String, base: String, variables: HlsVariables): MediaFiles {
        if ("#EXT-X-ENDLIST" !in text) refuse(DownloadRefusal.LiveStream)
        val segments = LinkedHashSet<String>()
        val needed = LinkedHashSet<String>()
        // The server does not have a segment that EXT-X-GAP marks, and the player does not ask for it (#1708).
        var gap = false
        for (raw in text.split('\n')) {
            val line = variables.replaceIn(raw.trim())
            when {
                line.startsWith("#EXT-X-MAP:") -> parseHlsAttributes(line.substringAfter(':'))["URI"]?.let { needed += resolve(base, it) }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attributes = parseHlsAttributes(line.substringAfter(':'))
                    val key = attributes["URI"]?.let { resolve(base, it) }
                    if (attributes["METHOD"] != "NONE" && key != null && key.isHttpUri()) needed += key
                }
                line == "#EXT-X-GAP" -> gap = true
                line.isEmpty() || line.startsWith("#") -> {}
                else -> {
                    if (!gap) segments += resolve(base, line)
                    gap = false
                }
            }
        }
        // A file that holds its own map is needed whole.
        return MediaFiles((segments - needed).toList(), needed.toList())
    }

    private fun resolve(base: String, reference: String): String =
        resolveReference(base, reference).firstOrNull() ?: base

    private companion object {
        const val IMAGE_STREAM = "#EXT-X-IMAGE-STREAM-INF:"

        /** The subtitle formats that a variant names among its codecs. */
        val SUBTITLE_CODECS = setOf("wvtt", "stpp")

        /** The endings of a sound file and of a sound segment. */
        val SOUND_ENDINGS = setOf("aac", "mp3", "m4a", "ac3", "ec3")

        /** Whether the file of [contentType] that starts with [head] is known to be sound alone. */
        fun isSoundFile(contentType: String?, head: ByteArray): Boolean {
            if (contentType?.trim()?.startsWith("audio/", ignoreCase = true) == true) return true
            fun has(text: String, at: Int) = head.size >= at + text.length && text.indices.all { head[at + it].toInt() == text[it].code }
            return has("ID3", 0) || has("fLaC", 0) || has("RIFF", 0) && has("WAVE", 8) || has("ftypM4A", 4) || has("ftypM4B", 4)
        }

        /** Whether the segments of the media playlist [text] are sound by their names. */
        fun isSoundPlaylist(text: String): Boolean = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .all { it.substringBefore('?').substringAfterLast('.', "").lowercase() in SOUND_ENDINGS }

        const val MAX_PLAYLIST_BYTES = 16 * 1024 * 1024

        /** Enough of the first bytes to tell a playlist or a manifest from a media file. */
        const val HEAD_BYTES = 512

        /** The choice that the state of a plain file names. */
        const val FILE = "file"

        /**
         * How many resources are fetched at a time. Small and the same for every server, because
         * some limit the requests of one client.
         */
        const val REQUESTS = 4

        /** How much of a file is stored at a time. A stopped download loses less than this. */
        const val PART_BYTES = 4L * 1024 * 1024
    }
}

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

/** Lets one download at a time fetch a resource, because the episodes of a show share some (#1277). */
private object SharedFetches {
    private class Turn {
        val mutex = Mutex()
        var users = 0
    }

    private val lock = StoreLock()
    private val turns = HashMap<String, Turn>()

    suspend fun <T> alone(name: String, block: suspend () -> T): T {
        val turn = lock.withLock { turns.getOrPut(name) { Turn() }.also { it.users++ } }
        try {
            return turn.mutex.withLock { block() }
        } finally {
            lock.withLock { if (--turn.users == 0) turns.remove(name) }
        }
    }
}
