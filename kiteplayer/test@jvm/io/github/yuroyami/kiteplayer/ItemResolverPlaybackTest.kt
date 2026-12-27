package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.ktor.client.HttpClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Addresses that live two seconds, looked up at each open (#1573), over real HTTP, FFmpeg and the engine. */
class ItemResolverPlaybackTest {

    @Test
    fun aQueueOfFivePlaysThroughAddressesThatLiveTwoSeconds() = withService("audio-aac.m4a") { player, service, output ->
        val pages = List(5) { MediaItem("page://$it", clip = MediaClip(end = 3.seconds)) }
        withTimeout(15.seconds) { player.openQueue(pages) }
        player.play()
        awaitThat("the end of the queue", 60.seconds, player) { player.state.value.status == PlaybackStatus.Ended }
        assertEquals(4, player.state.value.queueIndex)
        assertEquals(pages.map { it.uri }, service.asked.distinct())
        assertTrue(output.nonSilentFrames.get() > 14 * 44_100, "only ${output.nonSilentFrames.get()} frames were heard")
        assertEquals(emptyList(), service.refused)
        assertEquals(null, player.state.value.error)
    }

    @Test
    fun aPauseLongerThanTheAddressLivesPlaysOnWithNoRefusedRequest() = withService("baseline.mkv") { player, service, _ ->
        withTimeout(15.seconds) { player.open(MediaItem("page://film")) }
        player.play()
        awaitThat("the first second", 15.seconds, player) { player.position() >= 1.seconds }
        player.pause()
        delay(4.seconds)
        val held = player.position()
        val before = service.asked.size
        player.play()
        awaitThat("playing on", 15.seconds, player) {
            player.state.value.status == PlaybackStatus.Playing && player.position() >= held + 1.seconds
        }
        assertEquals(before + 1, service.asked.size, "the resume asked for one new address")
        assertEquals(emptyList(), service.refused, "a request went out with an address that had ended")
        assertEquals("page://film", player.state.value.media?.uri)
    }

    private fun withService(media: String, test: suspend (KitePlayer, Service, NetworkRecoveryPlaybackTest.SilentOutput) -> Unit) = runBlocking {
        val file = requireTestMedia(
            sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, media) }, File("testmedia/$media"), File("../testmedia/$media"))
                .filterNotNull().firstOrNull { it.isFile },
            "no $media to play; run scripts/testmedia.sh",
        )
        val client = HttpClient()
        val reader = KtorMediaIoResolver(client)
        val output = NetworkRecoveryPlaybackTest.SilentOutput()
        Service(file).use { service ->
            val player = KitePlayer.create(
                PlayerConfig(
                    backends = Backends(KiteFFmpegMediaBackend(), output),
                    network = NetworkConfig(
                        ioResolver = reader,
                        // A small window, so the film is never read whole before the pause.
                        ioCache = IoCachePolicy(readChunkBytes = 64 * 1024, backWindowBytes = 256 * 1024, forwardWindowBytes = 512 * 1024),
                    ),
                    hardwareDecode = HwdecPolicy.Off,
                    buffer = BufferPolicy(totalDuration = 1.seconds),
                    itemResolver = service,
                ),
            )
            try {
                test(player, service, output)
            } finally {
                withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
                output.close()
                reader.close()
                client.close()
            }
        }
    }

    private suspend fun awaitThat(what: String, limit: Duration, player: KitePlayer, condition: () -> Boolean) {
        val reached = withTimeoutOrNull(limit) {
            while (!condition()) delay(10)
            true
        }
        assertTrue(reached == true, "no $what within $limit: ${player.state.value.status} at ${player.position()}, ${player.state.value.error}")
    }

    /** Serves [file] at addresses that name the moment they end, and refuses a request that comes later. */
    private class Service(private val file: File) : MediaItemResolver, AutoCloseable {
        val asked = CopyOnWriteArrayList<String>()
        val refused = CopyOnWriteArrayList<String>()
        private val body = file.readBytes()
        private val executor = Executors.newCachedThreadPool { task -> Thread(task, "resolver-fixture-http").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val until = exchange.requestURI.query.removePrefix("until=").toLong()
                    if (System.currentTimeMillis() > until) {
                        refused += exchange.requestURI.toString()
                        exchange.sendResponseHeaders(403, -1)
                        return@createContext
                    }
                    val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")
                    val first = range?.substringBefore('-')?.toIntOrNull() ?: 0
                    if (first !in body.indices) {
                        exchange.responseHeaders.add("Content-Range", "bytes */${body.size}")
                        exchange.sendResponseHeaders(416, -1)
                        return@createContext
                    }
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-${body.lastIndex}/${body.size}")
                    exchange.sendResponseHeaders(if (range == null) 200 else 206, (body.size - first).toLong())
                    exchange.responseBody.use { it.write(body, first, body.size - first) }
                }
            }
            this.executor = this@Service.executor
            start()
        }

        override suspend fun resolve(item: MediaItem): MediaItem {
            delay(200.milliseconds)
            asked += item.uri
            val until = System.currentTimeMillis() + LIFE.inWholeMilliseconds
            return item.copy(uri = "http://127.0.0.1:${server.address.port}/${file.name}?until=$until")
        }

        override fun validFor(resolved: MediaItem): Duration = LIFE

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private companion object {
        val LIFE = 2.seconds
    }
}
