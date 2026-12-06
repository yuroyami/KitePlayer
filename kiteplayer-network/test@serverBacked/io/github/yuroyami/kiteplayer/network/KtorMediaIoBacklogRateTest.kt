package io.github.yuroyami.kiteplayer.network

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The network rate of a response whose reader stalls (#861). The server sends a steady 2 Mbit/s.
 * The reader reads nothing until the read-ahead is full and the copy has waited for it for 2 s,
 * while the bytes the server goes on sending pile up below the client. Then the reader drains
 * everything, so the backlog arrives at once, and the steady rate follows.
 */
class KtorMediaIoBacklogRateTest {

    private val servers = mutableListOf<EmbeddedServer<*, *>>()

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    /**
     * After the backlog, measuring resumes and reads the link, and the burst never reads as a
     * faster link: the estimate stays at or below 1.1 times 2 Mbit/s throughout, and reads 2 Mbit/s
     * within 20 % from 5 s after the stall on.
     */
    @Test
    fun measuringResumesAfterABacklogAndTheBurstNeverReadsAsAFasterLink(): Unit = runBlocking {
        val run = stallAndDrain()
        val high = run.samples.maxOf { it.rate ?: 0L }
        assertTrue(high <= LINK_BITS * 11 / 10, "the estimate reached $high: ${run.trace()}")
        assertTrue(run.frozenWhileStalled, "the copy never waited for the reader: ${run.trace()}")
        val after = run.samples.filter { it.at >= run.drainedAt + 5.seconds }
        assertTrue(after.isNotEmpty(), "no sample 5 s after the stall: ${run.trace()}")
        assertTrue(
            after.all { val rate = it.rate; rate != null && rate in LINK_BITS * 8 / 10..LINK_BITS * 12 / 10 },
            "the estimate was not 2 Mbit/s within 20 % from 5 s after the stall: ${run.trace()}",
        )
        val resumed = run.samples.last().bytes - run.bytesAtDrain
        assertTrue(resumed >= 500_000, "measuring did not resume after the stall: $resumed bytes measured: ${run.trace()}")
    }

    private class Sample(val at: Duration, val rate: Long?, val bytes: Long)

    private class Run(val samples: List<Sample>, val drainedAt: Duration, val bytesAtDrain: Long, val frozenWhileStalled: Boolean) {
        fun trace(): String = samples.filterIndexed { index, _ -> index % 10 == 0 }
            .joinToString { "${it.at.inWholeMilliseconds} ms ${it.rate} b/s ${it.bytes} B" } + "; drained at $drainedAt"
    }

    /** Plays the fixture once and samples the estimate every 50 ms. */
    private suspend fun stallAndDrain(): Run {
        val port = serve()
        val meter = DownloadMeter()
        val samples = ArrayList<Sample>()
        val start = TimeSource.Monotonic.markNow()
        var drainedAt = Duration.INFINITE
        var bytesAtDrain = 0L
        var frozen = false
        KtorMediaIo.open("http://127.0.0.1:$port/steady", null, emptyMap(), HttpReaderPolicy(), redirects = null, meter = meter).use { io ->
            withContext(Dispatchers.Default) {
                val sampler = launch {
                    while (true) {
                        samples += Sample(start.elapsedNow(), meter.bitsPerSecond(), meter.measuredBytes())
                        delay(50)
                    }
                }
                // About 4.2 s fill the read-ahead of a mebibyte at 2 Mbit/s; then the copy waits for 2 s.
                delay(STALL - 1.seconds)
                val before = meter.measuredBytes()
                delay(1.seconds)
                frozen = meter.measuredBytes() == before
                drainedAt = start.elapsedNow()
                bytesAtDrain = meter.measuredBytes()
                val sink = ByteArray(65_536)
                while (io.read(sink, 0, sink.size) >= 0) Unit
                sampler.cancelAndJoin()
            }
        }
        // Only the sampler adds, and it has ended.
        return Run(samples.toList(), drainedAt, bytesAtDrain, frozen)
    }

    /** `/steady` sends [TOTAL_SECONDS] of 2 Mbit/s: 25,000 bytes every 100 ms, on a fixed schedule. */
    private fun serve(): Int {
        val server = embeddedServer(CIO, port = 0) {
            routing {
                get("/steady") {
                    call.respondBytesWriter(contentLength = TICK_BYTES.toLong() * TICKS) {
                        val begun = TimeSource.Monotonic.markNow()
                        for (tick in 0 until TICKS) {
                            val due = TICK * tick
                            val wait = due - begun.elapsedNow()
                            if (wait.isPositive()) delay(wait)
                            writeFully(ByteArray(TICK_BYTES))
                            flush()
                        }
                    }
                }
            }
        }.start(wait = false)
        servers += server
        return runBlocking { server.engine.resolvedConnectors().first().port }
    }

    private companion object {
        const val LINK_BITS = 2_000_000L
        const val TICK_BYTES = 25_000
        val TICK = 100.milliseconds
        const val TOTAL_SECONDS = 15
        const val TICKS = TOTAL_SECONDS * 10

        /** How long the reader reads nothing: the read-ahead fills, then the copy waits 2 s. */
        val STALL = 6.5.seconds
    }
}
