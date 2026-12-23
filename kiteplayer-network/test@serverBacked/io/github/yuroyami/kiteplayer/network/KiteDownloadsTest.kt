package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.SegmentStore
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [KiteDownloads] against a local server, with the files of the store in memory (#680, #1341). */
class KiteDownloadsTest {

    private val server = FileServer()
    private val files = MemoryStoreFiles()
    private val store = openStore()

    @AfterTest
    fun cleanup() {
        store.close()
        server.close()
    }

    private fun openStore(): SegmentStore = assertNotNull(directorySegmentStore(files, "/downloads", Long.MAX_VALUE))

    private fun item(path: String, headers: Map<String, String> = emptyMap()) = MediaItem(server.root + path, headers = headers)

    private suspend fun download(item: MediaItem, selection: DownloadSelection = DownloadSelection()): DownloadProgress =
        KiteDownloads.download(item, selection, store).last()

    /** The whole of [path] as an offline player reads it, which fails for what is not stored. */
    private suspend fun offline(path: String, item: MediaItem): ByteArray {
        val downloads = Downloads(store, offline = true, item.uri)
        val io = KtorMediaIo.open(server.root + path, null, item.headers, HttpReaderPolicy(), redirects = null, downloads = downloads)
        try {
            var out = ByteArray(0)
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = io.read(buffer, 0, buffer.size)
                if (count < 0) return out
                out += buffer.copyOf(count)
            }
        } finally {
            io.close()
        }
    }

    /** The files that the store holds now. */
    private fun kept(): Set<String> = files.files.keys.filter { "/v1/" in it }.toSet()

    private fun playlist(vararg segments: String) =
        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n" + segments.joinToString("") { "#EXTINF:4,\n$it\n" } + "#EXT-X-ENDLIST\n"

    @Test
    fun aDownloadPlaysOfflineWithAnotherToken() = runBlocking {
        server.put("/film.m3u8", playlist("seg-1.ts"))
        server.put("/seg-1.ts", ByteArray(100))
        fun film(vararg headers: Pair<String, String>) = item("/film.m3u8", mapOf(*headers))
        val first = film("Authorization" to "Bearer ONE")
        assertTrue(download(first).finished)
        for (later in listOf(first, film("Authorization" to "Bearer TWO"), film("Cookie" to "session=3"), film())) {
            assertEquals(playlist("seg-1.ts"), offline("/film.m3u8", later).decodeToString())
            assertEquals(100, offline("/seg-1.ts", later).size)
        }
        server.take()
        assertTrue(download(film("Authorization" to "Bearer TWO")).finished)
        assertEquals(emptyList(), server.take(), "the second token fetched everything again")
        KiteDownloads.remove(film(), store)
        assertEquals(emptySet(), kept(), "files stayed after the removal")
    }

    @Test
    fun anEpisodeStillPlaysAfterTheOneBeforeItWasRemoved() = runBlocking {
        for (episode in 1..2) {
            server.put("/$episode.m3u8", playlist("intro.ts", "$episode.ts"))
            server.put("/$episode.ts", ByteArray(10 * episode))
        }
        server.put("/intro.ts", ByteArray(5))
        assertTrue(download(item("/1.m3u8")).finished)
        assertTrue(download(item("/2.m3u8")).finished)
        assertEquals(1, server.take().count { it == "/intro.ts" }, "the shared segment was fetched twice")
        KiteDownloads.remove(item("/1.m3u8"), store)
        assertEquals(listOf(item("/2.m3u8").uri), KiteDownloads.items(store))
        assertEquals(true, KiteDownloads.status(item("/2.m3u8"), store)?.finished)
        assertEquals(null, KiteDownloads.status(item("/1.m3u8"), store))
        assertEquals(5, offline("/intro.ts", item("/2.m3u8")).size)
        assertEquals(20, offline("/2.ts", item("/2.m3u8")).size)
    }
}
