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
 * Honest limits, recorded where they are true: the window is ONE contiguous span, not a set
 * (a far seek resets it, exactly like mpv's cache before ranges), and the forward half fills
 * as the demuxer reads rather than through its own prefetch worker; the packet queues above
 * already read ahead by [io.github.yuroyami.kiteplayer.BufferPolicy]'s budgets.
 */
internal class CachingMediaIo(
    private val upstream: MediaIo,
    private val policy: IoCachePolicy,
) : MediaIo {

    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    /** A related reader skips this cache: a segment is read once, from start to end. */
    override suspend fun openRelated(uri: String): MediaIo? = upstream.openRelated(uri)
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = upstream.openRelated(uri, offset, length)

    /**
     * The window's bytes, in chunks of [chunkSize]. Every chunk but the last is full, so the chunk
     * that holds a position is found by division, and the last fills from upstream reads until it
     * is full. A network reader answers about 8 KiB a read, and a chunk for each answer allocated
     * 256 KiB for each 8 KiB and walked thousands of chunks on every read (#649).
     */
    private val chunks = ArrayDeque<ByteArray>()
    private val chunkSize = policy.readChunkBytes

    /** Where each upstream read lands before it joins the window, made once (#649). */
    private var scratch: ByteArray? = null
    private var windowStart = 0L
    private var windowEnd = 0L

    /** Where the NEXT read serves from. Distinct from the upstream cursor past the window end. */
    private var cursor = 0L

    /** Upstream's own cursor, tracked so a window reset knows whether a real seek is needed. */
    private var upstreamPos = 0L
    private var upstreamEof = false

    /**
     * For the progress sampler only: windowStart and windowEnd, published as one pair. Two
     * atomics let a reader take the old start with the new end after a far seek (#262).
     */
    val window = atomic(ByteSpan(0L, 0L))

    /**
     * Bytes actually pulled from the source, for the stats sampler.
     *
     * Upstream reads only, so a seek served from the window costs nothing here and the figure means
     * what a network consumer would expect it to mean: what came over the wire. Read from the
     * stats thread while the demux worker writes it, so it is atomic.
     */
    val upstreamBytesRead = atomic(0L)

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        // Serve from the window when the cursor is inside it.
        if (cursor in windowStart until windowEnd) {
            val available = (windowEnd - cursor).toInt().coerceAtMost(length)
            copyOut(cursor, into, offset, available)
            cursor += available
            return available
        }
        // Not inside the window, so by construction AT its end: seek() either lands the cursor
        // inside the window or resets the window onto the seek target, and reads only ever
        // advance the cursor to windowEnd.
        check(cursor == windowEnd) { "cache cursor $cursor escaped the window [$windowStart, $windowEnd]" }
        if (upstreamEof && cursor == upstreamPos) return -1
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
        if (position in windowStart..windowEnd) {
            // Inside the window (its end included: the next read extends forward from there).
            // NO upstream traffic: this is the free seek-back the cache exists for.
            cursor = position
            return
        }
        upstream.seek(position)
        upstreamPos = position
        upstreamEof = false
        resetWindow(position)
        cursor = position
    }

    override fun close() {
        chunks.clear()
        scratch = null
        upstream.close()
    }

    private fun resetWindow(at: Long) {
        chunks.clear()
        windowStart = at
        windowEnd = at
        publish()
    }

    /** How many bytes of the last chunk hold window bytes. */
    private val lastFilled: Int get() = if (chunks.isEmpty()) 0 else (windowEnd - windowStart - (chunks.size - 1).toLong() * chunkSize).toInt()

    private fun append(bytes: ByteArray, filled: Int) {
        var from = 0
        while (from < filled) {
            var at = lastFilled
            if (chunks.isEmpty() || at == chunkSize) {
                chunks.addLast(ByteArray(chunkSize))
                at = 0
            }
            val take = (chunkSize - at).coerceAtMost(filled - from)
            bytes.copyInto(chunks.last(), at, from, from + take)
            from += take
            windowEnd += take
        }
        // Evict from the front, keeping the back window behind the cursor and the total budget.
        while (chunks.size > 1) {
            val first = chunks.first()
            val afterDrop = windowStart + first.size
            val keepsBackWindow = cursor - afterDrop >= policy.backWindowBytes
            val overBudget = windowEnd - windowStart > policy.forwardWindowBytes
            if (overBudget && keepsBackWindow) {
                chunks.removeFirst()
                windowStart = afterDrop
            } else {
                break
            }
        }
        publish()
    }

    private fun copyOut(from: Long, into: ByteArray, offset: Int, length: Int) {
        var remaining = length
        var at = from
        var written = offset
        check(from >= windowStart && from + length <= windowEnd) { "cache window failed to cover $length bytes at $from" }
        while (remaining > 0) {
            val index = ((at - windowStart) / chunkSize).toInt()
            val inChunk = ((at - windowStart) % chunkSize).toInt()
            val take = (chunkSize - inChunk).coerceAtMost(remaining)
            chunks[index].copyInto(into, written, inChunk, inChunk + take)
            written += take
            at += take
            remaining -= take
        }
    }

    private fun publish() {
        window.value = ByteSpan(windowStart, windowEnd)
    }
}

/** A byte range, from [start] inclusive to [end] exclusive. */
internal data class ByteSpan(val start: Long, val end: Long)
