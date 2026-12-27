package io.github.yuroyami.kiteplayer.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.utils.dropCompressionHeaders
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A server that sends a compressed copy of a file, whose sizes and ranges count the compressed bytes (#1104). */
class KtorMediaIoCompressedTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val asked = MutableStateFlow(listOf<String?>())

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    private val plain = ("#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + "#EXTINF:6.0,\nfilm.ts\n".repeat(10_000) + "#EXT-X-ENDLIST\n")
        .encodeToByteArray()

    /** [plain] as `gzip -9` writes it. */
    private val packed = Base64.decode(
            "H4sIAAAAAAAC/+3IMQrCMAAAwD3f6GqKIHToVmiUQI1QU8gLBEEn/T+K3/Cmg+tSq+fDFrqvscU6radU522dar6Ucfh9Lsdx6Pe7cLs/nv37Ja" +
            "WUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRS" +
            "SimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKa" +
            "WUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRS" +
            "SimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKa" +
            "WUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRS" +
            "SimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKa" +
            "WUUkoppZRSSimllPI/MraYyrzkaw0f4TBbd380AwA=",
    )

    private fun serve(answer: suspend ApplicationCall.() -> Unit): String {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/list.m3u8") {
                    asked.update { it + call.request.headers[HttpHeaders.AcceptEncoding] }
                    call.answer()
                }
            }
        }.start(wait = false)
        servers += server
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        return "http://127.0.0.1:$port/list.m3u8"
    }

    /** Answers with the packed copy whatever the request accepts, as an object store does with a file it holds packed. */
    private suspend fun ApplicationCall.respondPacked(status: HttpStatusCode, coding: String = "gzip") {
        response.header(HttpHeaders.ContentEncoding, coding)
        if (status == HttpStatusCode.PartialContent) {
            response.header(HttpHeaders.ContentRange, "bytes 0-${packed.size - 1}/${packed.size}")
        }
        respondBytes(packed, status = status)
    }

    private suspend fun readAll(io: KtorMediaIo): ByteArray {
        var out = ByteArray(0)
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = io.read(buffer, 0, buffer.size)
            if (count < 0) return out
            out += buffer.copyOf(count)
        }
    }

    private fun readsWhole(status: HttpStatusCode) = runBlocking {
        // A server that answers a range with a range answers a request for the whole file with all of it.
        val url = serve { respondPacked(if (request.headers[HttpHeaders.Range] == null) HttpStatusCode.OK else status) }
        val io = KtorMediaIo.open(url)
        try {
            val read = withTimeout(20.seconds) { readAll(io) }
            // The arrays are too long to print, and the requests tell what the client did.
            assertEquals(plain.size, read.size, "after ${asked.value.size} requests; the last bytes are ${read.takeLast(20).toByteArray().decodeToString()}")
            assertContentEquals(plain, read)
            assertNull(io.size, "the size of the packed copy is not the size of the bytes")
            assertFalse(io.seekable, "a range of the packed copy names no byte of the file")
        } finally {
            io.close()
        }
    }

    @Test
    fun aPackedCopySentAsARangeIsReadWhole() = readsWhole(HttpStatusCode.PartialContent)

    @Test
    fun aPackedCopySentWholeIsReadWhole() = readsWhole(HttpStatusCode.OK)

    @Test
    fun everyRequestAsksForPlainBytes() = runBlocking {
        val url = serve {
            val from = request.headers[HttpHeaders.Range]?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            response.header(HttpHeaders.ContentRange, "bytes $from-${plain.size - 1}/${plain.size}")
            respondBytes(plain.copyOfRange(from, plain.size), status = HttpStatusCode.PartialContent)
        }
        val io = KtorMediaIo.open(url)
        try {
            io.seek(150_000)
            assertTrue(io.read(ByteArray(10), 0, 10) > 0)
            assertEquals(listOf<String?>("identity", "identity"), asked.value)
        } finally {
            io.close()
        }
    }

    /** Ktor keeps what a redirect was packed with in a list that the next request shares. */
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    @Test
    fun aPackedRedirectLeavesThePlainFileSeekable() {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/first") {
                    call.response.header(HttpHeaders.Location, "/list.m3u8")
                    call.respondBytes(ByteArray(0), status = HttpStatusCode.Found)
                }
                get("/list.m3u8") {
                    call.response.header(HttpHeaders.ContentRange, "bytes 0-${plain.size - 1}/${plain.size}")
                    call.respondBytesWriter(status = HttpStatusCode.PartialContent) { writeFully(plain) }
                }
            }
        }.start(wait = false)
        servers += server
        val client = HttpClient()
        // As an engine that unpacks does it.
        client.plugin(HttpSend).intercept { request ->
            execute(request).also {
                if (request.url.build().encodedPath == "/first") {
                    HeadersBuilder().apply { append(HttpHeaders.ContentEncoding, "gzip") }.dropCompressionHeaders(HttpMethod.Get, request.attributes)
                }
            }
        }
        val io = runBlocking { KtorMediaIo.open("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}/first", client) }
        assertEquals(plain.size.toLong(), io.size)
        assertTrue(io.seekable)
        io.close()
        client.close()
    }
}
