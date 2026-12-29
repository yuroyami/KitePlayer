package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A live HLS stream seeks back inside the window of segments its playlist lists, and returns to the
 * live edge (#677). The server lists thirty two second segments, sixty seconds, and moves the list
 * on with the wall clock, as a live encoder's playlist does. The whole player plays it: real HTTP,
 * FFmpeg and the engine, with a silent clock-paced sound device. A live stream that stops growing
 * waits inside the read for ever, so a watchdog interrupts the source at its deadline.
 */
class LiveWindowPlaybackTest {

    @Test
    fun aLiveHlsStreamSeeksBackInsideItsWindowAndReturnsToTheEdge() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "live-74.ts").isFile },
            "testmedia/hls/live-74.ts is missing; run scripts/testmedia.sh",
        )
        // The stream has been on the air for a minute when the test starts, so the window is full.
        val onAir = System.nanoTime() - 60_000_000_000L
        val playlists = java.util.concurrent.atomic.AtomicInteger()
        FixtureServer(media) { path ->
            if (path != "live.m3u8") return@FixtureServer null
            playlists.incrementAndGet()
            val edge = ((System.nanoTime() - onAir) / 2_000_000_000L).toInt().coerceAtMost(SEGMENTS)
            val first = (edge - WINDOW).coerceAtLeast(0)
            buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n")
                append("#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n')
                for (segment in first until edge) append("#EXTINF:2.000000,\nlive-").append(segment).append(".ts\n")
            }.encodeToByteArray()
        }.use { server -> seekBackAndReturnToTheEdge(server, "live.m3u8", windowLength = 60.seconds) }
    }

    /** #1891: the stream then held one segment, and stopped every two seconds for as long as it played. */
    @Test
    fun aLiveStreamThatRanDryPlaysOnWithAReserve() = runBlocking<Unit> {
        val media = requireTestMedia(
            sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") }, File("testmedia/hls"), File("../testmedia/hls"))
                .filterNotNull().firstOrNull { File(it, "live-74.ts").isFile },
            "testmedia/hls/live-74.ts is missing; run scripts/testmedia.sh",
        )
        val onAir = System.nanoTime() - 20_000_000_000L
        fun edge() = ((System.nanoTime() - onAir) / 2_000_000_000L).toInt().coerceAtMost(SEGMENTS)
        val missing = setOf(13, 14, 15)
        FixtureServer(media) { path ->
            if (path != "live.m3u8") return@FixtureServer null
            val first = (edge() - 6).coerceAtLeast(0)
            buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n')
                for (segment in first until edge()) append("#EXTINF:2.000000,\n${if (segment in missing) "gone" else "live"}-").append(segment).append(".ts\n")
            }.encodeToByteArray()
        }.use { server ->
            val client = HttpClient()
            val resolver = KtorMediaIoResolver(client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0))
            val output = CapturingOutput()
            val player = KitePlayer.create(
                PlayerConfig(backends = Backends(ObservedBackend(), output), network = NetworkConfig(ioResolver = resolver), hardwareDecode = HwdecPolicy.Off),
            )
            val watching = CoroutineScope(Dispatchers.Default)
            val stops = java.util.concurrent.CopyOnWriteArrayList<Double>()
            try {
                withTimeout(30.seconds) { player.open(MediaItem("${server.root}/live.m3u8")) }
                player.play()
                withTimeout(30.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
                watching.launch {
                    player.state.collect { if (it.status == PlaybackStatus.Buffering) stops += (System.nanoTime() - onAir) / 1e9 }
                }
                delay(50.seconds)
                println("a live stream with two missing segments stopped at $stops")
                assertTrue(stops.isNotEmpty(), "the missing segments did not run the stream dry, so this proves nothing")
                assertTrue(stops.size <= 2, "the stream stopped at $stops")
                assertTrue(player.state.value.status == PlaybackStatus.Playing, "${player.state.value}")
            } finally {
                watching.cancel()
                withTimeout(10.seconds) { player.closeAndAwait() }
                output.close()
                resolver.close()
                client.close()
            }
        }
    }

    /**
     * The same through the DASH reader's stand-in playlist (#677): a dynamic presentation whose
     * segments become available with the wall clock, and a time shift buffer of 36 seconds.
     */
    @Test
    fun aLiveDashStreamSeeksBackInsideItsWindowAndReturnsToTheEdge() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "dash") },
                File("testmedia/dash"),
                File("../testmedia/dash"),
            ).filterNotNull().firstOrNull { File(it, "separate.mpd").isFile },
            "testmedia/dash/separate.mpd is missing; run scripts/testmedia.sh",
        )
        // Seventy seconds of segments, of which thirty six are available when the test starts.
        val start = java.time.Instant.now().minusSeconds(38)
        val live = File(media, "separate.mpd").readText().replace(
            Regex("""type="static"\s+mediaPresentationDuration="[^"]*""""),
            """type="dynamic" availabilityStartTime="$start" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT36S"""",
        )
        assertTrue("dynamic" in live, "the fixture manifest did not turn live")
        FixtureServer(media) { path ->
            if (path == "live-separate.mpd") live.encodeToByteArray() else null
        }.use { server -> seekBackAndReturnToTheEdge(server, "live-separate.mpd", windowLength = 36.seconds) }
    }

    /**
     * Plays the live stream at [path] from the edge, checks its window of about [windowLength], seeks
     * back twenty seconds inside it, plays on, and goes back to the live edge.
     */
    @Test
    fun aSeekPastAnAdvertisementWithAnEarlierClockPlaysOn() = seekPastAChangeOfClock(first = 1_000, second = 10)

    @Test
    fun aSeekPastAnAdvertisementWithALaterClockPlaysOn() = seekPastAChangeOfClock(first = 10, second = 1_000)

    /** Each part of a channel with advertisements counts on a clock of its own, here from [first] and from [second] seconds. */
    private fun seekPastAChangeOfClock(first: Int, second: Int) = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("kite-clocks").toFile()
        for ((name, clock) in listOf("one" to first, "two" to second)) {
            val made = try {
                ProcessBuilder(
                    "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=160x90:r=25:d=60", "-f", "lavfi", "-i", "sine=d=60:r=48000",
                    "-c:v", "libx264", "-g", "50", "-keyint_min", "50", "-sc_threshold", "0", "-bf", "0", "-c:a", "aac", "-output_ts_offset", "$clock",
                    "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_segment_filename", "${folder.path}/$name-%d.ts", "${folder.path}/$name.m3u8",
                ).redirectErrorStream(true).start().waitFor() == 0
            } catch (_: java.io.IOException) {
                false
            }
            requireTestMedia(made, "ffmpeg made no segments")
        }
        // The second part starts at segment 20, and the edge is two segments before it when the test starts.
        val onAir = System.nanoTime() - 36_000_000_000L
        FixtureServer(folder) { path ->
            if (path != "live.m3u8") return@FixtureServer null
            val edge = ((System.nanoTime() - onAir) / 2_000_000_000L).toInt().coerceAtMost(49)
            buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:").append(edge - 12).append('\n')
                for (segment in edge - 12 until edge) {
                    if (segment == 20) append("#EXT-X-DISCONTINUITY\n")
                    append("#EXTINF:2.000000,\n").append(if (segment < 20) "one-$segment.ts" else "two-${segment - 20}.ts").append('\n')
                }
            }.encodeToByteArray()
        }.use { server ->
            val client = HttpClient()
            val resolver = KtorMediaIoResolver(client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0))
            val screen = CapturingScreen()
            val player = KitePlayer.create(
                PlayerConfig(
                    backends = Backends(ObservedBackend(), CapturingOutput()), network = NetworkConfig(ioResolver = resolver),
                    hardwareDecode = HwdecPolicy.Off, progressInterval = 20.milliseconds,
                ),
            )
            try {
                withTimeout(60.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/live.m3u8"))
                    // Three segments before the edge of a list of 24 seconds.
                    val opened = 18.seconds
                    val began = System.nanoTime()
                    player.play()
                    // The list starts 24 seconds before the edge, so the second part starts 28 seconds into it.
                    while (player.position() < 34.seconds) delay(50)
                    val before = player.position()
                    val passed = (System.nanoTime() - began) / 1_000_000_000.0
                    assertTrue((before - opened).inWholeMilliseconds / 1000.0 - passed in -4.0..1.0, "from $opened to $before in $passed s")
                    withTimeout(8.seconds) { player.seek(before - 3.seconds) }
                    val shown = screen.pictures.size
                    val landed = player.position()
                    assertTrue(landed - (before - 3.seconds) in (-1).seconds..2.seconds, "sought from $before and landed at $landed")
                    delay(3_000)
                    assertTrue(screen.pictures.size - shown > 40, "${screen.pictures.size - shown} pictures in 3 s")
                    assertTrue(player.position() - landed in 1.seconds..5.seconds, "from $landed to ${player.position()}")
                    val window = assertNotNull(player.progress.value.liveWindow)
                    assertTrue(player.position() in window.start..window.edge && window.edge - window.start > 15.seconds, "${player.position()} in $window")
                    // Back into the part before, which counts on the first clock.
                    player.seek(27.seconds)
                    assertTrue(player.position() in 26.seconds..29.seconds, "sought to 27 s and landed at ${player.position()}")
                    player.seekToLiveEdge()
                    delay(1_000)
                    val live = assertNotNull(player.progress.value.liveWindow)
                    assertTrue(live.edge - player.position() in 0.seconds..12.seconds, "${player.position()} at the edge of $live")
                }
            } finally {
                withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
                resolver.close()
                client.close()
                folder.deleteRecursively()
            }
        }
    }

    private suspend fun seekBackAndReturnToTheEdge(server: FixtureServer, path: String, windowLength: Duration) {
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
        val watching = CoroutineScope(Dispatchers.Default)
        var timedOut = false
        val watchdog = watching.launch {
            delay(100_000)
            timedOut = true
            backend.source.get()?.interrupt()
        }
        try {
            withTimeout(30.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem("${server.root}/$path"))
            }
            player.play()
            // Joined near the edge, inside the window the stream lists.
            val joined = awaitProgress("after the open", player) { it.liveWindow != null && it.position > Duration.ZERO && player.state.value.status == PlaybackStatus.Playing }
            val window = assertNotNull(joined.liveWindow)
            assertTrue(player.state.value.seekable, "a live stream with a window is not shown as seekable")
            assertTrue(window.edge - window.start in windowLength - 4.seconds..windowLength + 2.seconds, "the window is $window")
            assertTrue(joined.position in window.start..window.edge, "the position ${joined.position} is outside $window")
            // A new title moves no time (#1102).
            val beforeTitle = player.position()
            player.setItemDetails("another title", artist = null, album = null)
            assertTrue(player.position() - beforeTitle in (-1).seconds..1.seconds, "the position moved from $beforeTitle to ${player.position()}")
            assertTrue(window.edge - joined.position < 10.seconds, "the open did not join near the edge: ${joined.position} in $window")

            // A reload moves the window on.
            val moved = awaitProgress("as the playlist reloads", player) { (it.liveWindow?.start ?: Duration.ZERO) > window.start }
            assertTrue(assertNotNull(moved.liveWindow).edge > window.edge, "the edge did not move: ${moved.liveWindow} after $window")

            // Twenty seconds back lands within one segment of the target and plays on from there.
            val before = player.position()
            val target = before - 20.seconds
            val asked = server.asked.size
            withTimeout(30.seconds) { player.seek(target) }
            val landed = player.position()
            assertTrue(landed - target in (-2).seconds..2.seconds, "the seek to $target landed at $landed")
            val heard = output.nonSilentFrames.get()
            val played = awaitProgress("after the seek back", player) {
                it.position >= target + 2.seconds && player.state.value.status == PlaybackStatus.Playing &&
                    output.nonSilentFrames.get() - heard >= 48_000
            }
            assertTrue(played.position < before, "the position ${played.position} did not go back from $before")
            val behind = assertNotNull(played.liveWindow)
            assertTrue(played.position in behind.start..behind.edge, "the position ${played.position} is outside $behind")
            // The segments from the target on were read again.
            val newRequests = server.asked.drop(asked).filter { it != path }
            assertTrue(newRequests.isNotEmpty(), "no segment was read after the seek")

            // Back to the live edge, where a fresh open starts: three segments from the edge.
            withTimeout(30.seconds) { player.seekToLiveEdge() }
            val live = awaitProgress("at the live edge", player) {
                player.state.value.status == PlaybackStatus.Playing && it.position > played.position + 10.seconds
            }
            val edgeWindow = assertNotNull(live.liveWindow)
            assertTrue(edgeWindow.edge - live.position <= 8.seconds, "the position ${live.position} is not near the edge of $edgeWindow")
            assertTrue(!timedOut, "the watchdog ended the stream")
            assertTrue(player.state.value.error == null, "the player failed: ${player.state.value.error}")
            println("live window $window, sought from $before to $landed, back at the edge at ${live.position} of $edgeWindow")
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

    private suspend fun awaitProgress(phase: String, player: KitePlayer, ready: (Progress) -> Boolean): Progress {
        var last: Progress? = null
        val reached = withTimeoutOrNull(30.seconds) {
            while (true) {
                check(player.state.value.error == null) { "player failed $phase: ${player.state.value.error}" }
                val now = player.progress.value
                last = now
                if (ready(now)) return@withTimeoutOrNull now
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        return reached ?: fail("not reached $phase: ${player.state.value.status}, $last")
    }

    private companion object {
        /** The segments the fixture has, two seconds each. */
        const val SEGMENTS = 75

        /** The segments the playlist lists at once. */
        const val WINDOW = 30
    }
}
