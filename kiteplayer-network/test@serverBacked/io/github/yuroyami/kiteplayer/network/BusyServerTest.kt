package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The open of an item at a server that is busy for a moment (#1801). */
@OptIn(ExperimentalAtomicApi::class)
class BusyServerTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val requests = AtomicInt(0)

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    /** Serves /media through [answer], which gets the number of the request from one, and returns its address. */
    private fun serve(answer: suspend ApplicationCall.(Int) -> Unit): String {
        val server = embeddedServer(CIO, port = 0) {
            routing { get("/media") { call.answer(requests.incrementAndFetch()) } }
        }.start(wait = false)
        servers += server
        return "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}/media"
    }

    private suspend fun open(uri: String, retryOpenFor: Duration = 10.seconds): MediaIo? =
        KtorMediaIoResolverProvider().createWith(OpenContext(retryOpenFor = retryOpenFor))!!.resolve(uri)

    @Test
    fun aServerThatIsBusyTwiceThenServesTheFile() = runBlocking {
        for (status in listOf(408, 429, 500, 503)) {
            requests.store(0)
            val uri = serve { n -> if (n <= 2) respond(HttpStatusCode.fromValue(status), "") else respondBytes(ByteArray(64)) }
            assertNotNull(open(uri), "$status").close()
            assertEquals(3, requests.load(), "requests after $status")
        }
    }

    /** A server that does not know the request will not learn it. */
    @Test
    fun aServerThatDoesNotImplementTheRequestIsAskedOnce() = runBlocking {
        for (status in listOf(501, 505)) {
            requests.store(0)
            val uri = serve { respond(HttpStatusCode.fromValue(status), "") }
            assertFailsWith<KtorMediaIoException>("$status") { open(uri) }
            assertEquals(1, requests.load(), "requests after $status")
        }
    }

    @Test
    fun theResolverOfTheAppFollowsItsPolicy() = runBlocking {
        val uri = serve { n -> if (n <= 2) respond(HttpStatusCode.ServiceUnavailable, "") else respondBytes(ByteArray(64)) }
        KtorMediaIoResolver(policy = HttpReaderPolicy(maxReconnects = 2, initialBackoff = 20.milliseconds)).use { resolver ->
            assertNotNull(resolver.resolve(uri)).close()
            assertEquals(3, requests.load())
        }
        requests.store(0)
        KtorMediaIoResolver(policy = HttpReaderPolicy(maxReconnects = 1, initialBackoff = 20.milliseconds)).use { resolver ->
            assertFailsWith<KtorMediaIoException> { resolver.resolve(uri) }
            assertEquals(2, requests.load())
        }
    }

    @Test
    fun theWaitIsAsLongAsTheServerAsks() = runBlocking {
        val uri = serve { n ->
            if (n == 1) {
                response.header(HttpHeaders.RetryAfter, "2")
                respond(HttpStatusCode.ServiceUnavailable, "")
            } else {
                respondBytes(ByteArray(64))
            }
        }
        val started = TimeSource.Monotonic.markNow()
        assertNotNull(open(uri)).close()
        assertTrue(started.elapsedNow() >= 2.seconds, "opened after ${started.elapsedNow()}")
        assertEquals(2, requests.load())
    }

    @Test
    fun theLastAnswerIsTheFailureWhenTheTimeIsOver() = runBlocking {
        val uri = serve { respond(HttpStatusCode.ServiceUnavailable, "") }
        val started = TimeSource.Monotonic.markNow()
        val failure = assertFailsWith<KtorMediaIoException> { open(uri, retryOpenFor = 2.seconds) }
        assertTrue("503" in failure.message!!, failure.message)
        assertTrue(started.elapsedNow() < 4.seconds, "failed after ${started.elapsedNow()}")
        assertTrue(requests.load() >= 2, "${requests.load()} requests")
        requests.store(0)
        assertFailsWith<KtorMediaIoException> { open(uri, retryOpenFor = Duration.ZERO) }
        assertEquals(1, requests.load(), "requests with no time to try again")
    }

    @Test
    fun aFinalAnswerFailsAtOnce() = runBlocking {
        for (status in listOf(400, 401, 403, 404, 410)) {
            requests.store(0)
            val uri = serve { respond(HttpStatusCode.fromValue(status), "") }
            assertFailsWith<KtorMediaIoException>("$status") { open(uri) }
            assertEquals(1, requests.load(), "requests after $status")
        }
    }

    @Test
    fun aClosedPortAndAnUnknownHostFailAtOnce() = runBlocking {
        val uri = serve { respond(HttpStatusCode.OK, "") }
        servers.single().stop(0, 0)
        for (address in listOf(uri, "http://no-such-host.invalid/media")) {
            val started = TimeSource.Monotonic.markNow()
            assertFailsWith<Exception>(address) { open(address, retryOpenFor = 30.seconds) }
            assertTrue(started.elapsedNow() < 8.seconds, "$address failed after ${started.elapsedNow()}")
        }
    }

    @Test
    fun aCancelEndsTheWait() = runBlocking {
        val uri = serve {
            response.header(HttpHeaders.RetryAfter, "20")
            respond(HttpStatusCode.ServiceUnavailable, "")
        }
        val opening = async(Dispatchers.Default) { open(uri, retryOpenFor = 60.seconds) }
        while (requests.load() == 0) delay(10.milliseconds)
        delay(200.milliseconds)
        assertTrue(opening.isActive, "the open did not wait")
        val started = TimeSource.Monotonic.markNow()
        opening.cancelAndJoin()
        assertTrue(started.elapsedNow() < 2.seconds, "ended after ${started.elapsedNow()}")
        assertEquals(1, requests.load())
    }
}
