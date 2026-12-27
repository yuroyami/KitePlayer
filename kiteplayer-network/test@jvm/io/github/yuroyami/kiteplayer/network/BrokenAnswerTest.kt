package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/** A server that takes the connection of an open and drops it before it answers (#1801). */
class BrokenAnswerTest {

    @Test
    fun aConnectionDroppedBeforeTheAnswerIsMadeAgain() = runBlocking {
        for (reset in listOf(false, true)) {
            val connections = AtomicInteger()
            ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
                thread(isDaemon = true) {
                    while (!server.isClosed) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: break
                        val number = connections.incrementAndGet()
                        val input = socket.getInputStream().bufferedReader()
                        while (input.readLine().orEmpty().isNotEmpty()) Unit
                        if (number <= 2) {
                            // With no time to linger the close is a reset, and else an orderly end.
                            if (reset) socket.setSoLinger(true, 0)
                        } else {
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-3/4\r\nContent-Length: 4\r\nConnection: close\r\n\r\nabcd".encodeToByteArray())
                                flush()
                            }
                        }
                        socket.close()
                    }
                }
                val context = OpenContext(retryOpenFor = 10.seconds)
                assertNotNull(KtorMediaIoResolverProvider().createWith(context)!!.resolve("http://127.0.0.1:${server.localPort}/media")).close()
                assertEquals(3, connections.get(), "connections, reset $reset")
            }
        }
    }
}
