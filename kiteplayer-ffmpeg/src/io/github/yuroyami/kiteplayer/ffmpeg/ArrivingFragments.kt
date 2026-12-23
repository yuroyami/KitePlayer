package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SourceRefusal

/**
 * The bytes of [upstream], a fragmented MP4 segment that the server may still be writing, with
 * FFmpeg never left waiting for the next fragment to get the one that has arrived (#1406).
 *
 * FFmpeg's HLS reader asks for 32 KiB at a time and goes on asking until it has them all. The next
 * fragment of a low-latency segment is made only a part of a second later, so the end of each one
 * stayed in that request, and a low bit rate of sound filled one only every few seconds. So a
 * `free` box longer than such a request, which every MP4 reader skips, follows each `mdat`.
 *
 * With [rewrite], each fragment is read whole and what [rewrite] makes of it is served in its place.
 * A stream that is not a fragmented MP4 segment passes through as it is.
 */
internal class ArrivingFragments(
    private val upstream: MediaIo,
    private val rewrite: ((ByteArray) -> ByteArray)? = null,
    private val padding: Int = PADDING_BYTES,
) : MediaIo {
    /** Bytes ready to be served, from [readyAt] on. */
    private var ready = ByteArray(0)
    private var readyAt = 0

    /** The fragment being gathered for [rewrite], the boxes before its `moof` included. */
    private var gathered = ByteArray(0)

    /** The bytes left of the box being read, or [TO_THE_END] for one that fills the rest of the segment. */
    private var left = 0L
    private var inData = false

    /** Null until the first box is known, then whether this is a segment to follow box by box. */
    private var follows: Boolean? = null
    private var ended = false

    /** Unknown: the server has not written the end, and the padding is not in any size it states. */
    override val size: Long? get() = null
    override val seekable: Boolean get() = false
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (readyAt < ready.size) {
                val count = minOf(length, ready.size - readyAt)
                ready.copyInto(into, offset, readyAt, readyAt + count)
                readyAt += count
                return count
            }
            if (ended) return -1
            if (follows != false && left == 0L) {
                nextBox()
                continue
            }
            val limit = if (follows == false || left == TO_THE_END) length.toLong() else minOf(length.toLong(), left)
            if (rewrite == null || follows == false) {
                val count = upstream.read(into, offset, limit.toInt())
                if (count < 0) ended = true
                if (count > 0) passed(count)
                return count
            }
            val part = ByteArray(minOf(if (left == TO_THE_END) GATHER_BYTES.toLong() else left, GATHER_BYTES.toLong()).toInt())
            val count = upstream.read(part, 0, part.size)
            when {
                count < 0 -> finish()
                count == 0 -> return 0
                else -> {
                    gather(part, count)
                    passed(count)
                }
            }
        }
    }

    /** Counts [count] bytes of the box being read, and ends the fragment with its `mdat`. */
    private fun passed(count: Int) {
        if (follows == false || left == TO_THE_END) return
        left -= count
        if (left > 0L || !inData) return
        inData = false
        serve(if (rewrite == null) ByteArray(0) else rewritten())
    }

    /** Reads the header of the next box and serves or gathers it. */
    private suspend fun nextBox() {
        var header = exactly(BOX_HEADER_BYTES)
        if (header.size < BOX_HEADER_BYTES) {
            ended = true
            if (rewrite != null) finish(header) else plain(header)
            return
        }
        val type = CharArray(4) { (header[4 + it].toInt() and 0xFF).toChar() }.concatToString()
        if (follows == null) follows = type in SEGMENT_BOXES
        if (follows == false) return plain(header)
        var size = number(header, 0, 4)
        if (size == 1L) {
            header += exactly(BOX_HEADER_BYTES)
            size = if (header.size < 2 * BOX_HEADER_BYTES) 0L else number(header, BOX_HEADER_BYTES, 8)
        }
        left = if (size == 0L) TO_THE_END else size - header.size
        // A box shorter than its own header is damage, which FFmpeg is left to judge.
        if (left < 0 && left != TO_THE_END) {
            follows = false
            gathered.takeIf { it.isNotEmpty() }?.let { header = it + header }
            gathered = ByteArray(0)
            return plain(header)
        }
        inData = type == "mdat"
        if (rewrite == null) plain(header) else gather(header, header.size)
        if (left == 0L && rewrite != null) passed(0)
    }

    private fun gather(bytes: ByteArray, count: Int) {
        check(gathered.size.toLong() + count <= MAX_FRAGMENT_BYTES) { "a fragment of ${location ?: "a segment"} holds more than $MAX_FRAGMENT_BYTES bytes" }
        gathered = gathered.copyOf(gathered.size + count).also { bytes.copyInto(it, gathered.size, 0, count) }
    }

    private fun rewritten(): ByteArray = checkNotNull(rewrite)(gathered).also { gathered = ByteArray(0) }

    /** The segment ended: what is gathered goes the way a fragment does, cut short or not. */
    private fun finish(rest: ByteArray = ByteArray(0)) {
        ended = true
        if (rest.isNotEmpty()) gather(rest, rest.size)
        if (gathered.isNotEmpty()) plain(rewritten())
    }

    private fun plain(bytes: ByteArray) {
        ready = bytes
        readyAt = 0
    }

    /** [bytes] and then the padding, a `free` box. */
    private fun serve(bytes: ByteArray) {
        val out = bytes.copyOf(bytes.size + padding)
        for (i in 0 until 4) out[bytes.size + i] = (padding ushr (24 - 8 * i)).toByte()
        "free".encodeToByteArray().copyInto(out, bytes.size + 4)
        plain(out)
    }

    /** The next [count] bytes, or fewer at the end. */
    private suspend fun exactly(count: Int): ByteArray {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = upstream.read(out, filled, count - filled)
            if (read < 0) return out.copyOf(filled)
            if (read == 0) kotlinx.coroutines.delay(1)
            filled += read
        }
        return out
    }

    private fun number(bytes: ByteArray, at: Int, count: Int): Long {
        var value = 0L
        for (i in at until at + count) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }

    override suspend fun seek(position: Long) {
        throw IllegalStateException("a segment that is still being written cannot seek")
    }

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) = upstream.setWarningSink(sink)
    override fun networkBitsPerSecond(): Long? = upstream.networkBitsPerSecond()
    override fun takeRefusal(): SourceRefusal? = upstream.takeRefusal()
    override fun close() = upstream.close()

    companion object {
        /** Twice what FFmpeg's HLS reader asks for at once. */
        const val PADDING_BYTES = 65_536
        private const val GATHER_BYTES = 65_536
        private const val BOX_HEADER_BYTES = 8
        private const val TO_THE_END = Long.MIN_VALUE

        /** The most one fragment may hold to be written again, as much as a whole segment may. */
        private const val MAX_FRAGMENT_BYTES = 64L shl 20

        /** The boxes a media segment may begin with. An initialization begins with `ftyp` and has no media. */
        private val SEGMENT_BOXES = setOf("styp", "sidx", "ssix", "prft", "emsg", "moof", "free", "skip")
    }
}
