@file:OptIn(KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.SourceFailureReason
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ClosedSelectorException
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun openTcp(host: String, port: Int, timeout: Duration, active: () -> Boolean): Connection {
    requirePort(port)
    return connectFirst(resolve(host).map { InetSocketAddress(it, port) }, "$host port $port", timeout, active)
}

/** The first of [targets] that accepts, each started [CONNECT_SLICE] after the one before while none answers. */
internal fun connectFirst(targets: List<InetSocketAddress>, where: String, timeout: Duration, active: () -> Boolean): Connection {
    val started = TimeSource.Monotonic.markNow()
    val addresses = targets.iterator()
    var lastFailure: Exception? = null
    Selector.open().use { selector ->
        val connecting = HashSet<SocketChannel>()
        try {
            while (addresses.hasNext() || connecting.isNotEmpty()) {
                if (!active()) throw MediaIoException("The connect to $where was given up")
                if (started.elapsedNow() >= timeout) break
                if (addresses.hasNext()) {
                    val target = addresses.next()
                    val channel = SocketChannel.open()
                    try {
                        channel.configureBlocking(false)
                        channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
                        if (channel.connect(target)) return JvmConnection(channel, peer = null, fixedPeer = true)
                        channel.register(selector, SelectionKey.OP_CONNECT)
                        connecting += channel
                    } catch (failure: Exception) {
                        channel.close()
                        lastFailure = failure
                        continue
                    }
                }
                // The next address starts, and [active] is asked again, after one silent slice.
                val slice = TimeSource.Monotonic.markNow() + minOf(CONNECT_SLICE, timeout - started.elapsedNow())
                val waiting = connecting.size
                while (connecting.size == waiting && waiting > 0) {
                    val left = -slice.elapsedNow()
                    if (!left.isPositive()) break
                    selector.select(left.inWholeMilliseconds.coerceAtLeast(1))
                    for (key in selector.selectedKeys()) {
                        val channel = key.channel() as SocketChannel
                        try {
                            if (!channel.finishConnect()) continue
                            val _ = connecting.remove(channel)
                            key.cancel()
                            return JvmConnection(channel, peer = null, fixedPeer = true)
                        } catch (failure: IOException) {
                            lastFailure = failure
                            val _ = connecting.remove(channel)
                            channel.close()
                        }
                    }
                    selector.selectedKeys().clear()
                }
            }
        } finally {
            for (channel in connecting) channel.close()
        }
    }
    throw MediaIoException(
        "Cannot connect to $where within $timeout: ${lastFailure?.message ?: "no address answered"}",
        cause = null, reason = SourceFailureReason.NoAnswer,
    )
}

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun hostAddresses(host: String): List<String> = resolve(host).mapNotNull { it.hostAddress }

/** How long one address may stay silent before the next one starts, from RFC 8305. */
private val CONNECT_SLICE = 250.milliseconds

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun openUdp(host: String, port: Int, receiveBufferBytes: Int): Connection {
    requirePort(port)
    val address = resolve(host).first()
    val channel = DatagramChannel.open(familyOf(address))
    return try {
        channel.configureBlocking(false)
        channel.setOption(StandardSocketOptions.SO_RCVBUF, receiveBufferBytes)
        channel.bind(null)
        JvmConnection(channel, peer = InetSocketAddress(address, port), fixedPeer = true)
    } catch (failure: IOException) {
        channel.close()
        throw MediaIoException("Cannot open a UDP socket to $host port $port: ${failure.message}")
    }
}

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun listenUdp(port: Int, receiveBufferBytes: Int, bindHost: String?): Connection {
    requirePort(port)
    val local = bindHost?.let { resolve(it).first() }
    val channel = if (local != null) DatagramChannel.open(familyOf(local)) else DatagramChannel.open()
    return try {
        channel.configureBlocking(false)
        channel.setOption(StandardSocketOptions.SO_RCVBUF, receiveBufferBytes)
        channel.bind(if (local != null) InetSocketAddress(local, port) else InetSocketAddress(port))
        JvmConnection(channel, peer = null, fixedPeer = false)
    } catch (failure: IOException) {
        channel.close()
        throw MediaIoException("Cannot listen for UDP on port $port: ${failure.message}")
    }
}

private fun requirePort(port: Int) = require(port in 0..65535) { "Port $port is outside 0..65535" }

private fun resolve(host: String): List<InetAddress> = try {
    InetAddress.getAllByName(host).toList()
} catch (failure: IOException) {
    throw MediaIoException("Cannot find the address of $host: ${failure.message}", null, SourceFailureReason.UnknownHost)
}

private fun familyOf(address: InetAddress) =
    if (address is java.net.Inet6Address) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET

/**
 * One socket channel in non-blocking mode, with a selector of its own that a read waits on. A
 * cancel or a close wakes the selector. A UDP channel is never connected: it keeps [peer] itself and
 * drops datagrams from other addresses, so an ICMP refusal never fails a read.
 */
internal class JvmConnection(
    private val channel: SelectableChannel,
    @Volatile private var peer: SocketAddress?,
    private val fixedPeer: Boolean,
) : Connection {
    private val selector: Selector = Selector.open()
    private val readKey: SelectionKey = channel.register(selector, SelectionKey.OP_READ)
    private val cancelled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    /** Whether [peer] is fixed. A listener's peer follows each sender until [confirmPeer]. */
    @Volatile private var confirmed = fixedPeer

    override fun confirmPeer() {
        if (peer != null) confirmed = true
    }

    override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
        requireReadSlice(into, offset, length)
        if (length == 0) return 0
        val deadline = TimeSource.Monotonic.markNow() + timeout
        val buffer = ByteBuffer.wrap(into, offset, length)
        while (true) {
            if (closed.get()) return -1
            if (cancelled.getAndSet(false)) return 0
            val got = try {
                readNow(buffer, deadline)
            } catch (failure: IOException) {
                if (closed.get()) return -1
                throw MediaIoException("Socket read failed: ${failure.message}")
            }
            if (got != 0) return got
            val left = -deadline.elapsedNow()
            if (!left.isPositive()) return 0
            try {
                // select(0) waits for ever, so a finite wait asks for at least 1 ms.
                selector.select(if (left.isInfinite()) 0L else left.inWholeMilliseconds.coerceAtLeast(1))
                selector.selectedKeys().clear()
            } catch (_: ClosedSelectorException) {
                return -1
            }
        }
    }

    /** One read that does not wait: the byte count, 0 for nothing yet, or -1 at the end. */
    private fun readNow(buffer: ByteBuffer, deadline: TimeMark): Int = when (channel) {
        is SocketChannel -> channel.read(buffer)
        is DatagramChannel -> receiveFromPeer(channel, buffer, deadline)
        else -> error("unknown channel")
    }

    /**
     * The next datagram from the peer, or 0 when none waits. An unconfirmed listener takes any
     * sender as its peer. A flood from other senders is dropped until [deadline] and no longer (#1485).
     */
    private fun receiveFromPeer(channel: DatagramChannel, buffer: ByteBuffer, deadline: TimeMark): Int {
        val start = buffer.position()
        var dropped = 0
        while (true) {
            buffer.position(start)
            if (dropped > 0 && deadline.hasPassedNow()) return 0
            val from = channel.receive(buffer) ?: return 0
            val got = buffer.position() - start
            if (confirmed) {
                if (from != peer) {
                    dropped++
                    continue
                }
            } else {
                peer = from
            }
            if (got > 0) return got
            dropped++
        }
    }

    override fun write(from: ByteArray, offset: Int, length: Int) {
        requireReadSlice(from, offset, length)
        if (closed.get()) throw MediaIoException("The connection is closed")
        val buffer = ByteBuffer.wrap(from, offset, length)
        try {
            when (channel) {
                is SocketChannel -> while (buffer.hasRemaining()) {
                    if (channel.write(buffer) == 0) awaitWritable()
                }
                is DatagramChannel -> {
                    val to = checkNotNull(peer) { "No sender has reached this UDP port yet, so it has no peer to write to" }
                    while (channel.send(buffer, to) == 0) awaitWritable()
                }
            }
        } catch (failure: IOException) {
            throw MediaIoException("Socket write failed: ${failure.message}")
        }
    }

    private fun awaitWritable() {
        if (closed.get()) throw MediaIoException("The connection is closed")
        Selector.open().use { writeSelector ->
            channel.register(writeSelector, SelectionKey.OP_WRITE)
            writeSelector.select(WRITE_WAIT_MILLIS)
        }
    }

    override fun cancel() {
        cancelled.set(true)
        selector.wakeup()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        selector.wakeup()
        readKey.cancel()
        try {
            channel.close()
        } finally {
            selector.close()
        }
    }

    private companion object {
        const val WRITE_WAIT_MILLIS = 100L
    }
}
