@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.internal.SocksRefusal
import io.github.yuroyami.kiteplayer.internal.SocksTarget
import io.github.yuroyami.kiteplayer.internal.socksConnect
import okhttp3.Dns
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.SocketFactory

/** Sockets that reach every server through the SOCKS5 proxy [proxy] (#1577). */
internal class SocksSocketFactory(private val proxy: NetworkProxy) : SocketFactory() {
    override fun createSocket(): Socket = SocksSocket(proxy)

    override fun createSocket(host: String, port: Int): Socket = connected(InetSocketAddress(NamesForTheProxy.named(host), port))
    override fun createSocket(host: InetAddress, port: Int): Socket = connected(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = createSocket(address, port)

    private fun connected(address: InetSocketAddress): Socket = SocksSocket(proxy).apply { connect(address) }
}

/**
 * Looks nothing up. Each name gets an address that no server has, and [SocksSocket] sends the name that
 * the address keeps. Two names get two addresses, because OkHttp shares a connection between servers of one address.
 */
internal object NamesForTheProxy : Dns {
    override fun lookup(hostname: String): List<InetAddress> = listOf(named(hostname))

    fun named(hostname: String): InetAddress {
        val hash = hostname.lowercase().hashCode()
        // 240.0.0.0/4, which nobody was given.
        return InetAddress.getByAddress(hostname, byteArrayOf((0xF0 or (hash ushr 24 and 0x0F)).toByte(), (hash ushr 16).toByte(), (hash ushr 8).toByte(), hash.toByte()))
    }

    fun isOurs(address: InetAddress): Boolean = address.address.let { it.size == 4 && it[0].toInt() and 0xF0 == 0xF0 }
}

private class SocksSocket(private val proxy: NetworkProxy) : Socket() {
    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val server = endpoint as InetSocketAddress
        val until = System.nanoTime() + timeout * 1_000_000L
        val address = server.address
        val target = try {
            if (address != null && !NamesForTheProxy.isOurs(address)) SocksTarget.address(address.address) else SocksTarget.name(server.hostString)
        } catch (failure: SocksRefusal) {
            throw UnknownHostException(failure.message)
        }
        val at = InetSocketAddress(InetAddress.getByName(proxy.host), proxy.port)
        super.connect(at, timeout)
        val before = soTimeout
        try {
            val input = getInputStream()
            val output = getOutputStream()
            socksConnect(proxy, target, server.port, read = { count ->
                val bytes = ByteArray(count)
                var got = 0
                while (got < count) {
                    if (timeout > 0) {
                        val left = (until - System.nanoTime()) / 1_000_000
                        if (left <= 0) throw SocketTimeoutException("the SOCKS proxy did not answer in time")
                        soTimeout = left.toInt().coerceAtLeast(1)
                    }
                    val now = input.read(bytes, got, count - got)
                    if (now < 0) throw EOFException("the SOCKS proxy hung up")
                    got += now
                }
                bytes
            }, write = { output.write(it); output.flush() })
            soTimeout = before
        } catch (failure: SocksRefusal) {
            close()
            throw if (failure.serverUnreachable) ConnectException(failure.message) else IOException(failure.message)
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }
}
