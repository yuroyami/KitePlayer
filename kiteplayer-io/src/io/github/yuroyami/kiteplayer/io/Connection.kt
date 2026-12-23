@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration

/**
 * A blocking TCP or UDP socket, for the readers that speak a protocol of their own over the
 * network, such as SRT over UDP (#1004) and SMB over TCP (#704).
 *
 * The JVM, Android, Apple and Linux have real sockets. Android native, Windows native and the web
 * have none, and every open there throws [UnsupportedOperationException]. A web page has no
 * sockets, and a desktop app runs on the JVM.
 *
 * One thread reads and one thread writes at a time. [cancel] and [close] may come from any thread.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface Connection : AutoCloseable {
    /**
     * Reads into [into] at [offset], at most [length] bytes, and waits at most [timeout] for them.
     * [Duration.INFINITE] waits for ever.
     *
     * UDP gives one datagram per call, and a datagram longer than [length] loses its tail. An
     * empty datagram is skipped.
     *
     * @return how many bytes were read, 0 when [timeout] passed or [cancel] cut the read short, or
     *         -1 at the end of the stream. A TCP stream ends when the peer closes it. Every
     *         connection reads -1 after [close].
     * @throws MediaIoException when the socket fails, as when the peer resets a TCP stream.
     */
    public fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int

    /**
     * Sends [length] bytes of [from] from [offset]. TCP sends all of them before it returns. UDP
     * sends them as one datagram, to the peer.
     *
     * @throws IllegalStateException when a [listenUdp] connection has no peer yet.
     * @throws MediaIoException when the socket fails or is closed.
     */
    public fun write(from: ByteArray, offset: Int, length: Int)

    /**
     * Ends the read in progress, which then returns 0. With no read in progress, the next read
     * returns 0 at once. A second call before that read changes nothing. It backs `cancelRead` of a
     * byte source. The connection stays open.
     */
    public fun cancel()

    /**
     * Keeps the sender of the last datagram read as the only peer of a [listenUdp] connection, as
     * a protocol does once that sender finished its handshake. Later reads drop datagrams from any
     * other address. It does nothing on other connections, whose peer is fixed at the open.
     */
    public fun confirmPeer() {}

    /** Closes the socket. A read in progress returns -1. A second call changes nothing. */
    override fun close()
}

/**
 * Opens a TCP connection to [host] at [port]. It starts with the first address of [host], and with
 * the next one each time 250 ms pass without an answer, as RFC 8305 advises. The first that accepts
 * is kept, and [timeout] limits the whole. Every 250 ms at most it asks [active], and a false ends
 * the wait at once, so a caller that is no longer there does not hold its thread (#1475).
 *
 * @throws MediaIoException when no address accepts the connection in time, or [active] answered false.
 * @throws UnsupportedOperationException on a platform with no sockets.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public expect fun openTcp(host: String, port: Int, timeout: Duration, active: () -> Boolean = { true }): Connection

/**
 * The addresses of [host] as numbers, in the order the system prefers them. A numeric host answers
 * itself. For a caller of [openUdp], which cannot see from the socket whether an address answers.
 *
 * @throws MediaIoException when [host] has no address.
 * @throws UnsupportedOperationException on a platform with no sockets.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public expect fun hostAddresses(host: String): List<String>

/**
 * Opens a UDP socket that sends to [host] at [port], the peer, and reads only what the peer sends.
 * Datagrams from any other address are dropped. This dials a sender, as an SRT caller does.
 *
 * [receiveBufferBytes] sets the size of the system's receive buffer, so a burst of datagrams waits
 * there until it is read. The system may give less.
 *
 * @throws MediaIoException when [host] has no address or the socket cannot open.
 * @throws UnsupportedOperationException on a platform with no sockets.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public expect fun openUdp(host: String, port: Int, receiveBufferBytes: Int): Connection

/**
 * Opens a UDP socket on [port] that waits for a sender, as an SRT listener does. Reads take a
 * datagram from any address, and writes go to the sender of the last datagram read, until the
 * caller calls [Connection.confirmPeer]. From then on that sender is the only peer, and datagrams
 * from any other address are dropped. A stray datagram before the real sender's therefore cannot
 * take the listener over (#1040).
 *
 * [bindHost] picks the local address, or every address when it is null. [receiveBufferBytes] is as
 * in [openUdp].
 *
 * @throws MediaIoException when the port is taken or the socket cannot open.
 * @throws UnsupportedOperationException on a platform with no sockets.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public expect fun listenUdp(port: Int, receiveBufferBytes: Int, bindHost: String? = null): Connection
