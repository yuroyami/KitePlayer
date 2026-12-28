package io.github.yuroyami.kiteplayer.ffmpeg

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

internal actual fun connectWire(host: String, port: Int): Wire {
    val socket = Socket()
    try {
        socket.connect(InetSocketAddress(InetAddress.getByName(host), port), CONNECT_MILLIS)
        return SocketWire(socket)
    } catch (failure: IOException) {
        socket.close()
        throw WireFailure("the SOCKS proxy does not answer: ${failure.message}")
    }
}

internal actual fun listenOnThisDevice(): WireListener = object : WireListener {
    private val server = ServerSocket(0, 4, InetAddress.getByName(LOOPBACK))
    override val port: Int = server.localPort

    override fun accept(): Wire? = try {
        SocketWire(server.accept())
    } catch (failure: IOException) {
        if (server.isClosed) null else throw WireFailure("the player cannot take a connection: ${failure.message}")
    }

    override fun hangUp() = server.close()
    override fun release() = server.close()
}

internal actual fun addressOf(host: String): ByteArray = try {
    InetAddress.getByName(host).address
} catch (failure: IOException) {
    throw WireFailure("cannot find the address of $host")
}

private const val CONNECT_MILLIS = 15_000

private class SocketWire(private val socket: Socket) : Wire {
    init {
        socket.tcpNoDelay = true
    }

    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    override fun read(into: ByteArray): Int = failing { input.read(into) }
    override fun write(from: ByteArray, length: Int) = failing { output.write(from, 0, length) }

    // Java closes a socket safely under a call on another thread.
    override fun hangUp() = socket.close()
    override fun release() = socket.close()

    private inline fun <T> failing(block: () -> T): T = try {
        block()
    } catch (failure: IOException) {
        throw WireFailure("the connection broke: ${failure.message}")
    }
}
