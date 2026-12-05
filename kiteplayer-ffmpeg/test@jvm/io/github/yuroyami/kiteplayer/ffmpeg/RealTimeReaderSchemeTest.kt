package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A live MPEG-TS stream that a Kotlin reader serves is real-time when its item's address is an
 * `srt://` one, as kiteplayer-srt's reader gives it (#1004). The same bytes under another address
 * are not, because a reader cannot say that it is live.
 */
class RealTimeReaderSchemeTest {

    private val clip = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "tsoffset1400.ts").readBytes()

    @Test
    fun aReaderOfAnSrtAddressIsRealTime() = runBlocking {
        KiteFFmpegMediaBackend().open(MediaItem("srt://127.0.0.1:9000", io = MediaIoFactory { LiveBytes(clip) })).use { session ->
            assertTrue(session.source.realTime)
        }
    }

    @Test
    fun theSameReaderUnderAnotherAddressIsNot() = runBlocking {
        KiteFFmpegMediaBackend().open(MediaItem("kite://live", io = MediaIoFactory { LiveBytes(clip) })).use { session ->
            assertFalse(session.source.realTime)
        }
    }

    /** The bytes of a file as a live sender gives them: no size and no seek. */
    private class LiveBytes(private val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long? get() = null
        override val seekable: Boolean get() = false

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long): Unit = throw UnsupportedOperationException()

        override fun close() {}
    }
}
