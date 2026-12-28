@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A download and a player on one slow line (#1807). */
class DownloadsGiveWayTest {
    private val server = FileServer()
    private val store = assertNotNull(directorySegmentStore(MemoryStoreFiles(), "/downloads", Long.MAX_VALUE))

    @AfterTest
    fun cleanup() {
        KiteDownloads.givesWay = true
        KiteDownloads.maxBitsPerSecond = null
        store.close()
        server.close()
    }

    /** Each part of a body takes [each] of a line that serves one at a time. */
    private fun slowLine(each: Duration) {
        val line = Mutex()
        server.pace = { _, _ -> line.withLock { delay(each) } }
    }

    private suspend fun play(path: String, pause: Duration = Duration.ZERO): Duration {
        val io = assertNotNull(KtorMediaIoResolverProvider().createWith(OpenContext())!!.resolve(server.root + path))
        return io.use {
            val chunk = ByteArray(64 * 1024)
            measureTime {
                while (io.read(chunk, 0, chunk.size) >= 0) if (pause > Duration.ZERO) delay(pause)
            }
        }
    }

    private suspend fun download(path: String) = KiteDownloads.download(MediaItem(server.root + path), store = store).last()

    /** The film alone, and the film beside a download. */
    private suspend fun filmBesideDownload(): Pair<Duration, Duration> = kotlinx.coroutines.coroutineScope {
        val alone = play("/film.mp4")
        val other = async(Dispatchers.Default) { download("/other.mp4") }
        delay(200.milliseconds)
        val beside = play("/film.mp4")
        assertTrue(other.await().finished, "the download did not end")
        alone to beside
    }

    @Test
    fun aPlayerThatWaitsForBytesHasTheLineToItself() = runBlocking {
        server.put("/film.mp4", ByteArray(8_000_000), tag = "\"f\"")
        server.put("/other.mp4", ByteArray(8_000_000), tag = "\"o\"")
        slowLine(40.milliseconds)
        val (alone, beside) = filmBesideDownload()
        assertTrue(beside < alone * 1.4, "the film took $beside beside a download and $alone alone")
        KiteDownloads.remove(MediaItem(server.root + "/other.mp4"), store)
        KiteDownloads.givesWay = false
        val (first, second) = filmBesideDownload()
        assertTrue(second > first * 1.4, "the line is not shared at all: $second beside a download and $first alone")
    }

    @Test
    fun aPlayerWithAFullBufferLetsADownloadThrough() = runBlocking {
        server.put("/film.mp4", ByteArray(20_000_000), tag = "\"f\"")
        server.put("/other.mp4", ByteArray(3_000_000), tag = "\"o\"")
        val film = async(Dispatchers.Default) { runCatching { play("/film.mp4", pause = 100.milliseconds) } }
        delay(1.seconds)
        val took = measureTime { assertTrue(download("/other.mp4").finished) }
        assertTrue(took < 5.seconds && film.isActive, "the download took $took")
        film.cancel()
    }

    @Test
    fun allDownloadsTogetherKeepToTheirRate() = runBlocking {
        KiteDownloads.maxBitsPerSecond = 0
        assertNull(KiteDownloads.maxBitsPerSecond)
        server.put("/a.mp4", ByteArray(500_000))
        server.put("/b.mp4", ByteArray(500_000))
        KiteDownloads.maxBitsPerSecond = 4_000_000
        val took = measureTime {
            val one = async { download("/a.mp4") }
            assertTrue(download("/b.mp4").finished && one.await().finished)
        }
        assertTrue(took in 1_700.milliseconds..5.seconds, "8 Mbit at 4 Mbit a second took $took")
        assertEquals(4_000_000, KiteDownloads.maxBitsPerSecond)
    }
}
