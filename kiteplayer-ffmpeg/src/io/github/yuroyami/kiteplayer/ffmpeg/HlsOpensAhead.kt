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
        first.init?.let { start(Request(it.address, it.offset, it.length)) }
        start(Request(first.address, first.offset, if (joinsRanges) runLength(playlist.segments) else first.length))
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

    private fun start(request: Request) {
        val answer = CompletableDeferred<MediaIo?>()
        val job = synchronized(lock) {
            if (closed || request in started || started.size >= MOST_AT_ONCE) return
            scope.launch {
                try {
                    val reader = upstream(request.address, request.offset, request.length)
                    // Nobody waits any more, so nobody else closes it.
                    if (!answer.complete(reader)) reader?.close()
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

        /** More than the parts that open a stream: playlists, maps and first segments of the picture and its sounds. */
        const val MOST_AT_ONCE = 8
        val KEEP_FOR = 10.seconds
    }
}
