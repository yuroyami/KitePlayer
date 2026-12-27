package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A film whose ad comes from a server that hangs goes on after a few seconds (#1877). */
class HangingAdTest {
    private val media = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia")).first { it.isDirectory }

    @Test
    fun anAdThatNeverAnswersDoesNotHoldTheFilm() = assertTheFilmGoesOn { 0 }

    @Test
    fun anAdThatStopsAfterAThirdDoesNotHoldTheFilm() = assertTheFilmGoesOn { it / 3 }

    /** Plays a film with an ad at 3 s, of which the server sends the first bytes and then holds the connection. */
    private fun assertTheFilmGoesOn(sent: (Int) -> Int) = runBlocking {
        val film = requireTestMedia(File(media, "tone-vbr.mp3").takeIf { it.isFile }, "no tone-vbr.mp3; run scripts/testmedia.sh")
        val ad = requireTestMedia(File(media, "tone-film.webm").takeIf { it.isFile }, "no tone-film.webm; run scripts/testmedia.sh").readBytes()
        val over = CountDownLatch(1)
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val from = exchange.requestHeaders.getFirst("Range")?.substringAfter('=')?.substringBefore('-')?.toIntOrNull() ?: 0
                val upTo = sent(ad.size)
                if (upTo > from) {
                    exchange.responseHeaders.add("Content-Range", "bytes $from-${ad.size - 1}/${ad.size}")
                    exchange.sendResponseHeaders(206, (ad.size - from).toLong())
                    runCatching {
                        exchange.responseBody.write(ad, from, upTo - from)
                        exchange.responseBody.flush()
                    }
                }
                over.await()
                runCatching { exchange.close() }
            }
            executor = threads
            start()
        }
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))
        val events = CopyOnWriteArrayList<PlayerEvent>()
        val watching = CoroutineScope(Dispatchers.Default)
        try {
            watching.launch { player.events.collect { events += it } }
            val asked = Interstitial(3.seconds, listOf(MediaItem("http://127.0.0.1:${server.address.port}/ad.webm")))
            player.open(MediaItem(film.absolutePath, interstitials = listOf(asked)))
            player.play()
            val began = TimeSource.Monotonic.markNow()
            var stood = Duration.ZERO
            var silent = Duration.ZERO
            var before = player.position()
            while (player.position() < 3.5.seconds && began.elapsedNow() < 40.seconds) {
                delay(20.milliseconds)
                val now = player.position()
                val adPlays = player.interstitial.value?.let { it.position > Duration.ZERO } == true
                if (now == before && !adPlays) stood += 20.milliseconds
                if (now == before && !adPlays && player.state.value.status != PlaybackStatus.Buffering) silent += 20.milliseconds
                before = now
            }
            val took = began.elapsedNow()
            assertTrue(took < 18.seconds, "the film was back after $took, stood still for $stood")
            assertEquals(listOf(InterstitialEnd.Failed), events.filterIsInstance<PlayerEvent.InterstitialEnded>().map { it.reason })
            assertTrue(silent < 1.seconds, "the status said nothing of the wait for $silent")
            assertEquals(emptyList(), events.filterIsInstance<PlayerEvent.Warning>().map { it.warning }.filterIsInstance<PlaybackWarning.ResourcesNotReleased>())
        } finally {
            watching.cancel()
            over.countDown()
            player.closeAndAwait()
            server.stop(0)
            threads.shutdownNow()
        }
    }
}
