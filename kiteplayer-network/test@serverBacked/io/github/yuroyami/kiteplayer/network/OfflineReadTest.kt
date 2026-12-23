package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An offline player asks the network for nothing, also when its store stops answering (#1458). */
class OfflineReadTest {

    @Test
    fun aStoreClosedUnderAnOfflineReaderSendsNoRequest() = runBlocking {
        FileServer().use { server ->
            server.put("/film.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nseg-1.ts\n#EXT-X-ENDLIST\n")
            server.put("/seg-1.ts", ByteArray(1_000) { it.toByte() })
            val item = MediaItem("${server.root}/film.m3u8")
            val store = assertNotNull(directorySegmentStore(MemoryStoreFiles(), "/downloads", Long.MAX_VALUE))
            assertTrue(KiteDownloads.download(item, store = store).last().finished)
            assertEquals(listOf("/film.m3u8", "/seg-1.ts"), server.take())

            val segment = "${server.root}/seg-1.ts"
            val downloads = Downloads(store, offline = true, item.uri)
            val io = KtorMediaIo.open(
                segment, null, emptyMap(), HttpReaderPolicy(), redirects = null, downloads = downloads,
            )
            try {
                assertEquals(10, io.read(ByteArray(10), 0, 10))
                store.close()
                val failure = assertFailsWith<PlaybackException> { io.read(ByteArray(10), 0, 10) }
                assertEquals(segment, assertIs<PlaybackError.NotDownloaded>(failure.error).address())
                assertEquals(emptyList(), server.take(), "an offline reader asked the server")
            } finally {
                io.close()
            }
        }
    }

    private fun PlaybackError.NotDownloaded.address(): String = resource
}
