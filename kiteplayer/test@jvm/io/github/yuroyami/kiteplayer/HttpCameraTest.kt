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
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A camera that sends one JPEG picture after another over HTTP, as `multipart/x-mixed-replace` (#1803). */
class HttpCameraTest {

    /** When each picture went out, by the server's clock. */
    private val sentAtNanos = CopyOnWriteArrayList<Long>()

    @Volatile
    private var sending = true

    /** How many pictures go out with no wait between them. */
    @Volatile
    private var burst = 0

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } } }

    @AfterTest
    fun cleanup() {
        server.stop(0)
    }

    private fun picture(number: Int, width: Int = 160, height: Int = 120): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color(number * 16, number * 16, number * 16)
            fillRect(0, 0, width, height)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    /** One picture as a camera sends it. */
    private fun part(jpeg: ByteArray): ByteArray =
        "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".encodeToByteArray() + jpeg + "\r\n".encodeToByteArray()

    private fun serve(picturesPerSecond: Int, width: Int = 160, height: Int = 120): String {
        val pictures = List(16) { picture(it, width, height) }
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
                        out.write(part(jpeg))
                        out.flush()
                        sentAtNanos += System.nanoTime()
                        if (burst > 0) {
                            burst--
                            next = System.nanoTime()
                            continue
                        }
                        next += 1_000_000_000L / picturesPerSecond
                        Thread.sleep(maxOf(0L, (next - System.nanoTime()) / 1_000_000))
                    }
                }
            }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/camera"
    }

    private fun play(picturesPerSecond: Int, stall: Int = 30, body: suspend (KitePlayer, CapturingScreen) -> Unit) =
        play(serve(picturesPerSecond), stall, opensWithin = 3_000, body)

    private fun play(uri: String, stall: Int = 30, opensWithin: Int = 10_000, body: suspend (KitePlayer, CapturingScreen) -> Unit) = runBlocking {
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
            assertTrue(opened < opensWithin, "the open took $opened ms")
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

    /** More pictures wait after a pause than the player keeps the arrival of, and none of them is old news worth showing. */
    @Test
    fun manyPicturesThatWaitedAreSkipped() = play(10) { player, screen ->
        delay(1.seconds)
        player.pause()
        delay(500.milliseconds)
        burst = 1_000
        delay(2.seconds)
        val before = screen.pictures.size
        player.play()
        val positions = List(60) {
            delay(25.milliseconds)
            player.position().inWholeMilliseconds
        }
        val shown = screen.pictures.drop(before)
        assertTrue(positions.zipWithNext().all { (one, next) -> next >= one }, "the position went back: $positions")
        assertTrue(positions.last() < 6_000, "the position ran ahead: $positions")
        val times = shown.map { it.ptsMicros / 1_000 }
        assertTrue(times.zipWithNext().all { (one, next) -> next >= one }, "older pictures came after newer ones: $times")
        assertTrue(shown.size < 300, "${shown.size} pictures shown")
    }

    /** A decoder that is slower than the camera shows fewer pictures, and never later ones. */
    @Test
    fun aCameraFasterThanTheDecoderIsNotShownLater() = play(serve(120, width = 3840, height = 2160)) { player, screen ->
        delay(4.seconds)
        sending = false
        val from = System.nanoTime()
        delay(4.seconds)
        val late = screen.pictures.filter { it.atNanos > from }
        assertTrue(late.size < 15, "${late.size} pictures came for ${late.lastOrNull()?.let { (it.atNanos - from) / 1_000_000 }} ms after the camera stopped")
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
    }

    /** What a camera sent, saved to a file, is a film of 25 pictures a second and no camera. */
    private fun playsAsAFilm(uri: String) = play(uri) { player, screen ->
        delay(2.seconds)
        assertTrue(player.position() < 3.seconds, "at ${player.position()} after two seconds")
        assertTrue(screen.pictures.size in 20..75, "${screen.pictures.size} pictures")
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
    }

    private fun saved(): ByteArray = List(16) { part(picture(it)) }.let { parts -> (0 until 150).map { parts[it % 16] }.reduce(ByteArray::plus) }

    @Test
    fun aSavedFilePlaysAsAFilm() {
        val file = File.createTempFile("kite-camera", ".mjpeg").apply { deleteOnExit() }
        file.writeBytes(saved())
        playsAsAFilm(file.path)
    }

    @Test
    fun aSavedFileOfAServerPlaysAsAFilm() {
        val bytes = saved()
        server.createContext("/saved") { exchange ->
            exchange.responseHeaders.add("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            runCatching { exchange.responseBody.use { it.write(bytes) } }
        }
        server.start()
        playsAsAFilm("http://127.0.0.1:${server.address.port}/saved")
    }

    @Test
    fun aRecordingKeepsThePaceOfTheCamera() = play(5) { player, _ ->
        delay(1.seconds)
        val file = File.createTempFile("kite-camera", ".mkv")
        player.startRecording(file.path)
        delay(4.seconds)
        player.stopRecording()
        val times = KiteFFmpegMediaBackend().open(MediaItem(file.path)).use { session ->
            session.source.selectStreams(setOf(0))
            generateSequence { runBlocking { session.source.readPacket() } }.map { packet -> packet.use { it.pts!!.micros / 1_000 } }.toList()
        }
        file.delete()
        assertTrue(times.size in 17..22, "${times.size} pictures")
        assertTrue(times.last() - times.first() in 3_300..4_300, "times in ms: $times")
    }
}
