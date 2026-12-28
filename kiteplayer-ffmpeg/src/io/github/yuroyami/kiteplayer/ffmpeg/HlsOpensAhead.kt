@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.network.HlsSegment
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Asks for what FFmpeg will ask for next while it opens an HLS stream or seeks in it, so the round
 * trips run beside each other instead of one after another (#1850, #1862).
 *
 * FFmpeg opens a stream in a fixed order: each playlist, then for each one its map and its first
 * segment. [expectPlaylist] starts the first kind, and a playlist that comes back starts the two
 * requests it names itself. [open] hands over what was started, or asks as before. A finished
 * playlist is always opened at its first segment, even for an item that starts later. A live one is
 * opened where FFmpeg works out, so nothing of it is guessed. [seek] starts the segments a seek needs,
 * from the same playlists.
 *
 * What nobody took within [KEEP_FOR], and what is left when the item closes, is closed here.
 */
internal class HlsOpensAhead(
    lifetime: Job,
    /**
     * True when FFmpeg reads the playlists itself, as the DASH stand-in writes them. It then asks for
     * neighbouring byte ranges of one file as one range. The variant switch gives each segment an
     * address of its own, so there they stay apart.
     */
    private val joinsRanges: Boolean,
    private val upstream: suspend (address: String, offset: Long, length: Long?) -> MediaIo?,
) : AutoCloseable {
    private data class Request(val address: String, val offset: Long, val length: Long?)

    private class Started(val answer: CompletableDeferred<MediaIo?>, val job: Job)

    // Supervised, because a request that fails answers only the one who takes it.
    private val scope = CoroutineScope(SupervisorJob(lifetime) + Dispatchers.Default)
    private val lock = SynchronizedObject()
    private val started = HashMap<Request, Started>()

    /** The playlists whose first bytes of media are asked for as soon as they are read. */
    private val opening = HashSet<String>()
    /** What each media playlist of the stream is, by its address. Empty when seeks are not helped. */
    private var kinds: Map<String, Kind> = emptyMap()

    /** The finished playlists read, by address, the newest last, and the last addresses opened. */
    private val tracks = LinkedHashMap<String, Track>()
    private val recent = ArrayDeque<String>()

    /**
     * The headers the finished playlists name, and the short ones read so far. FFmpeg asks for the header
     * of every track again at each seek, those that do not play included (#1869).
     */
    private val maps = HashSet<Request>()
    private val keptMaps = LinkedHashMap<Request, HeldBytes>()
    private var closed = false

    /** What a playlist carries: a variant, which holds the picture, or a sound of its own. */
    enum class Kind { Variant, Sound }

    /** A finished playlist. It is taken apart at the first seek, since many streams are never sought in. */
    private inner class Track(val kind: Kind, text: String, base: String) {
        val segments: List<HlsSegment> by lazy { segmentsOf(text, base) }
        val addresses: Set<String> by lazy { segments.mapTo(HashSet()) { it.address } }
    }

    /** Says what the playlists of the stream are, in the master's order, so that [seek] knows its tracks. */
    fun playlists(kinds: Map<String, Kind>) = synchronized(lock) { this.kinds = kinds }

    /**
     * The stream seeks to [targetMicros] from its start. FFmpeg goes to the picture's segment that holds the
     * target and to the sound's segment that holds the start of that one, and reads on from there. All
     * of them are asked for now, up to a moment after the target. What an earlier seek asked for and
     * nobody took is closed.
     *
     * [sound] is the place of the selected sound among the [sounds] of the stream. When each of them is a
     * playlist of its own, that says which one plays now, even right after a change (#1869). Otherwise it
     * is the sound that was read last.
     */
    fun seek(targetMicros: Long, sound: Int = -1, sounds: Int = 0) {
        val (stale, playing) = synchronized(lock) {
            val stale = started.values.toList().also { started.clear() }
            val named = kinds.filterValues { it == Kind.Sound }.keys.toList().takeIf { it.size == sounds }?.getOrNull(sound)
            stale to Kind.entries.map { kind ->
                if (kind == Kind.Sound && named != null) {
                    tracks[named]
                } else {
                    recent.asReversed().firstNotNullOfOrNull { address -> tracks.values.firstOrNull { it.kind == kind && address in it.addresses } }
                }
            }
        }
        stale.forEach(::discard)
        val (picture, heard) = playing
        val start = picture?.segments?.holding(targetMicros) ?: return
        startFrom(picture.segments, start, targetMicros)
        heard?.segments?.let { segments -> segments.holding(picture.segments[start].startMicros)?.let { startFrom(segments, it, targetMicros) } }
    }

    private fun List<HlsSegment>.holding(micros: Long): Int? =
        indexOfFirst { micros < it.startMicros + it.durationMicros }.takeIf { it >= 0 }

    /** Asks for the segments from [index] to the one that holds a moment after [targetMicros]. */
    private fun startFrom(segments: List<HlsSegment>, index: Int, targetMicros: Long) {
        for (at in index until segments.size) {
            val segment = segments[at]
            if (at > index) {
                // Parts of one file go one after the other, as at the open.
                if (segment.startMicros > targetMicros + SOON_MICROS || segment.address == segments[at - 1].address) return
            }
            if (segment.gap) continue
            start(Request(segment.address, segment.offset, if (joinsRanges) runLength(segments.subList(at, segments.size)) else segment.length))
        }
    }

    private fun segmentsOf(text: String, base: String): List<HlsSegment> =
        readSwitchablePlaylist(text, base, "map", "segment", keepUpToAMap = true)?.segments.orEmpty()

    /** Asks for the playlist at [address]. With [andItsStart], its map and first segment follow once it is read. */
    fun expectPlaylist(address: String, andItsStart: Boolean) {
        if (andItsStart) synchronized(lock) { opening += address }
        start(Request(address, 0L, null))
    }

    /** The media playlist [text], read from [base], is what FFmpeg opens next. */
    fun read(text: String, base: String) {
        if (text.length > LONGEST_PLAYLIST || "#EXT-X-ENDLIST" !in text || "#EXT-X-START:" in text || "#EXT-X-DEFINE:" in text) return
        val segments = segmentsOf(text, base)
        val first = segments.firstOrNull()?.takeUnless { it.gap } ?: return
        val media = Request(first.address, first.offset, if (joinsRanges) runLength(segments) else first.length)
        val map = first.init
        when {
            map == null -> start(media)
            map.address != media.address -> {
                start(Request(map.address, map.offset, map.length))
                start(media)
            }
            // Two parts of one file go one after the other, as FFmpeg asks for them: a segment store
            // answers the second from what the first one brought, and asks the server twice otherwise.
            else -> start(Request(map.address, map.offset, map.length), then = media)
        }
    }

    /** Keeps the playlist [text] at [address] for [seek]. A live one moves on, so it is not kept. */
    fun keep(text: String, base: String, kind: Kind, address: String) {
        if (text.length > LONGEST_PLAYLIST || "#EXT-X-ENDLIST" !in text || "#EXT-X-DEFINE:" in text) return
        synchronized(lock) {
            tracks.remove(address)
            tracks[address] = Track(kind, text, base)
            while (tracks.size > KEPT_TRACKS) tracks.remove(tracks.keys.first())
            for (map in mapsOf(text, base)) if (maps.size < KEPT_MAPS) maps += map
        }
    }

    /** The headers that the playlist [text] names, each once. */
    private fun mapsOf(text: String, base: String): Set<Request> = text.lineSequence()
        .filter { it.startsWith("#EXT-X-MAP:") }.distinct()
        .mapNotNullTo(HashSet()) { line ->
            val attributes = parseHlsAttributes(line.substringAfter(':'))
            val address = attributes["URI"]?.let { Playlists.resolve(base, it) } ?: return@mapNotNullTo null
            val range = attributes["BYTERANGE"] ?: return@mapNotNullTo Request(address, 0L, null)
            val length = range.substringBefore('@').trim().toLongOrNull() ?: return@mapNotNullTo null
            Request(address, range.substringAfter('@', "0").trim().toLongOrNull() ?: return@mapNotNullTo null, length)
        }

    /** The header [request] from [reader], read whole and kept when it is short, or [reader] as it is. */
    private suspend fun keepMap(request: Request, reader: MediaIo): MediaIo {
        val length = request.length ?: reader.size
        if (length == null || length > LONGEST_KEPT_MAP) return reader
        val held = heldWhole(reader, request.copy(length = length))
        if (held.length.toLong() == length) synchronized(lock) { if (!closed) keptMaps[request] = held }
        return held.again()
    }

    /** How many bytes of the first segment's file the first segments name without a gap, or null for all of it. */
    private fun runLength(segments: List<HlsSegment>): Long? {
        val first = segments.first()
        var end = first.offset + (first.length ?: return null)
        for (segment in segments.drop(1)) {
            if (segment.address != first.address || segment.offset != end || segment.init !== first.init) break
            end += segment.length ?: break
        }
        return end - first.offset
    }

    /** The reader for these bytes: the one asked for ahead, or a new one. */
    suspend fun open(address: String, offset: Long = 0L, length: Long? = null): MediaIo? {
        val request = Request(address, offset, length)
        val (ahead, map) = synchronized(lock) {
            keptMaps[request]?.let { return it.again() }
            started.remove(request) to (request in maps)
        }
        val reader = if (ahead == null) {
            upstream(address, offset, length)
        } else {
            try {
                ahead.answer.await()
            } catch (failure: Throwable) {
                discard(ahead)
                throw failure
            }
        }
        if (map && reader != null) return keepMap(request, reader)
        val whole = offset == 0L && length == null
        val (starts, kind) = synchronized(lock) {
            val kind = if (whole) kinds[address] else null
            if (kind == null) {
                recent += address
                if (recent.size > RECENT) recent.removeFirst()
            }
            (whole && opening.remove(address)) to kind
        }
        return if ((starts || kind != null) && reader != null) PlaylistReading(reader, address, starts, kind) else reader
    }

    /**
     * These bytes read whole, which the next [open] of them gets too. For what must be known to be there
     * before FFmpeg asks for it (#1834).
     */
    suspend fun hold(address: String, offset: Long = 0L, length: Long? = null): MediaIo? {
        val request = Request(address, offset, length)
        val reader = open(address, offset, length) ?: return null
        if (reader is HeldBytes && synchronized(lock) { request in keptMaps }) return reader
        val held = try {
            HeldBytes(readWhole(reader, LONGEST_HELD, address), offset, reader.size, reader.location, reader.contentType)
        } finally {
            reader.close()
        }
        synchronized(lock) {
            if (!closed) started[request] = Started(CompletableDeferred(held.again()), Job().apply { complete() })
        }
        return held
    }

    /** Asks for [request], and for [then] once [request] was read whole. */
    private fun start(request: Request, then: Request? = null) {
        if (then != null && (request.length ?: Long.MAX_VALUE) > LONGEST_MAP) return
        val answer = CompletableDeferred<MediaIo?>()
        val job = synchronized(lock) {
            if (closed || request in started || started.size >= MOST_AT_ONCE) return
            scope.launch {
                try {
                    val opened = upstream(request.address, request.offset, request.length)
                    val reader = if (then == null || opened == null) opened else heldWhole(opened, request)
                    // Nobody waits any more, so nobody else closes it.
                    if (!answer.complete(reader)) reader?.close()
                    if (then != null && reader != null) start(then)
                } catch (failure: Throwable) {
                    answer.completeExceptionally(failure)
                    if (failure is CancellationException) throw failure
                }
            }.also { started[request] = Started(answer, it) }
        }
        scope.launch {
            job.join()
            delay(KEEP_FOR)
            synchronized(lock) { started[request]?.takeIf { it.answer === answer }?.also { started.remove(request) } }?.let(::discard)
        }
    }

    /** Reads [request]'s bytes from [reader] and closes it, for a reader of the same bytes in memory. */
    private suspend fun heldWhole(reader: MediaIo, request: Request): HeldBytes = try {
        val bytes = ByteArray(checkNotNull(request.length).toInt())
        var filled = 0
        while (filled < bytes.size) {
            val count = reader.read(bytes, filled, bytes.size - filled)
            if (count < 0) break
            if (count == 0) delay(1) else filled += count
        }
        HeldBytes(bytes.copyOf(filled), request.offset, reader.size, reader.location, reader.contentType)
    } finally {
        reader.close()
    }

    /** [bytes] of a file, which begin at [start] in it. Its positions are the file's. */
    private class HeldBytes(
        private val bytes: ByteArray,
        private val start: Long,
        override val size: Long?,
        override val location: String?,
        override val contentType: String?,
    ) : MediaIo {
        private var position = start
        val length: Int get() = bytes.size

        /** A new reader of the same bytes. */
        fun again() = HeldBytes(bytes, start, size, location, contentType)
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            val at = position - start
            if (at !in 0L until bytes.size.toLong()) return -1
            val count = minOf(length, bytes.size - at.toInt())
            bytes.copyInto(into, offset, at.toInt(), at.toInt() + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position
        }

        override fun close() = Unit
    }

    /** Ends [ahead], and closes the reader it already has. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun discard(ahead: Started) {
        ahead.answer.cancel()
        ahead.job.cancel()
        if (!ahead.answer.isCancelled && ahead.answer.getCompletionExceptionOrNull() == null) ahead.answer.getCompleted()?.close()
    }

    override fun close() {
        val left = synchronized(lock) {
            closed = true
            keptMaps.clear()
            started.values.toList().also { started.clear() }
        }
        left.forEach(::discard)
        scope.cancel()
    }

    /** A playlist on its way to its reader, which is kept, and with [starts] opened from, once it was read to its end. */
    private inner class PlaylistReading(
        private val upstream: MediaIo,
        private val address: String,
        private val starts: Boolean,
        private val kind: Kind?,
    ) : MediaIo by upstream {
        private var text: ByteArray? = ByteArray(8_192)
        private var filled = 0

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            val count = upstream.read(into, offset, length)
            var held = text ?: return count
            if (count > 0) {
                if (filled + count > LONGEST_PLAYLIST) {
                    text = null
                    return count
                }
                if (filled + count > held.size) held = held.copyOf(maxOf(held.size * 2, filled + count)).also { text = it }
                into.copyInto(held, filled, offset, offset + count)
                filled += count
            } else if (count < 0) {
                text = null
                val whole = held.decodeToString(0, filled)
                val base = upstream.location ?: address
                if (starts) read(whole, base)
                if (kind != null) keep(whole, base, kind, address)
            }
            return count
        }

        override suspend fun seek(position: Long) {
            // Read out of order, it is not collected whole.
            text = null
            upstream.seek(position)
        }
    }

    private companion object {
        /** The longest playlist worth reading twice, in bytes: hours of segments. */
        const val LONGEST_PLAYLIST = 512 * 1024

        /** The longest map that is read into memory ahead of the segment after it in the same file. */
        const val LONGEST_MAP = 1024L * 1024

        /** More than the parts that open a stream: playlists, maps and first segments of the picture and its sounds. */
        const val MOST_AT_ONCE = 8
        val KEEP_FOR = 10.seconds

        /** The most that [hold] takes: any playlist and any header. */
        const val LONGEST_HELD = 16L * 1024 * 1024

        /** Several sounds and variants are kept for a seek, and it takes the ones read last. */
        const val KEPT_TRACKS = 8

        /** How many headers are kept, and the longest of them. Most are a kilobyte. */
        const val KEPT_MAPS = 32
        const val LONGEST_KEPT_MAP = 64L * 1024

        /** Enough of the last addresses for a sound in short segments to leave the picture's among them. */
        const val RECENT = 12

        /** How far past the target a seek reads before the picture shows and the sound has its lead. */
        const val SOON_MICROS = 1_000_000L
    }
}
