package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.spi.withWantedBytes
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking

/** One picture out of a large file of them (#1712). */
class WantedBytesTest {
    private val file = ByteArray(300_000) { (it % 251).toByte() }

    /** Serves [file], and keeps the `Range` of each request. */
    private inner class Server : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val asked = CopyOnWriteArrayList<String?>()
        val address = "http://127.0.0.1:${socket.localPort}/film.bif"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { client.use(::serve) } }
                }
            }
        }

        private fun serve(client: Socket) {
            val lines = client.getInputStream().bufferedReader()
            while (true) {
                val request = generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                if (request.isEmpty()) return
                val range = request.firstOrNull { it.startsWith("range:", ignoreCase = true) }?.substringAfter('=')
                asked += range
                val part = range?.split('-')
                val from = part?.get(0)?.toInt() ?: 0
                val to = part?.get(1)?.toIntOrNull() ?: file.lastIndex
                val head = if (part == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-$to/${file.size}\r\n"
                val out = client.getOutputStream()
                out.write((head + "Accept-Ranges: bytes\r\nContent-Length: ${to - from + 1}\r\n\r\n").encodeToByteArray())
                out.write(file, from, to - from + 1)
                out.flush()
            }
        }

        override fun close() = socket.close()
    }

    @Test
    fun aPictureCostsOneRequestForItsBytes() = Server().use { server ->
        runBlocking {
            for (resolver in listOf(KtorMediaIoResolver(), KtorMediaIoResolverProvider().create())) {
                server.asked.clear()
                val io = assertNotNull(withWantedBytes(server.address, 200_000L..200_999L) { resolver.resolve(server.address, emptyMap()) })
                io.use {
                    // As the engine does, because another resolver gives a reader of the whole file.
                    it.seek(200_000)
                    val bytes = ByteArray(1_000)
                    var read = 0
                    while (read < bytes.size) read += it.read(bytes, read, bytes.size - read)
                    assertContentEquals(file.copyOfRange(200_000, 201_000), bytes)
                    assertEquals(file.size.toLong(), it.size)
                }
                assertEquals(listOf<String?>("200000-200999"), server.asked.toList())
                // Another address that a resolver of the app opens on its way is read whole.
                server.asked.clear()
                withWantedBytes("app://film.bif", 200_000L..200_999L) { resolver.resolve(server.address, emptyMap()) }?.close()
                assertEquals(listOf<String?>("0-"), server.asked.toList())
                (resolver as? AutoCloseable)?.close()
            }
        }
    }
}
