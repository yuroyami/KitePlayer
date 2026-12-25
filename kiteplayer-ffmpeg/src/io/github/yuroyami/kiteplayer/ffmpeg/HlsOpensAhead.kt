@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.HlsSegment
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
 * Asks for what FFmpeg will ask for next while it opens an HLS stream, so the round trips of the
 * open run beside each other instead of one after another (#1850).
 *
 * FFmpeg opens a stream in a fixed order: each playlist, then for each one its map and its first
 * segment. [expectPlaylist] starts the first kind, and a playlist that comes back starts the two
 * requests it names itself. [open] hands over what was started, or asks as before. A finished
 * playlist is always opened at its first segment, even for an item that starts later. A live one is
 * opened where FFmpeg works out, so nothing of it is guessed.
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
    private var closed = false

    /** Asks for the playlist at [address]. With [andItsStart], its map and first segment follow once it is read. */
    fun expectPlaylist(address: String, andItsStart: Boolean) {
        if (andItsStart) synchronized(lock) { opening += address }
        start(Request(address, 0L, null))
    }

    /** The media playlist [text], read from [base], is what FFmpeg opens next. */
    fun read(text: String, base: String) {
        if (text.length > LONGEST_PLAYLIST || "#EXT-X-ENDLIST" !in text || "#EXT-X-START:" in text || "#EXT-X-DEFINE:" in text) return
        val playlist = readSwitchablePlaylist(text, base, "map", "segment", keepUpToAMap = true) ?: return
        val first = playlist.segments.firstOrNull() ?: return
        val media = Request(first.address, first.offset, if (joinsRanges) runLength(playlist.segments) else first.length)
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
        val ahead = synchronized(lock) { started.remove(request) }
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
        val starts = offset == 0L && length == null && synchronized(lock) { opening.remove(address) }
        return if (starts && reader != null) StartReading(reader, address) else reader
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
    private suspend fun heldWhole(reader: MediaIo, request: Request): MediaIo = try {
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
            started.values.toList().also { started.clear() }
        }
        left.forEach(::discard)
        scope.cancel()
    }

    /** A playlist on its way to its reader, which starts the requests it names once it was read to its end. */
    private inner class StartReading(private val upstream: MediaIo, private val address: String) : MediaIo by upstream {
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
                read(held.decodeToString(0, filled), upstream.location ?: address)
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
    }
}
