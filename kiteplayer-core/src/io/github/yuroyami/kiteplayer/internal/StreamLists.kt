package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaylistContents
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import io.github.yuroyami.kiteplayer.spi.StreamListFound
import kotlinx.coroutines.CancellationException

/*
 * An item that is a list of streams (#450, #1312): the PLS or M3U link of a radio station. Its first
 * entry that opens plays, each tried as an item of its own, so it opens with its own headers, through
 * the resolver any other item gets. The entries are read by the reader of openPlaylist.
 */

/** How the entries of an item that is a list of streams are read and reached. */
internal class StreamListRules(
    /**
     * The application's own reader of the item, whose [MediaIo.openRelated] serves the entries too,
     * or null when an entry is resolved as any address is.
     */
    val ownReader: MediaIoFactory? = null,
    /** The encoding of a list that is not Unicode and does not say, or null to detect it. */
    val fallbackEncoding: String? = null,
)

/** Reads the entries of the list in [bytes], which was read at [base], or null when it is no list this reads. */
internal fun MediaBackend.listEntries(
    bytes: ByteArray,
    base: String,
    headers: Map<String, String>,
    fallbackEncoding: String?,
): List<PlaylistEntry>? = listContents(bytes, base, headers, fallbackEncoding)?.entries

/** [listEntries], with what the list says about itself. */
internal fun MediaBackend.listContents(
    bytes: ByteArray,
    base: String,
    headers: Map<String, String>,
    fallbackEncoding: String?,
): PlaylistContents? {
    val parser = subtitleFileParser()
    val text = decodeSubtitleBytes(
        bytes,
        fallback = fallbackEncoding,
        eastAsian = { data, encoding -> parser?.decode(data, encoding) },
    ).text
    val parsed = try {
        PlaylistText.contentsOrRefusal(text, base) ?: return null
    } catch (refused: PlaylistTooLong) {
        throw PlaybackException(PlaybackError.NotMedia(base, refused.message))
    }
    if (headers.isEmpty()) return parsed
    // The list's own headers go only to its own server, as for an external subtitle.
    return parsed.withEntries(
        parsed.entries.map { entry ->
            val item = entry.item
            if (!sameHttpOrigin(item.uri, base)) return@map entry
            PlaylistEntry(item.copy(headers = headers + item.headers), entry.attributes, entry.length, entry.artwork)
        },
    )
}

internal fun PlaylistContents.withEntries(entries: List<PlaylistEntry>) = PlaylistContents(entries, title, author, artwork, guides)

/**
 * Opens [item] through [backend], or the first entry that opens when it is a list of streams, whose
 * names the session then carries for a stream that names itself nothing. Each entry gets its reader
 * from [resolve]. A list that names a list is followed, [MAX_LIST_DEPTH] deep at most, and never back
 * to one of the lists [above]. One open tries [MAX_LIST_TRIES] entries over all its lists, which
 * [tries] counts.
 */
@OptIn(KitePlayerInternalApi::class)
internal suspend fun openStreamOrList(
    backend: MediaBackend,
    item: MediaItem,
    context: OpenContext,
    rules: StreamListRules,
    resolve: suspend (MediaItem) -> MediaIo?,
    above: List<String> = emptyList(),
    tries: ListTries = ListTries(),
): BackendSession {
    if (item.parts.isNotEmpty()) return openPart(backend, item, context, rules, resolve)
    val list = listOnDisk(item)
    val lists = above.toMutableList().also { it += item.uri }
    val entries = if (list != null) {
        backend.listEntries(list, item.uri, emptyMap(), rules.fallbackEncoding)
            // An HLS playlist, or a file that only has the name of a list.
            ?: return backend.open(item, context)
    } else {
        try {
            return backend.open(item, context)
        } catch (found: StreamListFound) {
            lists += found.address
            backend.listEntries(found.bytes, found.address, item.headers, rules.fallbackEncoding).orEmpty()
        }
    }
    if (entries.isEmpty()) throw PlaybackException(PlaybackError.NotMedia(item.label, "the playlist names no stream"))
    if (tries.depth >= MAX_LIST_DEPTH) {
        throw PlaybackException(PlaybackError.NotMedia(item.label, "the playlist names playlists $MAX_LIST_DEPTH levels deep"))
    }
    val depth = tries.depth
    var last: Throwable? = null
    for (entry in entries) {
        val named = entry.item
        if (named.uri in lists) {
            last = PlaybackException(PlaybackError.NotMedia(item.label, "the playlist names itself"))
            continue
        }
        if (++tries.count > MAX_LIST_TRIES) {
            throw PlaybackException(
                PlaybackError.NotMedia(item.label, "none of the first $MAX_LIST_TRIES streams of the playlist opened; openPlaylist makes a queue of a list of channels"),
            )
        }
        // Everything the application asked of the item holds for the stream that plays it.
        val factory = rules.ownReader?.let { own -> MediaIoFactory { relatedReader(own, named.uri) } }
        val stream = item.copy(uri = named.uri, headers = named.headers, io = factory, formatHint = null)
        var reader: MediaIo? = null
        try {
            reader = resolve(stream) ?: factory?.open()
            val owned = reader
            val session = openStreamOrList(
                backend,
                if (owned == null) stream else stream.copy(io = SessionReader(named.uri, owned) { resolve(stream) ?: factory?.open() }),
                context,
                StreamListRules(factory, rules.fallbackEncoding),
                resolve,
                lists,
                tries.also { it.depth++ },
            )
            return named(session, named)
        } catch (failure: Throwable) {
            // The backend's own unwind may have closed the reader first. A second close is allowed.
            val _ = reader?.let { runCatching { it.close() } }
            if (failure is CancellationException) throw failure
            last = failure
        } finally {
            tries.depth = depth
        }
    }
    throw last ?: PlaybackException(PlaybackError.NotMedia(item.label, "no stream the playlist names could be opened"))
}

