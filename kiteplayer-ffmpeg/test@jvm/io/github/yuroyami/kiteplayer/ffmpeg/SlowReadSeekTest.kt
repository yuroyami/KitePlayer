package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A seek while the demux lane waits in a slow network read cuts that read short and lands (#713).
 * Before, the lane did not park within 2 s and the seek was refused.
 */
class SlowReadSeekTest {

    @Test
    fun aSeekDuringASlowReadLands() = runBlocking {
        val clip = File(formatMatrixMediaDir() ?: error("testmedia missing; run scripts/testmedia.sh"), "sync1080p30.mp4")
        val server = TrickleServer(clip.readBytes(), fastUpTo = 3L * 1024 * 1024)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem("http://127.0.0.1:${server.port}/clip.mp4")) }
            player.play()
            // Each video packet is about 60 KB, so at 1 KB a second the reads wait in one for a minute.
            withTimeout(20.seconds) { while (server.trickling.get() == 0) delay(50.milliseconds) }
            // Long enough for playback to use up what was read before the slow part.
            delay(3.seconds)
            val before = player.progress.value
            println("SlowReadSeekTest: before the seek at ${before.position}, ${before.bufferedAhead} read ahead, ${server.trickling.get()} slow")

            val started = TimeSource.Monotonic.markNow()
            withTimeout(20.seconds) { player.seek(8.seconds, SeekMode.Keyframe) }
            val took = started.elapsedNow()
            val landed = player.position()
            println("SlowReadSeekTest: the seek during a 1 KB/s read landed at $landed after $took")
            assertTrue(landed >= 7.seconds, "the seek landed at $landed")
            assertTrue(took < 5.seconds, "the seek took $took")
        } finally {
            player.closeAndAwait()
            server.close()
        }
    }

    /**
     * Serves [bytes] over HTTP with ranges. A connection that starts before [fastUpTo] sends at full
     * speed up to it and then 1 KB a second. A connection that starts at or past it sends at full speed.
     */
    private class TrickleServer(private val bytes: ByteArray, private val fastUpTo: Long) : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val open = mutableListOf<Socket>()
        val port: Int = socket.localPort

        /** How many connections send slowly now. */
        val trickling = AtomicInteger()

        init {
            thread(isDaemon = true, name = "trickle-accept") {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    synchronized(open) { open += client }
                    thread(isDaemon = true, name = "trickle-serve") { runCatching { serve(client) } }
                }
            }
        }

        private fun serve(client: Socket): Unit = client.use {
            val head = StringBuilder()
            val input = client.getInputStream()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { it >= 0 }?.toChar() ?: return)
            val from = Regex("(?i)range: bytes=(\\d+)-").find(head)?.groupValues?.get(1)?.toLong() ?: 0L
            val out = client.getOutputStream()
            val status = if (from > 0) "206 Partial Content" else "200 OK"
            out.write(
                ("HTTP/1.1 $status\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\n" +
                    "Content-Range: bytes $from-${bytes.size - 1}/${bytes.size}\r\n" +
                    "Content-Length: ${bytes.size - from}\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            if (from >= bytes.size) return
            val fastEnd = if (from < fastUpTo) fastUpTo.toInt() else bytes.size
            out.write(bytes, from.toInt(), fastEnd - from.toInt())
            out.flush()
            if (fastEnd >= bytes.size) return
            trickling.incrementAndGet()
            try {
                var at = fastEnd
                while (at < bytes.size) {
                    val count = minOf(128, bytes.size - at)
                    out.write(bytes, at, count)
                    out.flush()
                    at += count
                    Thread.sleep(125)
                }
            } finally {
                trickling.decrementAndGet()
            }
        }

        override fun close() {
            socket.close()
            synchronized(open) { open.forEach { runCatching { it.close() } } }
        }
    }
}
