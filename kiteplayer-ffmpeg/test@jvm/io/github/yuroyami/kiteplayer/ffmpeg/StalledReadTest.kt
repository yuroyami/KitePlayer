package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.BufferPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A sender that goes quiet in the middle of a stream that FFmpeg reads with its own protocol ends
 * the read with [PlaybackError.SourceStalled], the error a MediaIo reader's stall gives, rather
 * than a generic demuxer failure (#863). The player's stall timeout, which the open context
 * carries, sets how long each scheme of the URL fallback waits for a quiet sender.
 */
class StalledReadTest {

    @Test
    fun aTcpSenderThatGoesQuietStallsTheRead() = runBlocking {
        val clip = File(formatMatrixMediaDir() ?: error("testmedia missing; run scripts/testmedia.sh"), "tsoffset1400.ts")
        val bytes = clip.readBytes()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val held = mutableListOf<Socket>()
        thread(isDaemon = true, name = "quiet-sender") {
            val _ = runCatching {
                val socket = server.accept()
                synchronized(held) { held += socket }
                // Enough for the open to probe the streams and read a few packets, then nothing.
                socket.getOutputStream().apply {
                    write(bytes, 0, minOf(bytes.size, 256 * 1024))
                    flush()
                }
            }
        }
        val item = MediaItem(
            "tcp://127.0.0.1:${server.localPort}",
            openOptions = mapOf("rw_timeout" to "1000000"),
        )
        val source = KiteFFmpegSourceFactory().open(item) as KiteFFmpegSource
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            val failure = try {
                while (true) {
                    val packet = source.readPacket() ?: fail("the stream ended instead of stalling")
                    packet.close()
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } catch (stalled: PlaybackException) {
                stalled
            }
            val error = assertIs<PlaybackError.SourceStalled>(failure?.error, "the quiet sender gave ${failure?.error}")
            assertTrue(error.uri.startsWith("tcp://127.0.0.1"), "the error names ${error.uri}")
            assertTrue(error.stalledFor >= 0.9.seconds, "the read waited ${error.stalledFor}")
        } finally {
            source.close()
            server.close()
            synchronized(held) { held.forEach { val _ = runCatching { it.close() } } }
        }
    }

    /** A read on a TCP sender that goes quiet stalls near the stall timeout of the open context. */
    @Test
    fun aQuietTcpSenderStallsTheReadNearAShortStallTimeout() = quietTcpRead(2.seconds)

    /** The same with a long stall timeout, which shows how long FFmpeg waits on a quiet TCP sender. */
    @Test
    fun aQuietTcpSenderStallsTheReadNearALongStallTimeout() = quietTcpRead(20.seconds)

    /** A sender that never sends ends the open near a short stall timeout on every network scheme. */
    @Test
    fun aSilentSenderEndsTheOpenNearAShortStallTimeout() = silentOpensEnd(2.seconds)

    /** A stall timeout past the old fixed 10 seconds is used too. */
    @Test
    fun aSilentSenderEndsTheOpenNearALongStallTimeout() = silentOpensEnd(20.seconds)

    /**
     * The whole player reports a silent open of each scheme as stalled, near a short stall
     * timeout, because the engine passes the open's typed failure through.
     */
    @Test
    fun thePlayerReportsASilentOpenAsStalled() = runBlocking {
        val stall = 2.seconds
        val silent = LiveSchemeTest.SilentServer()
        val quiet = DatagramSocket(0).use { it.localPort } and 0xfffe
        val addresses = listOf(
            "http://127.0.0.1:${silent.port}/live.ts",
            "tcp://127.0.0.1:${silent.port}",
            "udp://127.0.0.1:${quiet + 2}",
            "rtp://127.0.0.1:${quiet + 4}",
            "rtsp://127.0.0.1:${silent.port}/live",
            "rtmp://127.0.0.1:${silent.port}/live/kite",
        )
        try {
            val seen = addresses.map { address ->
                val player = KitePlayer.create(
                    PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()), buffer = BufferPolicy(stallTimeout = stall)),
                )
                try {
                    val failure = withTimeout(stall * 2 + 10.seconds) { runCatching { player.open(MediaItem(address)) }.exceptionOrNull() }
                    address to ((failure as? PlaybackException)?.error ?: failure)
                } finally {
                    player.closeAndAwait()
                }
            }
            println("StalledReadTest: the player reported the silent opens as $seen")
            for ((address, error) in seen) {
                assertIs<PlaybackError.SourceStalled>(error, "the player reported the open of $address as $error; all: $seen")
            }
        } finally {
            silent.close()
        }
    }

    /** With no stall timeout the fallback sets no timeout, so FFmpeg's own default waits for ever. */
    @Test
    fun anEndlessStallTimeoutLeavesTheOpenWaiting() {
        val outcomes = silentOpens(OpenContext(), within = 13.seconds, schemes = setOf("http", "tcp", "udp"))
        for ((address, outcome) in outcomes) {
            assertTrue(outcome == null, "the open of $address ended after $outcome; all: $outcomes")
        }
    }

    /**
     * Opens a TCP stream through the backend with [stall] as the stall timeout, reads it until the
     * sender goes quiet, and checks how long the read waited.
     */
    private fun quietTcpRead(stall: Duration) = runBlocking {
        val clip = File(formatMatrixMediaDir() ?: error("testmedia missing; run scripts/testmedia.sh"), "tsoffset1400.ts")
        val bytes = clip.readBytes()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val held = mutableListOf<Socket>()
        var quietSince: TimeSource.Monotonic.ValueTimeMark? = null
        thread(isDaemon = true, name = "quiet-sender") {
            val _ = runCatching {
                val socket = server.accept()
                synchronized(held) { held += socket }
                socket.getOutputStream().apply {
                    write(bytes, 0, minOf(bytes.size, 256 * 1024))
                    flush()
                }
                quietSince = TimeSource.Monotonic.markNow()
            }
        }
        val session = KiteFFmpegMediaBackend().open(MediaItem("tcp://127.0.0.1:${server.localPort}"), OpenContext(stallTimeout = stall))
        val source = session.source as KiteFFmpegSource
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            val failure = try {
                while (true) {
                    val packet = source.readPacket() ?: fail("the stream ended instead of stalling")
                    packet.close()
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } catch (stalled: PlaybackException) {
                stalled
            }
            val took = checkNotNull(quietSince).elapsedNow()
            val error = assertIs<PlaybackError.SourceStalled>(failure?.error, "the quiet sender gave ${failure?.error}")
            println("StalledReadTest: a quiet TCP sender with a stall timeout of $stall failed the read after $took, stalledFor ${error.stalledFor}")
            assertTrue(error.stalledFor >= stall - 0.1.seconds, "the read waited ${error.stalledFor}")
            assertTrue(took >= stall - 0.5.seconds && took <= stall * 2 + 2.seconds, "the read failed $took after the sender went quiet")
        } finally {
            session.close()
            server.close()
            synchronized(held) { held.forEach { val _ = runCatching { it.close() } } }
        }
    }

    /**
     * Checks that a silent open of each scheme fails near [stall] with
     * [PlaybackError.SourceStalled], which the engine reports as it stands, because it passes a
     * typed failure of an open through.
     * Any other failure the engine reports as `SourceUnavailable`.
     */
    private fun silentOpensEnd(stall: Duration) {
        val outcomes = silentOpens(OpenContext(stallTimeout = stall), within = stall * 2 + 10.seconds)
        println("StalledReadTest: with a stall timeout of $stall the silent opens ended with $outcomes")
        for ((address, outcome) in outcomes) {
            val took = outcome?.took
            assertTrue(
                took != null && took >= stall - 0.5.seconds && took <= stall * 2 + 2.seconds,
                "the open of $address ended after $took; all: $outcomes",
            )
            val stalled = (outcome.failure as? PlaybackException)?.error
            assertIs<PlaybackError.SourceStalled>(stalled, "the open of $address failed with ${outcome.failure}; all: $outcomes")
            assertTrue(stalled.stalledFor >= stall, "the open of $address says it waited ${stalled.stalledFor}")
        }
    }

    /** How long a silent open took to fail, and its failure. */
    private class SilentOpen(val took: Duration, val failure: Throwable) {
        override fun toString(): String {
            val error = (failure as? PlaybackException)?.error ?: (failure as? FFmpegException)?.error ?: failure
            return "$took ${error::class.simpleName}: $error"
        }
    }

    /**
     * Opens one silent address of each scheme in [schemes] side by side with [context], and gives
     * how long each open took to fail and how, or null for one still waiting after [within]. An
     * open that succeeds fails the test.
     */
    private fun silentOpens(
        context: OpenContext,
        within: Duration,
        schemes: Set<String> = setOf("http", "tcp", "udp", "rtp", "rtsp", "rtmp"),
    ): Map<String, SilentOpen?> {
        val silent = LiveSchemeTest.SilentServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val quiet = DatagramSocket(0).use { it.localPort } and 0xfffe
            val addresses = mapOf(
                "http" to "http://127.0.0.1:${silent.port}/live.ts",
                "tcp" to "tcp://127.0.0.1:${silent.port}",
                "udp" to "udp://127.0.0.1:${quiet + 2}",
                "rtp" to "rtp://127.0.0.1:${quiet + 4}",
                "rtsp" to "rtsp://127.0.0.1:${silent.port}/live",
                "rtmp" to "rtmp://127.0.0.1:${silent.port}/live/kite",
            ).filterKeys { it in schemes }.values
            val started = TimeSource.Monotonic.markNow()
            val outcomes = addresses.associateWith { address ->
                scope.async {
                    val opened = runCatching { KiteFFmpegMediaBackend().open(MediaItem(address), context).close() }
                    SilentOpen(started.elapsedNow(), opened.exceptionOrNull() ?: error("the open of $address succeeded"))
                }
            }
            return runBlocking {
                val _ = withTimeoutOrNull(within) { outcomes.values.forEach { outcome -> val _ = runCatching { outcome.await() } } }
                outcomes.mapValues { (_, outcome) -> if (outcome.isCompleted) outcome.await() else null }
            }
        } finally {
            // The cancel interrupts an open still waiting, then the server goes.
            scope.cancel()
            runBlocking { delay(500) }
            silent.close()
        }
    }
}
