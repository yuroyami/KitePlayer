// ssize_t and socklen_t differ in width between these targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, ExperimentalNativeApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.errno
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockname
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.strerror
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalNativeApi

/** One address of a host, as the raw socket address that `connect` and `bind` take. */
private class RawAddress(val family: Int, val protocol: Int, val bytes: ByteArray)

private fun resolve(host: String, port: Int): List<RawAddress> = memScoped {
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_socktype = SOCK_STREAM
    val result = allocPointerTo<addrinfo>()
    if (getaddrinfo(host, port.toString(), hints.ptr, result.ptr) != 0) throw WireFailure("cannot find the address of $host")
    val found = ArrayList<RawAddress>()
    var entry = result.value
    while (entry != null) {
        val info = entry.pointed
        val raw = info.ai_addr
        if (raw != null) found += RawAddress(info.ai_family, info.ai_protocol, raw.reinterpret<ByteVar>().readBytes(info.ai_addrlen.convert<Int>()))
        entry = info.ai_next
    }
    freeaddrinfo(result.value)
    if (found.isEmpty()) throw WireFailure("cannot find the address of $host")
    found
}

// Every system here has the IPv4 address at byte 4 of a socket address and the IPv6 one at byte 8.
internal actual fun addressOf(host: String): ByteArray =
    resolve(host, 0).first().let { if (it.family == AF_INET) it.bytes.copyOfRange(4, 8) else it.bytes.copyOfRange(8, 24) }

internal actual fun connectWire(host: String, port: Int): Wire {
    var why = "no address"
    for (address in resolve(host, port)) {
        val fd = socket(address.family, SOCK_STREAM, address.protocol)
        if (fd < 0) {
            why = lastError()
            continue
        }
        val connected = address.bytes.usePinned { platform.posix.connect(fd, it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert()) }
        if (connected == 0) return PosixWire(fd)
        why = lastError()
        val _ = platform.posix.close(fd)
    }
    throw WireFailure("the SOCKS proxy does not answer: $why")
}

internal actual fun listenOnThisDevice(): WireListener {
    val address = resolve(LOOPBACK, 0).first()
    val fd = socket(address.family, SOCK_STREAM, address.protocol)
    if (fd < 0) throw WireFailure("cannot open a socket: ${lastError()}")
    val ready = address.bytes.usePinned { platform.posix.bind(fd, it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert()) } == 0 &&
        platform.posix.listen(fd, 4) == 0
    val bound = ByteArray(ADDRESS_ROOM)
    val named = memScoped {
        val length = alloc<socklen_tVar>()
        length.value = ADDRESS_ROOM.convert()
        bound.usePinned { getsockname(fd, it.addressOf(0).reinterpret<sockaddr>(), length.ptr) }
    }
    if (!ready || named != 0) {
        val why = lastError()
        val _ = platform.posix.close(fd)
        throw WireFailure("cannot listen on this device: $why")
    }
    return PosixListener(fd, port = (bound[2].toInt() and 0xFF shl 8) or (bound[3].toInt() and 0xFF))
}

private class PosixListener(private val fd: Int, override val port: Int) : WireListener {
    @Volatile
    private var over = false

    override fun accept(): Wire? {
        while (true) {
            val taken = platform.posix.accept(fd, null, null)
            if (over) {
                if (taken >= 0) { val _ = platform.posix.close(taken) }
                return null
            }
            if (taken >= 0) return PosixWire(taken)
            if (errno != EINTR) throw WireFailure("the player cannot take a connection: ${lastError()}")
        }
    }

    /** Apple does not end an `accept` on a shutdown, so a connection of our own does. */
    override fun hangUp() {
        over = true
        try {
            connectWire(LOOPBACK, port).release()
        } catch (_: WireFailure) {
            // The listener has gone already.
        }
    }

    override fun release() {
        val _ = platform.posix.close(fd)
    }
}

private class PosixWire(private val fd: Int) : Wire {
    init {
        if (isApple) memScoped {
            val on = alloc<IntVar>()
            on.value = 1
            val _ = setsockopt(fd, APPLE_SOL_SOCKET, APPLE_SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
        }
    }

    override fun read(into: ByteArray): Int {
        while (true) {
            val got: Long = into.usePinned { recv(fd, it.addressOf(0), into.size.convert(), 0).convert() }
            if (got > 0) return got.toInt()
            if (got == 0L) return -1
            if (errno != EINTR) throw WireFailure("the connection broke: ${lastError()}")
        }
    }

    override fun write(from: ByteArray, length: Int) {
        var sent = 0
        while (sent < length) {
            val count: Long = from.usePinned { send(fd, it.addressOf(sent), (length - sent).convert(), sendFlags).convert() }
            if (count >= 0) sent += count.toInt() else if (errno != EINTR) throw WireFailure("the connection broke: ${lastError()}")
        }
    }

    override fun hangUp() {
        val _ = shutdown(fd, SHUT_RDWR)
    }

    override fun release() {
        val _ = platform.posix.close(fd)
    }
}

private fun lastError(): String = strerror(errno)?.toKString() ?: "error $errno"

private const val ADDRESS_ROOM = 128
private val isApple = when (Platform.osFamily) {
    OsFamily.LINUX, OsFamily.ANDROID -> false
    else -> true
}

// A write to a peer that has gone must not end the process. Apple says so for each socket, and Linux and Android for each write.
// No name for either is shared by all of these systems.
private const val APPLE_SOL_SOCKET = 0xFFFF
private const val APPLE_SO_NOSIGPIPE = 0x1022
private const val MSG_NOSIGNAL = 0x4000
private val sendFlags = if (isApple) 0 else MSG_NOSIGNAL
