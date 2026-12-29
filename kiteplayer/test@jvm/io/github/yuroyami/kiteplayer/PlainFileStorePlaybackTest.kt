package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.network.fileSegmentStore
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A film that is one file plays a second time from the segment store (#1580). */
class PlainFileStorePlaybackTest {
    private val folder: File = Files.createTempDirectory("kite-plain-store").toFile()
    private val threads = Executors.newCachedThreadPool()
    private val sent = AtomicLong()
    private val ranges = CopyOnWriteArrayList<String?>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val bytes = File(folder, exchange.requestURI.path.drop(1)).readBytes()
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            exchange.responseHeaders.add("ETag", "\"one\"")
            if (exchange.requestHeaders.getFirst("If-None-Match") == "\"one\"") {
                exchange.sendResponseHeaders(304, -1)
            } else {
                exchange.responseHeaders.add("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                exchange.sendResponseHeaders(206, (bytes.size - from).toLong())
                runCatching {
                    exchange.responseBody.use { out ->
                        var at = from
                        while (at < bytes.size) {
                            val count = minOf(16_384, bytes.size - at)
                            out.write(bytes, at, count)
                            sent.addAndGet(count.toLong())
                            at += count
                        }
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

    private fun play(name: String, store: SegmentStore?): FloatArray = runBlocking {
        sent.set(0)
        ranges.clear()
        val sound = ArrayList<FloatArray>()
        val output = CapturingOutput(heard = { block, frames, channels, _ -> synchronized(sound) { sound += block.copyOf(frames * channels) } })
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), network = NetworkConfig(segmentStore = store)),
        )
        try {
            withTimeout(60.seconds) {
                player.open(MediaItem("http://127.0.0.1:${server.address.port}/$name"))
                for (target in listOf(9.seconds, 2.seconds, 6.seconds)) player.seek(target)
                player.seek(0.seconds)
                player.play()
                player.state.first { it.status == PlaybackStatus.Ended }
                assertEquals(emptyList(), player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.SegmentStoreFailed>())
            }
        } finally {
            player.close()
        }
        // A busy machine can lose a moment of sound right after the jump to the start (#1930), so the sound counts from its end.
        synchronized(sound) { sound.flatMap { it.asIterable() } }.dropLastWhile { it == 0f }.takeLast(9 * 48_000).toFloatArray()
    }

    private fun difference(a: FloatArray, b: FloatArray): String {
        val at = (0 until minOf(a.size, b.size)).filter { a[it] != b[it] }
        return "${a.size} and ${b.size} samples, ${at.size} differ from ${at.firstOrNull()} to ${at.lastOrNull()}"
    }

    @Test
    fun theSecondPlayLoadsNothingAndSoundsTheSame() {
        for ((name, more) in listOf("index-last.mp4" to emptyList(), "film.mkv" to emptyList(), "song.flac" to listOf("-vn", "-c:a", "flac"))) {
            val file = File(folder, name)
            val made = ProcessBuilder(
                listOf(
                    "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25", "-f", "lavfi", "-i",
                    "anoisesrc=amplitude=0.3:seed=5:sample_rate=48000", "-t", "11", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "12", "-g", "25", "-c:a", "aac",
                    // The decoder fills the noise of this tool with random values.
                    "-aac_pns", "0",
                ) + more + file.path,
            ).redirectErrorStream(true).redirectOutput(File(folder, "log")).start().waitFor()
            requireTestMedia(made == 0, "the ffmpeg command line made no $name")
            val plain = play(name, store = null)
            val without = ranges.toList()
            assertNotNull(fileSegmentStore(File(folder, "store-$name").path, maxBytes = 256L * 1024 * 1024)).use { store ->
                val first = play(name, store)
                assertTrue(plain.contentEquals(first), "$name: the first play with a store sounds different, ${difference(plain, first)}")
                assertTrue(sent.get() >= file.length(), "$name ${sent.get()} of ${file.length()}")
                val second = play(name, store)
                assertTrue(sent.get() < file.length() / 20, "$name sent ${sent.get()} of ${file.length()} again, $ranges, without a store $without")
                assertTrue(plain.contentEquals(second), "$name: the play from the store sounds different, ${difference(plain, second)}")
            }
        }
    }
}
