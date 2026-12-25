package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteffmpeg.MediaByteSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.Volatile

/**
 * The blocking bridge, for every target that has a blocking primitive.
 *
 * A [MediaIo.read] that returns 0 (nothing yet, more may come) is retried here, because the
 * blocking side's contract is block-or-end.
 *
 * Every read and seek runs as a child of [lifetime], which is what lets [interrupt] end a read that
 * waits inside the reader: the reader's suspended call resumes with a cancellation, and FFmpeg
 * receives an I/O error. Nothing that closes the reader may run on the demux lane while a read is in
 * flight, because this bridge holds that lane's thread; the engine closes a source only after its
 * reads have ended.
 *
 * [cancelRead] cancels only the read or seek in flight, not [lifetime], so the source can read
 * again after a seek.
 */
internal actual class BlockingMediaIo actual constructor(
    private val io: MediaIo,
    /** The parent of every read and seek, shared by every bridge of one source. Cancelled only by [interrupt]. */
    private val lifetime: Job,
) : MediaByteSource {

    actual override val size: Long? get() = io.size
    actual override val seekable: Boolean get() = io.seekable
    actual override val location: String? get() = io.location
    actual override fun takeTags(): Map<String, String>? = io.takeTags()

    /** The read or seek in flight, which [cancelRead] cancels. Null between calls. */
    @Volatile
    private var inFlight: Job? = null

    actual override fun read(into: ByteArray, offset: Int, length: Int): Int = cuttable {
        var r = io.read(into, offset, length)
        // Each empty answer waits twice as long as the one before, up to a ceiling, so a reader that
        // waits a long time for its data does not wake the demux thread a thousand times a second
        // (#660). The wait starts again from the shortest on the next read.
        var wait = FIRST_EMPTY_READ_WAIT_MS
        while (r == 0) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(LONGEST_EMPTY_READ_WAIT_MS)
            r = io.read(into, offset, length)
        }
        r
    }

    actual override fun seek(position: Long) {
        cuttable { io.seek(position) }
    }

    /** Runs [block] as a child of [lifetime] that [cancelRead] can cancel alone. */
    private fun <T> cuttable(block: suspend () -> T): T = runBlocking(lifetime) {
        val call = coroutineContext.job
        inFlight = call
        try {
            block()
        } finally {
            // Only this call clears the slot, so a late finally cannot hide the next call.
            if (inFlight === call) inFlight = null
        }
    }

    /**
     * KiteFFmpeg's cut of a read (#1015): ends the reader's suspended call with a cancellation, and
     * FFmpeg receives an I/O error. Later calls run as normal. Safe from any thread, never waits.
     */
    override fun cancelRead() {
        inFlight?.cancel(CancellationException("the read was cut short"))
    }

    actual override fun close() = io.close()

    actual fun interrupt() {
        lifetime.cancel(CancellationException("the media source was interrupted"))
    }
}

internal actual fun <T> blockingIn(lifetime: Job, block: suspend () -> T): T = runBlocking(lifetime) { block() }

internal actual val nestedOpensSupported: Boolean = true

internal actual val opensAheadSupported: Boolean = true

/** The wait after a read's first empty answer, in milliseconds. */
internal const val FIRST_EMPTY_READ_WAIT_MS: Long = 1

/** The longest wait between two empty answers, in milliseconds: small beside how long new data takes to come. */
internal const val LONGEST_EMPTY_READ_WAIT_MS: Long = 20
