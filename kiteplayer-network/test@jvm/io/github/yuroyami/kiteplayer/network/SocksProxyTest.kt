@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Every request of the automatic transport goes through a SOCKS5 proxy, which looks up the names with `socks5h` (#1577). */
class SocksProxyTest {
    private val body = ByteArray(40_000) { (it * 13).toByte() }

    private fun serve(server: HttpServer): HttpServer {
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/clip.bin") { call ->
            call.sendResponseHeaders(200, body.size.toLong())
            call.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }

    private suspend fun read(uri: String, proxy: NetworkProxy): ByteArray = withTimeout(20_000) {
        val io = checkNotNull(checkNotNull(KtorMediaIoResolverProvider().createWith(OpenContext(proxy = proxy))).resolve(uri))
        io.use {
            val all = ByteArray(body.size)
            var at = 0
            while (at < all.size) at += io.read(all, at, all.size - at).also { check(it > 0) { "short body" } }
            all
        }
    }

    @Test
    fun theProxyLooksUpTheNamesOnlyWhenItIsAskedTo(): Unit = runBlocking {
        val server = serve(HttpServer.create())
        try {
            // No resolver knows origin.kite.test, so an answer proves that the name went to the proxy.
            TestSocks(mapOf("origin.kite.test:80" to server.address.port)).use { proxy ->
                assertContentEquals(body, read("http://origin.kite.test/clip.bin", NetworkProxy("socks5h://127.0.0.1:${proxy.port}")))
                assertEquals(setOf("name origin.kite.test:80"), proxy.asked.toSet())
                proxy.asked.clear()
                val _ = assertFails { read("http://origin.kite.test/clip.bin", NetworkProxy("socks5://127.0.0.1:${proxy.port}")) }
                assertEquals(emptyList(), proxy.asked.toList(), "the name was looked up here and not found, so nothing was asked")
            }
            TestSocks(mapOf("127.0.0.1:8080" to server.address.port)).use { proxy ->
                assertContentEquals(body, read("http://127.0.0.1:8080/clip.bin", NetworkProxy("socks5h://localhost:${proxy.port}")))
                assertContentEquals(body, read("http://localhost:8080/clip.bin", NetworkProxy("socks5://localhost:${proxy.port}")))
                // A device with IPv6 has a second address for localhost, and the client may try both.
                val asked = proxy.asked.toSet()
                assertTrue("address 127.0.0.1:8080" in asked && asked.all { it.startsWith("address ") }, "$asked")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun theLoginGoesToTheProxyAndAWrongOneFails(): Unit = runBlocking {
        val server = serve(HttpServer.create())
        try {
            TestSocks(mapOf("origin.kite.test:80" to server.address.port), login = "ana:s3cret").use { proxy ->
                val at = "socks5h://127.0.0.1:${proxy.port}"
                assertContentEquals(body, read("http://origin.kite.test/clip.bin", NetworkProxy(at, "ana", "s3cret")))
                assertEquals(setOf("name origin.kite.test:80"), proxy.asked.toSet())
                proxy.asked.clear()
                val failure = assertFails { read("http://origin.kite.test/clip.bin", NetworkProxy(at, "ana", "wrong")) }
                val said = generateSequence(failure) { it.cause }.joinToString { it.message.orEmpty() }
                assertTrue("refused the login" in said, said)
                assertTrue("wrong" !in said, said)
                assertEquals(setOf("refused ana:wrong"), proxy.asked.toSet())
                val _ = assertFails { read("http://origin.kite.test/clip.bin", NetworkProxy(at)) }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun aSecureRequestIsEncryptedThroughTheProxy(): Unit = runBlocking {
        val tls = tlsContext()
        val server = serve(HttpsServer.create().apply { httpsConfigurator = HttpsConfigurator(tls.context) })
        proxyClientTuning = { sslSocketFactory(tls.socketFactory, tls.trust) }
        try {
            TestSocks(mapOf("origin.kite.test:443" to server.address.port)).use { proxy ->
                assertContentEquals(body, read("https://origin.kite.test/clip.bin", NetworkProxy("socks5h://127.0.0.1:${proxy.port}")))
                assertEquals(setOf("name origin.kite.test:443"), proxy.asked.toSet())
            }
        } finally {
            proxyClientTuning = null
            server.stop(0)
        }
    }
}
