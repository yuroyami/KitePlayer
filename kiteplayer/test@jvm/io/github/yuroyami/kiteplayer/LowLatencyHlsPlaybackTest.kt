package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A low-latency HLS stream plays near its PART-HOLD-BACK (#458). [LowLatencyHlsServer] publishes
 * 333 ms fMP4 parts at the pace they play and blocks a reload until the part it asks for exists.
 * The whole player plays it over real HTTP, with a silent clock-paced sound device, and its
 * distance from the live edge the playlist lists must settle within three parts of the 1 second
 * PART-HOLD-BACK, with no part read twice. The open itself takes a second or two here, which the
 * live catch-up wins back. The same media as a plain live playlist plays as it
 * always did: three segments behind its edge, with no blocking reload asked. A live stream that
 * stops growing waits inside the read for ever, so a watchdog interrupts the source at its deadline.
 */
class LowLatencyHlsPlaybackTest {

    @Test
    fun aLowLatencyStreamPlaysNearItsPartHoldBack() = runBlocking {
        LowLatencyHlsServer(parts(), lowLatency = true, history = HISTORY).use { server ->
            val distances = distancesFromTheEdge(server)
            // The last five seconds, after a slow start has been caught up.
            val last = distances.takeLast(50)
            val settled = last.sorted()[last.size / 2]
            val part = server.partTarget.seconds
            println(
                "low-latency distance from the edge: first ${distances.first()}, settled at $settled, " +
                    "from ${last.min()} to ${last.max()} over the last five seconds",
            )
            assertTrue(
                (settled - LowLatencyHlsServer.PART_HOLD_BACK.seconds).absoluteValue <= part * 3,
                "the distance from the live edge settled at $settled, not within three parts of ${LowLatencyHlsServer.PART_HOLD_BACK} s",
            )
            val twice = server.partRequests().groupingBy { it }.eachCount().filterValues { it > 1 }
            assertTrue(twice.isEmpty(), "parts were read more than once: $twice")
            assertTrue(server.partRequests().isNotEmpty(), "no part was read")
            val playlists = server.asked.filter { it.startsWith("live.m3u8") }
            assertTrue(playlists.drop(1).all { "_HLS_msn=" in it }, "a reload did not block: $playlists")
        }
    }

    /** A server may drop a part it announced, and the parts after it must still be read early (#1089). */
    @Test
    fun aRefusedEarlyRequestDoesNotStopTheStream() = runBlocking {
        LowLatencyHlsServer(parts(), lowLatency = true, history = HISTORY, refusedEarly = 1).use { server ->
            distancesFromTheEdge(server)
            val refused = server.refused.single()
            val after = server.partRequests().map { it.removePrefix("p").removeSuffix(".m4s").toInt() }.filter { it > refused }
            assertTrue(after.toSet().size >= 60, "after part $refused was refused, only ${after.toSet().size} parts were read")
        }
    }

    /**
     * A reader that stops for longer than the server lists parts for, as a paused player's does.
     * The newest segment was known in parts and is listed whole afterwards, and the parts not seen
     * must not leave a hole in the picture (#1196). Read below the player, which may drop late pictures.
     */
    @Test
    fun aPauseLeavesNoHoleInTheStream() = runBlocking {
        LowLatencyHlsServer(parts(), lowLatency = true, history = HISTORY, window = 30).use { server ->
            HttpClient().use { client ->
                val reader = checkNotNull(KtorMediaIoResolver(client).resolve("${server.root}/live.m3u8"))
                val source = KiteFFmpegMediaBackend().open(MediaItem("${server.root}/live.m3u8", io = { reader }), OpenContext()).source
                try {
                    val video = source.streams.first { it.kind == TrackKind.Video }.index
                    source.selectStreams(setOf(video))
                    val times = ArrayList<Long>()
                    var stopped = false
                    withTimeout(60.seconds) {
                        while (times.isEmpty() || times.max() < 25_000_000) {
                            val packet = source.readPacket() ?: break
                            packet.use { it.pts?.let { pts -> times += pts.micros } }
                            // In the middle of a segment, past the ones the server listed at the open.
                            if (!stopped && "p44.m4s" in server.partRequests()) {
                                stopped = true
                                delay(20.seconds)
                            }
                        }
                    }
                    assertTrue(server.asked.any { it.startsWith("seg-") }, "the stop was too short: ${server.asked}")
                    val holes = times.sorted().zipWithNext().filter { (one, next) -> next - one > 200_000 }
                    assertEquals(emptyList(), holes, "pictures are missing between these times after ${server.asked}")
                    assertEquals(times.size, times.toSet().size, "a picture came twice")
                } finally {
                    source.close()
                }
            }
        }
    }

    @Test
    fun aPlainLivePlaylistOfTheSameMediaPlaysAsBefore() = runBlocking {
        LowLatencyHlsServer(parts(), lowLatency = false, history = HISTORY).use { server ->
            val distances = distancesFromTheEdge(server)
            val settled = distances.sorted()[distances.size / 2]
            println("plain live distance from the edge: median $settled of ${distances.size} readings")
            // FFmpeg's own start, three two-second segments from the end, and no closer.
            assertTrue(settled in 4.seconds..8.seconds, "the plain stream played $settled from its edge")
            assertTrue(server.asked.none { "_HLS_" in it }, "the plain stream asked for a blocking reload: ${server.asked}")
            assertTrue(server.partRequests().isEmpty(), "the plain stream read parts: ${server.partRequests()}")
            assertEquals(emptyList(), server.asked.filter { it.startsWith("seg-") }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList())
        }
    }

    /** A seek back in the window is a replay, which plays at its own speed and keeps its distance (#1184). */
    @Test
    fun aSeekBackPlaysAtTheNormalSpeed() = runBlocking {
        LowLatencyHlsServer(parts(), lowLatency = true, history = 60).use { server ->
            val moved = playing(server) { player, _ ->
                delay(3.seconds)
                val target = player.position() - 10.seconds
                player.seek(target)
                withTimeout(20.seconds) { while (player.state.value.status != PlaybackStatus.Playing || player.position() <= target) delay(20) }
                delay(1.seconds)
                val from = player.position()
                val started = kotlin.time.TimeSource.Monotonic.markNow()
                delay(15.seconds)
                (player.position() - from) / started.elapsedNow()
            }
            println("a replay in a low-latency stream moved $moved seconds a second")
            assertTrue(moved in 0.97..1.03, "the replay played at $moved times the speed")
        }
    }

    /**
     * Plays [server]'s stream and reads its distance from the edge every 100 ms for 30 seconds from
     * the moment it plays. The live catch-up wins back a slow start at a tenth of a second each
     * second, so the first readings can be seconds further than the last.
     */
    private suspend fun distancesFromTheEdge(server: LowLatencyHlsServer): List<Duration> = playing(server) { player, output ->
        val distances = ArrayList<Duration>()
        repeat(300) {
            check(player.state.value.error == null) { "the player failed: ${player.state.value.error}" }
            val progress = player.progress.value
            val window = progress.liveWindow
            if (window != null && player.state.value.status == PlaybackStatus.Playing) distances += window.edge - progress.position
            delay(100)
        }
        assertTrue(distances.size >= 250, "the stream played for only ${distances.size} of 300 readings")
        assertTrue(output.nonSilentFrames.get() > 48_000, "the stream was not heard")
        distances
    }

    /** Runs [use] on a player that plays [server]'s stream. */
    private suspend fun <T> playing(server: LowLatencyHlsServer, use: suspend (KitePlayer, CapturingOutput) -> T): T {
        val client = HttpClient()
        val resolver = KtorMediaIoResolver(
            client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0),
        )
        val backend = ObservedBackend()
        val output = CapturingOutput()
        val screen = CapturingScreen()
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(backend, output),
                network = NetworkConfig(ioResolver = resolver),
                hardwareDecode = HwdecPolicy.Off,
                buffer = BufferPolicy(readyDuration = 300.milliseconds, readyPackets = 5, stallTimeout = 20.seconds),
                progressInterval = 20.milliseconds,
            ),
        )
        val watching = CoroutineScope(Dispatchers.Default)
        var timedOut = false
        val watchdog = watching.launch {
            delay(90_000)
            timedOut = true
            backend.source.get()?.interrupt()
        }
        try {
            withTimeout(30.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem("${server.root}/live.m3u8"))
            }
            player.play()
            awaitPlaying(player)
            val used = use(player, output)
            assertTrue(!timedOut, "the watchdog ended the stream")
            return used
        } finally {
            watchdog.cancel()
            watching.cancel()
            backend.source.get()?.interrupt()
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

    private suspend fun awaitPlaying(player: KitePlayer) {
        withTimeoutOrNull(30.seconds) {
            while (true) {
                check(player.state.value.error == null) { "the player failed: ${player.state.value.error}" }
                if (player.state.value.status == PlaybackStatus.Playing && player.progress.value.liveWindow != null) return@withTimeoutOrNull
                delay(20)
            }
        } ?: fail("the stream did not play: ${player.state.value.status}, ${player.progress.value}")
    }

    private fun parts(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "kiteplayer-ll-hls-parts")
        requireTestMedia(LowLatencyHlsServer.make(dir, seconds = 60), "no ffmpeg on PATH to make the low-latency parts")
        return dir
    }

    private companion object {
        /** The parts published when a test starts: ten seconds of them. */
        const val HISTORY = 30
    }
}
