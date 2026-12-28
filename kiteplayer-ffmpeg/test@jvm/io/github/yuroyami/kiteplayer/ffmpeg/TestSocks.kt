package io.github.yuroyami.kiteplayer.ffmpeg

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A SOCKS5 proxy for tests (#1577). [routes] maps each `host:port` that a client asks for to a port of this machine, so a client
 * that connected past the proxy to such a host would fail. With [login] it takes only that `user:password`.
 */
internal class TestSocks(private val routes: Map<String, Int>, private val login: String? = null) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val open = CopyOnWriteArrayList<Socket>()

    val port: Int = server.localPort

    /** What was asked for, as `name host:port` or `address host:port`, and `refused user:password` for a wrong login. */
    val asked = CopyOnWriteArrayList<String>()

    /** The first bytes that a client sent to a server, for a look at what it said. */
    @Volatile
    var said = ""

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                open += client
                thread(isDaemon = true) { runCatching { serve(client) }; client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        fun bytes(count: Int) = ByteArray(count).also(input::readFully)
        check(input.read() == 5)
        val methods = bytes(input.read()).map { it.toInt() }
        val method = if (login == null) 0 else 2
        if (method !in methods) return output.write(byteArrayOf(5, -1))
        output.write(byteArrayOf(5, method.toByte()))
        if (login != null) {
            check(input.read() == 1)
            val given = String(bytes(input.read())) + ":" + String(bytes(input.read()))
            output.write(byteArrayOf(1, if (given == login) 0 else 1))
            if (given != login) { asked += "refused $given"; return }
        }
        check(bytes(3)[1].toInt() == 1)
        val kind = input.read()
        val host = when (kind) {
            3 -> String(bytes(input.read()))
            else -> InetAddress.getByAddress(bytes(if (kind == 1) 4 else 16)).hostAddress
        }
        val target = "$host:${input.readUnsignedShort()}"
        asked += (if (kind == 3) "name " else "address ") + target
        val to = routes[target] ?: return output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
        val far = Socket(InetAddress.getLoopbackAddress(), to)
        open += far
        // The answer names the address by a name here, which a client must be able to skip.
        output.write(byteArrayOf(5, 0, 0, 3, 2, 'o'.code.toByte(), 'k'.code.toByte(), 0, 0))
        thread(isDaemon = true) { runCatching {
            val part = ByteArray(8192)
            while (true) {
                val count = input.read(part)
                if (count < 0) break
                if (said.length < 16_384) said += String(part, 0, count, Charsets.ISO_8859_1)
                far.getOutputStream().write(part, 0, count)
            }
        }; runCatching { far.shutdownOutput() } }
        far.getInputStream().copyTo(output)
    }

    override fun close() {
        server.close()
        open.forEach(Socket::close)
    }
}
