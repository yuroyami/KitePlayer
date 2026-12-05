@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel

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
}
