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
    fun anHlsStreamWithAnAdInAnotherCodecPlaysThrough() = playsThroughTheAd("ad-break-hevc.m3u8")

    /**
     * An MPEG-TS stream whose picture changes from H.264 at 320x180 to HEVC at 480x270 at a
     * discontinuity, on the same PID, plays through as one item of 8 seconds (#1020): the picture
     * changes codec and size, the position runs on, and Ended comes once. FFmpeg kept the HEVC
     * packets on the H.264 stream, and the picture froze on the last H.264 frame.
     */
    @Test
    fun anMpegTsStreamWhosePictureChangesCodecPlaysThrough() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "codec-change.m3u8").isFile },
            "testmedia/hls/codec-change.m3u8 is missing; run scripts/testmedia.sh",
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
                    player.open(MediaItem("${server.root}/codec-change.m3u8"))
                }
                assertEquals(8.0, assertNotNull(player.state.value.duration).inWholeMilliseconds / 1000.0, 0.5, "the item is as long as its two runs")
                player.play()
                awaitOutput("into the HEVC half", player, output) { player.position() >= 6.seconds }
                awaitOutput("at the end", player, output) { player.state.value.status == PlaybackStatus.Ended }
                val sizes = screen.pictures.groupingBy { it.size }.eachCount()
                assertTrue((sizes[VideoSize(320, 180)] ?: 0) >= 90, "the H.264 half was not shown at its size: $sizes")
                assertTrue((sizes[VideoSize(480, 270)] ?: 0) >= 90, "the HEVC half was not shown at its size: $sizes")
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

    /** The same with the stream's first variant opened alone, as a media playlist with no master (#1017). */
    @Test
    fun aMediaPlaylistWithAnAdInAnotherCodecPlaysThrough() = playsThroughTheAd("ad-break-hevc-0.m3u8")

    private fun playsThroughTheAd(name: String) = runBlocking {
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
                    player.open(MediaItem("${server.root}/$name"))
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

    /**
     * A live HLS stream whose subtitle playlist lists 16 seconds and never marks the advertisement
     * ends with NotMedia at the part before it (#1022). The stream used to wait there in Buffering.
     */
    @Test
    fun aLiveSubtitlePlaylistThatNeverMarksTheAdEndsTheStream() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "ad-break-hevc.m3u8").isFile },
            "testmedia/hls/ad-break-hevc.m3u8 is missing; run scripts/testmedia.sh",
        )
        val master = File(media, "ad-break-hevc.m3u8").readText().replace("ad-break-hevc-", "live-hevc-")
            .replace("#EXT-X-VERSION:7\n", "#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"en\",DEFAULT=YES,AUTOSELECT=YES,URI=\"live-subs.m3u8\"\n")
            .replace("mp4a.40.2\"", "mp4a.40.2\",SUBTITLES=\"subs\"")
        val subs = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" + (0 until 8).joinToString("") { "#EXTINF:2.000000,\nsubs-$it.vtt\n" }
        val since = java.util.concurrent.atomic.AtomicLong()
        FixtureServer(media) { path ->
            when {
                path == "live-hevc.m3u8" -> master.encodeToByteArray()
                path == "live-subs.m3u8" -> subs.encodeToByteArray()
                path.startsWith("subs-") -> "WEBVTT\n\n00:00:00.500 --> 00:00:01.500\nline\n".encodeToByteArray()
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
            val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            // A live stream that stops growing waits inside the read for ever.
            val watchdog = watching.launch {
                delay(60_000)
                backend.source.get()?.interrupt()
            }
            try {
                withTimeout(30.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/live-hevc.m3u8"))
                }
                player.play()
                var furthest = kotlin.time.Duration.ZERO
                val error = withTimeoutOrNull(40.seconds) {
                    while (player.state.value.error == null) {
                        furthest = maxOf(furthest, player.position())
                        delay(20)
                    }
                    player.state.value.error
                }
                assertTrue(server.asked.any { it.startsWith("subs-") }, "the subtitles were not read: ${server.asked}")
                assertTrue(error is PlaybackError.NotMedia, "the stream did not end with NotMedia: $error, ${player.state.value}, at $furthest")
                // The error comes when the reads reach the end of the part, before the buffer plays out.
                assertTrue(furthest >= 1.seconds, "the first part did not play: $furthest")
                assertTrue(server.asked.none { it.startsWith("ad-hevc-") && it.endsWith(".m4s") }, "a segment of the advertisement was read: ${server.asked}")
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

    /**
     * A live HLS stream with a correct live subtitle playlist plays on into an advertisement in
     * HEVC (#1022). FFmpeg does not reload the subtitle playlist past the held variant, so the
     * switch reads it again itself. The stream used to wait at the advertisement for ever.
     */
    @Test
    fun aLiveStreamWithACorrectSubtitlePlaylistPlaysIntoTheAd() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "ad-break-hevc.m3u8").isFile },
            "testmedia/hls/ad-break-hevc.m3u8 is missing; run scripts/testmedia.sh",
        )
        val master = File(media, "ad-break-hevc.m3u8").readText().replace("ad-break-hevc-", "live-hevc-")
            .replace("#EXT-X-VERSION:7\n", "#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"en\",DEFAULT=NO,AUTOSELECT=NO,URI=\"live-subs.m3u8\"\n")
            .replace("mp4a.40.2\"", "mp4a.40.2\",SUBTITLES=\"subs\"")
        // The same parts and durations as the variant: 3 x 2 s, the advertisement of 2 x 2 s, then 3 x 2 s.
        fun cue(n: Int) = "#EXTINF:2.000000,\nsubs-$n.vtt\n"
        val before = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" + (0..2).joinToString("") { cue(it) }
        val whole = before + "#EXT-X-DISCONTINUITY\n" + (3..4).joinToString("") { cue(it) } + "#EXT-X-DISCONTINUITY\n" + (5..7).joinToString("") { cue(it) }
        val since = java.util.concurrent.atomic.AtomicLong()
        val early = { since.compareAndSet(0L, System.nanoTime()); System.nanoTime() - since.get() < 3_000_000_000L }
        FixtureServer(media) { path ->
            when {
                path == "live-hevc.m3u8" -> master.encodeToByteArray()
                path == "live-subs.m3u8" -> (if (early()) before else whole).encodeToByteArray()
                path.startsWith("subs-") -> "WEBVTT\n\n00:00:00.500 --> 00:00:01.500\nline\n".encodeToByteArray()
                path.startsWith("live-hevc-") -> {
                    val text = File(media, path.replace("live-hevc-", "ad-break-hevc-")).readText()
                        .replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "").replace("#EXT-X-ENDLIST\n", "")
                    (if (early()) text.substringBefore("#EXT-X-DISCONTINUITY") else text).encodeToByteArray()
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
            val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            // A live stream that stops growing waits inside the read for ever.
            val watchdog = watching.launch {
                delay(60_000)
                backend.source.get()?.interrupt()
            }
            try {
                withTimeout(30.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/live-hevc.m3u8"))
                }
                player.play()
                val reached = withTimeoutOrNull(40.seconds) {
                    while (player.position() < 9.seconds) {
                        check(player.state.value.error == null) { "player failed: ${player.state.value.error}" }
                        delay(20)
                    }
                    true
                }
                val asked = server.asked.toList()
                println("HlsRunsPlaybackTest: live-subs.m3u8 read ${asked.count { it == "live-subs.m3u8" }} times, the variant ${asked.count { it.startsWith("live-hevc-") }} times")
                assertTrue(reached == true, "the stream did not play into the advertisement: ${player.state.value.status} at ${player.position()}")
                assertTrue(asked.any { it.startsWith("ad-hevc-") && it.endsWith(".m4s") }, "no segment of the advertisement was read: $asked")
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
