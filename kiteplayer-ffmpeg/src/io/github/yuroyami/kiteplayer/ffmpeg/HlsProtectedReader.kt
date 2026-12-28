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
import io.github.yuroyami.kiteplayer.network.withoutProtectedSessionKeys
import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import io.github.yuroyami.kiteplayer.webm.Webm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.microseconds

/**
 * [reader], the reader of the HLS item at [uri], with every playlist and initialization as FFmpeg can
 * use them under digital rights management (#1514).
 *
 * - A media playlist loses the key lines that FFmpeg misreads, as [HlsProtection] says. A playlist
 *   that [keys] cannot open is refused with a typed error.
 * - An initialization that a playlist names is read once, before that playlist is given out, because
 *   only it may name the key. It is then served from memory, as [Fmp4.statingPatterns] writes it.
 *
 * A stream that starts with something it can play plays that much: its playlists end where the
 * part begins that nobody can play, and [protectedPart] says so (#1522). The clear segments of an
 * initialization whose key is missing go with that initialization in the clear, because FFmpeg asks
 * for the key even when no sample needs it.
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

    /** Why a playlist cannot play from [atMicros] on, which is zero for one that cannot play at all. */
    private class Stop(val atMicros: Long, val refusal: PlaybackException)

    /** The first stop of the playlists that play. */
    @Volatile
    private var stop: Stop? = null

    /** Whether a playlist that the server has not finished stopped, so every other one ends too. */
    @Volatile
    private var liveStopped = false

    /** The part that follows what plays, and that nobody can play, or null (#1522). */
    val protectedPart: ProtectedPart?
        get() = stop?.let { ProtectedPart(if (liveStopped) null else it.atMicros.microseconds, it.refusal.error) }

    private fun stopsAt(found: Stop) {
        if (found.atMicros < (stop?.atMicros ?: Long.MAX_VALUE)) stop = found
    }

    /**
     * The media playlist [text] at [location] as FFmpeg reads it, up to where nobody can play it.
     *
     * @throws PlaybackException when its first segment is protected and the keys do not open it
     */
    suspend fun accept(text: String, location: String): String {
        val read = readHlsProtection(text, location) ?: return text
        if (read.declared) declared = true
        val found = stopOf(read)
        if (found != null) {
            if (found.atMicros == 0L) throw found.refusal
            if (!read.ended) liveStopped = true
            stopsAt(found)
        }
        // Sound and picture end together. The times of two live playlists do not compare.
        val until = if (read.ended) stop?.atMicros else found?.atMicros
        val ends = !read.ended && liveStopped
        if (until == null && !ends) return if (read.declared) read.playlist() else text
        for (part in read.parts) if (until == null || part.startMicros < until) part.map?.let { map -> if (part.system == null) clearInitialization(map) }
        return read.playlist(until, ends)
    }

    /** Where nobody can play [read] on, or null when it plays to its end. */
    private suspend fun stopOf(read: HlsProtection): Stop? {
        if (keys != null || read.declared) {
            for (part in read.parts) refusalOf(part, read.declared)?.let { return Stop(part.startMicros, it) }
        }
        val next = read.next ?: return null
        val id = next.keyId
        return Stop(read.lengthMicros, if (keys != null && id != null) keys.keyMissing(id) else unsupported(next.system))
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

    /** Serves the initialization that [map] names in the clear when nobody has its key. Its segments that play are clear. */
    private suspend fun clearInitialization(map: HlsProtection.InitMap) {
        val init = initialization(map) ?: return
        val ids = init.tracks.flatMap { it.protections }.filterNotNull().mapNotNull { it.keyId }
        if (ids.isEmpty() || keys != null && keys.missing(ids) == null) return
        val clear = Fmp4.withoutProtection(init.bytes)
        initLock.withLock { keep(map, Init(clear, init.location, Fmp4.tracks(clear), webm = false)) }
    }

    /** Keeps [init] as what [map] names. Under [initLock]. */
    private fun keep(map: HlsProtection.InitMap, init: Init) {
        inits[map] = init
        while (inits.size > MAX_INITS) inits.remove(inits.keys.first())
        served = inits.entries.groupBy({ it.key.address }, { it.key to it.value })
    }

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
            Init(stated, location, tracks, webm).also { keep(map, it) }
        }
    }

    override suspend fun openRelated(uri: String): MediaIo? {
        readyLock.withLock { ready.remove(uri) }?.let { read ->
            return read.getOrThrow().let { TextMediaIo(checked(it.bytes, it.location ?: uri), it.location, it.contentType) }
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
     * variant among those that are not refused, or answers null for a media playlist. A variant that
     * plays whole goes before one that only starts with something that plays (#1522).
     *
     * The playlists of the variant chosen are read here and kept for their first open. The other
     * variants' playlists are read only for a stream that names a system of rights management. With
     * [readsAhead] off, as for a stream whose addresses only FFmpeg knows, an item without keys has
     * nothing read here.
     *
     * @throws PlaybackException when nothing in it can play
     */
    suspend fun offer(text: String, base: String, readsAhead: Boolean, keep: suspend (String, Set<Int>) -> HlsMaster?): Offer {
        val named = hlsDrmRefusal(text, uri)
        if (keys == null && !readsAhead) {
            if (named != null) throw named
            return Offer(text, keep(text, emptySet()), emptySet())
        }
        if (named != null) declared = true
        var plain = if (named == null) text else withoutProtectedSessionKeys(text)
        val refused = LinkedHashMap<Int, PlaybackException>()
        // The variants that play up to a protected part, which count as refused until nothing else is left.
        val partly = LinkedHashMap<Int, PlaybackException>()
        while (true) {
            val out = refused.keys + partly.keys
            val master = keep(plain, out) ?: return Offer(text, null, emptySet())
            if (master.chosen in out) {
                if (partly.isEmpty()) throw refused.values.first()
                val last = checkNotNull(keep(plain, refused.keys))
                look(last, base) { plain = without(plain, it) }?.let { stopsAt(it) }
                return Offer(plain, checkNotNull(keep(plain, refused.keys)), refused.keys)
            }
            val found = look(master, base) { plain = without(plain, it) }
            if (found != null) {
                (if (found.atMicros == 0L) refused else partly)[master.chosen] = found.refusal
            }
            if (declared) others(master, base, refused, partly)
            // Kept again, because a sound may have left the text.
            if (found == null) return Offer(plain, checkNotNull(keep(plain, refused.keys + partly.keys)), refused.keys + partly.keys)
        }
    }

    /**
     * Reads the playlists of the variant that [master] keeps, and answers where nobody can play it
     * on, or null. One sound of several that no key opens leaves the text, which [leaveOut] then gets,
     * and the only one stops the variant.
     */
    private suspend fun look(master: HlsMaster, base: String, leaveOut: (Set<Map<String, String>>) -> Unit): Stop? {
        val address = Playlists.resolve(base, master.addresses[master.chosen])
        val beside = if (opensAheadSupported && currentCoroutineContext()[ContinuationInterceptor] != null) {
            renditions(master.playlist, "AUDIO").mapNotNull { it["URI"] }.map { Playlists.resolve(base, it) }.distinct().filter { it != address }.take(READS_AT_ONCE - 1)
        } else {
            emptyList()
        }
        // FFmpeg asks for the sounds next, so they do not wait for the picture's answer (#1850).
        val picture = coroutineScope {
            beside.forEach { launch { take(it) } }
            take(address)
        }
        // The sounds of a clear stream are read when FFmpeg asks for them.
        if (picture?.atMicros == 0L || keys == null && !declared) return picture
        val sounds = renditions(master.playlist, "AUDIO").associateWith { sound -> sound["URI"]?.let { take(Playlists.resolve(base, it)) } }
        val silent = sounds.filterValues { it?.atMicros == 0L }
        if (silent.isNotEmpty() && silent.size == sounds.size) return silent.values.first()
        if (silent.isNotEmpty()) leaveOut(silent.keys)
        return (sounds.values + picture).filterNotNull().filter { it.atMicros > 0 }.minByOrNull { it.atMicros }
    }

    /** Adds each other variant of [master] that its playlist refuses to [refused], and one it refuses later on to [partly]. */
    private suspend fun others(master: HlsMaster, base: String, refused: MutableMap<Int, PlaybackException>, partly: MutableMap<Int, PlaybackException>) {
        val left = master.addresses.indices.filter { it != master.chosen && it !in refused && it !in partly && looked.add(it) }
        val found = arrayOfNulls<Stop>(master.addresses.size)
        suspend fun look(index: Int) {
            found[index] = stated(Playlists.resolve(base, master.addresses[index]))
        }
        // With no dispatcher to come back on, as in FFmpeg's own reads on the web, nothing may wait.
        if (currentCoroutineContext()[ContinuationInterceptor] == null) {
            left.forEach { look(it) }
        } else {
            for (some in left.chunked(READS_AT_ONCE)) coroutineScope { some.forEach { launch { look(it) } } }
        }
        for (index in left) found[index]?.let { (if (it.atMicros == 0L) refused else partly)[index] = it.refusal }
    }

    /** The variants that [others] has read. */
    private val looked = HashSet<Int>()

    /** Where the playlist at [address] says that nobody can play it on, without its initializations. One that cannot be read says nothing. */
    private suspend fun stated(address: String): Stop? = try {
        reader.openRelated(address)?.use { opened ->
            val text = readPlaylist(opened, address).decodeToString()
            readHlsProtection(text, opened.location ?: address)?.parts?.firstNotNullOfOrNull { part -> statedRefusal(part)?.let { Stop(part.startMicros, it) } }
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
    }

    /** Reads the playlist at [address] now, keeps it for its first open, and answers where nobody can play it on, or null. */
    private suspend fun take(address: String): Stop? {
        // Only FFmpeg puts a variable of the master in, and it meets the refusal then.
        if ("{$" in address) return null
        val read = readyLock.withLock { ready[address] } ?: try {
            val opened = reader.openRelated(address) ?: return null
            opened.use {
                Result.success(Text(readPlaylist(it, address), it.location ?: address, it.contentType))
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Result.failure(failure)
        }.also { made -> readyLock.withLock { ready[address] = made } }
        val text = read.getOrNull() ?: return null
        val protection = readHlsProtection(text.bytes.decodeToString(), text.location ?: address) ?: return null
        if (protection.declared) declared = true
        return stopOf(protection)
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

    internal companion object {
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
