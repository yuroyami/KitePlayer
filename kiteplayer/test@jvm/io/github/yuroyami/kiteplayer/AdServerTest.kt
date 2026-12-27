package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.network.KiteAds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An ad server of the test counts the calls of a full ad, a broken one and a skipped one, in a real player (#1593). */
class AdServerTest {
    private val media = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia")).first { it.isDirectory }

    private fun ad(id: String, sequence: Int, file: String, more: String = "") = """
        <Ad id="$id" sequence="$sequence"><InLine><AdTitle>$id</AdTitle><Error>/t/$id/error/[ERRORCODE]</Error><Impression>/t/$id/impression</Impression><Creatives><Creative>
        <Linear $more><Duration>00:00:05</Duration><TrackingEvents>
        ${listOf("start", "firstQuartile", "midpoint", "thirdQuartile", "complete", "skip", "pause", "resume", "mute").joinToString("") { "<Tracking event=\"$it\">/t/$id/$it</Tracking>" }}
        </TrackingEvents><MediaFiles><MediaFile type="audio/mpeg">$file</MediaFile></MediaFiles></Linear></Creative></Creatives></InLine></Ad>
    """

    @Test
    fun eachStepOfTheAdsIsCalledOnce() = runBlocking {
        val clip = requireTestMedia(File(media, CLIP).takeIf { it.isFile }, "no $CLIP; run scripts/testmedia.sh")
        val bytes = clip.readBytes()
        val called = CopyOnWriteArrayList<String>()
        val pod = "<VAST version=\"3.0\">${ad("broken", 1, "/gone.mp3")}${ad("full", 2, "/ad.mp3")}</VAST>"
        val answers = mapOf(
            "/ads" to "<vmap:VMAP xmlns:vmap=\"x\"><vmap:AdBreak timeOffset=\"start\"><vmap:AdSource><vmap:VASTAdData>$pod</vmap:VASTAdData></vmap:AdSource></vmap:AdBreak>" +
                "<vmap:AdBreak timeOffset=\"00:00:02\"><vmap:AdSource><vmap:AdTagURI>/mid</vmap:AdTagURI></vmap:AdSource></vmap:AdBreak></vmap:VMAP>",
            "/mid" to "<VAST version=\"4.2\">${ad("skipped", 1, "/ad.mp3", "skipoffset=\"00:00:01\"")}</VAST>",
        )
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val body = answers[path]?.encodeToByteArray() ?: bytes.takeIf { path == "/ad.mp3" }
                if (path.startsWith("/t/")) called += path.removePrefix("/t/")
                val from = exchange.requestHeaders.getFirst("Range")?.substringAfter('=')?.substringBefore('-')?.toIntOrNull()
                runCatching {
                    when {
                        path.startsWith("/t/") -> exchange.sendResponseHeaders(204, -1)
                        body == null -> exchange.sendResponseHeaders(404, -1)
                        from == null || from >= body.size -> {
                            exchange.sendResponseHeaders(200, body.size.toLong())
                            exchange.responseBody.write(body)
                        }
                        else -> {
                            exchange.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
                            exchange.sendResponseHeaders(206, (body.size - from).toLong())
                            exchange.responseBody.write(body, from, body.size - from)
                        }
                    }
                }
                exchange.close()
            }
            executor = threads
            start()
        }
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))
        val watching = CoroutineScope(Dispatchers.Default)
        try {
            val ads = KiteAds.load("http://127.0.0.1:${server.address.port}/ads")
            assertEquals(emptyList(), ads.failures)
            assertEquals(2, ads.breaks.size)
            watching.launch(start = CoroutineStart.UNDISPATCHED) { ads.track(player) }
            player.open(ads.addTo(MediaItem(clip.absolutePath)))
            player.play()
            withTimeout(60.seconds) {
                player.interstitial.first { it != null && ads.adOf(it)?.id == "full" && it.position > 1.seconds }
                player.pause()
                delay(500.milliseconds)
                player.play()
                player.interstitial.first { it != null && ads.adOf(it)?.id == "skipped" && it.skippable }
                assertTrue(player.skipInterstitial())
                while ("skipped/skip" !in called) delay(20.milliseconds)
            }
            val calls = called.toList()
            assertEquals(listOf("broken/error/405"), calls.filter { it.startsWith("broken") })
            assertEquals(
                listOf("impression", "start", "firstQuartile", "midpoint", "thirdQuartile", "complete"),
                calls.filter { it.startsWith("full") && it.substringAfter('/') !in listOf("pause", "resume") }.map { it.substringAfter('/') },
            )
            assertEquals(listOf("full/pause", "full/resume"), calls.filter { it == "full/pause" || it == "full/resume" })
            val skipped = calls.filter { it.startsWith("skipped") }.map { it.substringAfter('/') }
            assertEquals(listOf("impression", "start"), skipped.take(2))
            assertEquals("skip", skipped.last())
            assertTrue("complete" !in skipped)
        } finally {
            watching.cancel()
            player.closeAndAwait()
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private companion object {
        const val CLIP = "tone-vbr.mp3"
    }
}
