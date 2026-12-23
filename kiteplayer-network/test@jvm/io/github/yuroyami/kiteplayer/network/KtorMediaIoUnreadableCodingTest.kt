package io.github.yuroyami.kiteplayer.network

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** OkHttp hands over a body in a coding it was not asked to read, and the reader knows only gzip (#1104). */
class KtorMediaIoUnreadableCodingTest {
    @Test
    fun aCodingTheReaderDoesNotKnowIsRefusedByName() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/list.m3u8") { exchange ->
            exchange.responseHeaders.add("Content-Encoding", "zstd")
            exchange.sendResponseHeaders(200, 4)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }
        server.start()
        try {
            val failure = assertFailsWith<KtorMediaIoException> {
                runBlocking { KtorMediaIo.open("http://127.0.0.1:${server.address.port}/list.m3u8") }
            }
            assertTrue("zstd" in failure.message.orEmpty(), "the refusal names the coding: ${failure.message}")
        } finally {
            server.stop(0)
        }
    }
}
