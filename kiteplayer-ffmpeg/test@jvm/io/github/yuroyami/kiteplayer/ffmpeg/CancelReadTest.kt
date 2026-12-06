package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.ReadState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A cut of a read that waits inside the item's own reader ends that read, and the source reads
 * again after a seek (#1015). A failing run leaves a blocked daemon thread behind.
 */
class CancelReadTest {

    /** Serves [bytes] with seeks, and holds a read at [gateAt] until that read is cancelled. */
    private class SeekableGatedReader(private val bytes: ByteArray) : MediaIo {
        @Volatile
        var gateAt: Int = Int.MAX_VALUE

        @Volatile
        var position: Int = 0
            private set

        val waiting = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()

        override val size: Long = bytes.size.toLong()
        override val seekable: Boolean = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            if (position >= gateAt) {
                waiting.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            val count = minOf(length, bytes.size - position, gateAt - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position.toInt()
        }

        override fun close() = Unit
    }

    @Test
    fun aCutReadEndsAndTheSourceReadsAgainAfterASeek() {
        val reader = SeekableGatedReader(baselineMkvBytes())
        val session = runBlocking { KiteFFmpegMediaBackend().open(MediaItem("custom://baseline.mkv", io = { reader })) }
        val source = session.source
        assertTrue(source.recoversFromCancel, "a seekable Matroska input recovers from a cut")
        source.selectStreams(source.streams.map { it.index }.toSet())
        // A little further on, the next read waits for bytes that never come.
        reader.gateAt = reader.position + 256 * 1024
        val ended = CompletableDeferred<Throwable?>()
        thread(isDaemon = true, name = "cancel-read-demux") {
            try {
                runBlocking {
                    while (true) (source.readPacket() ?: break).close()
                }
                ended.complete(null)
            } catch (failure: Throwable) {
                ended.complete(failure)
            }
        }
        assertNotNull(
            runBlocking { withTimeoutOrNull(10.seconds) { reader.waiting.await() } },
            "the packet reads never reached the held read",
        )

        source.cancelRead()

        val failure = runBlocking { withTimeoutOrNull(5.seconds) { ended.await() } }
        assertNotNull(failure, "the packet read kept waiting after cancelRead(), or reached the end")
        assertTrue(reader.cancelled.isCompleted, "the reader's own read must have been cancelled")
        assertEquals(ReadState.NeedsSeek, source.readState)

        reader.gateAt = Int.MAX_VALUE
        runBlocking { source.seekToKeyframe(Pts(0)) }
        assertEquals(ReadState.Ready, source.readState)
        val packet = runBlocking { source.readPacket() }
        assertNotNull(packet, "the source reads again after the seek").close()
        session.close()
    }
}
