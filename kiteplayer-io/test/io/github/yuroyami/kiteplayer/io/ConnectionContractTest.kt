@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A TCP server on the loopback address that a test accepts one client from. */
interface TestTcpListener : AutoCloseable {
    val port: Int

    /** Waits for the next client and hands its side of the connection over. */
    fun accept(): Connection
}

/**
 * The loopback contract of [openTcp], [openUdp] and [listenUdp] (#1007). Each platform with real
 * sockets supplies a TCP server and a free UDP port, which the socket layer itself does not offer.
 */
abstract class ConnectionContractTest {
    abstract fun tcpListener(): TestTcpListener

    /** A UDP port on the loopback address that nothing holds right now. */
    abstract fun freeUdpPort(): Int

    @Test
    fun tcpCarriesBytesBothWays() = blocking {
        tcpListener().use { listener ->
            val server = async { listener.accept() }
            openTcp(LOOPBACK, listener.port, 5.seconds).use { client ->
                server.await().use { peer ->
                    client.write("hello".encodeToByteArray(), 0, 5)
                    assertEquals("hello", peer.readText(5))
                    peer.write("xworldx".encodeToByteArray(), 1, 5)
                    assertEquals("world", client.readText(5))
                }
            }
        }
    }

    @Test
    fun tcpReadWaitsForItsTimeoutThenReadsNothing() = blocking {
        tcpListener().use { listener ->
            val server = async { listener.accept() }
            openTcp(LOOPBACK, listener.port, 5.seconds).use { client ->
                server.await().use {
                    val started = TimeSource.Monotonic.markNow()
                    assertEquals(0, client.read(ByteArray(16), 0, 16, 200.milliseconds))
                    val waited = started.elapsedNow()
                    assertTrue(waited >= 150.milliseconds && waited < 5.seconds, "waited $waited")
                }
            }
        }
    }

    @Test
    fun tcpReadsMinusOneAtTheEndOfTheStream() = blocking {
        tcpListener().use { listener ->
            val server = async { listener.accept() }
            openTcp(LOOPBACK, listener.port, 5.seconds).use { client ->
                server.await().use { peer -> peer.write(byteArrayOf(7), 0, 1) }
                assertEquals("\u0007", client.readText(1))
                assertEquals(-1, client.read(ByteArray(16), 0, 16, 5.seconds))
            }
        }
    }

    @Test
    fun tcpToAPortThatNobodyListensOnFails() = blocking {
        val port = tcpListener().use { it.port }
        assertFailsWith<MediaIoException> { openTcp(LOOPBACK, port, 2.seconds) }
    }

    @Test
    fun cancelEndsABlockedTcpRead() = blocking {
        tcpListener().use { listener ->
            val server = async { listener.accept() }
            openTcp(LOOPBACK, listener.port, 5.seconds).use { client ->
                server.await().use { peer ->
                    assertCancelEndsTheRead(client)
                    // The connection stays open after a cancel.
                    peer.write("after".encodeToByteArray(), 0, 5)
                    assertEquals("after", client.readText(5))
                }
            }
        }
    }

    @Test
    fun udpCallerReadsTheAnswerOfItsListener() = blocking {
        val port = freeUdpPort()
        listenUdp(port, BUFFER, LOOPBACK).use { listener ->
            openUdp(LOOPBACK, port, BUFFER).use { caller ->
                caller.write("ping".encodeToByteArray(), 0, 4)
                assertEquals("ping", listener.readDatagram())
                listener.write("pong".encodeToByteArray(), 0, 4)
                assertEquals("pong", caller.readDatagram())
            }
        }
    }

    @Test
    fun udpListenerKeepsTheSenderItConfirmed() = blocking {
        val port = freeUdpPort()
        listenUdp(port, BUFFER, LOOPBACK).use { listener ->
            openUdp(LOOPBACK, port, BUFFER).use { first ->
                openUdp(LOOPBACK, port, BUFFER).use { second ->
                    first.write("one".encodeToByteArray(), 0, 3)
                    assertEquals("one", listener.readDatagram())
                    listener.confirmPeer()
                    second.write("intruder".encodeToByteArray(), 0, 8)
                    first.write("two".encodeToByteArray(), 0, 3)
                    assertEquals("two", listener.readDatagram())
                    // Loopback may deliver the two senders out of order, so wait for the intruder too.
                    assertEquals(0, listener.read(ByteArray(64), 0, 64, 300.milliseconds))
                    listener.write("back".encodeToByteArray(), 0, 4)
                    assertEquals("back", first.readDatagram())
                    assertEquals(0, second.read(ByteArray(64), 0, 64, 200.milliseconds))
                }
            }
        }
    }

