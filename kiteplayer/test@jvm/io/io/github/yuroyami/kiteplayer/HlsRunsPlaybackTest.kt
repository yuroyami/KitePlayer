package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.ktor.client.HttpClient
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** HLS stream runs through the whole player, with real FFmpeg and a local HTTP server (#621). */
class HlsRunsPlaybackTest {

    /**
     * An HLS stream whose advertisement is in HEVC, between two stretches in H.264, plays through as
     * one item of 16 seconds: the position runs on across both joins, the advertisement's segments
     * are read, and Ended comes once. The stream used to end where the advertisement starts.
     */
    @Test
    fun anHlsStreamWithAnAdInAnotherCodecPlaysThrough() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "ad-break-hevc.m3u8").isFile },
            "testmedia/hls/ad-break-hevc.m3u8 is missing; run scripts/testmedia.sh",
        )
        FixtureServer(media).use { server ->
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
                    buffer = BufferPolicy(totalDuration = 4.seconds, stallTimeout = 10.seconds),
                    progressInterval = 20.milliseconds,
                ),
            )
            val events = java.util.concurrent.CopyOnWriteArrayList<PlayerEvent>()
            val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            try {
                watching.launch { player.events.collect { events += it } }
                withTimeout(15.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/ad-break-hevc.m3u8"))
                }
                assertEquals(16.0, assertNotNull(player.state.value.duration).inWholeMilliseconds / 1000.0, 0.5, "the item is as long as its three runs")
                withTimeout(15.seconds) { player.seek(5.seconds, SeekMode.Precise) }
                player.play()
                awaitOutput("into the advertisement", player, output) { player.position() >= 7.seconds }
                assertTrue(server.asked.any { it.startsWith("ad-hevc-") && it.endsWith(".m4s") }, "no HEVC picture was read: ${server.asked}")
                awaitOutput("after the advertisement", player, output) { player.position() >= 11.seconds }
                assertEquals(PlaybackStatus.Playing, player.state.value.status)

                withTimeout(15.seconds) { player.seek(14.seconds, SeekMode.Precise) }
                awaitOutput("at the end", player, output) { player.state.value.status == PlaybackStatus.Ended }
                assertEquals(1, events.count { it is PlayerEvent.Ended }, "one Ended, after the last run")
                assertEquals(1, events.count { it is PlayerEvent.Opened }, "one item")
                val skipped = events.filterIsInstance<PlayerEvent.Warning>().map { it.warning }
                    .filter { it is PlaybackWarning.StreamRunSkipped || it is PlaybackWarning.SegmentSkipped }
                assertEquals(emptyList(), skipped, "a part of the stream was left out")
            } finally {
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
    }

    /**
     * A live HLS stream with two variants plays on into an advertisement in HEVC that a reload adds
     * (#621). The H.264 run ends where the advertisement starts, the player opens the advertisement's
     * run by its key and then the run after it, with the position running on and nothing left out.
     * The stream used to stop at the advertisement's map. A live stream that stops growing waits
     * inside the read for ever, so a watchdog interrupts the source at its deadline.
     */
    @Test
    fun aLiveHlsStreamPlaysOnIntoAnAdInAnotherCodecThatAReloadAdds() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "ad-break-hevc.m3u8").isFile },
            "testmedia/hls/ad-break-hevc.m3u8 is missing; run scripts/testmedia.sh",
        )
        // For its first 3 seconds the stream lists its first 6 seconds only, and then all of it, with no end.
        val master = File(media, "ad-break-hevc.m3u8").readText().replace("ad-break-hevc-", "live-hevc-")
        val since = java.util.concurrent.atomic.AtomicLong()
        FixtureServer(media) { path ->
            when {
                path == "live-hevc.m3u8" -> master.encodeToByteArray()
                path.startsWith("live-hevc-") -> {
                    val whole = File(media, path.replace("live-hevc-", "ad-break-hevc-")).readText()
                        .replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "").replace("#EXT-X-ENDLIST\n", "")
                    since.compareAndSet(0L, System.nanoTime())
                    val early = System.nanoTime() - since.get() < 3_000_000_000L
                    (if (early) whole.substringBefore("#EXT-X-DISCONTINUITY") else whole).encodeToByteArray()
                }
                else -> null
            }
        }.use { server ->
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
                    buffer = BufferPolicy(totalDuration = 4.seconds, stallTimeout = 20.seconds),
                    progressInterval = 20.milliseconds,
                ),
            )
            val events = java.util.concurrent.CopyOnWriteArrayList<PlayerEvent>()
            val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            var timedOut = false
            val watchdog = watching.launch {
                delay(90_000)
                timedOut = true
                backend.source.get()?.interrupt()
            }
            try {
                watching.launch { player.events.collect { events += it } }
                withTimeout(30.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/live-hevc.m3u8"))
                }
                player.play()
                var last = kotlin.time.Duration.ZERO
                var backwards = 0
                val after = withTimeoutOrNull(60.seconds) {
                    while (true) {
                        check(player.state.value.error == null) { "player failed: ${player.state.value.error}" }
                        val now = player.position()
                        if (now < last - 100.milliseconds) backwards++
                        last = maxOf(last, now)
                        if (now >= 11.seconds && player.state.value.status == PlaybackStatus.Playing) break
                        delay(20)
                    }
                    true
                }
                assertTrue(after == true && !timedOut, "the stream did not play past the advertisement: ${player.state.value}, ${player.progress.value}, asked ${server.asked}")
                assertTrue(server.asked.any { it.startsWith("ad-hevc-") && it.endsWith(".m4s") }, "no HEVC picture was read: ${server.asked}")
                assertTrue(server.asked.any { it.matches(Regex("ladder-[01]-3\\.m4s")) }, "the run after the advertisement was not read: ${server.asked}")
                assertEquals(0, backwards, "the position stepped back at a join")
                assertEquals(1, events.count { it is PlayerEvent.Opened }, "one item")
                assertEquals(0, events.count { it is PlayerEvent.Ended }, "the item goes on")
                val skipped = events.filterIsInstance<PlayerEvent.Warning>().map { it.warning }
                    .filter { it is PlaybackWarning.StreamRunSkipped || it is PlaybackWarning.SegmentSkipped }
                assertEquals(emptyList(), skipped, "a part of the stream was left out")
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
    }

    private suspend fun awaitOutput(phase: String, player: KitePlayer, output: CapturingOutput, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(20.seconds) {
            while (true) {
                output.failure.get()?.let { throw AssertionError("the sound device failed $phase", it) }
                check(player.state.value.error == null) { "player failed $phase: ${player.state.value.error}" }
                if (ready()) break
                delay(10)
            }
            true
        }
        assertTrue(reached == true, "the player did not get $phase: ${player.state.value}, ${player.progress.value}")
    }
}
