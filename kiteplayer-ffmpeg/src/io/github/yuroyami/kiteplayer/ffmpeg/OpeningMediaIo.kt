package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.internal.WEB_PAGE_HEAD
import io.github.yuroyami.kiteplayer.internal.isWebPage
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * [io] while FFmpeg opens the item at [uri], with what went wrong in it. FFmpeg answers a failed read
 * with what it then missed in the file, "moov atom not found" for one, which reads like a damaged file
 * (#1888).
 *
 * A reader that cannot seek is refused at the first large media box of an MP4 or MOV file whose index
 * comes later. FFmpeg reads the whole file for that index, and cannot go back to the media then (#1889).
 * An open that only looks at the file, which is one without [goesBack], reads on to the index.
 */
internal class OpeningMediaIo(private val io: MediaIo, private val uri: String, goesBack: Boolean = true) : MediaIo by io {

    /** The first failure of a read or a seek, or null. */
    @Volatile
    var failure: Throwable? = null
        private set

    /** The first bytes of the file, [WEB_PAGE_HEAD] at most, as far as reads that go on from its start gave them. */
    var head: ByteArray? = null
        private set

    /** The start of a transport stream, [TS_PROGRAM_PROBE_BYTES] at most, for what its program maps say, or null. */
    val tsHead: ByteArray? get() = tsBytes?.copyOf(tsCount)
    private var tsBytes: ByteArray? = null
    private var tsCount = 0
    private var position = 0L

    /** Whether the bytes are a web page, such as the one where a network asks for a login (#1802). */
    val isWebPage: Boolean get() = head?.let(::isWebPage) == true

    private var boxes: BoxOrder? = if (io.seekable || !goesBack) null else BoxOrder()

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        val count = try {
            io.read(into, offset, length)
        } catch (failed: Exception) {
            throw noted(failed)
        }
        if (count > 0) {
            val known = head ?: ByteArray(0)
            if (known.size < WEB_PAGE_HEAD && position <= known.size && position + count > known.size) {
                val from = offset + (known.size - position).toInt()
                head = known + into.copyOfRange(from, minOf(offset + count, from + WEB_PAGE_HEAD - known.size))
            }
            keepTsHead(into, offset, count)
            position += count
        }
        val order = boxes ?: return count
        if (count <= 0) return count
        when (order.read(into, offset, count)) {
            BoxOrder.Verdict.Unknown -> Unit
            BoxOrder.Verdict.Fine -> boxes = null
            BoxOrder.Verdict.MediaFirst -> {
                boxes = null
                throw noted(PlaybackException(PlaybackError.SourceNotSeekable(uri)))
            }
        }
        return count
    }

    private fun keepTsHead(from: ByteArray, offset: Int, count: Int) {
        if (position == 0L && tsBytes == null && from[offset] == TS_SYNC) tsBytes = ByteArray(TS_PROGRAM_PROBE_BYTES.toInt())
        val kept = tsBytes ?: return
        if (position > tsCount || position + count <= tsCount || tsCount == kept.size) return
        val skipped = (tsCount - position).toInt()
        val taken = minOf(count - skipped, kept.size - tsCount)
        from.copyInto(kept, tsCount, offset + skipped, offset + skipped + taken)
        tsCount += taken
    }

    override suspend fun seek(position: Long) {
        this.position = position
        try {
            io.seek(position)
        } catch (failed: Exception) {
            // A cut file sends FFmpeg past its end, and that is a fault of the file.
            throw if (position > (io.size ?: Long.MAX_VALUE)) failed else noted(failed)
        }
    }

    private fun noted(failed: Exception): Exception {
        if (failed !is CancellationException && failure == null) failure = failed
        return failed
    }

    /** The error of an open that failed after a read of this reader did, or null when none did. */
    fun refusal(): PlaybackException? = when (val failed = failure) {
        null -> null
        is PlaybackException -> failed
        else -> PlaybackException(PlaybackError.SourceUnavailable(uri, failed, failed.message))
    }
}

/** Reads the order of the outer boxes of an MP4 or MOV file, from bytes that come one after the other. */
internal class BoxOrder {

    enum class Verdict {
        /** More bytes decide. */
        Unknown,

        /** The index comes first, or the bytes are no such file. */
        Fine,

        /** A media box larger than FFmpeg's own buffer comes before any index. */
        MediaFirst,
    }

    private val header = ByteArray(LONG_HEADER)
    private var held = 0
    private var toSkip = 0L
    private var first = true

    fun read(bytes: ByteArray, offset: Int, count: Int): Verdict {
        var at = offset
        val end = offset + count
        while (at < end) {
            if (toSkip > 0) {
                val step = minOf(toSkip, (end - at).toLong())
                toSkip -= step
                at += step.toInt()
                continue
            }
            header[held++] = bytes[at++]
            if (held < SHORT_HEADER) continue
            val short = number(0, 4)
            if (short == 1L && held < LONG_HEADER) continue
            val type = header.decodeToString(4, 8)
            val size = if (short == 1L) number(8, 8) else short
            if (first && type !in FIRST_BOXES) return Verdict.Fine
            first = false
            when {
                type == "mdat" && size > FFMPEG_BUFFER -> return Verdict.MediaFirst
                type in INDEX_BOXES || size < held -> return Verdict.Fine
            }
            toSkip = size - held
            held = 0
        }
        return Verdict.Unknown
    }

    private fun number(from: Int, count: Int): Long {
        var value = 0L
        for (i in from until from + count) value = value shl 8 or (header[i].toLong() and 0xFF)
        return value
    }

    private companion object {
        const val SHORT_HEADER = 8
        const val LONG_HEADER = 16

        /** What KiteFFmpeg gives FFmpeg to read into. It goes back within it without a seek. */
        const val FFMPEG_BUFFER = 64L * 1024

        val FIRST_BOXES = setOf("ftyp", "styp", "mdat", "moov", "wide", "free", "skip", "pnot", "uuid")

        /** `moof` is a fragment, which holds its own index, and `meta` is that of a picture file. */
        val INDEX_BOXES = setOf("moov", "moof", "meta", "sidx")
    }
}
