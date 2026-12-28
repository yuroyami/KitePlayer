package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A channel that a server sends as one endless transport stream, in real time and with no length (#1893). */
class LiveChannelTest {
    private val folder: File = Files.createTempDirectory("kite-channel").toFile()
    private val threads = Executors.newCachedThreadPool()
    private val connections = AtomicInteger()

    /** How connection number n goes: seconds of the channel to send and how it ends, or null for 404. */
    private class Connection(val sends: Duration, val silence: Duration = Duration.ZERO, val sendsAfter: Duration = Duration.ZERO, val startsAt: Duration = Duration.ZERO)

    @Volatile
    private var script: (Int) -> Connection? = { null }

    private val channel: ByteArray by lazy {
        val out = File(folder, "channel.ts")
        val run = ProcessBuilder(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i",
            "sine=frequency=440:sample_rate=48000", "-t", "60", "-c:v", "libx264", "-preset", "ultrafast", "-g", "12", "-c:a", "aac", out.path,
        ).redirectErrorStream(true).redirectOutput(File(folder, "log")).start().waitFor()
        requireTestMedia(run == 0, "the ffmpeg command line made no channel: ${File(folder, "log").readText()}")
        out.readBytes()
    }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val plan = script(connections.incrementAndGet())
            if (plan == null) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
                return@createContext
            }
            exchange.responseHeaders.add("Content-Type", "video/mp2t")
            exchange.sendResponseHeaders(200, 0L)
            runCatching {
                exchange.responseBody.use { out ->
                    val each = channel.size / 600 / 188 * 188
                    var at = (plan.startsAt / 100.milliseconds).toInt() * each
                    fun send(time: Duration, burst: Int) = repeat((time / 100.milliseconds).toInt()) { step ->
                        out.write(channel, at, each)
                        out.flush()
                        at += each
                        // A channel opens with a second or two at once, as an IPTV server does.
                        if (step >= burst) Thread.sleep(100)
                    }
                    send(plan.sends, burst = 20)
                    Thread.sleep(plan.silence.inWholeMilliseconds)
                    send(plan.sendsAfter, burst = 0)
                }
            }
            exchange.close()
        }
        executor = threads
        start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        threads.shutdownNow()
        folder.deleteRecursively()
    }

    private fun play(isLive: Boolean?, stall: Duration = 30.seconds, body: suspend (KitePlayer) -> Unit): Unit = runBlocking {
        channel
        connections.set(0)
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), buffer = BufferPolicy(stallTimeout = stall)),
        )
        try {
            withTimeout(90.seconds) {
                player.open(MediaItem("http://127.0.0.1:${server.address.port}/user/word/77", isLive = isLive))
                player.play()
                body(player)
            }
        } finally {
            player.close()
        }
    }

    /** Waits until [position], and returns the longest time in which the position stood still. */
    private suspend fun KitePlayer.playsTo(position: Duration): Duration {
        var last = position()
        var moved = TimeSource.Monotonic.markNow()
        var longest = Duration.ZERO
        while (last < position) {
            delay(20)
            val now = position()
            assertTrue(now >= last - 50.milliseconds, "the position went back from $last to $now")
            assertTrue(now < last + 3.seconds, "the position jumped from $last to $now")
            assertTrue(state.value.status != PlaybackStatus.Ended && state.value.error == null, "stopped at $now: ${state.value.status} ${state.value.error}")
            if (now > last) {
                longest = maxOf(longest, moved.elapsedNow())
                moved = TimeSource.Monotonic.markNow()
                last = now
            }
        }
        return longest
    }

    @Test
    fun aChannelWhoseServerClosesTheConnectionPlaysOn() {
        // The second connection starts its clock again at 0, and the third one ahead of the others.
        script = { n -> Connection(sends = 7.seconds, startsAt = if (n == 3) 40.seconds else Duration.ZERO) }
        play(isLive = true) { player ->
            val still = player.playsTo(16.seconds)
            assertTrue(still < 2.seconds, "the channel stood still for $still")
            assertTrue(connections.get() >= 3)
            val told = player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.SourceReconnecting>()
            assertTrue(told.size >= 2, "$told")
        }
    }

    @Test
    fun aChannelThatFallsSilentPlaysOn() {
        // The first silence ends by itself, and the second one lasts until the player connects again.
        script = { n -> if (n == 1) Connection(4.seconds, silence = 2.seconds, sendsAfter = 20.seconds) else Connection(20.seconds) }
        play(isLive = true, stall = 4.seconds) { player ->
            player.playsTo(8.seconds)
            assertEquals(1, connections.get())
        }
        script = { n -> if (n == 1) Connection(4.seconds, silence = 60.seconds) else Connection(20.seconds) }
        play(isLive = true, stall = 4.seconds) { player ->
            player.playsTo(8.seconds)
            assertEquals(2, connections.get())
        }
    }

    @Test
    fun aChannelThatIsGoneEndsWithAnError() {
        script = { n -> if (n == 1) Connection(3.seconds) else null }
        play(isLive = true, stall = 2.seconds) { player ->
            val end = player.state.first { it.error != null || it.status == PlaybackStatus.Ended }
            val error = assertIs<PlaybackError.SourceUnavailable>(end.error, "${end.status} ${end.error}")
            assertEquals(SourceFailureReason.NotFound, error.reason)
        }
    }

    @Test
    fun anItemThatDoesNotSayItIsLiveEndsOnce() {
        script = { Connection(5.seconds) }
        for (said in listOf(null, false)) {
            play(isLive = said) { player ->
                player.state.first { it.status == PlaybackStatus.Ended }
                assertEquals(1, connections.get())
            }
        }
    }
}
