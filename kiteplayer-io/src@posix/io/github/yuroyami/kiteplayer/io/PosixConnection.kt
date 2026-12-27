// ssize_t, socklen_t and nfds_t differ in width between these targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, KitePlayerInternalApi::class, ExperimentalAtomicApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.socklen_tVar
import platform.posix.AI_PASSIVE
import platform.posix.NI_NUMERICHOST
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.SOCK_DGRAM
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.freeaddrinfo
import platform.posix.gai_strerror
import platform.posix.getaddrinfo
import platform.posix.getnameinfo
import platform.posix.getsockopt
import platform.posix.memset
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.recvfrom
import platform.posix.send
import platform.posix.sendto
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.strerror
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun openTcp(host: String, port: Int, timeout: Duration, active: () -> Boolean): Connection {
    requirePort(port)
    val started = TimeSource.Monotonic.markNow()
    var lastFailure = "no address answered"
    val addresses = resolve(host, port, SOCK_STREAM, passive = false).iterator()
    val connecting = ArrayList<Int>()
    try {
        while (addresses.hasNext() || connecting.isNotEmpty()) {
            if (!active()) throw MediaIoException("The connect to $host port $port was given up")
            if (started.elapsedNow() >= timeout) break
            if (addresses.hasNext()) {
                val address = addresses.next()
                val fd = socket(address.family, SOCK_STREAM, address.protocol)
                if (fd < 0) {
                    lastFailure = lastError()
                    continue
                }
                try {
                    prepare(fd)
                    if (startConnect(fd, address)) return PosixConnection(fd, stream = true, peer = null)
                    connecting += fd
                } catch (failure: MediaIoException) {
                    val _ = platform.posix.close(fd)
                    lastFailure = failure.message ?: lastFailure
                    continue
                }
            }
            // The next address starts, and [active] is asked again, after one silent slice.
            val slice = TimeSource.Monotonic.markNow() + minOf(CONNECT_SLICE, timeout - started.elapsedNow())
            val waiting = connecting.size
            while (connecting.size == waiting) {
                val left = -slice.elapsedNow()
                if (!left.isPositive()) break
                for (fd in waitForAny(connecting, left)) {
                    connecting -= fd
                    val failure = connectFailure(fd)
                    if (failure == null) return PosixConnection(fd, stream = true, peer = null)
                    val _ = platform.posix.close(fd)
                    lastFailure = failure
                }
            }
        }
    } finally {
        for (fd in connecting) { val _ = platform.posix.close(fd) }
    }
    throw MediaIoException("Cannot connect to $host port $port within $timeout: $lastFailure", null, SourceFailureReason.NoAnswer)
}

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun hostAddresses(host: String): List<String> =
    resolve(host, 0, SOCK_DGRAM, passive = false).map { numericHost(it) }

/** [address] written as numbers, with the scope of a link-local IPv6 address. */
private fun numericHost(address: SocketAddress): String = memScoped {
    val name = allocArray<ByteVar>(NAME_ROOM)
    val status = address.bytes.usePinned {
        getnameinfo(it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert(), name, NAME_ROOM.convert(), null, 0.convert(), NI_NUMERICHOST)
    }
    if (status != 0) throw MediaIoException("Cannot read an address: ${gai_strerror(status)?.toKString() ?: "error $status"}")
    name.toKString()
}

/** Room for any numeric host, the value of `NI_MAXHOST`. */
private const val NAME_ROOM = 1025

/** How long one address may stay silent before the next one starts, from RFC 8305. */
private val CONNECT_SLICE = 250.milliseconds

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun openUdp(host: String, port: Int, receiveBufferBytes: Int): Connection {
    requirePort(port)
    val address = resolve(host, port, SOCK_DGRAM, passive = false).first()
    val fd = socket(address.family, SOCK_DGRAM, address.protocol)
    if (fd < 0) throw MediaIoException("Cannot open a UDP socket to $host port $port: ${lastError()}")
    try {
        prepare(fd)
        setReceiveBuffer(fd, receiveBufferBytes)
        return PosixConnection(fd, stream = false, peer = address)
    } catch (failure: Throwable) {
        platform.posix.close(fd)
        throw failure
    }
}

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun listenUdp(port: Int, receiveBufferBytes: Int, bindHost: String?): Connection {
    requirePort(port)
    // With no host, an IPv6 socket on every address also takes IPv4 senders. A system with no IPv6
    // falls back to IPv4 only.
    val hosts = if (bindHost != null) listOf(bindHost) else listOf("::", "0.0.0.0")
    var lastFailure = "no local address"
    for (host in hosts) {
        val address = try {
            resolve(host, port, SOCK_DGRAM, passive = true).first()
        } catch (failure: MediaIoException) {
            lastFailure = failure.message ?: lastFailure
            continue
        }
        val fd = socket(address.family, SOCK_DGRAM, address.protocol)
        if (fd < 0) {
            lastFailure = lastError()
            continue
        }
        val bound = address.bytes.usePinned { platform.posix.bind(fd, it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert()) }
        if (bound != 0) {
            lastFailure = lastError()
            platform.posix.close(fd)
            continue
        }
        try {
            prepare(fd)
            setReceiveBuffer(fd, receiveBufferBytes)
            return PosixConnection(fd, stream = false, peer = null)
        } catch (failure: Throwable) {
            platform.posix.close(fd)
            throw failure
        }
    }
    throw MediaIoException("Cannot listen for UDP on port $port: $lastFailure")
}

