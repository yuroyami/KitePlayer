package io.github.yuroyami.kiteplayer.ffmpeg

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * With a proxy set, FFmpeg's own http reader goes through it, for an HLS playlist and the segment
 * it names, and answers the proxy's 407 with its login (#703). The item names a host that only the
 * proxy knows, so a direct connection would fail. No forwarded log line holds the password.
 */
class ProxyHttpReaderTest {

    private val clip = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "tsoffset1400.ts")

    @Test
    fun anHttpPlaylistAndItsSegmentOpenThroughTheProxy() = runBlocking {
        val segment = clip.readBytes()
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val origin = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                asked += path
                val body = when (path) {
                    "/list.m3u8" -> playlist
                    "/seg0.ts" -> segment
                    else -> null
                }
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1)
                } else {
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                exchange.close()
            }
            start()
        }
        val proxy = ForwardProxy(mapOf("origin.kite.test:80" to origin.address.port), "ana", "s3cret")
        val lines = Collections.synchronizedList(mutableListOf<String>())
        KiteLog.install { tag, message -> lines += "$tag $message" }
        try {
            val context = OpenContext(proxy = NetworkProxy("http://127.0.0.1:${proxy.port}", "ana", "s3cret"))
            KiteFFmpegMediaBackend().open(MediaItem("http://origin.kite.test/list.m3u8"), context).use { session ->
                assertTrue(session.source.streams.isNotEmpty(), "the playlist opened with no streams")
            }
            // FFmpeg writes the port into the address it sends to a proxy.
            assertEquals("407 GET http://origin.kite.test:80/list.m3u8", proxy.log.first(), "the proxy did not ask for its login first: ${proxy.log}")
            val carried = proxy.log.filterNot { it.startsWith("407 ") }.map { it.substringAfter("http://origin.kite.test:80") }
            assertEquals(asked.toList(), carried, "a request reached the origin past the proxy")
            assertEquals(listOf("/list.m3u8", "/seg0.ts"), asked.distinct())
            val secret = Base64.getEncoder().encodeToString("ana:s3cret".toByteArray())
            lines.forEach { line -> assertFalse("s3cret" in line || secret in line, line) }
        } finally {
            KiteLog.install(null)
            proxy.close()
            origin.stop(0)
        }
    }

    @Test
    fun theProxyGoesToFFmpegWithItsPortAndEscapedCredentials() {
        assertEquals("http://127.0.0.1:80", ffmpegProxyAddress(NetworkProxy("http://127.0.0.1")))
        assertEquals("http://proxy.test:3128", ffmpegProxyAddress(NetworkProxy("HTTP://proxy.test:3128/")))
        assertEquals("http://a%20b:p%40ss%3Aw@[::1]:8080", ffmpegProxyAddress(NetworkProxy("http://[::1]:8080", "a b", "p@ss:w")))
        assertEquals("http://ana@[::1]:80", ffmpegProxyAddress(NetworkProxy("http://[::1]", "ana")))
    }

    /**
     * A forward proxy for FFmpeg's http reader: one request for each connection, and 407 to every
     * request without the right Basic login. [routes] maps `host:port` to a port on 127.0.0.1.
     */
    private class ForwardProxy(private val routes: Map<String, Int>, username: String, password: String) : AutoCloseable {
        private val expected = "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int = server.localPort
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    thread(isDaemon = true) { client.use { serve(it) } }
                }
            }
        }

        private fun serve(client: Socket) {
            val input = client.getInputStream()
            val head = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
            if (head.isEmpty()) return
            val (method, target) = head.first().split(' ').let { it[0] to it[1] }
            val login = head.drop(1).firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
            val out = client.getOutputStream()
            if (login != expected) {
                log += "407 $method $target"
                out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"kite\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            log += "$method $target"
            val rest = target.substringAfter("://")
            val authority = rest.substringBefore('/')
            val key = if (':' in authority) authority else "$authority:80"
            val originPort = routes[key] ?: return
            Socket(InetAddress.getLoopbackAddress(), originPort).use { origin ->
                val headers = head.drop(1).filterNot { it.startsWith("Proxy-", ignoreCase = true) || it.startsWith("Connection:", ignoreCase = true) }
                val request = "$method /${rest.substringAfter('/', "")} HTTP/1.1\r\n" + headers.joinToString("") { "$it\r\n" } + "Connection: close\r\n\r\n"
                origin.getOutputStream().apply { write(request.toByteArray()); flush() }
                origin.getInputStream().copyTo(out)
                out.flush()
            }
        }

        private fun readLine(input: java.io.InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (line.isEmpty()) null else line.toString()
                if (byte == '\n'.code) return line.toString().removeSuffix("\r")
                line.append(byte.toChar())
            }
        }

        override fun close() = server.close()
    }

    /** The server decides what it answers, and a script of FFmpeg opens addresses on its own. */
    @Test
    fun anAnswerThatIsNoMediaOpensNoAddressOfItsOwn() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { target ->
            target.soTimeout = 500
            val script = "ffconcat version 1.0\nfile 'tcp://127.0.0.1:${target.localPort}'\n".toByteArray()
            val origin = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    exchange.sendResponseHeaders(200, script.size.toLong())
                    exchange.responseBody.use { it.write(script) }
                }
                start()
            }
            val proxy = ForwardProxy(mapOf("origin.kite.test:80" to origin.address.port), "ana", "s3cret")
            try {
                val context = OpenContext(proxy = NetworkProxy("http://127.0.0.1:${proxy.port}", "ana", "s3cret"))
                val item = MediaItem("http://origin.kite.test/film.mp4")
                assertTrue(runCatching { KiteFFmpegMediaBackend().open(item, context).close() }.isFailure)
                assertTrue(runCatching { target.accept().close() }.isFailure, "FFmpeg connected past the proxy")
            } finally {
                proxy.close()
                origin.stop(0)
            }
        }
    }

    @Test
    fun headersOfAnHlsItemNeverGoToFFmpegsOwnReader() {
        val item = MediaItem("http://origin.kite.test/list.m3u8", headers = mapOf("Authorization" to "Bearer a"))
        kotlin.test.assertFailsWith<io.github.yuroyami.kiteplayer.PlaybackException> { keepingHeadersHome(item, emptyMap()) }
        val file = item.copy(uri = "http://origin.kite.test/film.mp4")
        assertFalse("hls" in keepingHeadersHome(file, emptyMap()).getValue("format_whitelist").split(','))
        assertEquals(emptyMap(), keepingHeadersHome(item.copy(headers = emptyMap()), emptyMap()))
    }
}
