package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.network.HlsMaster
import io.github.yuroyami.kiteplayer.network.HlsProtection
import io.github.yuroyami.kiteplayer.network.StreamKeys
import io.github.yuroyami.kiteplayer.network.hlsDrmRefusal
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.readHlsProtection
import io.github.yuroyami.kiteplayer.network.refusesProtection
import io.github.yuroyami.kiteplayer.network.withoutProtectedSessionKeys
import io.github.yuroyami.kiteplayer.webm.Webm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor

/**
 * [reader], the reader of the HLS item at [uri], with every playlist and initialization as FFmpeg can
 * use them under digital rights management (#1514).
 *
 * - A media playlist loses the key lines that FFmpeg misreads, as [HlsProtection] says. A playlist
 *   that [keys] cannot open is refused with a typed error.
 * - An initialization that a playlist names is read once, before that playlist is given out, because
 *   only it may name the key. It is then served from memory, as [Fmp4.statingPatterns] writes it.
 *
 * Every other byte passes through as it came. [keys] is null for an item without keys, whose clear
 * streams this leaves as they are.
 */
internal class HlsProtectedReader(
    private val reader: MediaIo,
    private val uri: String,
    val keys: StreamKeys?,
) : MediaIo by reader {

    /** What an `EXT-X-MAP` names, as it is served. */
    private class Init(val bytes: ByteArray, val location: String?, val tracks: List<Fmp4.Track>, val webm: Boolean)

    private val initLock = Mutex()

    /** The initializations read, oldest first. Under [initLock]. */
    private val inits = LinkedHashMap<HlsProtection.InitMap, Init>()

    /** [inits] by address, for the opens, which wait for no lock. */
    @Volatile
    private var served: Map<String, List<Pair<HlsProtection.InitMap, Init>>> = emptyMap()

    private class Text(val bytes: ByteArray, val location: String?, val contentType: String?)

    /** The playlists that [offer] read, for the first open of each. */
    private val ready = HashMap<String, Result<Text>>()
    private val readyLock = Mutex()

    /** Whether a playlist named a system of digital rights management. */
    @Volatile
    private var declared = false

    /**
     * The media playlist [text] at [location] as FFmpeg reads it.
     *
     * @throws PlaybackException when it is protected and the keys do not open it
     */
    suspend fun accept(text: String, location: String): String {
        val read = readHlsProtection(text, location) ?: return text
        if (read.declared) declared = true
        if (keys == null && !read.declared) return text
        for (part in read.parts) refusalOf(part, read.declared)?.let { throw it }
        return if (read.declared) read.playlist() else text
    }

    /** Why [part] cannot play as far as its playlist says, or null. */
    private suspend fun statedRefusal(part: HlsProtection.Part): PlaybackException? {
        val system = part.system ?: return null
        if (keys == null) return unsupported(system)
        if (part.readable) return null
        // Without a map the segments are MPEG-TS, which Common Encryption keys do not open.
        if (part.map == null) return unsupported(system)
        return keys.missing(part.keyIds)?.let(keys::keyMissing)
    }

    /** Why [part] of a playlist cannot play, or null. [declared] says whether the playlist names a system at all. */
    private suspend fun refusalOf(part: HlsProtection.Part, declared: Boolean): PlaybackException? {
        statedRefusal(part)?.let { return it }
        if (keys == null || part.readable) return null
        val init = part.map?.let { initialization(it) } ?: return null
        if (init.webm) return part.system?.let(::unsupported)
        // A playlist with no key line at all may still be protected: only its initialization says so.
        if (part.system == null && declared) return null
        val protections = init.tracks.flatMap { it.protections }.filterNotNull()
        keys.missing(protections.mapNotNull { it.keyId })?.let { return keys.keyMissing(it) }
        // FFmpeg takes the protection of the first sample description of a track only.
        val hidden = init.tracks.any { track -> track.protection == null && track.protections.any { it != null } }
        return if (hidden) unsupported(part.system ?: "Common Encryption in a second sample description") else null
    }

    private fun unsupported(system: String) = PlaybackException(PlaybackError.DrmUnsupported(uri, system))

    /** What [map] names, read once, or null when it cannot be read here and is left to FFmpeg. */
    private suspend fun initialization(map: HlsProtection.InitMap): Init? {
        // One that is encrypted as a file is read where its key is.
        if (map.encrypted) return null
        return initLock.withLock {
            inits[map]?.let { return it }
            val (bytes, location) = try {
                val opened = if (map.offset == 0L && map.length == null) reader.openRelated(map.address) else reader.openRelated(map.address, map.offset, map.length)
                opened?.use { readUpTo(it, map.length ?: MAX_INIT_BYTES) to it.location } ?: return null
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                // FFmpeg asks for it again, and what fails then is the stream's own failure.
                return null
            }
            val webm = Webm.isWebm(bytes)
            val stated: ByteArray
            val tracks: List<Fmp4.Track>
            try {
                stated = if (webm) bytes else Fmp4.statingPatterns(bytes)
                tracks = if (webm) emptyList() else Fmp4.tracks(stated)
            } catch (failure: Fmp4UnsupportedException) {
                throw unsupported("Common Encryption that this player cannot read: ${failure.message}")
            }
            Init(stated, location, tracks, webm).also { read ->
                inits[map] = read
                while (inits.size > MAX_INITS) inits.remove(inits.keys.first())
                served = inits.entries.groupBy({ it.key.address }, { it.key to it.value })
            }
        }
    }

    override suspend fun openRelated(uri: String): MediaIo? {
        readyLock.withLock { ready.remove(uri) }?.let { read ->
            return read.getOrThrow().let { TextMediaIo(it.bytes, it.location, it.contentType) }
        }
        fromMemory(uri, 0L, null)?.let { return it }
        return reader.openRelated(uri)?.let { overlaid(uri, 0L, Checked(it, uri)) }
    }

    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? {
        if (offset == 0L && length == null) return openRelated(uri)
        return fromMemory(uri, offset, length) ?: reader.openRelated(uri, offset, length)?.let { overlaid(uri, offset, it) }
    }

    /** The initialization that the bytes from [offset] of [address] are, or null. */
    private fun fromMemory(address: String, offset: Long, length: Long?): MediaIo? {
        val (_, init) = served[address]?.firstOrNull { (map, _) ->
            map.offset == offset && (map.length == length || map.length == null)
        } ?: return null
        return BytesMediaIo(init.bytes, init.location)
    }

    /** [opened], at [offset] of [address], with the initializations in that file as they are served. */
    private fun overlaid(address: String, offset: Long, opened: MediaIo): MediaIo {
        val inside = served[address]?.filter { (map, init) -> map.offset + init.bytes.size > offset } ?: return opened
        return if (inside.isEmpty()) opened else Overlaid(opened, offset, inside.map { (map, init) -> map.offset to init.bytes })
    }

    /**
     * What a playlist offers: its text without what no key opens, the [master] kept from it, or null
     * for a media playlist, and the variants that no key opens.
     */
    class Offer(val text: String, val master: HlsMaster?, val refused: Set<Int>)

    /**
     * What the master playlist [text], read against [base], offers with the keys. [keep] chooses a
     * variant among those that are not refused, or answers null for a media playlist.
     *
     * The playlists of the variant chosen are read here and kept for their first open. The other
     * variants' playlists are read only for a stream that names a system of rights management.
     *
     * @throws PlaybackException when nothing in it can play
     */
    suspend fun offer(text: String, base: String, keep: (String, Set<Int>) -> HlsMaster?): Offer {
        var plain = withoutProtectedSessionKeys(text)
        val named = hlsDrmRefusal(text, uri)
        if (named != null) {
            if (keys == null) throw named
            declared = true
        }
        // A clear stream asks for its playlists when FFmpeg does, and for no other.
        if (keys == null) return Offer(text, keep(text, emptySet()), emptySet())
        val refused = LinkedHashMap<Int, PlaybackException>()
        while (true) {
            val master = keep(plain, refused.keys) ?: return Offer(text, null, emptySet())
            if (master.chosen in refused) throw refused.values.first()
            val refusal = take(Playlists.resolve(base, master.addresses[master.chosen])) ?: run {
                // One sound of several that no key opens is left out, and the only one stops the variant.
                val sounds = renditions(master.playlist, "AUDIO")
                val silent = sounds.associateWith { sound -> sound["URI"]?.let { take(Playlists.resolve(base, it)) } }.filterValues { it != null }
                if (silent.size < sounds.size) plain = without(plain, silent.keys)
                silent.values.firstOrNull().takeIf { silent.size == sounds.size }
            }
            if (refusal != null) {
                refused[master.chosen] = refusal
                continue
            }
            if (declared) others(master, base, refused)
            // Kept again, because a sound may have left the text.
            return Offer(plain, checkNotNull(keep(plain, refused.keys)), refused.keys)
        }
    }

    /** Adds to [refused] each other variant of [master] whose playlist says that no key opens it. */
    private suspend fun others(master: HlsMaster, base: String, refused: MutableMap<Int, PlaybackException>) {
        val left = master.addresses.indices.filter { it != master.chosen && it !in refused }
        val found = arrayOfNulls<PlaybackException>(master.addresses.size)
        suspend fun look(index: Int) {
            found[index] = stated(Playlists.resolve(base, master.addresses[index]))
        }
        // With no dispatcher to come back on, as in FFmpeg's own reads on the web, nothing may wait.
        if (currentCoroutineContext()[ContinuationInterceptor] == null) {
            left.forEach { look(it) }
        } else {
            for (some in left.chunked(READS_AT_ONCE)) coroutineScope { some.forEach { launch { look(it) } } }
        }
        for (index in left) found[index]?.let { refused[index] = it }
    }

    /** What the playlist at [address] says against playing it, without its initializations. One that cannot be read says nothing. */
    private suspend fun stated(address: String): PlaybackException? = try {
        reader.openRelated(address)?.use { opened ->
            val text = readPlaylist(opened, address).decodeToString()
            readHlsProtection(text, opened.location ?: address)?.parts?.firstNotNullOfOrNull { statedRefusal(it) }
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
    }

    /** Reads the playlist at [address] now, keeps it for its first open, and answers why it cannot play, or null. */
    private suspend fun take(address: String): PlaybackException? {
        // Only FFmpeg puts a variable of the master in, and it meets the refusal then.
        if ("{$" in address) return null
        readyLock.withLock { ready[address] }?.let { return it.exceptionOrNull() as? PlaybackException }
        val read = try {
            val opened = reader.openRelated(address) ?: return null
            opened.use {
                val bytes = readPlaylist(it, address)
                val location = it.location ?: address
                Result.success(Text(checked(bytes, location), location, it.contentType))
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (failure.refusesProtection) return failure as PlaybackException
            Result.failure(failure)
        }
        readyLock.withLock { ready[address] = read }
        return null
    }

    /** [bytes], a playlist read from [location], as FFmpeg reads it, or the same array for one with nothing to change. */
    private suspend fun checked(bytes: ByteArray, location: String): ByteArray {
        val text = bytes.decodeToString()
        val accepted = accept(text, location)
        return if (accepted === text) bytes else accepted.encodeToByteArray()
    }

    /** Passes [upstream], opened whole at [address], through, or the playlist it turns out to be as [accept] writes it. */
    private inner class Checked(private val upstream: MediaIo, private val address: String) : MediaIo by upstream {
        private var from: MediaIo? = null

        override val size: Long? get() = (from ?: upstream).size

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            val source = from ?: run {
                val sniffed = SniffedMediaIo.sniff(upstream, HLS_SNIFF_BYTES)
                if (startsLikeHls(sniffed.head)) BytesMediaIo(checked(readPlaylist(sniffed, address), upstream.location ?: address), null) else sniffed
            }.also { from = it }
            return source.read(into, offset, length)
        }

        override suspend fun seek(position: Long) {
            (from ?: upstream.also { from = it }).seek(position)
        }
    }

    private companion object {
        /** The most an initialization may hold. One is a few kilobytes. */
        const val MAX_INIT_BYTES = 4L shl 20

        /** The initializations kept, more than a live playlist names at once. */
        const val MAX_INITS = 64

        /** How many playlists are read at the same time. */
        const val READS_AT_ONCE = 4

        /** The renditions of [type] in [master], as their attributes. */
        fun renditions(master: String, type: String): List<Map<String, String>> = master.lineSequence()
            .filter { it.startsWith("#EXT-X-MEDIA:") }.map { parseHlsAttributes(it.substringAfter(':')) }.filter { it["TYPE"] == type }.toList()

        /** [master] without the lines of [renditions]. */
        fun without(master: String, renditions: Set<Map<String, String>>): String = if (renditions.isEmpty()) {
            master
        } else {
            master.lineSequence().filterNot { it.startsWith("#EXT-X-MEDIA:") && parseHlsAttributes(it.substringAfter(':')) in renditions }.joinToString("\n")
        }

        suspend fun readUpTo(io: MediaIo, limit: Long): ByteArray {
            var bytes = ByteArray(minOf(limit, 64L shl 10).toInt())
            var filled = 0
            while (filled < limit) {
                if (filled == bytes.size) bytes = bytes.copyOf(minOf(limit, bytes.size * 2L).toInt())
                val count = io.read(bytes, filled, bytes.size - filled)
                if (count < 0) break
                // Nothing yet, and more may come.
                if (count == 0) kotlinx.coroutines.delay(1)
                filled += count
            }
            return bytes.copyOf(filled)
        }
    }
}

/** A playlist in memory, which says where it came from and as what. */
private class TextMediaIo(bytes: ByteArray, override val location: String?, override val contentType: String?) : MediaIo by BytesMediaIo(bytes, location)

/** [upstream], which stands at [position] of its file, with each of [patches] in the place it starts at. */
private class Overlaid(private val upstream: MediaIo, private var position: Long, private val patches: List<Pair<Long, ByteArray>>) : MediaIo by upstream {
    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(into, offset, length)
        if (count <= 0) return count
        for ((start, bytes) in patches) {
            val from = maxOf(start, position)
            val to = minOf(start + bytes.size, position + count)
            if (from < to) bytes.copyInto(into, offset + (from - position).toInt(), (from - start).toInt(), (to - start).toInt())
        }
        position += count
        return count
    }

    override suspend fun seek(position: Long) {
        upstream.seek(position)
        this.position = position
    }
}