private fun requirePort(port: Int) = require(port in 0..65535) { "Port $port is outside 0..65535" }

internal fun lastError(): String = strerror(errno)?.toKString() ?: "error ${errno}"

/** One address of a host, as the raw socket address that `connect`, `bind` and `sendto` take. */
internal class SocketAddress(val family: Int, val protocol: Int, val bytes: ByteArray) {
    /** The port and the address without the fields that vary between datagrams, such as the IPv6 flow label. */
    val key: ByteArray get() = endpointKey(bytes, bytes.size)
}

/**
 * The port and the address of a raw socket address. Apple and Linux lay both out at the same
 * offsets: the port at byte 2, the IPv4 address at byte 4, and the IPv6 address and scope at byte 8.
 * Only the first two bytes differ, so this never reads them.
 */
internal fun endpointKey(bytes: ByteArray, length: Int): ByteArray = when {
    length >= IPV6_ADDRESS_BYTES -> bytes.copyOfRange(2, 4) + bytes.copyOfRange(8, IPV6_ADDRESS_BYTES)
    length >= IPV4_ADDRESS_BYTES -> bytes.copyOfRange(2, 8)
    else -> bytes.copyOf(length)
}

private const val IPV4_ADDRESS_BYTES = 16
private const val IPV6_ADDRESS_BYTES = 28

/** Room for any socket address, the size of `sockaddr_storage`. */
private const val ADDRESS_ROOM = 128

internal fun resolve(host: String, port: Int, socketType: Int, passive: Boolean): List<SocketAddress> = memScoped {
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_socktype = socketType
    if (passive) hints.ai_flags = AI_PASSIVE
    val result = allocPointerTo<addrinfo>()
    val status = getaddrinfo(host, port.toString(), hints.ptr, result.ptr)
    if (status != 0) {
        throw MediaIoException("Cannot find the address of $host: ${gai_strerror(status)?.toKString() ?: "error $status"}", null, SourceFailureReason.UnknownHost)
    }
    val found = ArrayList<SocketAddress>()
    try {
        var entry = result.value
        while (entry != null) {
            val info = entry.pointed
            val raw = info.ai_addr
            if (raw != null) {
                val length = info.ai_addrlen.convert<Int>()
                found += SocketAddress(info.ai_family, info.ai_protocol, raw.reinterpret<ByteVar>().readBytes(length))
            }
            entry = info.ai_next
        }
    } finally {
        freeaddrinfo(result.value)
    }
    if (found.isEmpty()) throw MediaIoException("Cannot find the address of $host", null, SourceFailureReason.UnknownHost)
    found
}

/** Non-blocking mode, and no SIGPIPE when the peer has gone. */
internal fun prepare(fd: Int) {
    val flags = fcntl(fd, F_GETFL, 0)
    if (flags < 0 || fcntl(fd, F_SETFL, flags or socketNonBlockingFlag) < 0) {
        throw MediaIoException("Cannot make the socket non-blocking: ${lastError()}")
    }
    preventSigPipe(fd)
}

private fun setReceiveBuffer(fd: Int, bytes: Int) = memScoped {
    val value = alloc<IntVar>()
    value.value = bytes
    // The system may give less than asked, or refuse a size above its limit, and both are fine.
    setsockopt(fd, socketOptionLevel, socketReceiveBufferOption, value.ptr, sizeOf<IntVar>().convert())
}

/** Starts to connect [fd]. True when it is connected already, false while the system still tries. */
private fun startConnect(fd: Int, address: SocketAddress): Boolean {
    val started = address.bytes.usePinned { platform.posix.connect(fd, it.addressOf(0).reinterpret<sockaddr>(), address.bytes.size.convert()) }
    if (started == 0) return true
    if (errno != errorInProgress) throw MediaIoException(lastError())
    return false
}

