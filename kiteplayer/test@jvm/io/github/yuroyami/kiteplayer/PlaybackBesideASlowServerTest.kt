package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A server that is slow or silent holds back neither a seek of the viewer nor the join to the next item. */
class PlaybackBesideASlowServerTest {
    private val folder: File = Files.createTempDirectory("kite-slow").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private fun made(name: String, vararg options: String): File {
        val file = File(folder, name)
        val tool = try {
            ProcessBuilder("ffmpeg", "-v", "error", "-y", *options, file.path).redirectErrorStream(true).start()
        } catch (_: java.io.IOException) {
            null
        }
        requireTestMedia(tool != null && tool.waitFor() == 0, "ffmpeg made no $name")
        return file
    }

    /** Serves [bytes]. A request that starts past the first tenth waits for [late], nothing past [silentFrom] is ever sent, and [rate] is the most bytes in a second. */
    private class Slow(private val bytes: ByteArray, private val late: Duration = Duration.ZERO, private val silentFrom: Int = Int.MAX_VALUE, private val rate: Int? = null) : AutoCloseable {
        val waits = CountDownLatch(1)
        private val over = CountDownLatch(1)
        private val threads = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val from = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                if (from > bytes.size / 10 && late > Duration.ZERO) {
                    waits.countDown()
                    Thread.sleep(late.inWholeMilliseconds)
                }
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Range", "bytes $from-${bytes.lastIndex}/${bytes.size}")
                exchange.sendResponseHeaders(206, (bytes.size - from).toLong())
                runCatching {
                    val end = minOf(silentFrom, bytes.size)
                    val step = rate?.div(20) ?: bytes.size
                    for (at in from until end step step) {
                        exchange.responseBody.write(bytes, at, minOf(step, end - at))
                        if (rate != null) Thread.sleep(50)
                    }
                    exchange.responseBody.flush()
                    if (silentFrom < bytes.size) {
                        waits.countDown()
                        over.await()
                    }
                    exchange.close()
                }
            }
            executor = threads
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}/file"

        override fun close() {
            over.countDown()
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private fun played(screen: CapturingScreen = CapturingScreen(), block: suspend (KitePlayer) -> Unit) = runBlocking {
        val output = CapturingOutput(heard = { _, _, _, _ -> })
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), hardwareDecode = HwdecPolicy.Off)).use { player ->
            player.attachRenderer(screen)
            withTimeout(1.minutes) { block(player) }
        }
    }

    @Test
    fun aSoundFileWhoseServerGoesSilentLeavesTheSeekAlone() {
        val film = made("film.mp4", "-f", "lavfi", "-i", "testsrc=s=128x72:r=25:d=60", "-c:v", "libx264", "-g", "25")
        val sound = made("sound.mp3", "-f", "lavfi", "-i", "sine=d=60:r=48000", "-b:a", "320k")
        Slow(sound.readBytes(), silentFrom = sound.length().toInt() / 5).use { server ->
            played { player ->
                player.open(MediaItem(film.path, externalAudio = listOf(AudioSource(server.url))))
                player.selectTrack(TrackKind.Audio, player.state.value.tracks.audio.single().id)
                player.play()
                player.state.first { it.status == PlaybackStatus.Playing }
                player.state.first { it.status == PlaybackStatus.Buffering }
                val took = measureTime { player.seek(3.seconds) }
                assertTrue(took < 1_800.milliseconds, "the seek took $took")
                assertTrue(player.position() < 5.seconds, "at ${player.position()}")
            }
        }
    }

    @Test
    fun thePictureGoesOnAtAJoinWhileTheNextFilmStillLoads() {
        fun film(name: String, seconds: Int) = made(
            name, "-f", "lavfi", "-i", "nullsrc=s=640x360:r=25:d=$seconds,geq=random(1)*255:128:128", "-f", "lavfi", "-i", "sine=d=$seconds:r=48000",
            "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "4M", "-maxrate", "4M", "-bufsize", "4M", "-g", "25", "-c:a", "aac", "-movflags", "+faststart",
        )
        val first = film("first.mp4", 7)
        val next = film("next.mp4", 20)
        val screen = CapturingScreen()
        Slow(next.readBytes(), rate = (next.length() / 20 * 3 / 2).toInt()).use { server ->
            played(screen) { player ->
                player.openQueue(listOf(MediaItem(first.path), MediaItem(server.url)))
                player.play()
                player.state.first { it.queueIndex == 1 }
                delay(3.seconds)
                val shown = screen.pictures.map { it.atNanos }
                val longest = shown.zipWithNext { a, b -> b - a }.max() / 1_000_000
                assertTrue(longest < 1_000, "the picture stood for $longest ms")
                assertTrue(player.warningHistory().none { it.warning is PlaybackWarning.ResourcesNotReleased })
            }
        }
    }

    @Test
    fun theNextItemsServerDoesNotHoldASeekInThisOne() {
        val options = arrayOf("-f", "lavfi", "-i", "testsrc=s=640x360:r=25:d=20", "-f", "lavfi", "-i", "sine=d=20:r=48000", "-c:v", "libx264", "-g", "25", "-c:a", "aac", "-movflags", "+faststart", "-shortest")
        val film = made("film.mp4", *options)
        val next = made("next.mp4", *options)
        Slow(next.readBytes(), late = 5.seconds).use { server ->
            played { player ->
                player.openQueue(listOf(MediaItem(film.path), MediaItem(server.url, startPosition = 15.seconds)))
                player.seek(16.seconds)
                player.play()
                while (!server.waits.await(0, java.util.concurrent.TimeUnit.MILLISECONDS)) delay(20)
                val took = measureTime { player.seek(2.seconds) }
                assertTrue(took < 1_800.milliseconds, "the seek took $took")
                assertTrue(player.position() < 5.seconds && player.state.value.queueIndex == 0, "at ${player.position()}")
            }
        }
    }
}
