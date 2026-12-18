@file:OptIn(KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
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
import kotlin.time.TimeSource

@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public actual fun openTcp(host: String, port: Int, timeout: Duration): Connection {
    requirePort(port)
    val addresses = resolve(host)
    val deadline = TimeSource.Monotonic.markNow() + timeout
    var lastFailure: Exception? = null
    for (address in addresses) {
        val left = -deadline.elapsedNow()
        if (!left.isPositive()) break
        val channel = SocketChannel.open()
        try {
            channel.configureBlocking(false)
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
            if (!channel.connect(InetSocketAddress(address, port))) awaitConnect(channel, left)
            return JvmConnection(channel, peer = null, fixedPeer = true)
        } catch (failure: Exception) {
            channel.close()
            lastFailure = failure
        }
    }
    throw MediaIoException(
        "Cannot connect to $host port $port within $timeout: ${lastFailure?.message ?: "no address answered"}",
    )
}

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
    throw MediaIoException("Cannot find the address of $host: ${failure.message}")
}

private fun familyOf(address: InetAddress) =
    if (address is java.net.Inet6Address) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET

private fun awaitConnect(channel: SocketChannel, timeout: Duration) {
    Selector.open().use { selector ->
        channel.register(selector, SelectionKey.OP_CONNECT)
        if (selector.select(timeout.inWholeMilliseconds.coerceAtLeast(1)) == 0) {
            throw IOException("timed out")
        }
        channel.finishConnect()
    }
}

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
                readNow(buffer)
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
    private fun readNow(buffer: ByteBuffer): Int = when (channel) {
        is SocketChannel -> channel.read(buffer)
        is DatagramChannel -> receiveFromPeer(channel, buffer)
        else -> error("unknown channel")
    }

    /** The next datagram from the peer, or 0 when none waits. An unconfirmed listener takes any sender as its peer. */
    private fun receiveFromPeer(channel: DatagramChannel, buffer: ByteBuffer): Int {
        val start = buffer.position()
        while (true) {
            buffer.position(start)
            val from = channel.receive(buffer) ?: return 0
            val got = buffer.position() - start
            if (confirmed) {
                if (from != peer) continue
            } else {
                peer = from
            }
            if (got > 0) return got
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
