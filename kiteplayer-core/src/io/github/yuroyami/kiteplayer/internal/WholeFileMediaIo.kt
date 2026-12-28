@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.atomicfu.atomic

/** What the engine asks of the reader that holds bytes in memory, for the progress and the stats. */
internal interface BufferedMediaIo : MediaIo {
    /** The bytes that are held where the reads are. */
    val window: kotlinx.atomicfu.AtomicRef<ByteSpan>

    /** The bytes that came from the source. */
    val upstreamBytesRead: kotlinx.atomicfu.AtomicLong

    /**
     * Lets go of the bytes that the reads do not need now, and keeps few from then on while [stayLow] answers true (#1696).
     * Only the lane that reads calls it. Answers how many bytes went.
     */
    fun giveBack(stayLow: () -> Boolean): Long = 0L
}

/**
 * Makes a file that arrives once, from its start to its end, one that can be sought (#1800): it keeps every byte that
 * arrived. A seek back reads what is kept, and a seek ahead reads on until it is there, so no byte is asked for twice.
 *
 * [prepare] decides from the size and the first bytes. A file of a known size that fits in [limit] is kept. So is an
 * MP4 whose index stands behind its media, with or without a known size, because it does not open in any other way; one
 * that is too large fails with a reason. Everything else passes through as it is: a file that is too large, and one
 * with no size, which may as well be a live channel.
 *
 * While the item opens, a look far ahead answers the end of the file. Several demuxers look at the end for a length or
 * for tags, and the film would then start only once all of it had arrived. An MP4 that needs its index is the exception.
 *
 * Threading: [MediaIo]'s own contract. [window] and [upstreamBytesRead] are read by the actor.
 */
