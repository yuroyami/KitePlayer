@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An app with its own network code downloads through it, and plays what it downloaded (#1529). */
class OwnReaderDownloadTest {

    /** The app's reader over files in memory, at addresses that no server has. */
    private class Memory(val files: MutableMap<String, ByteArray>, val related: Boolean = true, val saysSize: Boolean = true) : MediaIoResolver {
        val asked = mutableListOf<String>()

        // A download opens and closes several files at a time.
        private val opened = MutableStateFlow(0)
        private val asking = Mutex()
        val open get() = opened.value

        override suspend fun resolve(uri: String): MediaIo? {
            asking.withLock { asked += uri }
            val bytes = files[uri] ?: return null
            opened.update { it + 1 }
            return object : MediaIo {
                private var at = 0
                private var closed = false
                override val size = bytes.size.toLong().takeIf { saysSize }
                override val seekable = saysSize
                override val contentType get() = if (uri.endsWith("m3u8")) "application/vnd.apple.mpegurl" else null
                override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                    check(!closed) { "read after the close" }
                    if (at >= bytes.size) return -1
                    val count = minOf(length, bytes.size - at)
                    bytes.copyInto(into, offset, at, at + count)
                    at += count
                    return count
                }

                override suspend fun seek(position: Long) {
                    at = position.toInt()
                }

                override suspend fun openRelated(uri: String): MediaIo? = if (related) this@Memory.resolve(uri) else null

                /** As a stream that was asked for with a range: it stands there, and says nothing of it. */
                override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = openRelated(uri)?.also { it.seek(offset) }

                override fun close() {
                    if (!closed) opened.update { it - 1 }
                    closed = true
                }
            }
        }
    }

    private val base = "https://films.invalid"
    private val first = ByteArray(300_000) { (it % 251).toByte() }
    private val second = ByteArray(200_000) { (it % 241).toByte() }

    private fun film() = mutableMapOf(
        "$base/film.m3u8" to "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n1.ts\n#EXTINF:4,\n2.ts\n#EXT-X-ENDLIST\n".encodeToByteArray(),
        "$base/1.ts" to first, "$base/2.ts" to second,
    )

    private suspend fun MediaIo.all(): ByteArray {
        val into = ByteArray(1_000_000)
        var at = 0
        while (true) {
            val got = read(into, at, into.size - at)
            if (got < 0) return into.copyOf(at)
            at += got
        }
    }

    private suspend fun stored(app: Memory, context: OpenContext): MediaIo? =
        assertNotNull(KtorMediaIoResolverProvider().createForDownloads(context, app)).resolve("$base/film.m3u8", emptyMap())

    @Test
    fun anOwnReaderBringsTheDownloadAndIsNotAskedAtThePlay() = runBlocking {
        for (related in listOf(true, false)) {
            val app = Memory(film(), related)
            val store = assertNotNull(fileDownloadStore(temporaryDirectory()))
            val last = KiteDownloads.download(MediaItem("$base/film.m3u8"), store = store, reader = app).last()
            assertTrue(last.finished, "$last")
            assertEquals(0, app.open, "a reader was left open")
            app.asked.clear()

            val root = assertNotNull(stored(app, OpenContext(downloadStore = store)))
            assertTrue("1.ts" in root.all().decodeToString())
            val segment = assertNotNull(root.openRelated("$base/2.ts"))
            assertContentEquals(second, segment.all())
            segment.close()
            assertEquals(emptyList(), app.asked)
            root.close()
        }
    }

    @Test
    fun anOwnReaderBringsWhatTheStoreLacks() = runBlocking {
        val app = Memory(film())
        val store = assertNotNull(fileDownloadStore(temporaryDirectory()))
        assertNull(stored(app, OpenContext(downloadStore = store)), "an item that is not stored is the app's own")
        assertTrue(KiteDownloads.download(MediaItem("$base/film.m3u8"), store = store, reader = app).last().finished)
        app.files["$base/other.key"] = byteArrayOf(1, 2, 3)
        app.asked.clear()

        val root = assertNotNull(stored(app, OpenContext(downloadStore = store)))
        assertContentEquals(byteArrayOf(1, 2, 3), assertNotNull(root.openRelated("$base/other.key")).use { it.all() })
        assertEquals("$base/other.key", app.asked.last())
        root.close()
        assertEquals(0, app.open)
        val offline = assertNotNull(stored(app, OpenContext(downloadStore = store, offline = true)))
        val _ = assertNotNull(runCatching { offline.openRelated("$base/other.key") }.exceptionOrNull())
        offline.close()
    }

    @Test
    fun aFileStoppedInTheMiddleGoesOnAtItsByte() = runBlocking {
        val app = Memory(film())
        val io = KtorMediaIo.open("$base/1.ts", readerClient(app), emptyMap(), HttpReaderPolicy(), redirects = null, ownsClient = true)
        assertEquals(300_000L, io.size)
        assertTrue(io.seekable)
        io.seek(299_000)
        assertContentEquals(first.copyOfRange(299_000, 300_000), io.all())
        io.close()
        assertEquals(0, app.open)
    }

    @Test
    fun aRangeOfAReaderThatTellsNoSizeIsNotTakenForTheStart() = runBlocking {
        val app = Memory(film(), saysSize = false)
        val client = readerClient(app)
        val _ = client.get("$base/film.m3u8").bodyAsBytes()
        val answer = client.get("$base/1.ts") { header(HttpHeaders.Range, "bytes=1000-") }
        assertEquals(HttpStatusCode.OK, answer.status)
        assertContentEquals(first, answer.bodyAsBytes())
        client.close()
        assertEquals(0, app.open, "a reader was left open")
    }
}
