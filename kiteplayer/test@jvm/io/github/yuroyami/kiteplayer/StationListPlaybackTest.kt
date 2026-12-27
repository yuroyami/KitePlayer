package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * `open` of a list of streams, with the whole player and a local server (#1312): each entry opens as
 * an item of its own, with the headers the list gives it and the reader its address needs.
 */
class StationListPlaybackTest {

    private val media: File = listOfNotNull(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "dash") },
        File("testmedia/dash"),
        File("../testmedia/dash"),
    ).firstOrNull { File(it, "separate.mpd").isFile }
        ?: error("testmedia/dash is missing; run scripts/testmedia.sh")

    /** Each path asked for, with its `User-Agent`. */
    private val asked = CopyOnWriteArrayList<Pair<String, String?>>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/")
            val agent = exchange.requestHeaders.getFirst("User-Agent")
            asked += path to agent
            val body = when (path) {
                "news.m3u" -> "#EXTM3U\n#EXTINF:-1,Nachrichten für alle\n#EXTVLCOPT:http-user-agent=Box/1.0\nseparate.mpd\n"
                    .toByteArray(Charsets.ISO_8859_1)
                "listen.asx" -> "<ASX version=\"3.0\"><Entry><Title>Station</Title><Ref href=\"ondemand-video.mp4\"/></Entry></ASX>".toByteArray()
                "list.xspf" -> ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<playlist version=\"1\" xmlns=\"http://xspf.org/ns/0/\">" +
                    "<trackList><track><location>ondemand-video.mp4</location></track></trackList></playlist>").toByteArray()
                "weekly" -> "{\"playlist\": {\"track\": [{\"location\": [\"ondemand-video.mp4\"]}]}}".toByteArray()
                else -> File(media, path).takeIf { it.isFile && it.parentFile == media }?.readBytes()
            }
            // The stream answers only the player its list names, as an IPTV server does.
            if (body == null || path == "separate.mpd" && agent != "Box/1.0") {
                exchange.sendResponseHeaders(if (body == null) 404 else 403, -1)
                exchange.close()
                return@createContext
            }
            val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")
            val first = range?.substringBefore('-')?.toInt() ?: 0
            val last = range?.substringAfter('-')?.toIntOrNull()?.coerceAtMost(body.size - 1) ?: (body.size - 1)
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            // Many servers send ASX under the type of ASF, a film format.
            if (path == "listen.asx") exchange.responseHeaders.add("Content-Type", "video/x-ms-asf")
            if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${body.size}")
            val part = body.copyOfRange(first, last + 1)
            exchange.sendResponseHeaders(if (range != null) 206 else 200, part.size.toLong())
            exchange.responseBody.use { it.write(part) }
        }
        executor = Executors.newCachedThreadPool()
        start()
    }
    private val root = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun anEntryThatIsADashManifestOpensWithTheHeadersOfItsList() = opened("$root/news.m3u") { player ->
        assertTrue(player.state.value.tracks.video.isNotEmpty(), "the stream has a picture")
        assertEquals("Nachrichten für alle", player.state.value.metadata["title"])
        assertEquals("Box/1.0", asked.first { it.first == "separate.mpd" }.second)
    }

    @Test
    fun aPlsFileOnDiskOpensItsStream() {
        val list = File.createTempFile("listen", ".pls").apply {
            deleteOnExit()
            writeText("[playlist]\nFile1=$root/gone\nFile2=$root/ondemand-video.mp4\nTitle2=Second\n")
        }
        opened(list.absolutePath) { player ->
            assertTrue(player.state.value.tracks.video.isNotEmpty(), "the stream has a picture")
        }
    }

    /** A list in markup or JSON on a server opens its stream as a PLS address does (#1880). */
    @Test
    fun aListInMarkupOrJsonOpensItsStream() {
        for (list in listOf("listen.asx", "list.xspf", "weekly")) opened("$root/$list") { player ->
            assertTrue(player.state.value.tracks.video.isNotEmpty(), "the stream of $list has a picture")
        }
    }

    private fun opened(uri: String, check: suspend (KitePlayer) -> Unit) = runBlocking {
        val output = NetworkRecoveryPlaybackTest.SilentOutput()
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), hardwareDecode = HwdecPolicy.Off),
        )
        try {
            withTimeout(30.seconds) { player.open(MediaItem(uri)) }
            check(player)
        } finally {
            withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
            output.close()
        }
    }
}