/** Why the connect that [fd] finished failed, or null when it is connected. */
private fun connectFailure(fd: Int): String? = memScoped {
    val code = alloc<IntVar>()
    val length = alloc<socklen_tVar>()
    length.value = sizeOf<IntVar>().convert()
    getsockopt(fd, socketOptionLevel, socketErrorOption, code.ptr, length.ptr)
    if (code.value == 0) null else strerror(code.value)?.toKString() ?: "error ${code.value}"
}

/** Those of [sockets] whose connect has ended, after a wait of at most [timeout]. */
private fun waitForAny(sockets: List<Int>, timeout: Duration): List<Int> = memScoped {
    val fds = allocArray<pollfd>(sockets.size)
    for ((index, fd) in sockets.withIndex()) {
        fds[index].fd = fd
        fds[index].events = POLLOUT.toShort()
    }
    val ready = poll(fds, sockets.size.convert(), timeout.inWholeMilliseconds.toInt().coerceAtLeast(1))
    if (ready < 0 && errno != errorInterrupted) throw MediaIoException("Socket wait failed: ${lastError()}")
    if (ready <= 0) emptyList() else sockets.filterIndexed { index, _ -> fds[index].revents.toInt() != 0 }
}

/**
 * Waits up to [timeout] for [events] on [fd], or for a byte on [wakeFd] when it is not -1.
 * Returns the events [fd] reported, or 0 when the time ran out or [wakeFd] woke it.
 */
private fun waitFor(fd: Int, events: Int, wakeFd: Int, timeout: Duration): Int = memScoped {
    val count = if (wakeFd >= 0) 2 else 1
    val fds = allocArray<pollfd>(count)
    fds[0].fd = fd
    fds[0].events = events.toShort()
    if (wakeFd >= 0) {
        fds[1].fd = wakeFd
        fds[1].events = POLLIN.toShort()
    }
    val millis = when {
        timeout.isInfinite() -> -1
        else -> timeout.inWholeMilliseconds.coerceIn(0, Int.MAX_VALUE.toLong()).toInt().let {
            // A wait that rounds down to 0 ms would not wait at all.
            if (it == 0 && timeout.isPositive()) 1 else it
        }
    }
    val ready = poll(fds, count.convert(), millis)
    if (ready < 0) {
        if (errno == errorInterrupted) return@memScoped 0
        throw MediaIoException("Socket wait failed: ${lastError()}")
    }
    if (ready == 0) 0 else fds[0].revents.toInt()
}

/**
 * One socket in non-blocking mode. A read waits in `poll` on the socket and on a pipe that a cancel
 * or a close writes to. A UDP socket is never connected: it keeps [peer] itself and drops datagrams
 * from other addresses, so an ICMP refusal never fails a read.
 *
 * The descriptors are closed by whichever comes last of [close] and the read or write in progress,
 * so a close from another thread never closes a descriptor that a `poll` still waits on.
 */
