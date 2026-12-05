// socklen_t differs in width between these targets, and every use below converts it.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.SOCK_DGRAM
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.socklen_tVar

/** The socket contract over POSIX sockets (#1007). */
class PosixConnectionTest : ConnectionContractTest() {
    override fun tcpListener(): TestTcpListener {
        val fd = boundLoopback(SOCK_STREAM)
        check(listen(fd, 4) == 0) { "listen failed: ${lastError()}" }
        return object : TestTcpListener {
            override val port: Int = portOf(fd)

            override fun accept(): Connection {
                val client = accept(fd, null, null)
                check(client >= 0) { "accept failed: ${lastError()}" }
                prepare(client)
                return PosixConnection(client, stream = true, peer = null)
            }

            override fun close() {
                close(fd)
            }
        }
    }

    override fun freeUdpPort(): Int {
        val fd = boundLoopback(SOCK_DGRAM)
        try {
            return portOf(fd)
        } finally {
            close(fd)
        }
    }

    /** A socket bound to an ephemeral port of 127.0.0.1, whose address the resolver of the layer gives. */
    private fun boundLoopback(type: Int): Int {
        val address = resolve("127.0.0.1", 0, type, passive = false).first()
        val fd = socket(address.family, type, 0)
        check(fd >= 0) { "socket failed: ${lastError()}" }
        val bound = address.bytes.usePinned { bind(fd, it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert()) }
        check(bound == 0) { "bind failed: ${lastError()}" }
        return fd
    }

    /** The port at byte 2 of the socket address, in network order, on Apple and Linux alike. */
    private fun portOf(fd: Int): Int = memScoped {
        val room = allocArray<ByteVar>(128)
        val length = alloc<socklen_tVar>()
        length.value = 128.convert()
        check(getsockname(fd, room.reinterpret<sockaddr>(), length.ptr) == 0) { "getsockname failed: ${lastError()}" }
        val bytes = room.readBytes(4)
        ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    }
}
