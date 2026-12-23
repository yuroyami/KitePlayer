@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The socket contract over `java.nio` (#1007). */
class JvmConnectionTest : ConnectionContractTest() {
    override fun tcpListener(): TestTcpListener {
        val server = ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        return object : TestTcpListener {
            override val port: Int = server.socket().localPort

            override fun accept(): Connection {
                val client = server.accept()
                client.configureBlocking(false)
                return JvmConnection(client, peer = null, fixedPeer = true)
            }

            override fun close() = server.close()
        }
    }

    override fun freeUdpPort(): Int =
        DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)).use { it.localPort }

    /** One address that never answers does not use up the time of the next one (#1475). */
    @Test
    fun anAddressThatStaysSilentDoesNotHoldBackTheNextOne() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocketChannel.open().bind(InetSocketAddress(loopback, 0)).use { alive ->
            // A server that takes nobody in: once its short queue is full, a connect hears nothing.
            ServerSocketChannel.open().bind(InetSocketAddress(loopback, 0), 1).use { full ->
                val queued = List(4) {
                    SocketChannel.open().apply {
                        configureBlocking(false)
                        connect(full.localAddress)
                    }
                }
                try {
                    val targets = listOf(full.localAddress as InetSocketAddress, alive.localAddress as InetSocketAddress)
                    val started = TimeSource.Monotonic.markNow()
                    connectFirst(targets, "test", 5.seconds) { true }.close()
                    assertTrue(started.elapsedNow() < 2.seconds, "the connect took ${started.elapsedNow()}")
                    var asked = 0
                    assertFailsWith<MediaIoException> { connectFirst(targets.take(1), "test", 30.seconds) { asked++ < 2 } }
                    assertTrue(started.elapsedNow() < 6.seconds, "a connect nobody wants took ${started.elapsedNow()}")
                } finally {
                    queued.forEach { it.close() }
                }
            }
        }
    }

    /** Datagrams from others do not keep a read past its time limit (#1485). */
    @Test
    fun datagramsFromOthersDoNotStretchARead() {
        val port = freeUdpPort()
        listenUdp(port, 1 shl 16).use { listener ->
            openUdp("127.0.0.1", port, 1 shl 16).use { peer ->
                peer.write(byteArrayOf(1), 0, 1)
                val into = ByteArray(16)
                assertEquals(1, listener.read(into, 0, 16, 5.seconds))
                listener.confirmPeer()
                val flooding = AtomicBoolean(true)
                val others = List(2) {
                    thread(isDaemon = true) {
                        openUdp("127.0.0.1", port, 1 shl 16).use { other -> while (flooding.get()) other.write(byteArrayOf(9), 0, 1) }
                    }
                }
                try {
                    Thread.sleep(100)
                    val started = TimeSource.Monotonic.markNow()
                    assertEquals(0, listener.read(into, 0, 16, 200.milliseconds))
                    assertTrue(started.elapsedNow() < 2.seconds, "the read took ${started.elapsedNow()}")
                } finally {
                    flooding.set(false)
                    others.forEach { it.join() }
                }
            }
        }
    }
}
