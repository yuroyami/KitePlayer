package io.github.yuroyami.kiteplayer.network

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Ktor reader against a REAL local HTTP server: range probing decides seekability and
 * size, reads return the exact bytes, a seek costs one ranged request, and a server without
 * ranges yields an honest forward-only reader. https shares every line of this code path with
 * TLS handled by the platform engine beneath it, which is the design.
 */
class KtorMediaIoTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    private fun content(size: Int): ByteArray = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }

    /** Serves [bytes] at /media, with Range support unless [ranged] is false. */
    private fun serve(bytes: ByteArray, ranged: Boolean = true, ranges: MutableList<String>? = null): Int {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/media") {
                    val header = call.request.headers[HttpHeaders.Range]
                    if (ranged && header != null) {
                        ranges?.add(header)
                        val spec = header.removePrefix("bytes=")
                        val start = spec.substringBefore('-').toLong()
                        val endSpec = spec.substringAfter('-')
                        val end = endSpec.toLongOrNull() ?: (bytes.size - 1L)
                        call.response.header(
                            HttpHeaders.ContentRange,
                            "bytes $start-$end/${bytes.size}",
                        )
                        call.respondBytes(
                            bytes.copyOfRange(start.toInt(), (end + 1).toInt()),
                            status = HttpStatusCode.PartialContent,
                        )
                    } else {
                        call.respondBytes(bytes)
                    }
                }
            }
        }.start(wait = false)
        servers += server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    private suspend fun readFully(io: KtorMediaIo, want: Int): ByteArray {
        val out = ByteArray(want)
        var at = 0
        while (at < want) {
            val r = io.read(out, at, want - at)
            check(r > 0) { "short read at $at (got $r)" }
            at += r
        }
        return out
    }

    /**
     * A related reader opened at an offset sends its range with its first request (#619). It
     * probed from byte 0 and then asked again from the offset at the first read, so every byte
     * range segment of the HLS and DASH switch cost two requests and on HTTP/1.1 two connections.
     */
    @Test
    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    fun aRangedRelatedOpenSendsOneRequestWithItsRange() = runBlocking {
        val bytes = content(2_000_000)
        val ranges = mutableListOf<String>()
        val port = serve(bytes, ranges = ranges)
        val item = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            ranges.clear()
            val related = checkNotNull(item.openRelated("http://127.0.0.1:$port/media", 1_000_000L, 1_000L))
            try {
                val read = readFully(related as KtorMediaIo, 1_000)
                assertTrue(read.contentEquals(bytes.copyOfRange(1_000_000, 1_001_000)), "the range must arrive exactly")
                assertEquals(listOf("bytes=1000000-1000999"), ranges.toList(), "one request, carrying the range")
                assertEquals(bytes.size.toLong(), related.size, "the size comes from Content-Range")
                // A read past the range asks again, from where it stands, with no reconnect.
                val more = readFully(related, 10)
                assertTrue(more.contentEquals(bytes.copyOfRange(1_001_000, 1_001_010)))
                assertEquals("bytes=1001000-", ranges.last())
            } finally {
                related.close()
            }
        } finally {
            item.close()
        }
    }

    /** Serves [bytes], at most [most] of them for one request. */
    private fun serveInParts(bytes: ByteArray, most: Int): Int {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/media") {
                    val start = checkNotNull(call.request.headers[HttpHeaders.Range]).removePrefix("bytes=").substringBefore('-').toInt()
                    val end = minOf(start + most, bytes.size)
                    call.response.header(HttpHeaders.ContentRange, "bytes $start-${end - 1}/${bytes.size}")
                    call.respondBytes(bytes.copyOfRange(start, end), status = HttpStatusCode.PartialContent)
                }
            }
        }.start(wait = false)
        servers += server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    /** A server that sends less than was asked for is asked for the rest, which is no lost connection (#1782). */
    @Test
    fun aFileThatComesInPartsNeedsNoReconnect() = runBlocking {
        val bytes = content(4_500)
        val port = serveInParts(bytes, most = 1_000)
        KtorMediaIo.open("http://127.0.0.1:$port/media", policy = HttpReaderPolicy(maxReconnects = 0)).use { io ->
            assertEquals(4_500L, io.size)
            assertTrue(readFully(io, 4_500).contentEquals(bytes))
            io.seek(3_300)
            assertTrue(readFully(io, 1_200).contentEquals(bytes.copyOfRange(3_300, 4_500)))
        }
    }

    /** True once [serveSlowly] has written its whole first response, which the client then has. */
    private val firstTakenWhole = MutableStateFlow(false)

    /** Serves [bytes] and runs [onSecond] before it answers any request that does not start at byte 0. */
    private fun serveSlowly(bytes: ByteArray, ranges: MutableList<String>, onSecond: suspend (firstOver: CompletableDeferred<Unit>) -> Boolean): Int {
        val firstOver = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/media") {
                    val header = checkNotNull(call.request.headers[HttpHeaders.Range])
                    ranges += header
                    val start = header.removePrefix("bytes=").substringBefore('-').toInt()
                    if (start != 0 && !onSecond(firstOver)) {
                        call.respondBytes(ByteArray(0), status = HttpStatusCode.Forbidden)
                        return@get
                    }
                    call.response.header(HttpHeaders.ContentRange, "bytes $start-${bytes.size - 1}/${bytes.size}")
                    // In small parts, because one large write returns before the client has taken it.
                    call.respondBytesWriter(status = HttpStatusCode.PartialContent, contentLength = bytes.size - start.toLong()) {
                        try {
                            for (at in start until bytes.size step 65_536) writeFully(bytes, at, minOf(at + 65_536, bytes.size))
                            if (start == 0) firstTakenWhole.value = true
                        } finally {
                            if (start == 0) firstOver.complete(Unit)
                        }
                    }
                }
            }
        }.start(wait = false)
        servers += server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    /** Reads the start of a film, its index at the end, and then on from the start. */
    private suspend fun readsTheIndexAndComesBack(port: Int, bytes: ByteArray) {
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            assertTrue(readFully(io, 100_000).contentEquals(bytes.copyOfRange(0, 100_000)))
            io.seek(bytes.size - 5_000L)
            assertTrue(readFully(io, 5_000).contentEquals(bytes.copyOfRange(bytes.size - 5_000, bytes.size)))
            io.seek(100_000)
            assertTrue(readFully(io, 1_000_000).contentEquals(bytes.copyOfRange(100_000, 1_100_000)))
        } finally {
            io.close()
        }
    }

    /**
     * Apple's client takes a whole response from the server whatever the reader has read, so the server is
     * free again for the second request, and none is needed after it.
     */
    private fun assertRequests(expected: List<String>, ranges: List<String>) =
        assertEquals(if (takesResponsesWhole && firstTakenWhole.value) listOf("bytes=0-", "bytes=29995000-") else expected, ranges.toList())

    /** A look at the index at the end of a film costs one request, and the first response goes on after it (#1846). */
    @Test
    fun aLookAtTheIndexGoesOnWithTheFirstResponse() = runBlocking {
        val bytes = content(30_000_000)
        val ranges = mutableListOf<String>()
        val port = serve(bytes, ranges = ranges)
        readsTheIndexAndComesBack(port, bytes)
        assertEquals(listOf("bytes=0-", "bytes=29995000-"), ranges.toList())
    }

    /** A server that refuses a second connection gets the first one back, and is asked again (#1846). */
    @Test
    fun aServerThatRefusesASecondConnectionStillServesTheIndex() = runBlocking {
        val bytes = content(30_000_000)
        val ranges = mutableListOf<String>()
        val port = serveSlowly(bytes, ranges) { firstOver ->
            withTimeoutOrNull(300) { firstOver.await() } != null
        }
        readsTheIndexAndComesBack(port, bytes)
        assertRequests(listOf("bytes=0-", "bytes=29995000-", "bytes=29995000-", "bytes=100000-"), ranges)
    }

    /** A server that makes a second connection wait for the first is not waited for in turn (#1846). */
    @Test
    fun aServerThatServesOneConnectionAtATimeStillServesTheIndex() = runBlocking {
        val bytes = content(30_000_000)
        val ranges = mutableListOf<String>()
        val port = serveSlowly(bytes, ranges) { firstOver ->
            firstOver.await()
            true
        }
        withTimeout(8_000) { readsTheIndexAndComesBack(port, bytes) }
        assertRequests(listOf("bytes=0-", "bytes=29995000-", "bytes=100000-"), ranges)
    }

    /** A seek into the middle of a film leaves no second connection behind (#1846). */
    @Test
    fun aSeekIntoTheMiddleLetsTheFirstResponseGo() = runBlocking {
        val bytes = content(30_000_000)
        val ranges = mutableListOf<String>()
        val gone = CompletableDeferred<CompletableDeferred<Unit>>()
        val port = serveSlowly(bytes, ranges) { firstOver ->
            gone.complete(firstOver)
            true
        }
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            readFully(io, 100_000)
            io.seek(5_000_000)
            assertTrue(readFully(io, 1_000).contentEquals(bytes.copyOfRange(5_000_000, 5_001_000)))
            withTimeout(5_000) { gone.await().await() }
        } finally {
            io.close()
        }
    }

    /**
     * A read takes every byte the response has already buffered, not one 8 KiB segment of it
     * (#649), so the bridge to FFmpeg runs one round per buffer rather than one per segment.
     */
    @Test
    fun aReadTakesMoreThanOneBufferedSegment() = runBlocking {
        val bytes = content(2_000_000)
        val port = serve(bytes)
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            val out = ByteArray(bytes.size)
            var at = 0
            var largest = 0
            while (at < out.size) {
                // Wait a moment so the local server's bytes are buffered before each read.
                kotlinx.coroutines.delay(5)
                val r = io.read(out, at, minOf(64 * 1024, out.size - at))
                check(r > 0) { "short read at $at (got $r)" }
                largest = maxOf(largest, r)
                at += r
            }
            assertTrue(out.contentEquals(bytes), "the bytes must arrive exactly")
            assertTrue(largest > 8192, "no read took more than one 8 KiB segment; the largest was $largest")
        } finally {
            io.close()
        }
    }

    @Test
    fun aRangedServerYieldsASeekableSizedReaderWithExactBytes() = runBlocking {
        val bytes = content(300_000)
        val ranges = mutableListOf<String>()
        val port = serve(bytes, ranges = ranges)
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            assertTrue(io.seekable, "a 206 answer means seekable")
            assertEquals(bytes.size.toLong(), io.size, "total size comes from Content-Range")

            val head = readFully(io, 10_000)
            for (i in 0 until 10_000) assertEquals(bytes[i], head[i], "byte $i corrupted")

            io.seek(200_000)
            val tail = readFully(io, 5_000)
            for (i in 0 until 5_000) assertEquals(bytes[200_000 + i], tail[i], "post-seek byte $i corrupted")
            assertTrue(ranges.any { it == "bytes=200000-" }, "the seek must become one ranged request, saw $ranges")
        } finally {
            io.close()
        }
    }

    @Test
    fun aServerWithoutRangesYieldsAForwardOnlyReader() = runBlocking {
        val bytes = content(64_000)
        val port = serve(bytes, ranged = false)
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        try {
            assertTrue(!io.seekable, "a 200 answer to a ranged probe means forward-only")
            assertEquals(bytes.size.toLong(), io.size, "size still comes from Content-Length")
            val all = readFully(io, bytes.size)
            assertTrue(all.contentEquals(bytes), "forward-only content corrupted")
            val one = ByteArray(1)
            assertEquals(-1, io.read(one, 0, 1), "the declared size bounds the stream")
        } finally {
            io.close()
        }
    }

    @Test
    fun theResolverAnswersForHttpSchemesOnlyAndCaseInsensitively() = runBlocking {
        val port = serve(content(1_000))
        val resolver = KtorMediaIoResolver()
        assertNull(resolver.resolve("/videos/movie.mkv"), "a local path is not the resolver's")
        assertNull(resolver.resolve("content://media/id"), "a content uri is not the resolver's")
        val io = resolver.resolve("HTTP://127.0.0.1:$port/media")
        assertTrue(io is KtorMediaIo, "an http uri resolves to the Ktor reader")
        io.close()
    }

    @Test
    fun itemHeadersOverrideResolverDefaultsWithoutDuplicatingHttpNames() = runBlocking {
        withTimeout<Unit>(15_000) {
            val received = CompletableDeferred<List<String>?>()
            val server = embeddedServer(CIO, port = 0) {
                routing {
                    get("/media") {
                        received.complete(call.request.headers.getAll(HttpHeaders.Authorization))
                        call.respondBytes(content(16))
                    }
                }
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().first().port
                KtorMediaIoResolver(headers = mapOf("authorization" to "Bearer default")).use { resolver ->
                    val io = resolver.resolve(
                        "http://127.0.0.1:$port/media",
                        mapOf("Authorization" to "Bearer item"),
                    ) ?: error("HTTP resolver declined the URL")
                    try {
                        assertEquals(listOf("Bearer item"), received.await())
                    } finally {
                        io.close()
                    }
                }
            } finally {
                // This server is a child of runBlocking, so @AfterTest would run too late to stop it.
                server.stop(100, 500)
            }
        }
    }

    @Test
    fun aReadAfterCloseRefusesInsteadOfHangingForEver() = runBlocking {
        // close() cancels the scope, so a later read once reached openAt, whose scope.launch
        // body never ran. Nothing wrote to the pipe and readAvailable suspended FOR EVER: no
        // error, no timeout, no thread to blame. This test would not finish before the fix.
        val bytes = content(4096)
        val port = serve(bytes)
        val io = KtorMediaIo.open("http://127.0.0.1:$port/media")
        val buffer = ByteArray(64)
        assertTrue(io.read(buffer, 0, buffer.size) > 0, "the reader works before close")
        // The seek is what makes this the real defect: it moves the position away from the open
        // body, so the read after close cannot be served from it and MUST go through openAt.
        io.seek(2048)
        io.close()

        assertFailsWith<KtorMediaIoException> { io.read(buffer, 0, buffer.size) }
        assertFailsWith<KtorMediaIoException> { io.seek(1024) }
        // Closing twice is a no-op rather than a second cancel of a dead scope.
        io.close()
    }
}
