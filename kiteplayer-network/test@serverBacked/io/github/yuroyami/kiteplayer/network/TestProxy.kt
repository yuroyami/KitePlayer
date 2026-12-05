package io.github.yuroyami.kiteplayer.network

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyAndClose
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.encoding.Base64

/**
 * A small HTTP proxy for tests (#703). It forwards a plain request to its origin, opens a tunnel for
 * CONNECT, and answers 407 to every request without the right Basic login. With no [username] it
 * asks for no login.
 *
 * [routes] maps each `host:port` that a client asks for to a port on 127.0.0.1, so the test's
 * addresses can name hosts that no resolver knows: a client that connected past the proxy would
 * fail. Every request is noted in [log], a refused one with `407 ` before it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class TestProxy(
    private val routes: Map<String, Int>,
    username: String?,
    password: String?,
) : AutoCloseable {
    private val expected = username?.let { "Basic " + Base64.Default.encode("$it:${password.orEmpty()}".encodeToByteArray()) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val selector = SelectorManager(Dispatchers.IO)
    private val server = runBlocking { aSocket(selector).tcp().bind("127.0.0.1", 0) }
    private val noted = AtomicReference(listOf<String>())

    /** The port the proxy listens on, on 127.0.0.1. */
    val port: Int = (server.localAddress as InetSocketAddress).port

    /** Each request line the proxy took, in order, as `METHOD target`, with `407 ` before a refused one. */
    val log: List<String> get() = noted.load()

    /** The request lines that the proxy carried, with the refused ones left out. */
    val carried: List<String> get() = log.filterNot { it.startsWith("407 ") }

    init {
        scope.launch {
            while (true) {
                val client = server.accept()
                launch { client.use { serve(it) } }
            }
        }
    }

    private suspend fun serve(client: Socket) {
        val input = client.openReadChannel()
        val output = client.openWriteChannel(autoFlush = true)
        val head = readHead(input) ?: return
        val (method, target) = head.first().split(' ').let { it[0] to it[1] }
        val login = head.drop(1).firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
        if (expected != null && login != expected) {
            note("407 $method $target")
            output.writeStringUtf8(
                "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"kite\"\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n",
            )
            output.flushAndClose()
            return
        }
        note("$method $target")
        if (method == "CONNECT") {
            val origin = connect(target) ?: return refuse(output)
            output.writeStringUtf8("HTTP/1.1 200 Connection established\r\n\r\n")
            origin.use {
                val upstreamIn = it.openReadChannel()
                val upstreamOut = it.openWriteChannel(autoFlush = true)
                val upload = scope.launch { input.copyAndClose(upstreamOut) }
                upstreamIn.copyAndClose(output)
                upload.cancel()
            }
            return
        }
        // An absolute address: scheme://host[:port]/path.
        val rest = target.substringAfter("://")
        val authority = rest.substringBefore('/')
        val path = "/" + rest.substringAfter('/', "")
        val key = if (':' in authority) authority else "$authority:80"
        val origin = connect(key) ?: return refuse(output)
        origin.use {
            val upstreamIn = it.openReadChannel()
            val upstreamOut = it.openWriteChannel(autoFlush = true)
            val headers = head.drop(1).filterNot { line ->
                line.startsWith("Proxy-", ignoreCase = true) || line.startsWith("Connection:", ignoreCase = true)
            }
            upstreamOut.writeStringUtf8("$method $path HTTP/1.1\r\n" + headers.joinToString("") { line -> "$line\r\n" } + "Connection: close\r\n\r\n")
            upstreamIn.copyAndClose(output)
        }
    }

    private suspend fun connect(hostAndPort: String): Socket? {
        val port = routes[hostAndPort.lowercase()] ?: return null
        return aSocket(selector).tcp().connect("127.0.0.1", port)
    }

    private suspend fun refuse(output: ByteWriteChannel) {
        output.writeStringUtf8("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        output.flushAndClose()
    }

    private suspend fun readHead(input: ByteReadChannel): List<String>? {
        val lines = mutableListOf<String>()
        while (true) {
            val line = input.readLine() ?: return null
            if (line.isEmpty()) return lines.takeIf { it.isNotEmpty() }
            lines += line
        }
    }

    private fun note(line: String) {
        while (true) {
            val old = noted.load()
            if (noted.compareAndSet(old, old + line)) return
        }
    }

    override fun close() {
        // Stop the accept loop first, so that closing the socket under it reports nothing.
        scope.cancel()
        server.close()
        selector.close()
    }
}
