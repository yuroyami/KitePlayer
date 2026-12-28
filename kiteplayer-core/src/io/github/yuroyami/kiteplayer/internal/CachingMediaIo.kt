@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.IoCachePolicy
import io.github.yuroyami.kiteplayer.MediaIo
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.atomicfu.atomic

/**
 * The byte cache: one contiguous RAM window over the wrapped [MediaIo].
 *
 * What it buys, in order of value on a network stream:
 *  - Chunked upstream reads: each upstream read asks for [IoCachePolicy.readChunkBytes], so a
 *    source that can answer that much at once sees far fewer round trips than the demuxer's
 *    small reads would make. A source that answers less, as a network reader answering about
 *    8 KiB a read does, is asked as often as it answers.
 *  - A free seek-back window: a seek landing inside the window is served from RAM with NO
 *    upstream seek, which on http means no new ranged request. This is the piece that makes
 *    scrubbing a network stream tolerable.
 *  - An honest [io.github.yuroyami.kiteplayer.Progress.bufferedRanges]: the window's byte span, published through [window]
 *    and time-mapped by the engine where duration and size are both known.
 *
 * Threading: MediaIo's own contract (demux worker only, one call at a time) is inherited, so
 * the mutable state below needs no lock; [window] exists ONLY so the progress sampler on the
 * actor thread can read a coherent span.
 *
 * A far seek starts a new window and keeps the one it leaves, for the seek that comes back: a
 * film's index at the end of the file is read and left again (#1845). Both share the one byte
 * budget, and the kept one gives way as the new one grows.
 *
 * Honest limits, recorded where they are true: at most two spans are held, the progress reports
 * only the one being read, and the forward half fills
 * as the demuxer reads rather than through its own prefetch worker; the packet queues above
 * already read ahead by [io.github.yuroyami.kiteplayer.BufferPolicy]'s budgets.
 */
