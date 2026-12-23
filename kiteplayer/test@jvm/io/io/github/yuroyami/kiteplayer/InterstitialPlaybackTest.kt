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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An HLS interstitial through the whole player, with real FFmpeg and a local HTTP server (#1010).
 * The main content is the first variant of the ladder, twelve seconds of fMP4 at 640x360, with an
 * interstitial four seconds in whose asset is the four second advertisement of `testmedia`, at
 * 320x180. Both carry their sound as AAC at 48 kHz.
 */
class InterstitialPlaybackTest {

    /** The ladder's first variant, dated, with the interstitial after its second segment. */
    private fun mainPlaylist(media: File): String {
        val ladder = File(media, "ladder-0.m3u8").readText()
        return ladder.replace(
            "#EXT-X-PLAYLIST-TYPE:VOD\n",
            "#EXT-X-PLAYLIST-TYPE:VOD\n" +
                "#EXT-X-PROGRAM-DATE-TIME:2026-10-07T21:34:00.000Z\n" +
                "#EXT-X-DATERANGE:ID=\"ad-1\",CLASS=\"com.apple.hls.interstitial\"," +
                "START-DATE=\"2026-10-07T21:34:04.000Z\",DURATION=4,X-ASSET-URI=\"ad-0.m3u8\",X-RESUME-OFFSET=0\n",
        )
    }

    @Test
    fun theAdvertisementPlaysAtItsTimeAndTheMainContentResumesThere() = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") },
                File("testmedia/hls"),
                File("../testmedia/hls"),
            ).filterNotNull().firstOrNull { File(it, "ladder-0.m3u8").isFile && File(it, "ad-0.m3u8").isFile },
            "testmedia/hls/ladder-0.m3u8 or ad-0.m3u8 is missing; run scripts/testmedia.sh",
        )
        val playlist = mainPlaylist(media).encodeToByteArray()
        FixtureServer(media) { path -> playlist.takeIf { path == "interstitial.m3u8" } }.use { server ->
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
                    statsInterval = 20.milliseconds,
                ),
            )
            val events = CopyOnWriteArrayList<PlayerEvent>()
            val droppedLate = java.util.concurrent.atomic.AtomicLong()
            val heldAt = CopyOnWriteArrayList<Duration>()
            val watching = CoroutineScope(Dispatchers.Default)
            try {
                watching.launch { player.stats.collect { stats -> droppedLate.accumulateAndGet(stats.droppedFramesLate, ::maxOf) } }
                watching.launch {
                    player.events.collect { event ->
                        if (event is PlayerEvent.InterstitialStarted) heldAt += player.position()
                        events += event
                    }
                }
                withTimeout(15.seconds) {
                    player.attachRendererAndAwait(screen)
                    player.open(MediaItem("${server.root}/interstitial.m3u8"))
                }
                player.play()
                awaitOutput("into the advertisement", player, output) { player.interstitial.value != null }
                val playing = assertNotNull(player.interstitial.value)
                assertEquals("${server.root}/ad-0.m3u8", playing.assetUri)
                assertEquals("ad-1", playing.dateRange?.id)
                assertEquals(listOf(4.seconds), heldAt.toList(), "the main content held at the range's start")
                assertEquals("${server.root}/interstitial.m3u8", player.state.value.media?.uri, "the item stays the main content")

                awaitOutput("back to the main content", player, output) {
                    player.interstitial.value == null && player.position() > 4.seconds
                }
                assertTrue(player.position() < 6.seconds, "the main content resumed at the range's start: ${player.position()}")
                awaitOutput("at the end", player, output) { player.state.value.status == PlaybackStatus.Ended }

                val started = events.filterIsInstance<PlayerEvent.InterstitialStarted>()
                val ended = events.filterIsInstance<PlayerEvent.InterstitialEnded>()
                assertEquals(1, started.size, "the asset started once")
                assertEquals(listOf(InterstitialEnd.Finished), ended.map { it.reason }, "and ended once, at its end")
                assertEquals(1, events.count { it is PlayerEvent.Ended }, "one Ended, for the main content")
                assertEquals(1, events.count { it is PlayerEvent.Opened }, "one item")
                assertEquals(0, output.stops.get(), "the sound device never stopped across either join")

                // The pictures, in the order shown: the main content to the range's start, the
                // advertisement, then the main content from where it stopped.
                val shown = screen.pictures.toList()
                val firstAd = shown.indexOfFirst { it.size == VideoSize(320, 180) }
                val lastAd = shown.indexOfLast { it.size == VideoSize(320, 180) }
                assertTrue(firstAd > 0 && lastAd > firstAd, "the advertisement's pictures were shown: ${shown.map { it.size }.distinct()}")
                val origin = shown.first().ptsMicros
                val frameUs = 1_000_000L / 30 + 1
                val beforeAd = shown[firstAd - 1]
                val afterAd = shown[lastAd + 1]
                assertEquals(VideoSize(640, 360), beforeAd.size)
                assertTrue(
                    beforeAd.ptsMicros - origin in 4_000_000L - frameUs until 4_000_000L,
                    "the main content's last picture before the advertisement was at ${beforeAd.ptsMicros - origin} us",
                )
                assertTrue(
                    afterAd.ptsMicros - origin in 4_000_000L until 4_000_000L + frameUs,
                    "the main content came back at ${afterAd.ptsMicros - origin} us",
                )
                assertTrue(
                    shown.drop(firstAd).take(lastAd - firstAd + 1).all { it.size == VideoSize(320, 180) },
                    "no picture of the main content during the advertisement",
                )
                // A slow host drops pictures that it wakes too late for, so those count toward the floor.
                val adPictures = lastAd - firstAd + 1
                val late = droppedLate.get()
                assertTrue(
                    adPictures <= 120 && adPictures + late >= 110,
                    "four seconds of the advertisement were shown: $adPictures pictures, $late dropped late",
                )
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

    private suspend fun awaitOutput(phase: String, player: KitePlayer, output: CapturingOutput, within: Duration = 30.seconds, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(within) {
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

    private fun hlsMedia(needed: String): File = requireTestMedia(
        sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "hls") }, File("testmedia/hls"), File("../testmedia/hls"))
            .filterNotNull().firstOrNull { File(it, needed).isFile && File(it, "ad-0.m3u8").isFile },
        "testmedia/hls/$needed or ad-0.m3u8 is missing; run scripts/testmedia.sh",
    )

    /** Every segment of [playlist] at the server's root, so the playlist may stand in any folder. */
    private fun atTheRoot(playlist: String): String = playlist.lines().joinToString("\n") { line ->
        if (line.isEmpty() || line.startsWith("#EXT-X-MAP")) line.replace("URI=\"", "URI=\"/") else if (line.startsWith("#")) line else "/$line"
    }

    /** Plays [uri] with the whole player until [use] is done, and answers the events it saw. */
    private suspend fun playing(uri: String, use: suspend (KitePlayer, CapturingOutput, List<PlayerEvent>) -> Unit) {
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
        val events = CopyOnWriteArrayList<PlayerEvent>()
        val watching = CoroutineScope(Dispatchers.Default)
        try {
            watching.launch { player.events.collect { events += it } }
            withTimeout(30.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem(uri))
            }
            player.play()
            use(player, output, events)
        } finally {
            watching.cancel()
            backend.source.get()?.interrupt()
            runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
            listOf(output, screen, resolver, client).forEach { runCatching { it.close() } }
        }
    }

    /** The master and the media playlist are in two folders, and the advertisement is beside the second (#1141). */
    @Test
    fun aRelativeAdvertisementIsFoundBesideItsOwnPlaylist() = runBlocking {
        val media = hlsMedia("ladder-0.m3u8")
        for (attribute in listOf("X-ASSET-URI=\"ads/ad.m3u8\"", "X-ASSET-LIST=\"ads/break.json\"")) {
            val main = atTheRoot(mainPlaylist(media)).replace("X-ASSET-URI=\"ad-0.m3u8\"", attribute)
            val files = mapOf(
                "show/master.m3u8" to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nv5/prog.m3u8\n",
                "show/v5/prog.m3u8" to main,
                "show/v5/ads/ad.m3u8" to atTheRoot(File(media, "ad-0.m3u8").readText()),
                "show/v5/ads/break.json" to """{"ASSETS":[{"URI":"ad.m3u8","DURATION":4.0}]}""",
            )
            FixtureServer(media) { path -> files[path]?.encodeToByteArray() }.use { server ->
                playing("${server.root}/show/master.m3u8") { player, output, events ->
                    awaitOutput("past the advertisement of $attribute", player, output) { events.any { it is PlayerEvent.InterstitialEnded } }
                    val ended = events.filterIsInstance<PlayerEvent.InterstitialEnded>().single()
                    assertEquals(InterstitialEnd.Finished, ended.reason, "$attribute: the server was asked for ${server.asked}")
                }
            }
        }
    }

    /** A live stream keeps its numbers and its next advertisement across the first one (#1111). */
    @Test
    fun aLiveStreamKeepsItsPositionAcrossTwoAdvertisements() = runBlocking {
        val media = hlsMedia("live-74.ts")
        // On the air for a minute, so the window of thirty segments is full.
        val onAir = System.nanoTime() - 60_000_000_000L
        val start = java.time.Instant.parse("2026-10-07T21:00:00.000Z")
        FixtureServer(media) { path ->
            if (path != "live.m3u8") return@FixtureServer null
            val edge = ((System.nanoTime() - onAir) / 2_000_000_000L).toInt().coerceAtMost(75)
            val first = (edge - 30).coerceAtLeast(0)
            buildString {
                append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n')
                append("#EXT-X-PROGRAM-DATE-TIME:").append(start.plusSeconds(2L * first)).append('\n')
                for (at in listOf(68L, 90L)) {
                    append("#EXT-X-DATERANGE:ID=\"ad-").append(at).append("\",CLASS=\"com.apple.hls.interstitial\",START-DATE=\"")
                    append(start.plusSeconds(at)).append("\",DURATION=4,X-ASSET-URI=\"ad-0.m3u8\"\n")
                }
                for (segment in first until edge) append("#EXTINF:2.000000,\nlive-").append(segment).append(".ts\n")
            }.encodeToByteArray()
        }.use { server ->
            playing("${server.root}/live.m3u8") { player, output, events ->
                var highest = Duration.ZERO
                val fellBack = CopyOnWriteArrayList<String>()
                awaitOutput("past the second advertisement", player, output, within = 90.seconds) {
                    val now = player.position()
                    if (now < highest - 1.seconds) fellBack += "$highest to $now"
                    highest = maxOf(highest, now)
                    events.count { it is PlayerEvent.InterstitialEnded } == 2 && player.interstitial.value == null
                }
                assertEquals(emptyList(), fellBack.take(3), "the position went back")
                assertEquals(
                    listOf("ad-68", "ad-90"),
                    events.filterIsInstance<PlayerEvent.InterstitialStarted>().map { it.playback.dateRange?.id },
                )
                assertEquals(emptyList(), player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.StartPositionIgnored>())
            }
        }
    }
}