internal class PosixConnection(
    private val fd: Int,
    private val stream: Boolean,
    peer: SocketAddress?,
) : Connection {
    @Volatile
    private var peerBytes: ByteArray? = peer?.bytes

    @Volatile
    private var peerKey: ByteArray? = peer?.key

    /** Whether the peer is fixed. A listener's peer follows each sender until [confirmPeer]. */
    @Volatile
    private var confirmed = peer != null
    private val wakeRead: Int
    private val wakeWrite: Int
    private val cancelled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val users = AtomicInt(0)

    init {
        val ends = IntArray(2)
        val made = ends.usePinned { pipe(it.addressOf(0)) }
        if (made != 0) throw MediaIoException("Cannot make the wake pipe of a socket: ${lastError()}")
        wakeRead = ends[0]
        wakeWrite = ends[1]
        for (end in ends) {
            val flags = fcntl(end, F_GETFL, 0)
            fcntl(end, F_SETFL, flags or socketNonBlockingFlag)
        }
    }

    override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
        requireReadSlice(into, offset, length)
        if (length == 0) return 0
        return holding { readWhileHeld(into, offset, length, timeout) } ?: -1
    }

    private fun readWhileHeld(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        while (true) {
            if (closed.load()) return -1
            if (cancelled.exchange(false)) {
                drainWake()
                return 0
            }
            val got = readNow(into, offset, length, deadline)
            if (got != 0) return got
            val left = -deadline.elapsedNow()
            if (!left.isPositive()) return 0
            if (waitFor(fd, POLLIN, wakeRead, left) == 0) drainWake()
        }
    }

    /** One read that does not wait: the byte count, 0 for nothing yet, or -1 at the end. */
    private fun readNow(into: ByteArray, offset: Int, length: Int, deadline: TimeMark): Int {
        if (stream) {
            val got: Long = into.usePinned { recv(fd, it.addressOf(offset), length.convert(), 0).convert() }
            return when {
                got > 0 -> got.toInt()
                got == 0L -> -1
                wouldBlock() -> 0
                else -> throw MediaIoException("Socket read failed: ${lastError()}")
            }
        }
        return memScoped {
            val from = allocArray<ByteVar>(ADDRESS_ROOM)
            val fromLength = alloc<socklen_tVar>()
            var dropped = 0
            while (true) {
                // A flood from other senders is dropped until the deadline and no longer (#1485).
                if (dropped > 0 && deadline.hasPassedNow()) return@memScoped 0
                fromLength.value = ADDRESS_ROOM.convert()
                val got: Long = into.usePinned {
                    recvfrom(fd, it.addressOf(offset), length.convert(), 0, from.reinterpret<sockaddr>(), fromLength.ptr).convert()
                }
                if (got < 0) {
                    if (wouldBlock()) return@memScoped 0
                    throw MediaIoException("Socket read failed: ${lastError()}")
                }
                val size = fromLength.value.convert<Int>().coerceAtMost(ADDRESS_ROOM)
                val sender = from.readBytes(size)
                val key = endpointKey(sender, size)
                if (confirmed) {
                    if (peerKey?.contentEquals(key) != true) {
                        dropped++
                        continue
                    }
                } else {
                    peerKey = key
                    peerBytes = sender
                }
                if (got > 0) return@memScoped got.toInt()
                dropped++
            }
            @Suppress("UNREACHABLE_CODE")
            0
        }
    }

    override fun write(from: ByteArray, offset: Int, length: Int) {
        requireReadSlice(from, offset, length)
        holding { writeWhileHeld(from, offset, length) } ?: throw MediaIoException("The connection is closed")
    }

    private fun writeWhileHeld(from: ByteArray, offset: Int, length: Int) {
        if (stream) {
            var sent = 0
            while (sent < length) {
                if (closed.load()) throw MediaIoException("The connection is closed")
                val count: Long = from.usePinned {
                    send(fd, it.addressOf(offset + sent), (length - sent).convert(), socketSendFlags).convert()
                }
                when {
                    count >= 0 -> sent += count.toInt()
                    wouldBlock() -> waitFor(fd, POLLOUT, wakeFd = -1, WRITE_WAIT)
                    else -> throw MediaIoException("Socket write failed: ${lastError()}")
                }
            }
            return
        }
        val to = checkNotNull(peerBytes) { "No sender has reached this UDP port yet, so it has no peer to write to" }
        while (true) {
            if (closed.load()) throw MediaIoException("The connection is closed")
            val count: Long = from.usePinned { data ->
                to.usePinned { address ->
                    sendto(
                        fd, if (length == 0) null else data.addressOf(offset), length.convert(), socketSendFlags,
                        address.addressOf(0).reinterpret<sockaddr>(), to.size.convert(),
                    ).convert()
                }
            }
            when {
                count >= 0 -> return
                wouldBlock() -> waitFor(fd, POLLOUT, wakeFd = -1, WRITE_WAIT)
                else -> throw MediaIoException("Socket write failed: ${lastError()}")
            }
        }
    }

    override fun confirmPeer() {
        if (peerKey != null) confirmed = true
    }

    override fun cancel() {
        // The descriptors stay open until the byte is written, whoever closes meanwhile (#1320).
        val _ = holding {
            cancelled.store(true)
            wake()
        }
    }

    override fun close() {
        // The close is a user too, so no reader that leaves can release the pipe under its write.
        val _ = users.incrementAndFetch()
        try {
            if (closed.compareAndSet(false, true)) wake()
        } finally {
            if (users.decrementAndFetch() == 0) release()
        }
    }

    /** Runs [block] while this connection holds its descriptors, or answers null when it is closed. */
    private inline fun <T> holding(block: () -> T): T? {
        val _ = users.incrementAndFetch()
        try {
            if (closed.load()) return null
            return block()
        } finally {
            if (users.decrementAndFetch() == 0 && closed.load()) release()
        }
    }

    /** Wakes the read in progress. Only for a caller that counts as a user, so the pipe is open. */
    private fun wake() {
        val one = ByteArray(1)
        // A full pipe already holds a wake, so a failed write changes nothing.
        one.usePinned { platform.posix.write(wakeWrite, it.addressOf(0), 1.convert()) }
    }

    private fun drainWake() {
        val sink = ByteArray(64)
        sink.usePinned { pinned ->
            do {
                val drained = platform.posix.read(wakeRead, pinned.addressOf(0), sink.size.convert()).convert<Long>()
            } while (drained > 0)
        }
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        platform.posix.close(fd)
        platform.posix.close(wakeRead)
        platform.posix.close(wakeWrite)
    }

    private fun wouldBlock(): Boolean = errno.let {
        it == errorWouldBlock || it == errorTryAgain || it == errorInterrupted
    }

    private companion object {
        val WRITE_WAIT = 100.milliseconds
    }
}