internal class CachingMediaIo(
    private val upstream: MediaIo,
    private val policy: IoCachePolicy,
) : BufferedMediaIo {

    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType
    override val isForwardOnlyFile: Boolean get() = upstream.isForwardOnlyFile

    /** A related reader skips this cache: a segment is read once, from start to end. */
    override suspend fun openRelated(uri: String): MediaIo? = upstream.openRelated(uri)
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = upstream.openRelated(uri, offset, length)

    private val chunkSize = policy.readChunkBytes

    /** The span being read. */
    private var current = Span(0L)

    /** The span the last far seek left, or null (#1845). */
    private var kept: Span? = null

    /** Where each upstream read lands before it joins the window, made once (#649). */
    private var scratch: ByteArray? = null

    /** Where the NEXT read serves from. Distinct from the upstream cursor past the window end. */
    private var cursor = 0L

    /** Upstream's own cursor, tracked so a window reset knows whether a real seek is needed. */
    private var upstreamPos = 0L
    private var upstreamEof = false

    /**
     * For the progress sampler only: windowStart and windowEnd, published as one pair. Two
     * atomics let a reader take the old start with the new end after a far seek (#262).
     */
    override val window = atomic(ByteSpan(0L, 0L))

    /**
     * Bytes actually pulled from the source, for the stats sampler.
     *
     * Upstream reads only, so a seek served from the window costs nothing here and the figure means
     * what a network consumer would expect it to mean: what came over the wire. Read from the
     * stats thread while the demux worker writes it, so it is atomic.
     */
    override val upstreamBytesRead = atomic(0L)

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        // Serve from the window when the cursor is inside it.
        if (cursor in current.start until current.end) {
            val available = (current.end - cursor).toInt().coerceAtMost(length)
            copyOut(cursor, into, offset, available)
            cursor += available
            return available
        }
        // Not inside the window, so by construction AT its end: seek() either lands the cursor
        // inside the window or resets the window onto the seek target, and reads only ever
        // advance the cursor to the window's end.
        check(cursor == current.end) { "cache cursor $cursor escaped the window [${current.start}, ${current.end}]" }
        if (upstreamEof && cursor == upstreamPos) return -1
        if (upstreamPos != cursor) {
            // The reads came back to a kept window, and its end is where they go on.
            upstream.seek(cursor)
            upstreamPos = cursor
        }
        val chunk = scratch ?: ByteArray(chunkSize).also { scratch = it }
        val pulled = upstream.read(chunk, 0, chunk.size)
        if (pulled > 0) {
            upstreamBytesRead.addAndGet(pulled.toLong())
            // The tags belong at the first byte of this upstream read, which this read serves (#423).
            upstream.takeTags()?.let { tags -> pendingTags = pendingTags?.plus(tags) ?: tags }
        }
        if (pulled < 0) {
            upstreamEof = true
            return -1
        }
        if (pulled == 0) return 0
        upstreamPos += pulled
        append(chunk, pulled)
        val served = pulled.coerceAtMost(length)
        copyOut(cursor, into, offset, served)
        cursor += served
        return served
    }

    /** The tags of the upstream read whose first byte the last read served, once (#423). */
    private var pendingTags: Map<String, String>? = null

    override fun takeTags(): Map<String, String>? = pendingTags.also { pendingTags = null }

    /** The upstream's stream runs, which the cache does not change (#706). */
    @HiddenFromObjC
    @get:JvmSynthetic
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    override val streamRuns: io.github.yuroyami.kiteplayer.MediaIoRuns? get() = upstream.streamRuns

    override suspend fun seek(position: Long) {
        // A seek asks the source again, so a file that grew since its end was read is read on
        // (#430). For one that did not grow that costs one more read that answers the end.
        upstreamEof = false
        if (position in current.start..current.end) {
            // Inside the window (its end included: the next read extends forward from there).
            // NO upstream traffic: this is the free seek-back the cache exists for.
            cursor = position
            return
        }
        val back = kept?.takeIf { position in it.start..it.end }
        if (back != null) {
            // The source is moved only when a read passes the end of what is held.
            kept = current.takeIf { it.size > 0 }
            current = back
        } else {
            upstream.seek(position)
            upstreamPos = position
            // The larger of the two stays: a look at an index must not replace the film.
            if (current.size >= (kept?.size ?: 0L)) kept = current.takeIf { it.size > 0 }
            current = Span(position)
        }
        cursor = position
        publish()
    }

    /** Whether few bytes are kept now, because the memory of the device ran low (#1696). */
    private var staysLow: () -> Boolean = { false }

    override fun giveBack(stayLow: () -> Boolean): Long {
        // A source that cannot be sought keeps what it can still read back.
        if (!upstream.seekable) return 0L
        staysLow = stayLow
        val before = current.size + (kept?.size ?: 0L)
        kept = null
        while (current.chunkCount > 1 && cursor - (current.start + chunkSize) >= 0) current.dropFirst()
        // A read past the new end moves the source back there.
        while (current.chunkCount > 1 && current.end - cursor > chunkSize) current.dropLast()
        publish()
        return before - current.size
    }

    override fun close() {
        kept = null
        current = Span(cursor)
        scratch = null
        upstream.close()
    }

    private fun append(bytes: ByteArray, filled: Int) {
        current.append(bytes, filled)
        val low = staysLow()
        val most = if (low) minOf(policy.forwardWindowBytes, LOW_WINDOW_BYTES) else policy.forwardWindowBytes
        val behind = if (low) minOf(policy.backWindowBytes, LOW_BACK_BYTES) else policy.backWindowBytes
        // What was left behind gives way first, its oldest bytes before the ones next to where the
        // reads left it.
        kept?.let { left ->
            while (left.size > 0 && left.size + current.size > most) left.dropFirst()
            if (left.size == 0L) kept = null
        }
        // Evict from the front, keeping the back window behind the cursor and the total budget.
        while (current.chunkCount > 1) {
            val keepsBackWindow = cursor - (current.start + chunkSize) >= behind
            if (current.size <= most || !keepsBackWindow) break
            current.dropFirst()
        }
        publish()
    }

    private fun copyOut(from: Long, into: ByteArray, offset: Int, length: Int) {
        current.copyOut(from, into, offset, length)
    }

    private fun publish() {
        window.value = ByteSpan(current.start, current.end)
    }

    /**
     * One contiguous run of bytes from [start] to [end], in chunks of [chunkSize]. Every chunk but
     * the last is full, so the chunk that holds a position is found by division, and the last fills
     * from upstream reads until it is full. A network reader answers about 8 KiB a read, and a chunk
     * for each answer allocated 256 KiB for each 8 KiB and walked thousands of chunks on every read
     * (#649).
     */
    private inner class Span(start: Long) {
        private val chunks = ArrayDeque<ByteArray>()

        var start = start
            private set
        var end = start
            private set
        val size: Long get() = end - start
        val chunkCount: Int get() = chunks.size

        fun append(bytes: ByteArray, filled: Int) {
            var from = 0
            while (from < filled) {
                var at = if (chunks.isEmpty()) chunkSize else (size - (chunks.size - 1).toLong() * chunkSize).toInt()
                if (at == chunkSize) {
                    chunks.addLast(ByteArray(chunkSize))
                    at = 0
                }
                val take = (chunkSize - at).coerceAtMost(filled - from)
                bytes.copyInto(chunks.last(), at, from, from + take)
                from += take
                end += take
            }
        }

        /** Lets the oldest chunk go. */
        fun dropFirst() {
            chunks.removeFirst()
            start = (start + chunkSize).coerceAtMost(end)
        }

        /** Lets the newest chunk go. */
        fun dropLast() {
            chunks.removeLast()
            end = start + chunks.size.toLong() * chunkSize
        }

        fun copyOut(from: Long, into: ByteArray, offset: Int, length: Int) {
            var remaining = length
            var at = from
            var written = offset
            check(from >= start && from + length <= end) { "cache window failed to cover $length bytes at $from" }
            while (remaining > 0) {
                val index = ((at - start) / chunkSize).toInt()
                val inChunk = ((at - start) % chunkSize).toInt()
                val take = (chunkSize - inChunk).coerceAtMost(remaining)
                chunks[index].copyInto(into, written, inChunk, inChunk + take)
                written += take
                at += take
                remaining -= take
            }
        }
    }
}

/** What the window keeps in all and behind the reads while the memory is low. */
private const val LOW_WINDOW_BYTES = 4L * 1024 * 1024
private const val LOW_BACK_BYTES = 1L * 1024 * 1024

/** A byte range, from [start] inclusive to [end] exclusive. */
internal data class ByteSpan(val start: Long, val end: Long)
