package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Files from a server that answers every request with the whole file (#1800). */
class ServerWithoutRangesTest {
    private val folder: File = Files.createTempDirectory("kite-no-ranges").toFile()
    private val threads = Executors.newCachedThreadPool()
    private val requests = AtomicInteger()
    private val sent = AtomicLong()

    /** False sends the file with no length. */
    @Volatile
    private var namesLength = true

    /** Bytes for each hundredth of a second, or zero for no limit. */
    @Volatile
    private var pace = 0

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests.incrementAndGet()
            val bytes = File(folder, exchange.requestURI.path.drop(1)).readBytes()
            exchange.sendResponseHeaders(200, if (namesLength) bytes.size.toLong() else 0L)
            runCatching {
                exchange.responseBody.use { out ->
                    var at = 0
                    while (at < bytes.size) {
                        val count = minOf(if (pace > 0) pace else 65_536, bytes.size - at)
                        out.write(bytes, at, count)
                        out.flush()
                        at += count
                        sent.addAndGet(count.toLong())
                        if (pace > 0) Thread.sleep(10)
                    }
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

    /** Thirty seconds of a noisy picture and a tone, as [name], and the size of the file. */
    private fun film(name: String, vararg more: String): Long {
        val out = File(folder, name)
        val run = ProcessBuilder(
            listOf(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=48000", "-t", "30", "-c:v", "libx264", "-preset", "ultrafast", "-g", "25", "-c:a", "aac",
            ) + more + out.path,
        ).redirectErrorStream(true).redirectOutput(File(folder, "log")).start().waitFor()
        requireTestMedia(run == 0, "the ffmpeg command line made no $name: ${File(folder, "log").readText()}")
        return out.length()
    }

    private fun <T> playing(name: String, limit: Long = 64L * 1024 * 1024, body: suspend (KitePlayer) -> T): T = runBlocking {
        requests.set(0)
        sent.set(0)
        val config = PlayerConfig(
            backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()),
            network = NetworkConfig(ioCache = IoCachePolicy(wholeFileBytes = limit)),
        )
        val player = KitePlayer.create(config)
        try {
            withTimeout(60.seconds) {
                player.open(MediaItem("http://127.0.0.1:${server.address.port}/$name"))
                body(player)
            }
        } finally {
            player.close()
        }
    }

    private suspend fun KitePlayer.jumpsAheadAndBack() {
        assertTrue(state.value.seekable)
        play()
        for (target in listOf(24.seconds, 3.seconds, 15.seconds)) {
            seek(target)
            assertTrue(position() in (target - 100.milliseconds)..(target + 3.seconds), "asked for $target and is at ${position()}")
            assertEquals(null, state.value.error)
        }
        assertEquals(emptyList(), warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.SourceDamaged>())
    }

    @Test
    fun anMp4WithItsIndexAtTheEndPlaysAndSeeks() {
        val size = film("last.mp4")
        for (named in listOf(true, false)) {
            namesLength = named
            playing("last.mp4") { it.jumpsAheadAndBack() }
            assertEquals(1, requests.get())
            assertTrue(sent.get() <= size)
        }
    }

    @Test
    fun otherFilesSeekWithOneRequest() {
        film("first.mp4", "-movflags", "+faststart")
        film("parts.mp4", "-movflags", "+frag_keyframe+empty_moov")
        film("film.mkv")
        film("film.ts")
        film("song.ogg", "-vn", "-c:a", "libopus", "-b:a", "256k")
        for (name in listOf("first.mp4", "parts.mp4", "film.mkv", "film.ts", "song.ogg")) {
            try {
                playing(name) { it.jumpsAheadAndBack() }
            } catch (failure: Throwable) {
                throw AssertionError("$name: ${failure.message}", failure)
            }
            assertEquals(1, requests.get(), name)
        }
    }

    @Test
    fun aFileStartsBeforeAllOfItArrived() {
        // About five seconds for the whole file.
        val made = mapOf(
            "film.mkv" to film("film.mkv"),
            "film.ts" to film("film.ts"),
            "song.ogg" to film("song.ogg", "-vn", "-c:a", "libopus", "-b:a", "256k"),
            "song.mp3" to film("song.mp3", "-vn", "-c:a", "libmp3lame", "-b:a", "320k", "-id3v2_version", "0"),
        )
        for ((name, size) in made) {
            pace = (size / 500).toInt()
            playing(name) { player ->
                assertTrue(sent.get() < size * 3 / 4, "$name: ${sent.get()} of $size bytes were sent before it opened")
                assertTrue(player.state.value.seekable, name)
                assertEquals(size, player.state.value.sizeBytes, name)
                val length = player.state.value.duration
                assertTrue(length != null && length in 27.seconds..33.seconds, "$name lasts $length")
            }
        }
    }

    @Test
    fun aFileAboveTheLimitPlaysAsBeforeOrSaysWhyNot() {
        val size = film("last.mp4")
        for (named in listOf(true, false)) {
            namesLength = named
            pace = (size / 200).toInt()
            val failure = assertFailsWith<PlaybackException> { playing("last.mp4", limit = size / 2) { } }
            val error = assertIs<PlaybackError.SourceUnavailable>(failure.error)
            assertTrue("cannot send a part of the file" in error.message, error.message)
            assertTrue(sent.get() < size, "a file that cannot play was read to its end")
        }
        namesLength = true
        pace = 0
        val other = film("film.mkv")
        playing("film.mkv", limit = other / 2) { player ->
            assertFalse(player.state.value.seekable)
            player.play()
            player.state.first { it.status == PlaybackStatus.Playing }
        }
        namesLength = false
        playing("film.mkv") { player -> assertFalse(player.state.value.seekable, "a stream with no length may be a live one") }
    }
}
