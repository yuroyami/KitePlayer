package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A camera that sends one JPEG picture after another over HTTP, as `multipart/x-mixed-replace` (#1803). */
class HttpCameraTest {

    /** When each picture went out, by the server's clock. */
    private val sentAtNanos = CopyOnWriteArrayList<Long>()

    @Volatile
    private var sending = true

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } } }

    @AfterTest
    fun cleanup() {
        server.stop(0)
    }

    private fun picture(number: Int): ByteArray {
        val image = BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color(number * 16, number * 16, number * 16)
            fillRect(0, 0, 160, 120)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private fun serve(picturesPerSecond: Int): String {
        val pictures = List(16) { picture(it) }
        server.createContext("/camera") { exchange ->
            exchange.responseHeaders.add("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            exchange.sendResponseHeaders(200, 0)
            runCatching {
                exchange.responseBody.use { out ->
                    var next = System.nanoTime()
                    var number = 0
                    while (true) {
                        while (!sending) Thread.sleep(20)
                        val jpeg = pictures[number++ % 16]
                        out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".encodeToByteArray() + jpeg + "\r\n".encodeToByteArray())
                        out.flush()
                        sentAtNanos += System.nanoTime()
                        next += 1_000_000_000L / picturesPerSecond
                        Thread.sleep(maxOf(0L, (next - System.nanoTime()) / 1_000_000))
                    }
                }
            }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/camera"
    }

    private fun play(picturesPerSecond: Int, stall: Int = 30, body: suspend (KitePlayer, CapturingScreen) -> Unit) = runBlocking {
        val uri = serve(picturesPerSecond)
        val output = CapturingOutput()
        val screen = CapturingScreen()
        val config = PlayerConfig(
            backends = Backends(KiteFFmpegMediaBackend(), output),
            hardwareDecode = HwdecPolicy.Off,
            buffer = BufferPolicy(stallTimeout = stall.seconds),
        )
        KitePlayer.create(config).use { player ->
            player.attachRendererAndAwait(screen)
            val started = System.nanoTime()
            withContext(Dispatchers.Default) { player.open(MediaItem(uri)) }
            val opened = (System.nanoTime() - started) / 1_000_000
            assertTrue(opened < 1_000, "the open took $opened ms")
            player.play()
            body(player, screen)
        }
        output.close()
    }

    /** How long each picture on the screen since [fromNanos] had been on its way, in milliseconds. The pictures repeat after 16. */
    private fun waits(screen: CapturingScreen, fromNanos: Long): List<Long> {
        val numbers = screen.pictures.map { it.checksum }.distinct()
        assertTrue(numbers.size <= 16, "${numbers.size} different pictures")
        return screen.pictures.filter { it.atNanos >= fromNanos }.map { shown ->
            val number = greys.getValue(shown.checksum)
            val sent = sentAtNanos.withIndex().last { (index, at) -> at <= shown.atNanos + 5_000_000 && index % 16 == number }.value
            maxOf(0, shown.atNanos - sent) / 1_000_000
        }
    }

    /** The number of each picture by the checksum of its luma plane, whose rows a decoder can pad. */
    private val greys: Map<Long, Int> = buildMap {
        for (number in 0 until 16) for (stride in listOf(160, 192, 224, 256)) for (height in listOf(120, 128)) {
            put(java.util.zip.CRC32().apply { update(ByteArray(stride * height) { (number * 16).toByte() }) }.value, number)
        }
    }

    private fun eachPictureShowsWhenItArrives(picturesPerSecond: Int) = play(picturesPerSecond) { player, screen ->
        delay(1.seconds)
        val from = System.nanoTime()
        val before = player.stats.value.rebuffers
        delay(4.seconds)
        val waits = waits(screen, from)
        assertTrue(waits.size >= 4 * picturesPerSecond - 2, "${waits.size} pictures")
        // One late picture is the machine's.
        assertTrue(waits.sorted()[waits.size - 2] < 100, "waits in ms at $picturesPerSecond a second: $waits")
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        assertEquals(before, player.stats.value.rebuffers)
    }

    @Test
    fun fivePicturesASecondShowAsTheyArrive() = eachPictureShowsWhenItArrives(5)

    @Test
    fun fifteenPicturesASecondShowAsTheyArrive() = eachPictureShowsWhenItArrives(15)

    @Test
    fun onePictureASecondKeepsPlaying() = play(1) { player, screen ->
        val from = System.nanoTime() + 500_000_000
        delay(5.seconds)
        assertTrue(waits(screen, from).all { it < 200 }, "${waits(screen, from)}")
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        assertEquals(0, player.stats.value.rebuffers)
    }

    @Test
    fun afterAPauseTheNewestPictureShows() = play(10) { player, screen ->
        delay(1.seconds)
        player.pause()
        delay(4.seconds)
        player.play()
        delay(1.seconds)
        val from = System.nanoTime()
        delay(2.seconds)
        val waits = waits(screen, from)
        assertTrue(waits.sorted()[waits.size - 2] < 100, "$waits")
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
    }

    @Test
    fun aCameraThatFallsSilentIsStalled() = play(5, stall = 3) { player, _ ->
        delay(1.seconds)
        sending = false
        delay(8.seconds)
        assertEquals(PlaybackStatus.Failed, player.state.value.status)
        assertIs<PlaybackError.SourceStalled>(player.state.value.error)
    }
}