internal class WholeFileMediaIo(
    private val upstream: MediaIo,
    private val limit: Long,
    /** What an error names. */
    private val label: String,
) : BufferedMediaIo {
    private val chunks = ArrayList<ByteArray>()
    private var arrived = 0L
    private var cursor = 0L
    private var ended = false
    private var scratch: ByteArray? = null

    /** Whether every byte is kept. False passes the reads through, once what [prepare] read is given back. */
    var keeps = false
        private set

    /** The file cannot open without its end. */
    private var indexIsLast = false
    private var opening = true

    override val window = atomic(ByteSpan(0L, 0L))
    override val upstreamBytesRead = atomic(0L)

    /**
     * How much of a transport stream or an Ogg file there is while it opens, or null for any other file. FFmpeg takes such a file's
     * length from its last bytes, so it gets the length of the part that is here, and the source counts on from that.
     */
    private var openingSize: Long? = null

    override val size: Long? get() = openingSize?.takeIf { opening } ?: upstream.size ?: arrived.takeIf { keeps && ended }
    override val seekable: Boolean get() = keeps
    override val isForwardOnlyFile: Boolean get() = true
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    /** Reads the first bytes and decides what to do with the file. */
    suspend fun prepare() {
        val known = upstream.size
        val fits = known != null && known in 1..limit
        val kind = kindOf()
        indexIsLast = kind == Kind.IndexLast
        if (indexIsLast && known != null && known > limit) throw tooLarge()
        keeps = indexIsLast || (fits && kind != Kind.Text)
        if (keeps && (kind == Kind.TransportStream || kind == Kind.Ogg)) {
            val _ = arrives(if (kind == Kind.Ogg) LOOK_BYTES else PART_BYTES)
            openingSize = arrived
        }
    }

    /** The item opened, so a seek ahead is the viewer's and waits for the bytes. */
    fun opened() {
        opening = false
    }

    private enum class Kind { Text, IndexLast, TransportStream, Ogg, Other }

    /** Walks the boxes of an MP4 up to its index or its media. A playlist and a manifest are text. */
    private suspend fun kindOf(): Kind {
        if (!arrives(BOX_HEAD)) return Kind.Other
        val first = byteAt(0)
        if (first == '#'.code || first == '<'.code || first == 0xEF || first == '{'.code) return Kind.Text
        if (first == TS_SYNC && arrives(TS_PACKET * 2 + 1) && byteAt(TS_PACKET) == TS_SYNC && byteAt(TS_PACKET * 2) == TS_SYNC) return Kind.TransportStream
        if (nameAt(0) == "OggS") return Kind.Ogg
        if (nameAt(4) != "ftyp") return Kind.Other
        var at = 0L
        while (at < HEAD_BYTES && arrives(at + BOX_HEAD * 2)) {
            val short = numberAt(at, 4)
            val length = if (short == 1L) numberAt(at + 8, 8) else short
            when (nameAt(at + 4)) {
                "moov", "moof", "sidx", "styp" -> return Kind.Other
                "mdat" -> {
                    // A media box that names no length runs to the end of the file, so no index comes after it.
                    if (short == 0L) return Kind.Other
                    if (length > limit) throw tooLarge()
                    return Kind.IndexLast
                }
            }
            if (length < BOX_HEAD) return Kind.Other
            at += length
        }
        return Kind.Other
    }

    private fun byteAt(at: Long): Int = chunks[(at / CHUNK).toInt()][(at % CHUNK).toInt()].toInt() and 0xFF

    private fun numberAt(at: Long, bytes: Int): Long = (0 until bytes).fold(0L) { value, i -> value shl 8 or byteAt(at + i).toLong() }

    private fun nameAt(at: Long): String = CharArray(4) { byteAt(at + it).toChar() }.concatToString()

    /** Reads on until [until] bytes are here. False when the file ends before. */
    private suspend fun arrives(until: Long): Boolean {
        while (arrived < until) if (!pull()) return false
        return true
    }

    /** One read of the source into what is kept. False at the end of the file. */
    private suspend fun pull(): Boolean {
        if (ended) return false
        val chunk = scratch ?: ByteArray(CHUNK).also { scratch = it }
        val count = upstream.read(chunk, 0, chunk.size)
        if (count < 0) {
            ended = true
            return false
        }
        if (count == 0) {
            kotlinx.coroutines.delay(1)
            return true
        }
        if (arrived + count > maxOf(limit, HEAD_BYTES * 2L)) throw tooLarge()
        var from = 0
        while (from < count) {
            val at = (arrived % CHUNK).toInt()
            if (at == 0) chunks += ByteArray(CHUNK)
            val take = minOf(CHUNK - at, count - from)
            chunk.copyInto(chunks.last(), at, from, from + take)
            from += take
            arrived += take
        }
        val _ = upstreamBytesRead.addAndGet(count.toLong())
        window.value = ByteSpan(0L, arrived)
        return true
    }

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        if (cursor >= arrived) {
            if (!keeps) {
                chunks.clear()
                return upstream.read(into, offset, length).also { if (it > 0) upstreamBytesRead.addAndGet(it.toLong()) }
            }
            if (opening && !indexIsLast && cursor - arrived > LOOK_BYTES) return -1
            if (openingSize?.let { opening && cursor >= it } == true) return -1
            if (!arrives(cursor + 1)) return -1
        }
        val at = (cursor % CHUNK).toInt()
        val count = minOf(length.toLong(), arrived - cursor, (CHUNK - at).toLong()).toInt()
        chunks[(cursor / CHUNK).toInt()].copyInto(into, offset, at, at + count)
        cursor += count
        return count
    }

    override suspend fun seek(position: Long) {
        cursor = position
    }

    private fun tooLarge(): PlaybackException = PlaybackException(
        PlaybackError.SourceUnavailable(
            label, null,
            "the server cannot send a part of the file, whose index is at its end, and the file is larger than the " +
                "$limit bytes that IoCachePolicy.wholeFileBytes keeps",
        ),
    )

    override fun setWarningSink(sink: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit) = upstream.setWarningSink(sink)
    override suspend fun openRelated(uri: String): MediaIo? = upstream.openRelated(uri)
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = upstream.openRelated(uri, offset, length)
    override fun networkBitsPerSecond(): Long? = upstream.networkBitsPerSecond()
    override fun takeTags(): Map<String, String>? = upstream.takeTags()

    @HiddenFromObjC
    @get:JvmSynthetic
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    override val streamRuns: io.github.yuroyami.kiteplayer.MediaIoRuns? get() = upstream.streamRuns

    override fun close() {
        chunks.clear()
        arrived = 0
        cursor = 0
        ended = true
        scratch = null
        upstream.close()
    }

    private companion object {
        const val CHUNK = 256 * 1024
        const val BOX_HEAD = 8L
        const val TS_SYNC = 0x47
        const val TS_PACKET = 188L

        /** How far the walk over the boxes goes. */
        const val HEAD_BYTES = 256 * 1024L

        /** How far ahead a read may go while the item opens. */
        const val LOOK_BYTES = 256 * 1024L

        /** How much of a transport stream is here before it opens. */
        const val PART_BYTES = 1024 * 1024L
    }
}
