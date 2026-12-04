package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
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
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The whole player plays a Smooth Streaming presentation (#700): the `smooth/` fixture that
 * ffmpeg's smoothstreaming muxer writes, through real HTTP, FFmpeg and the engine, onto a screen
 * and a sound device paced on the real clock. It plays, seeks and plays to the end, and a live
 * manifest whose window moves keeps playing across its reloads.
 */
class SmoothStreamingPlaybackTest {

    private val media: File = requireTestMedia(
        sequenceOf(
            System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "smooth") },
            File("testmedia/smooth"),
            File("../testmedia/smooth"),
        ).filterNotNull().firstOrNull { File(it, "Manifest").isFile },
        "testmedia/smooth/Manifest is missing; run scripts/testmedia.sh",
    )

    @Test
    fun aPresentationPlaysSeeksAndPlaysToTheEnd() = runBlocking {
        FixtureServer(media).use { server ->
            playing(server.root + "/Manifest") { player, output, screen ->
                awaitOutput("at the start", player, output, 15.seconds) {
                    val pictures = screen.pictures.filter { it.ptsMicros in 0L..3_000_000L }
                    output.nonSilentFrames.get() >= 24_000 && pictures.size >= 15
                }
                val firstGeneration = screen.pictures.last().generation
                withTimeout(15.seconds) { player.seek(24.seconds, SeekMode.Precise) }
                awaitOutput("after the seek to 24 s", player, output, 15.seconds) {
                    screen.pictures.count { it.generation != firstGeneration && it.ptsMicros in 24_000_000L..27_000_000L } >= 15
                }
                val after = screen.pictures.filter { it.generation != firstGeneration }
                assertTrue(after.first().ptsMicros in 24_000_000L..24_100_000L, "the first picture after the seek was at ${after.first().ptsMicros} us")
                awaitOutput("at the end", player, output, 15.seconds) { player.state.value.status == PlaybackStatus.Ended }
                val last = screen.pictures.maxOf { it.ptsMicros }
                assertTrue(last >= 29_900_000L, "the last picture shown was at $last us of 30 s")
                val lastSound = File(media, "QualityLevels(96000)").list().orEmpty()
                    .mapNotNull { Regex("""Fragments\(audio=(\d+)\)""").matchEntire(it)?.groupValues?.get(1)?.toLong() }.max()
                assertTrue(server.asked.any { it == "QualityLevels(96000)/Fragments(audio=$lastSound)" }, "the last sound fragment was never read: ${server.asked}")
            }
        }
    }

    /**
     * A live manifest that lists five fragments of each stream, one more every two seconds as the
     * oldest leaves, from the fixture's own fragments. The player starts in the first window and
     * plays pictures that only the third manifest or a later one lists.
     */
    @Test
    fun aLiveManifestWhoseWindowMovesKeepsPlayingAcrossTwoReloads() = runBlocking {
        val manifests = CopyOnWriteArrayList<Int>()
        LiveServer(media, manifests).use { server ->
            playing(server.root + "/live/Manifest") { player, output, screen ->
                awaitOutput("in the live window", player, output, 30.seconds) {
                    screen.pictures.any { it.ptsMicros >= 10_100_000L }
                }
                assertTrue(manifests.size >= 3, "the manifest was fetched ${manifests.size} times")
                assertTrue(manifests.first() < 6, "the first manifest already listed the sixth fragment")
                assertEquals(PlaybackStatus.Playing, player.state.value.status)
                val shown = screen.pictures.map { it.ptsMicros }
                assertTrue(shown.zipWithNext().all { (a, b) -> b > a }, "the pictures went back in time across a reload")
            }
        }
    }

    private suspend fun playing(address: String, check: suspend (KitePlayer, CapturingOutput, CapturingScreen) -> Unit) {
        val client = HttpClient()
        val resolver = KtorMediaIoResolver(
            client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0),
        )
        val output = CapturingOutput()
        val screen = CapturingScreen()
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(ObservedBackend(), output),
                network = NetworkConfig(ioResolver = resolver),
                hardwareDecode = HwdecPolicy.Off,
                buffer = BufferPolicy(totalDuration = 4.seconds, stallTimeout = 10.seconds),
                progressInterval = 20.milliseconds,
            ),
        )
        try {
            withTimeout(15.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem(address))
            }
            assertTrue(player.state.value.tracks.all.any { it.kind == TrackKind.Video }, "no video track")
            assertTrue(player.state.value.tracks.all.any { it.kind == TrackKind.Audio }, "no audio track")
            player.play()
            check(player, output, screen)
        } finally {
            try {
                withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
            } finally {
                try {
                    output.close()
                } finally {
                    try {
                        screen.close()
                    } finally {
                        try {
                            resolver.close()
                        } finally {
                            client.close()
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitOutput(phase: String, player: KitePlayer, output: CapturingOutput, limit: Duration, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(limit) {
            while (true) {
                output.failure.get()?.let { throw AssertionError("the sound device failed $phase", it) }
                check(player.state.value.error == null) { "the player failed $phase: ${player.state.value.error}" }
                if (ready()) break
                delay(10)
            }
            true
        }
        assertTrue(reached == true, "the player did not get there $phase: ${player.state.value}, ${player.progress.value}")
    }

    /**
     * The fixture's files, and at `live/Manifest` a live manifest over them. Its window ends at the
     * third fragment at the first request, and one fragment later for every two seconds since. It
     * lists the five fragments of each stream before its end. [manifests] gets the end of each window served.
     */
    private class LiveServer(private val media: File, private val manifests: MutableList<Int>) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool { task -> Thread(task, "smooth-live-http").apply { isDaemon = true } }
        private var startedAt: Long? = null
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val path = exchange.requestURI.path.removePrefix("/")
                    val body = if (path == "live/Manifest") {
                        val started = synchronized(this@LiveServer) { startedAt ?: System.nanoTime().also { startedAt = it } }
                        val end = minOf(15, 3 + ((System.nanoTime() - started) / 2_000_000_000L).toInt())
                        manifests += end
                        liveManifest(File(media, "Manifest").readText(), (end - 5).coerceAtLeast(0), end).encodeToByteArray()
                    } else {
                        File(media, path.removePrefix("live/")).takeIf { it.isFile }?.readBytes()
                    }
                    if (body == null) {
                        exchange.sendResponseHeaders(404, -1)
                        return@createContext
                    }
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
            executor = this@LiveServer.executor
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}"

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "the HTTP fixture executor did not stop" }
        }

        /** [manifest] made live, listing the fragments [from] to [until] of each stream with their starts. */
        private fun liveManifest(manifest: String, from: Int, until: Int): String {
            val chunk = Regex("""<c n="(\d+)"(?: t="(\d+)")? d="(\d+)" />\n""")
            val streams = Regex("""(<StreamIndex [^>]*>\n(?:<QualityLevel [^\n]*\n)*)((?:<c [^\n]*\n)*)</StreamIndex>""")
            val live = streams.replace(manifest) { stream ->
                var start = 0L
                val listed = chunk.findAll(stream.groupValues[2]).mapIndexedNotNull { index, c ->
                    c.groupValues[2].takeIf { it.isNotEmpty() }?.let { start = it.toLong() }
                    val duration = c.groupValues[3].toLong()
                    val line = "<c t=\"$start\" d=\"$duration\" />\n".takeIf { index in from until until }
                    start += duration
                    line
                }.joinToString("")
                stream.groupValues[1] + listed + "</StreamIndex>"
            }
            return live.replace(Regex("""Duration="\d+""""), """Duration="0" IsLive="TRUE" DVRWindowLength="100000000" LookAheadFragmentCount="2"""")
        }
    }
}
