package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The automatic HTTP reader takes the player's stall timeout from the open context (#863). Its
 * waits are no longer than the stall timeout, and a read keeps reconnecting past it, so the
 * player's own stall watch ends the session first, as stalled.
 */
class AutomaticReaderStallTimeoutTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    @Test
    fun aReadOnAQuietServerFailsJustPastAShortStallTimeout() = quietRead(2.seconds)

    @Test
    fun aReadOnAQuietServerFailsJustPastALongStallTimeout() = quietRead(20.seconds)

    /** A camera, or a server without ranges, cannot go on from the middle, so its one response is waited for past the stall timeout. */
    @Test
    fun aReadThatNoRequestCanGoOnFromFailsPastTheStallTimeoutToo() = quietRead(2.seconds, ranges = false)

    /**
     * Reads what a server sends before it goes quiet, then measures how long the next read takes
     * to fail. The reader's waits are each at most 10 seconds and at most [stall], and it gives up
     * only after one more wait past [stall], plus a reconnect's pause of up to 4 seconds.
     */
    private fun quietRead(stall: Duration, ranges: Boolean = true) = runBlocking {
        val port = serveThenGoQuiet(size = 200_000, sent = 32_000, ranges)
        val provider = KtorMediaIoResolverProvider()
        // The player takes the plain resolver when this answers null, as the registry does.
        val resolver = provider.createWith(OpenContext(stallTimeout = stall)) ?: provider.create()
        val io = assertNotNull(resolver.resolve("http://127.0.0.1:$port/media", emptyMap()))
        try {
            val buffer = ByteArray(8_192)
            var read = 0
            while (read < 32_000) {
                val count = io.read(buffer, 0, buffer.size)
                check(count > 0) { "the stream ended at $read" }
                read += count
            }
            val quiet = TimeSource.Monotonic.markNow()
            val wait = minOf(10.seconds, stall)
            val latest = stall + wait + 4.seconds + 1.seconds
            val failed = withTimeoutOrNull(latest + 5.seconds) {
                runCatching { io.read(buffer, 0, buffer.size) }.exceptionOrNull()
            }
            val took = quiet.elapsedNow()
            println("AutomaticReaderStallTimeoutTest: with a stall timeout of $stall the read failed after $took with $failed")
            assertTrue(failed != null, "the read did not fail within $took")
            assertTrue(took >= stall, "the read failed after $took, before the stall timeout of $stall")
            // The player's stall watch ends the session at the stall timeout, so the reader must not fail at that moment.
            assertTrue(took >= stall + wait / 2, "the read failed after $took, together with the stall timeout of $stall")
            assertTrue(took <= latest, "the read failed after $took, later than $latest")
        } finally {
            io.close()
        }
    }

    /**
     * Serves /media. The first request gets the first [sent] bytes of [size], and every later
     * request gets its headers only. Then each response sends nothing more. Without [ranges] each answer is the whole file.
     */
    private fun serveThenGoQuiet(size: Int, sent: Int, ranges: Boolean): Int {
        val bytes = ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        var first = true
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/media") {
                    val start = if (!ranges) 0 else call.request.headers[HttpHeaders.Range]?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
                    val count = if (first) sent else 0
                    first = false
                    if (ranges) {
                        call.response.header(HttpHeaders.AcceptRanges, "bytes")
                        call.response.header(HttpHeaders.ContentRange, "bytes $start-${size - 1}/$size")
                    }
                    call.respond(object : OutgoingContent.WriteChannelContent() {
                        override val status: HttpStatusCode = if (ranges) HttpStatusCode.PartialContent else HttpStatusCode.OK
                        override val contentLength: Long = (size - start).toLong()

                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeFully(bytes.copyOfRange(start, start + count))
                            channel.flush()
                            awaitCancellation()
                        }
                    })
                }
            }
        }.start(wait = false)
        servers += server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }
}