/** The bytes of [item] when it is a file on disk with the name of a playlist, which nothing else reads as one. */
private fun listOnDisk(item: MediaItem): ByteArray? {
    if (item.io != null) return null
    val path = localPathOf(item.uri) ?: return null
    val name = path.lowercase()
    val hint = item.formatHint
    val named = if (hint == null) LIST_ENDINGS.any { name.endsWith(it) } else hint.lowercase() in LIST_HINTS
    if (!named) return null
    return (readExternalFile(path, FileLimit(LIST_BYTES, "playlist")) as? ExternalFile.Read)?.bytes
}

/** The reader of [address] from the reader that [own] opens, which stays open until the stream's closes. */
private suspend fun relatedReader(own: MediaIoFactory, address: String): MediaIo {
    val list = own.open()
    val stream = try {
        list.openRelated(address)
    } catch (failure: Throwable) {
        list.close()
        throw failure
    }
    if (stream == null) {
        list.close()
        throw PlaybackException(PlaybackError.NotMedia(address, "the item's reader does not open this entry of its list"))
    }
    return RelatedStreamIo(stream, list)
}

/** [stream], and [list], the reader it came from and may share a client with. */
private class RelatedStreamIo(private val stream: MediaIo, private val list: MediaIo) : MediaIo by stream {
    override fun close() {
        try {
            stream.close()
        } finally {
            list.close()
        }
    }
}

/** [session] with the title, the artist and the album that a list gives [entry], where the stream says none. */
private fun named(session: BackendSession, entry: MediaItem): BackendSession {
    val names = buildMap {
        entry.title?.let { put("title", it) }
        entry.artist?.let { put("artist", it) }
        entry.album?.let { put("album", it) }
    }
    return if (names.isEmpty()) session else ListedSession(session, names)
}

private class ListedSession(private val session: BackendSession, names: Map<String, String>) : BackendSession by session {
    override val source: PlayerMediaSource = session.source.let { source ->
        if (source is RecordingCapable) ListedRecordingSource(source, source, names) else ListedSource(source, names)
    }
}

private open class ListedSource(private val stream: PlayerMediaSource, private val names: Map<String, String>) :
    PlayerMediaSource by stream {
    override val metadata: Map<String, String> get() = withNames(stream.metadata)

    fun withNames(tags: Map<String, String>): Map<String, String> {
        val missing = names.filterKeys { name -> tags.none { (key, value) -> key.equals(name, ignoreCase = true) && value.isNotBlank() } }
        return if (missing.isEmpty()) tags else tags + missing
    }
}

/**
 * [tags], which a packet of this source brought, with the names of the list the stream came from
 * where they say none. A packet carries the stream's own tags, which replace the ones shown.
 */
internal fun PlayerMediaSource.withListNames(tags: Map<String, String>): Map<String, String> = when (this) {
    is ExternalAudioSource -> main.withListNames(tags)
    is ListedSource -> withNames(tags)
    is PartSource -> metadata
    else -> tags
}

private class ListedRecordingSource(stream: PlayerMediaSource, recorder: RecordingCapable, names: Map<String, String>) :
    ListedSource(stream, names), RecordingCapable by recorder

/** How deep one open is in lists that name lists, and how many entries it tried. */
internal class ListTries {
    var depth: Int = 0
    var count: Int = 0
}

/** The most entries one open tries. The backups of one station need a handful. */
private const val MAX_LIST_TRIES = 20

/** How many lists deep a list of a list of streams is followed. */
private const val MAX_LIST_DEPTH = 3

/** The most bytes a list of streams has, as for a list of openPlaylist. */
private const val LIST_BYTES = 32 * 1024 * 1024

private val LIST_HINTS = setOf("pls", "m3u", "m3u8", "xspf", "jspf", "asx", "wax", "wvx", "wpl", "zpl")
private val LIST_ENDINGS = LIST_HINTS.map { ".$it" }

/** Whether [path], in lower case, names a list by its ending, and never by `.m3u8`, which is HLS. */
internal fun namesListFile(path: String): Boolean = !path.endsWith(".m3u8") && LIST_ENDINGS.any { path.endsWith(it) }