    @Test
    fun aStrayDatagramBeforeTheRealSenderDoesNotTakeTheListenerOver() = blocking {
        // A port scan or a stray packet first, then the real sender, which the listener confirms (#1040).
        val port = freeUdpPort()
        listenUdp(port, BUFFER, LOOPBACK).use { listener ->
            openUdp(LOOPBACK, port, BUFFER).use { stray ->
                openUdp(LOOPBACK, port, BUFFER).use { real ->
                    stray.write("scan".encodeToByteArray(), 0, 4)
                    assertEquals("scan", listener.readDatagram())
                    real.write("hello".encodeToByteArray(), 0, 5)
                    assertEquals("hello", listener.readDatagram())
                    listener.write("welcome".encodeToByteArray(), 0, 7)
                    assertEquals("welcome", real.readDatagram(), "the answer went to the stray sender")
                    listener.confirmPeer()
                    stray.write("again".encodeToByteArray(), 0, 5)
                    real.write("data".encodeToByteArray(), 0, 4)
                    assertEquals("data", listener.readDatagram())
                    assertEquals(0, listener.read(ByteArray(64), 0, 64, 300.milliseconds))
                }
            }
        }
    }

    @Test
    fun aListenerWithNoSenderCannotWrite() = blocking {
        listenUdp(freeUdpPort(), BUFFER, LOOPBACK).use { listener ->
            assertFailsWith<IllegalStateException> { listener.write(byteArrayOf(1), 0, 1) }
        }
    }

    @Test
    fun cancelEndsABlockedUdpRead() = blocking {
        val port = freeUdpPort()
        listenUdp(port, BUFFER, LOOPBACK).use { listener ->
            assertCancelEndsTheRead(listener)
            openUdp(LOOPBACK, port, BUFFER).use { caller ->
                caller.write("after".encodeToByteArray(), 0, 5)
                assertEquals("after", listener.readDatagram())
            }
        }
    }

    @Test
    fun closeEndsABlockedRead() = blocking {
        val listener = listenUdp(freeUdpPort(), BUFFER, LOOPBACK)
        val started = TimeSource.Monotonic.markNow()
        val reading = async { listener.read(ByteArray(64), 0, 64, 30.seconds) }
        delay(200.milliseconds)
        listener.close()
        assertEquals(-1, withTimeout(10.seconds) { reading.await() })
        assertTrue(started.elapsedNow() < 10.seconds)
        assertEquals(-1, listener.read(ByteArray(64), 0, 64, 1.seconds))
    }

    private suspend fun assertCancelEndsTheRead(connection: Connection) = withContext(Dispatchers.Default) {
        val started = TimeSource.Monotonic.markNow()
        val reading = async { connection.read(ByteArray(64), 0, 64, 30.seconds) }
        delay(200.milliseconds)
        connection.cancel()
        assertEquals(0, withTimeout(10.seconds) { reading.await() })
        val waited = started.elapsedNow()
        assertTrue(waited < 10.seconds, "the cancelled read took $waited")
    }

    /** Reads exactly [count] bytes of a TCP stream. */
    private fun Connection.readText(count: Int): String {
        val into = ByteArray(count)
        var got = 0
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (got < count) {
            val left = -deadline.elapsedNow()
            check(left.isPositive()) { "only $got of $count bytes arrived" }
            val n = read(into, got, count - got, left)
            check(n >= 0) { "the stream ended after $got bytes" }
            got += n
        }
        return into.decodeToString()
    }

    /** Reads one datagram. */
    private fun Connection.readDatagram(): String {
        val into = ByteArray(64)
        val n = read(into, 0, into.size, 10.seconds)
        check(n > 0) { "no datagram arrived: read answered $n" }
        return into.decodeToString(0, n)
    }

    private fun blocking(body: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        runTest(timeout = 60.seconds) { withContext(Dispatchers.Default) { body() } }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val BUFFER = 1 shl 16
    }
}
