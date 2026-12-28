package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A stream from a server that a proxy with a limited speed stands before, so the address is of no server on this device (#1694):
 * the player starts in what the line carries, and goes up when it is fast.
 */
class StartOnSlowNetworkTest {

    private val media = requireTestMedia(
        sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") }, File("testmedia/hls"), File("../testmedia/hls"))
            .filterNotNull().firstOrNull { File(it, "ts.m3u8").isFile },
        "testmedia/hls is missing; run scripts/testmedia.sh",
    )

    private val master = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2"
        best.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180,CODECS="avc1.42c00d,mp4a.40.2"
        low.m3u8
    """.trimIndent()

    /** Five times the twelve seconds of the fixture. */
    private fun playlist(variant: Int) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        repeat(5) { round ->
            if (round > 0) append("#EXT-X-DISCONTINUITY\n")
            repeat(6) { append("#EXTINF:2.0,\nts-$variant-$it.ts?round=$round\n") }
        }
        append("#EXT-X-ENDLIST\n")
    }

    /** Plays the stream over a line of [bytesPerSecond], or a free one, until [until] says so, and answers the segments asked for. */
    private fun playing(bytesPerSecond: Int?, until: suspend (KitePlayer) -> Unit): List<String> = runBlocking {
        val asked = ConcurrentLinkedQueue<String>()
        val pool = Executors.newCachedThreadPool()
        val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        proxy.executor = pool
        proxy.createContext("/") { exchange ->
            val name = exchange.requestURI.path.substringAfterLast('/')
            val bytes = when (name) {
                "master.m3u8" -> master.encodeToByteArray()
                "best.m3u8" -> playlist(1).encodeToByteArray()
                "low.m3u8" -> playlist(0).encodeToByteArray()
                else -> File(media, name).readBytes().also { asked += name }
            }
            runCatching {
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { body ->
                    for (at in bytes.indices step 4_096) {
                        val count = minOf(4_096, bytes.size - at)
                        body.write(bytes, at, count)
                        if (bytesPerSecond != null) {
                            body.flush()
                            Thread.sleep(count * 1_000L / bytesPerSecond)
                        }
                    }
                }
            }
        }
        proxy.start()
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()),
                network = NetworkConfig(proxy = NetworkProxy("http://127.0.0.1:${proxy.address.port}")),
                hardwareDecode = HwdecPolicy.Off,
            ),
        )
        try {
            withTimeout(60.seconds) {
                player.attachRendererAndAwait(CapturingScreen())
                player.open(MediaItem("http://films.test/master.m3u8"))
                assertEquals(1, player.state.value.tracks.selectedVariant, "it starts low")
                player.play()
                until(player)
            }
        } finally {
            player.closeAndAwait()
            proxy.stop(0)
            pool.shutdownNow()
        }
        asked.toList()
    }

    /** Both in one test, because the players of an app share the speed they measure. */
    @Test
    fun aSlowLineStaysLowAndAFastOneIsBestWithinTenSeconds() {
        val slow = playing(bytesPerSecond = 125_000) { player ->
            while (player.position() < 8.seconds) delay(50)
            assertEquals(0L, player.stats.value.rebuffers, "it had to wait")
        }
        assertTrue(slow.isNotEmpty() && slow.none { it.startsWith("ts-1") }, "$slow")
        val fast = playing(bytesPerSecond = null) { player ->
            while (player.state.value.videoSize?.height != 360) {
                check(player.position() < 10.seconds) { "still ${player.state.value.videoSize} at ${player.position()}" }
                delay(50)
            }
        }
        assertTrue(fast.any { it.startsWith("ts-1") }, "$fast")
    }
}
