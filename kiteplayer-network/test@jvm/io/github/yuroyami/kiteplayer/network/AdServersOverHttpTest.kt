package io.github.yuroyami.kiteplayer.network

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.NetworkProxy
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What goes to an ad server, to which one, and what a server that hangs holds up (#1593). */
class AdServersOverHttpTest {
    private val threads: ExecutorService = Executors.newCachedThreadPool()
    private val opened = ArrayList<HttpServer>()
    private val never = CountDownLatch(1)

    private fun server(handle: (HttpExchange) -> Unit): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = threads
        server.createContext("/") { exchange ->
            runCatching { handle(exchange) }
            exchange.close()
        }
        server.start()
        opened += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private fun HttpExchange.answer(text: String) {
        val bytes = text.encodeToByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.write(bytes)
    }

    @AfterTest
    fun stop() {
        never.countDown()
        for (each in opened) each.stop(0)
        threads.shutdownNow()
    }

    @Test
    fun theHeadersOfTheAppStayOnItsServer() = runBlocking {
        val keys = CopyOnWriteArrayList<String?>()
        val other = server { keys += it.requestHeaders.getFirst("X-Api-Key"); it.answer("<VAST version=\"4.0\"/>") }
        val first = server {
            keys += it.requestHeaders.getFirst("X-Api-Key")
            it.responseHeaders.add("Location", "$other/ads")
            it.sendResponseHeaders(302, -1)
        }
        assertEquals(303, KiteAds.load("$first/ads", AdOptions(headers = mapOf("X-Api-Key" to "secret"))).failures.single().code)
        assertEquals(listOf<String?>("secret", null), keys.toList())
    }

    @Test
    fun aServerThatHangsHoldsNeitherTheFilmNorTheOtherCalls() = runBlocking {
        val told = CountDownLatch(2)
        val dead = server { never.await() }
        val good = server { told.countDown() }
        val from = TimeSource.Monotonic.markNow()
        val answer = "<VAST version=\"4.0\"><Error>$dead/1</Error><Error>$dead/2</Error><Error>$good/1</Error><Error>$good/2</Error></VAST>"
        val ads = KiteAds.read(answer, AdOptions(timeout = 20.seconds))
        assertEquals(303, ads.failures.single().code)
        assertTrue(told.await(10, TimeUnit.SECONDS), "the calls to the server that answers are made")
        assertTrue(from.elapsedNow() < 15.seconds, "${from.elapsedNow()}")
    }

    @Test
    fun theProxyCarriesTheRequests() = runBlocking {
        val asked = CopyOnWriteArrayList<String>()
        val proxy = server { asked += it.requestURI.toString(); it.answer("<VAST version=\"4.0\"/>") }
        assertEquals(303, KiteAds.load("http://ads.invalid/tag", AdOptions(proxy = NetworkProxy(proxy))).failures.single().code)
        assertEquals(listOf("http://ads.invalid/tag"), asked.toList())
    }
}
