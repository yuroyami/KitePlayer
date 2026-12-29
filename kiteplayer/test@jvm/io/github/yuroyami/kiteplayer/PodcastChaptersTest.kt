package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The pictures and the links of a podcast's chapters (#1730), from a real MP3 file and from a chapter list beside it. */
class PodcastChaptersTest {
    private val red = byteArrayOf(-1, -40, -1, 1, 1)
    private val blue = byteArrayOf(-1, -40, -1, 2, 2)

    private fun four(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

    private fun frame(id: String, body: ByteArray) = id.toByteArray() + four(body.size) + ByteArray(2) + body

    private fun chapter(start: Int, end: Int, title: String, link: String, picture: ByteArray) = frame(
        "CHAP",
        "$title\u0000".toByteArray() + four(start) + four(end) + ByteArray(8) { -1 } + frame("TIT2", byteArrayOf(3) + title.toByteArray()) +
            frame("WXXX", byteArrayOf(0) + "\u0000$link".toByteArray()) +
            frame("APIC", byteArrayOf(0) + "image/jpeg\u0000\u0003\u0000".toByteArray() + picture),
    )

    /** An episode of six seconds with two chapters, the second of which has [second] as its picture. */
    private fun episode(second: ByteArray = blue): ByteArray {
        val sound = File.createTempFile("episode", ".mp3")
        try {
            val made = ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440", "-t", "6", "-write_id3v2", "0", "-write_xing", "0", sound.path,
            ).inheritIO().start().waitFor()
            assertEquals(0, made)
            val frames = chapter(0, 3000, "One", "https://example.com/1", red) + chapter(3000, 6000, "Two", "https://example.com/2", second)
            val size = ByteArray(4) { ((frames.size ushr (21 - 7 * it)) and 0x7F).toByte() }
            return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + size + frames + sound.readBytes()
        } finally {
            sound.delete()
        }
    }

    private val asked = CopyOnWriteArrayList<String>()

    private fun served(files: Map<String, ByteArray>, test: suspend (String, KitePlayer) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/")
            asked += path
            val bytes = files[path]
            val from = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt()
            when {
                bytes == null -> exchange.sendResponseHeaders(404, -1)
                from != null -> {
                    val until = exchange.requestHeaders.getFirst("Range").substringAfter('-').toIntOrNull()?.plus(1)?.coerceAtMost(bytes.size) ?: bytes.size
                    exchange.responseHeaders.add("Content-Range", "bytes $from-${until - 1}/${bytes.size}")
                    exchange.sendResponseHeaders(206, (until - from).toLong())
                    runCatching { exchange.responseBody.write(bytes, from, until - from) }
                }
                else -> {
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    runCatching { exchange.responseBody.write(bytes) }
                }
            }
            exchange.close()
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.start()
        try {
            runBlocking {
                val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))
                try {
                    withTimeout(60.seconds) { test("http://127.0.0.1:${server.address.port}", player) }
                } finally {
                    player.closeAndAwait()
                }
            }
        } finally {
            server.stop(0)
        }
    }

    private fun KitePlayer.unread() = warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.ChaptersUnreadable>()

    @Test
    fun anMp3FileGivesTheLinkAndThePictureOfEachChapter() {
        requireTestMedia(hasFfmpeg(), "no ffmpeg on PATH")
        served(mapOf("e.mp3" to episode())) { base, player ->
            player.open(MediaItem("$base/e.mp3"))
            assertContentEquals(red, player.chapterPictureAt(1.seconds)?.bytes)
            assertContentEquals(blue, player.chapterPictureAt(4.seconds)?.bytes)
            val chapters = player.state.first { state -> state.chapters.any { it.link != null } }.chapters
            assertEquals(listOf("One" to "https://example.com/1", "Two" to "https://example.com/2"), chapters.map { it.title to it.link })
            assertTrue(chapters.all { it.imageUri == null })
            // The flow follows the playback by itself.
            assertContentEquals(red, player.chapterPicture.first { it != null }?.bytes)
            player.seek(4.seconds)
            assertContentEquals(blue, player.chapterPicture.first { it != null && it.bytes[3] == 2.toByte() }?.bytes)
            assertEquals(emptyList(), player.unread())
            // A clip counts the pictures from its own start.
            player.stop()
            player.open(MediaItem("$base/e.mp3", clip = MediaClip(2.seconds)))
            assertContentEquals(red, player.chapterPictureAt(500.milliseconds)?.bytes)
            assertContentEquals(blue, player.chapterPictureAt(1500.milliseconds)?.bytes)
        }
    }

    @Test
    fun aListBesideTheEpisodeWinsAndItsHiddenChapterChangesThePicture() {
        requireTestMedia(hasFfmpeg(), "no ffmpeg on PATH")
        val list = """{"version":"1.2.0","chapters":[
            {"startTime":0,"title":"Hello","img":"red.jpg","url":"about.html"},
            {"startTime":1,"toc":false,"img":"blue.jpg"},
            {"startTime":2,"title":"Talk","img":"file:///etc/hostname"},
            {"startTime":5,"title":"Bye"}]}"""
        served(mapOf("e.mp3" to episode(), "c.json" to list.toByteArray(), "red.jpg" to red, "blue.jpg" to blue)) { base, player ->
            player.open(MediaItem("$base/e.mp3", chaptersUri = "$base/c.json"))
            assertContentEquals(red, player.chapterPictureAt(500.milliseconds)?.bytes)
            assertContentEquals(blue, player.chapterPictureAt(1500.milliseconds)?.bytes)
            assertNull(player.chapterPictureAt(3.seconds))
            val chapters = player.state.first { it.chapters.size == 3 }.chapters
            assertEquals(listOf("Hello", "Talk", "Bye"), chapters.map { it.title })
            assertEquals("$base/about.html", chapters[0].link)
            assertNull(chapters[1].imageUri, "a list from a server named a file of this device")
            assertEquals(emptyList(), player.unread())
        }
    }

    @Test
    fun aBrokenListAndABrokenPictureWarnAndTheEpisodePlays() {
        requireTestMedia(hasFfmpeg(), "no ffmpeg on PATH")
        served(mapOf("e.mp3" to episode(second = "no picture".toByteArray()), "c.json" to "{".toByteArray())) { base, player ->
            player.open(MediaItem("$base/e.mp3", chaptersUri = "$base/c.json"))
            assertContentEquals(red, player.chapterPictureAt(1.seconds)?.bytes)
            assertNull(player.chapterPictureAt(4.seconds))
            assertNull(player.chapterPictureAt(4.seconds))
            assertEquals(listOf("$base/c.json", "$base/e.mp3"), player.unread().map { it.uri })
            assertEquals(listOf("One", "Two"), player.state.value.chapters.map { it.title })
            player.play()
            player.progress.first { it.position >= 500.milliseconds }
        }
    }

    private fun hasFfmpeg() = runCatching { ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor() == 0 }
        .getOrDefault(false)
}
