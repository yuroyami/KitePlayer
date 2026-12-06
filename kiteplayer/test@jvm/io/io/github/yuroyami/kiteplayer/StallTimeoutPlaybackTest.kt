package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The whole player on the automatic HTTP reader, with a server that goes away in the middle of
 * the item (#863). The session ends as stalled near the player's stall timeout, because the
 * reader keeps reconnecting until the player's own stall watch ends it.
 */
class StallTimeoutPlaybackTest {

    @Test
    fun aServerThatGoesAwayStallsThePlaybackNearAShortStallTimeout() = serverGoesAway(2.seconds)

    @Test
    fun aServerThatGoesAwayStallsThePlaybackNearALongStallTimeout() = serverGoesAway(20.seconds)

    private fun serverGoesAway(stall: Duration) = runBlocking {
        val file = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, MEDIA) },
                File("testmedia/$MEDIA"),
                File("../testmedia/$MEDIA"),
            ).filterNotNull().firstOrNull { it.isFile },
            "no $MEDIA to play; run scripts/testmedia.sh",
        )
        LeavingServer(file).use { server ->
            val output = CapturingOutput()
            val player = KitePlayer.create(
                PlayerConfig(
                    backends = Backends(KiteFFmpegMediaBackend(), output),
                    hardwareDecode = HwdecPolicy.Off,
                    buffer = BufferPolicy(totalDuration = 1.seconds, stallTimeout = stall),
                    progressInterval = 20.milliseconds,
                ),
            )
            try {
                withTimeout(15.seconds) { player.open(MediaItem("${server.root}/$MEDIA")) }
                player.play()
                withTimeout(15.seconds) { while (player.position() < 2.seconds) delay(10) }
                server.up = false
                val gone = TimeSource.Monotonic.markNow()
                val took = withTimeoutOrNull(stall + 30.seconds) {
                    while (player.state.value.status.isActive) delay(20)
                    gone.elapsedNow()
                }
                val state = player.state.value
                println("StallTimeoutPlaybackTest: stall timeout $stall, the server went away and the player was ${state.status} after $took, error ${state.error}")
                assertEquals(PlaybackStatus.Failed, state.status, "error ${state.error}")
                assertTrue(state.error is PlaybackError.SourceStalled, "the session ended with ${state.error}")
                assertTrue(took != null && took >= stall - 0.5.seconds && took <= stall + 5.seconds, "the session ended after $took")
            } finally {
                try {
                    withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
                } finally {
                    output.close()
                }
            }
        }
    }

    /**
     * Serves [file] with ranges, paced a little faster than it plays. Once [up] is false it cuts
     * every response and closes every new connection before answering.
     */
    private class LeavingServer(file: File) : AutoCloseable {
        @Volatile
        var up = true
        private val body = file.readBytes()
        private val executor = Executors.newCachedThreadPool { task -> Thread(task, "stall-fixture-http").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    if (!up) return@createContext
                    val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")
                    val first = range?.substringBefore('-')?.toIntOrNull() ?: 0
                    if (first !in body.indices) {
                        exchange.responseHeaders.add("Content-Range", "bytes */${body.size}")
                        exchange.sendResponseHeaders(416, -1)
                        return@createContext
                    }
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-${body.lastIndex}/${body.size}")
                    exchange.sendResponseHeaders(if (range == null) 200 else 206, (body.size - first).toLong())
                    val out = exchange.responseBody
                    var at = first
                    while (at < body.size) {
                        if (!up) return@createContext
                        val count = minOf(CHUNK, body.size - at)
                        out.write(body, at, count)
                        out.flush()
                        at += count
                        Thread.sleep(CHUNK_PACE_MS)
                    }
                    out.close()
                }
            }
            this.executor = this@LeavingServer.executor
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}"

        override fun close() {
            up = false
            server.stop(0)
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "the HTTP fixture executor did not stop" }
        }
    }

    private companion object {
        const val MEDIA = "baseline.mkv"

        // 64 KiB every 28 ms is about 2.3 MB a second, a little faster than the clip's 2 MB.
        const val CHUNK = 64 * 1024
        const val CHUNK_PACE_MS = 28L
    }
}
