package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A live channel recorded with a reader of its own, while the viewer does as they like (#1537). */
class StreamRecordingLiveTest {

    private val folder: File = kotlin.io.path.createTempDirectory("kiteplayer-live").toFile()
    private var sender: Process? = null
    private var server: HttpServer? = null
    private val handlers = Executors.newCachedThreadPool()

    @Volatile
    private var away = false

    private fun run(vararg command: String): Pair<Int, String> = runCatching {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val said = process.inputStream.readBytes().decodeToString()
        process.waitFor() to said
    }.getOrDefault(-1 to "")

    /** Sends a channel of 25 pictures a second in segments of one second, the last 30 of them. */
    private fun channel(): String? {
        if (run("ffmpeg", "-version").first != 0 || run("ffprobe", "-version").first != 0) return null
        val sending = ProcessBuilder(
            "ffmpeg", "-v", "error", "-re", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-re", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-c:v", "libx264", "-preset", "ultrafast", "-g", "25", "-bf", "2", "-sc_threshold", "0", "-c:a", "aac",
            "-f", "hls", "-hls_time", "1", "-hls_list_size", "30", "-hls_flags", "delete_segments+temp_file", File(folder, "live.m3u8").path,
        ).redirectErrorStream(true).redirectOutput(File(folder, "log")).start()
        sender = sending
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.executor = handlers
        http.createContext("/") { exchange ->
            val file = File(folder, exchange.requestURI.path.trimStart('/'))
            val bytes = if (away) null else runCatching { file.readBytes() }.getOrNull()
            exchange.responseHeaders.add("Content-Type", if (file.extension == "m3u8") "application/vnd.apple.mpegurl" else "video/mp2t")
            exchange.sendResponseHeaders(if (bytes != null) 200 else if (away) 503 else 404, bytes?.size?.toLong() ?: -1L)
            bytes?.let { exchange.responseBody.write(it) }
            exchange.close()
        }
        http.start()
        server = http
        val until = System.nanoTime() + 30_000_000_000
        while (!File(folder, "live4.ts").exists()) {
            check(sending.isAlive && System.nanoTime() < until) { "no channel: ${File(folder, "log").readText()}" }
            Thread.sleep(100)
        }
        return "http://127.0.0.1:${http.address.port}/live.m3u8"
    }

    @AfterTest
    fun stopEverything() {
        sender?.destroyForcibly()?.waitFor(5, TimeUnit.SECONDS)
        server?.stop(0)
        handlers.shutdownNow()
        folder.deleteRecursively()
    }

    private fun player() = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))

    /** The times of the packets of [file] in the stream that [which] names, sorted, in seconds. */
    private fun times(file: String, which: String): List<Double> {
        val (code, said) = run("ffprobe", "-v", "error", "-select_streams", "$which:0", "-show_entries", "packet=pts_time", "-of", "csv=p=0", file)
        assertEquals(0, code, said)
        return said.lines().mapNotNull { it.trim().trimEnd(',').toDoubleOrNull() }.sorted()
    }

    /** Each decoded picture of [file] as a checksum. Fails when one of them does not decode cleanly. */
    private fun pictures(file: String): List<String> {
        val (code, said) = run("ffmpeg", "-v", "error", "-i", file, "-map", "0:v", "-fps_mode", "passthrough", "-f", "framemd5", "-")
        assertEquals(0, code, said)
        return said.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringAfterLast(',').trim() }
    }

    private fun assertEven(times: List<Double>, step: Double, what: String) {
        val wrong = times.zipWithNext { a, b -> b - a }.withIndex().filter { abs(it.value - step) > step * 0.1 }
        assertTrue(wrong.isEmpty(), "$what: ${wrong.take(5)} of ${times.size}")
    }

    @Test
    fun threeSeeksAndAPauseLeaveTheRecordingWhole() = runBlocking {
        val address = channel() ?: return@runBlocking println("no ffmpeg here, so no live channel")
        val length = (System.getenv("KITE_RECORDING_SECONDS")?.toInt() ?: 20).seconds
        val target = File(folder, "programme.mkv").path
        val player = player()
        try {
            withTimeout(20.seconds) { player.open(MediaItem(address)) }
            player.play()
            val recording = player.recordStream(player.state.value.media!!, target)
            repeat(3) {
                delay(length / 4)
                val window = player.progress.value.liveWindow!!
                withTimeout(15.seconds) { player.seek(maxOf(window.start, player.position() - 3.seconds)) }
            }
            player.pause()
            delay(length / 4)
            val soFar = recording.state.value
            assertEquals(StreamRecordingStatus.Recording, soFar.status, "$soFar")

            // What a crash would leave now. FFmpeg writes a Matroska file in clusters of up to five seconds.
            val crashed = File(folder, "crashed.mkv").also { File(target).copyTo(it) }.path
            val left = pictures(crashed).size
            assertTrue(left / 25.0 > soFar.recorded.inWholeMilliseconds / 1000.0 - 5.5, "a crash after ${soFar.recorded} leaves $left pictures")

            val done = withTimeout(10.seconds) { recording.stop() }
            assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
            assertEquals(listOf(target), done.parts)
            val shown = pictures(target)
            println("recorded $done, ${shown.size} pictures, a crash leaves $left")
            assertTrue(shown.size / 25.0 > length.inWholeSeconds - 2, "$done holds ${shown.size} pictures")
            assertEquals(shown.size, shown.toSet().size, "a picture is there twice")
            // A stop can come between a picture and the ones that are shown before it.
            assertEven(times(target, "v").dropLast(1), 0.04, "pictures")
            assertEven(times(target, "a"), 1024 / 48000.0, "sound")
            assertTrue(done.bytesRead in File(target).length() * 9 / 10..File(target).length() * 11 / 10, "${done.bytesRead} for a file of ${File(target).length()}")
        } finally {
            player.closeAndAwait()
        }
    }

    /** A place in memory, for one file. */
    private class Memory(override val name: String) : RecordingSink {
        val bytes = ByteArrayOutputStream()
        var closed = 0
        override val seekable get() = false
        override fun write(from: ByteArray, offset: Int, length: Int) = bytes.write(from, offset, length)
        override fun seek(position: Long) = error("cannot seek")
        override fun close() { closed++ }
    }

    @Test
    fun theClockAndTheLengthCutTheFilesAndNothingIsLostBetween() = runBlocking {
        val address = channel() ?: return@runBlocking println("no ffmpeg here, so no live channel")
        val places = mutableListOf<Memory>()
        val player = player()
        try {
            val start = Clock.System.now() + 2.seconds
            val end = start + 9.seconds
            val recording = player.recordStream(
                MediaItem(address), { part -> Memory("part $part").also { places += it } }, RecordingOptions(start = start, end = end, partDuration = 3.seconds),
            )
            assertEquals(StreamRecordingStatus.Waiting, recording.state.value.status)
            delay(1.seconds)
            assertEquals(StreamRecordingStatus.Waiting, recording.state.value.status, "it began too early")
            val done = withTimeout(30.seconds) { recording.awaitEnd() }
            assertTrue((Clock.System.now() - end).absoluteValue < 1500.milliseconds, "it ended ${Clock.System.now() - end} after its end" + ": $done")
            assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
            assertEquals(PlaybackStatus.Idle, player.state.value.status)
            assertTrue(done.parts.size >= 3, "$done")
            println("cut $done, ${places.map { it.name to it.bytes.size() }}")
            assertEquals(done.parts, places.map { it.name })
            assertEquals(List(places.size) { 1 }, places.map { it.closed })
            val files = places.map { place -> File(folder, "${place.name}.mkv").also { it.writeBytes(place.bytes.toByteArray()) }.path }
            val shown = files.flatMap(::pictures)
            assertEquals(shown.size, shown.toSet().size, "a picture is there twice")
            // The pictures of the channel are its own count, so what the files hold has to be what one file would.
            assertTrue(abs(shown.size / 25.0 - done.recorded.inWholeMilliseconds / 1000.0) < 0.2, "${shown.size} pictures of ${done.recorded}")
            val sound = files.sumOf { times(it, "a").size } * 1024 / 48000.0
            assertTrue(abs(sound - shown.size / 25.0) < 0.3, "$sound s of sound for ${shown.size / 25.0} s of picture")
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun aChannelThatGoesAwayIsRecordedAgainWhenItIsBack() = runBlocking {
        val address = channel() ?: return@runBlocking println("no ffmpeg here, so no live channel")
        val player = player()
        try {
            val recording = player.recordStream(MediaItem(address), File(folder, "gap.mkv").path, RecordingOptions(end = Clock.System.now() + 2.minutes, retryFor = 60.seconds))
            suspend fun until(what: (StreamRecordingState) -> Boolean) = withTimeout(60.seconds) { recording.state.first(what) }
            val _ = until { it.recorded > 5.seconds }
            away = true
            val lost = until { it.status == StreamRecordingStatus.Connecting }
            away = false
            val back = until { it.recorded > lost.recorded + 3.seconds }
            assertEquals(2, back.parts.size, "$back")
            val done = recording.stop()
            assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
            done.parts.forEach { assertTrue(pictures(it).size > 50, it) }
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun aFolderThatIsNotThereFailsWithItsName() = runBlocking {
        val address = channel() ?: return@runBlocking println("no ffmpeg here, so no live channel")
        val player = player()
        try {
            val missing = File(folder, "nowhere/film.mkv").path
            val done = withTimeout(20.seconds) { player.recordStream(MediaItem(address), missing).awaitEnd() }
            assertEquals(StreamRecordingStatus.Failed, done.status)
            assertTrue(missing in (done.error as PlaybackError.ConfigurationInvalid).toString(), "${done.error}")
            val refused: Duration = done.recorded
            assertEquals(Duration.ZERO, refused)
        } finally {
            player.closeAndAwait()
        }
    }
}
