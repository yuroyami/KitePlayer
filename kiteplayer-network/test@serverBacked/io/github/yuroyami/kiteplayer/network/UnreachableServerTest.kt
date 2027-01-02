package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.NetworkStatus
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What each answer and each lost connection says of why the film cannot be read (#1802). */
class UnreachableServerTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val quick = HttpReaderPolicy(connectTimeout = 1.seconds, readTimeout = 1.seconds, maxReconnects = 1, initialBackoff = 10.milliseconds, retryOpenFor = Duration.ZERO)

    @AfterTest
    fun cleanup() {
        networkOfDevice = ::platformNetworkStatus
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    private fun serve(answer: suspend ApplicationCall.() -> Unit): String {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { get("/film.mkv") { call.answer() } } }.start(wait = false)
        servers += server
        return "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}/film.mkv"
    }

    private suspend fun failureOf(uri: String): KtorMediaIoException =
        KtorMediaIoResolver(policy = quick).use { resolver -> assertFailsWith<KtorMediaIoException>(uri) { resolver.resolve(uri)?.close() } }

    @Test
    fun anAnswerGivesItsReasonAndItsStatus() = runBlocking {
        val reasons = mapOf(
            401 to SourceFailureReason.NotAllowed, 403 to SourceFailureReason.NotAllowed, 451 to SourceFailureReason.NotAllowed,
            404 to SourceFailureReason.NotFound, 410 to SourceFailureReason.NotFound,
            429 to SourceFailureReason.ServerBusy, 500 to SourceFailureReason.ServerBusy, 503 to SourceFailureReason.ServerBusy,
            400 to SourceFailureReason.Other,
        )
        for ((status, reason) in reasons) {
            val failure = failureOf(serve { respond(HttpStatusCode(status, "words of the server"), "secret text") })
            assertEquals(reason, failure.reason, "$status")
            assertEquals(status, failure.httpStatus)
            assertEquals(null, failure.retryAfterMillis)
            assertTrue("words of the server" !in failure.message!! && "secret" !in failure.message!!, failure.message)
        }
    }

    @Test
    fun theTimeToWaitIsKept() = runBlocking {
        val failure = failureOf(
            serve {
                response.header(HttpHeaders.RetryAfter, "120")
                respond(HttpStatusCode.TooManyRequests, "")
            },
        )
        assertEquals(120_000, failure.retryAfterMillis)
        assertEquals(429, failure.httpStatus)
        assertEquals(SourceFailureReason.ServerBusy, failure.reason)
    }

    @Test
    fun aConnectionThatFailsGivesItsReasonInWordsOfThePlayer() = runBlocking {
        val closed = serve { respond(HttpStatusCode.OK, "") }
        servers.single().stop(0, 0)
        val silent = serve { delay(20.seconds) }
        val circle = serve { respondRedirect("/film.mkv") }
        for ((uri, reason, words) in listOf(
            Triple(closed, SourceFailureReason.NoAnswer, "it did not answer"),
            Triple("http://no-such-host.invalid/film.mkv", SourceFailureReason.UnknownHost, "no server has that name"),
            Triple(silent, SourceFailureReason.NoAnswer, "no answer"),
            Triple(circle, SourceFailureReason.Other, "redirected too many times"),
        )) {
            val failure = failureOf(uri)
            assertEquals(reason, failure.reason, "$uri: ${failure.message}")
            assertTrue(words in failure.message!!, failure.message)
            assertTrue("127.0.0.1" !in failure.message!! && "invalid" !in failure.message!!, failure.message)
            assertEquals(null, failure.httpStatus)
        }
    }

    @Test
    fun aDeviceWithoutANetworkSaysSo() = runBlocking {
        networkOfDevice = {
            NetworkStatus { told ->
                told(false)
                AutoCloseable { }
            }
        }
        assertEquals(SourceFailureReason.NoNetwork, failureOf("http://no-such-host.invalid/film.mkv").reason)
        // A server on the device itself needs no network, and an answer shows that there is one.
        assertEquals(SourceFailureReason.NotFound, failureOf(serve { respond(HttpStatusCode.NotFound, "") }).reason)
        val closed = serve { }
        servers.last().stop(0, 0)
        assertEquals(SourceFailureReason.NoAnswer, failureOf(closed).reason)
    }

    @Test
    fun aConnectionThatBreaksInTheFilmGivesItsReason() = runBlocking {
        // The rest never comes, so the end of the server falls into the body however fast the machine is.
        val uri = serve {
            respondBytesWriter(contentLength = 4_000_000) {
                writeFully(ByteArray(256 * 1024))
                flush()
                awaitCancellation()
            }
        }
        KtorMediaIoResolver(policy = quick).use { resolver ->
            val io = checkNotNull(resolver.resolve(uri))
            val buffer = ByteArray(64 * 1024)
            assertTrue(io.read(buffer, 0, buffer.size) > 0)
            servers.single().stop(0, 0)
            val failure = assertFailsWith<KtorMediaIoException> { while (io.read(buffer, 0, buffer.size) >= 0) Unit }
            assertEquals(SourceFailureReason.NoAnswer, failure.reason, "${failure.message}, from ${failure.cause}, from ${failure.cause?.cause}")
            io.close()
        }
    }
}
