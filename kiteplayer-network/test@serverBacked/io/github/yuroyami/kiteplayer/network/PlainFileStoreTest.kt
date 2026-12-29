package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.SegmentStoreWriter
import io.github.yuroyami.kiteplayer.StoredAddressRule
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Plain films and songs in the segment store (#1580). */
@OptIn(ExperimentalAtomicApi::class)
class PlainFileStoreTest {

    /** One request as the server saw it. */
    private data class Seen(
        val path: String,
        val range: String? = "bytes=0-",
        val ifNoneMatch: String? = null,
        val ifModifiedSince: String? = null,
        val ifRange: String? = null,
    )

    /** What the server answers for one path. [body] may depend on the request. */
    private class Served(
        val headers: Map<String, String> = emptyMap(),
        val ranges: Boolean = true,
        val type: String = "video/mp2t",
        val redirect: String? = null,
        /** False for a server that answers a range whatever `If-Range` says. */
        val honoursIfRange: Boolean = true,
        val body: (ApplicationCall) -> ByteArray,
    )

    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val served = AtomicReference(mapOf<String, Served>())
    private val log = AtomicReference(listOf<Seen>())
    private val files = MemoryStoreFiles()
    private var now = 1_000_000_000L
    private val quick = HttpReaderPolicy(initialBackoff = 10.milliseconds, maxBackoff = 20.milliseconds, maxReconnects = 1)
    private var port = 0

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    private fun bytes(count: Int, seed: Int): ByteArray = ByteArray(count) { (it * 7 + it / 251 + seed).toByte() }

    private fun serve(path: String, answer: Served) {
        served.store(served.load() + (path to answer))
    }

    private fun serve(path: String, body: ByteArray, headers: Map<String, String>, ranges: Boolean = true) =
        serve(path, Served(headers, ranges) { body })

    private fun start() {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/{path...}") {
                    val request = call.request
                    val path = request.path()
                    log.store(
                        log.load() + Seen(
                            path, request.headers[HttpHeaders.Range], request.headers[HttpHeaders.IfNoneMatch],
                            request.headers[HttpHeaders.IfModifiedSince], request.headers[HttpHeaders.IfRange],
                        ),
                    )
                    val answer = served.load()[path]
                    if (answer == null) {
                        call.respondBytes(ByteArray(0), status = HttpStatusCode.NotFound)
                        return@get
                    }
                    if (answer.redirect != null) {
                        call.respondRedirect(answer.redirect)
                        return@get
                    }
                    answer.headers.forEach { (name, value) -> call.response.header(name, value) }
                    val tag = answer.headers[HttpHeaders.ETag]
                    val modified = answer.headers[HttpHeaders.LastModified]
                    val unchanged = (tag != null && request.headers[HttpHeaders.IfNoneMatch] == tag) ||
                        (modified != null && request.headers[HttpHeaders.IfModifiedSince] == modified)
                    if (unchanged) {
                        call.respondBytes(ByteArray(0), status = HttpStatusCode.NotModified)
                        return@get
                    }
                    val body = answer.body(call)
                    val type = ContentType.parse(answer.type)
                    val from = request.headers[HttpHeaders.Range]?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
                    val sameFile = !answer.honoursIfRange || request.headers[HttpHeaders.IfRange].let { it == null || it == tag || it == modified }
                    if (from == null || !answer.ranges || !sameFile) {
                        call.respondBytes(body, type)
                    } else {
                        call.response.header(HttpHeaders.ContentRange, "bytes $from-${body.size - 1}/${body.size}")
                        call.respondBytes(body.copyOfRange(from, body.size), type, HttpStatusCode.PartialContent)
                    }
                }
            }
        }.start(wait = false)
        servers += server
        port = runBlocking { server.engine.resolvedConnectors().first().port }
    }

    private fun url(path: String) = "http://127.0.0.1:$port$path"

    private fun requests(path: String): List<Seen> = log.load().filter { it.path == path }

    private fun newStore(maxBytes: Long = 20_000_000, maxFileBytes: Long = maxBytes, namespace: String = "", private: Boolean = false): SegmentStore =
        assertNotNull(directorySegmentStore(files, "/cache", maxBytes, namespace, private, maxFileBytes = maxFileBytes))

    private val fresh = mapOf(HttpHeaders.ETag to "\"a\"", HttpHeaders.CacheControl to "max-age=1000")
    private val asks = mapOf(HttpHeaders.ETag to "\"a\"")

    private suspend fun open(store: SegmentStore?, headers: Map<String, String> = emptyMap(), path: String = "/film.mp4"): KtorMediaIo =
        KtorMediaIo.open(url(path), null, headers, quick, redirects = null, reuse = store?.let { SegmentReuse(it) { now } })

    private suspend fun KtorMediaIo.part(from: Int, count: Int): ByteArray {
        seek(from.toLong())
        val out = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = read(out, at, count - at)
            if (read < 0) return out.copyOf(at)
            at += read
        }
        return out
    }

    @Test
    fun aFilmIsReadOnceFromTheServer() = runBlocking {
        val film = bytes(9_000_000, 3)
        serve("/film.mp4", film, fresh)
        start()
        for (round in 1..2) newStore().use { store -> open(store).use { assertContentEquals(film, it.part(0, film.size + 1)) } }
        assertEquals(1, requests("/film.mp4").size)
        // Stale, it asks once whether the film changed, and loads nothing.
        now += 5_000
        newStore().use { store -> open(store).use { assertContentEquals(film, it.part(0, film.size + 1)) } }
        assertEquals(listOf(null, "\"a\""), requests("/film.mp4").map { it.ifNoneMatch })
    }

    @Test
    fun seeksStorePartsAndALaterPlayAsksOnlyForTheRest() = runBlocking {
        val film = bytes(9_000_000, 3)
        serve("/film.mp4", film, fresh)
        start()
        newStore().use { store ->
            open(store).use {
                assertContentEquals(film.copyOfRange(0, 100_000), it.part(0, 100_000))
                assertContentEquals(film.copyOfRange(4_000_000, 6_500_000), it.part(4_000_000, 2_500_000))
                assertContentEquals(film.copyOfRange(8_990_000, 9_000_000), it.part(8_990_000, 10_000))
                assertContentEquals(film.copyOfRange(4_100_000, 4_200_000), it.part(4_100_000, 100_000))
            }
        }
        val before = requests("/film.mp4").size
        assertEquals(3, before)
        newStore().use { store ->
            open(store).use { assertContentEquals(film, it.part(0, film.size + 1)) }
            // The check, the bytes up to the stored middle, and those from there to the stored end.
            val later = requests("/film.mp4").drop(before)
            assertEquals(3, later.size, "$later")
            assertEquals("\"a\"", later[0].ifNoneMatch)
            assertTrue(later[1].range!!.removePrefix("bytes=").removeSuffix("-").toInt() >= 100_000)
            assertEquals("bytes=6500000-", later[2].range)
            open(store).use { assertContentEquals(film, it.part(0, film.size + 1)) }
        }
        assertEquals(before + 3, requests("/film.mp4").size)
    }

    @Test
    fun aChangedFilmIsNeverMixedWithTheOldOne() = runBlocking {
        start()
        val old = bytes(3_000_000, 3)
        val new = bytes(3_000_000, 90)
        serve("/film.mp4", old, fresh)
        newStore().use { store -> open(store).use { it.part(0, 2_000_000) } }
        serve("/film.mp4", new, mapOf(HttpHeaders.ETag to "\"b\"", HttpHeaders.CacheControl to "max-age=1000"))
        for (round in 1..2) newStore().use { store -> open(store).use { assertContentEquals(new, it.part(0, new.size + 1)) } }
    }

    @Test
    fun aServerWithoutRangesGivesTheWholeFilmOnce() = runBlocking {
        val film = bytes(2_000_000, 3)
        serve("/film.mp4", film, asks, ranges = false)
        start()
        newStore().use { store ->
            open(store).use {
                assertTrue(it.isForwardOnlyFile)
                assertContentEquals(film, it.part(0, film.size + 1))
            }
            open(store).use {
                assertTrue(it.seekable)
                assertContentEquals(film.copyOfRange(500_000, 600_000), it.part(500_000, 100_000))
                assertContentEquals(film.copyOfRange(0, 1_000), it.part(0, 1_000))
            }
        }
        assertEquals(2, requests("/film.mp4").size)
    }

    @Test
    fun listsAndLargeFilesAndFilesOfAnAccountAreNotStored() = runBlocking {
        start()
        serve("/film.mp4", bytes(600_000, 3), fresh)
        serve("/list.m3u8", "#EXTM3U\n#EXTINF:4,\nseg.ts\n".encodeToByteArray(), fresh)
        serve("/list.mpd", "<MPD></MPD>".encodeToByteArray(), fresh)
        newStore(maxFileBytes = 500_000).use { store ->
            for (path in listOf("/film.mp4", "/list.m3u8", "/list.mpd")) {
                for (round in 1..2) open(store, path = path).use { it.part(0, 1_000_000) }
                assertEquals(2, requests(path).size, path)
            }
            assertEquals(0, store.sizeBytes)
        }
        newStore().use { store ->
            for (round in 1..2) open(store, mapOf(HttpHeaders.Authorization to "Bearer x")).use { it.part(0, 1_000_000) }
            assertEquals(0, store.sizeBytes)
        }
        newStore(private = true).use { store ->
            val before = requests("/film.mp4").size
            for (round in 1..2) open(store, mapOf(HttpHeaders.Authorization to "Bearer x")).use { it.part(0, 1_000_000) }
            assertEquals(before + 1, requests("/film.mp4").size)
        }
    }

    @Test
    fun aFileThatGrowsIsNotStored() = runBlocking {
        start()
        serve("/film.mp4", bytes(600_000, 3), fresh)
        newStore().use { store ->
            open(store).use {
                it.followGrowth()
                it.part(0, 600_000)
                serve("/film.mp4", bytes(700_000, 3), fresh)
                assertContentEquals(bytes(700_000, 3).copyOfRange(600_000, 700_000), it.part(600_000, 100_000))
            }
            assertEquals(0, store.sizeBytes)
        }
    }

    @Test
    fun aFileLoadsAheadIntoTheStore() = runBlocking {
        start()
        val song = bytes(3_000_000, 3)
        val headers = mapOf(HttpHeaders.ETag to "\"a\"", HttpHeaders.CacheControl to "max-age=100000000")
        serve("/song.flac", song, headers)
        serve("/list.m3u8", "#EXTM3U\n".encodeToByteArray(), headers)
        newStore().use { store ->
            val item = MediaItem(url("/song.flac"))
            assertEquals(1_000_000, KiteDownloads.loadAhead(item, store, maxBytes = 1_000_000))
            // A disk that is full ends the load, and not only the storing.
            val full = object : SegmentStore by store {
                override fun open(name: String): SegmentStoreEntry = object : SegmentStoreEntry by store.open(name) {
                    override fun write(position: Long): SegmentStoreWriter = throw IllegalStateException("the disk is full")
                }
            }
            val sent = requests("/song.flac").size
            assertEquals(0, KiteDownloads.loadAhead(MediaItem(url("/song.flac") + "?b"), full))
            assertEquals(1, requests("/song.flac").size - sent)
            assertEquals(3_000_000, KiteDownloads.loadAhead(item, store))
            now = wallClockSeconds()
            val before = requests("/song.flac").size
            open(store, path = "/song.flac").use { assertContentEquals(song, it.part(0, song.size + 1)) }
            assertEquals(3_000_000, KiteDownloads.loadAhead(item, store))
            assertEquals(before, requests("/song.flac").size)
            // What is stored costs no turn of the rate limit: at this rate the song takes four minutes.
            KiteDownloads.maxBitsPerSecond = 100_000
            try {
                kotlinx.coroutines.withTimeout(20_000) { assertEquals(3_000_000, KiteDownloads.loadAhead(item, store)) }
            } finally {
                KiteDownloads.maxBitsPerSecond = null
            }
            assertEquals(0, KiteDownloads.loadAhead(MediaItem(url("/list.m3u8")), store))
            val failure = kotlin.test.assertFailsWith<io.github.yuroyami.kiteplayer.PlaybackException> { KiteDownloads.loadAhead(MediaItem(url("/none.mp3")), store) }
            assertTrue(failure.error is io.github.yuroyami.kiteplayer.PlaybackError.SourceUnavailable)
        }
    }
}
