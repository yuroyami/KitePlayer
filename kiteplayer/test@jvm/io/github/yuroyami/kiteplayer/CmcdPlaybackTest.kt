package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** What a delivery network sees of real HLS and DASH streams with CTA-5004 data on (#1578). */
class CmcdPlaybackTest {
    private class Request(val path: String, val told: Map<String, String>, val query: String?, val headers: Set<String>)

    private val media = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia")
    private val threads = Executors.newCachedThreadPool()
    private val seen = CopyOnWriteArrayList<Request>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val headers = exchange.requestHeaders.filterKeys { it.startsWith("cmcd-", ignoreCase = true) }
            val query = exchange.requestURI.rawQuery
            val text = query?.removePrefix("CMCD=")?.let { URLDecoder.decode(it, "UTF-8") } ?: headers.values.joinToString(",") { it.single() }
            seen += Request(exchange.requestURI.path, pairs(text), query, headers.keys)
            val file = File(media, exchange.requestURI.path.drop(1))
            if (!file.isFile) {
                exchange.sendResponseHeaders(404, -1)
            } else {
                val bytes = file.readBytes()
                val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
                val from = range?.get(0)?.toInt() ?: 0
                val end = range?.get(1)?.toIntOrNull()?.plus(1)?.coerceAtMost(bytes.size) ?: bytes.size
                exchange.responseHeaders.add("Content-Range", "bytes $from-${end - 1}/${bytes.size}")
                exchange.sendResponseHeaders(206, (end - from).toLong())
                runCatching { exchange.responseBody.use { it.write(bytes, from, end - from) } }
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
    }

    /** The values of [text], whose commas count only outside quotes. */
    private fun pairs(text: String): Map<String, String> =
        Regex("([a-z]+)(?:=(\"(?:[^\"\\\\]|\\\\.)*\"|[^,]*))?").findAll(text).associate { it.groupValues[1] to it.groupValues[2] }

    private fun play(path: String, cmcd: CmcdConfig?, more: suspend (KitePlayer) -> Unit = {}): List<Request> = runBlocking {
        requireTestMedia(File(media, path).isFile, path)
        seen.clear()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), network = NetworkConfig(cmcd = cmcd)))
        try {
            withTimeout(60.seconds) {
                player.open(MediaItem("http://127.0.0.1:${server.address.port}/$path", id = "film-7"))
                player.play()
                player.progress.first { it.position > 1.seconds }
                more(player)
            }
        } finally {
            player.close()
        }
        seen.toList()
    }

    @Test
    fun hlsRequestsSayWhatTheyCarryThroughAQualityChangeAndASeek() {
        val requests = play("hls/ts.m3u8", CmcdConfig(itemIdIsContentId = true)) { player ->
            val variants = player.state.value.tracks.variants
            player.selectVariant(variants.first { it.index != player.state.value.tracks.selectedVariant }.index)
            player.seek(8.seconds)
            player.progress.first { it.position > 9.seconds }
        }
        assertTrue(requests.all { it.query == null && it.headers.isNotEmpty() }, "a request with no headers of CMCD")
        assertEquals(setOf("\"film-7\""), requests.map { it.told["cid"] }.toSet())
        assertEquals(1, requests.map { it.told["sid"] }.toSet().size)
        assertEquals(setOf("h"), requests.map { it.told["sf"] }.toSet())
        for (request in requests.filter { it.path.endsWith(".m3u8") }) assertEquals("m", request.told["ot"], request.path)
        val segments = requests.filter { it.path.endsWith(".ts") }
        assertTrue(segments.isNotEmpty() && segments.all { it.told["ot"] == "av" && it.told["st"] == "v" && it.told["d"] == "2000" }, "${segments.map { it.path to it.told }}")
        assertEquals(2, segments.mapNotNull { it.told["br"] }.toSet().size, "both qualities")
        assertEquals(segments.maxOf { it.told.getValue("br").toInt() }.toString(), segments.map { it.told["tb"] }.toSet().single())
        // A fast machine has every segment before the film plays, and then only the playlist of the other quality is asked for later.
        assertTrue("su" in requests.first().told && requests.any { "su" !in it.told }, "waiting at the start only")
        assertEquals("0", segments.first().told["bl"])
        assertTrue(segments.any { it.told.getValue("bl").toInt() >= 1_000 }, "${segments.map { it.told["bl"] }}")
        val named = segments.mapNotNull { request -> request.told["nor"]?.trim('"')?.let { request to URLDecoder.decode(it, "UTF-8") } }
        assertTrue(named.isNotEmpty() && named.all { (request, next) -> File(media, request.path).resolveSibling(next).isFile }, "$named")
    }

    /** An ad is on another server, and the film that comes back after it is the same session (review of #1578). */
    @Test
    fun anAdIsToldNothingAndTheFilmKeepsItsSession() = runBlocking {
        requireTestMedia(File(media, "film-tagged.mp4").isFile, "film-tagged.mp4")
        val root = "http://127.0.0.1:${server.address.port}"
        KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), network = NetworkConfig(cmcd = CmcdConfig()), queue = QueueConfig(gapless = false)),
        ).use { player ->
            withTimeout(60.seconds) {
                val ad = MediaItem("$root/film-tagged.mp4", clip = MediaClip(end = 1.seconds))
                player.open(MediaItem("$root/hls/ts.m3u8", interstitials = listOf(Interstitial(at = 2.seconds, assets = listOf(ad)))))
                player.play()
                player.interstitial.first { it != null }
                player.interstitial.first { it == null }
                player.progress.first { it.position > 4.seconds }
            }
        }
        val (ads, film) = seen.partition { "film-tagged" in it.path }
        assertTrue(ads.isNotEmpty() && ads.all { it.headers.isEmpty() }, "${ads.map { it.told }}")
        assertEquals(1, film.map { it.told["sid"] }.toSet().size)
        assertTrue(film.count { it.path.endsWith("ts.m3u8") } > 1, "the film did not open again, so this shows nothing")
    }

    @Test
    fun dashRequestsSayWhatTheyCarryInTheQuery() {
        val requests = play("dash/separate.mpd", CmcdConfig("film", sessionId = "s", placement = CmcdPlacement.Query)) { player ->
            player.seek(30.seconds)
            player.progress.first { it.position > 31.seconds }
        }
        assertTrue(requests.all { it.headers.isEmpty() && it.told["cid"] == "\"film\"" && it.told["sid"] == "\"s\"" && it.told["sf"] == "d" }, "${requests.map { it.path to it.query }}")
        assertEquals("m", requests.first { it.path.endsWith(".mpd") }.told["ot"])
        val media = requests.filter { !it.path.endsWith(".mpd") }
        assertTrue(media.all { it.told["ot"] in setOf("a", "v", "i") }, "${media.map { it.path to it.told }}")
        for (kind in listOf("a", "v")) {
            val own = media.filter { it.told["ot"] == kind }
            assertTrue(own.isNotEmpty() && own.all { it.told["br"] != null && it.told["d"] != null && it.told["bl"] != null }, "$kind ${own.map { it.path to it.told }}")
        }
    }

    @Test
    fun onlyTheChosenKeysAreSentAndNothingWithoutAConfig() {
        assertEquals(setOf("bl", "sid"), play("hls/ts.m3u8", CmcdConfig(keys = setOf(CmcdKey.BufferLength, CmcdKey.SessionId))).flatMap { it.told.keys }.toSet())
        val plain = play("hls/ts.m3u8", null)
        assertTrue(plain.isNotEmpty() && plain.all { it.query == null && it.headers.isEmpty() })
    }
}
