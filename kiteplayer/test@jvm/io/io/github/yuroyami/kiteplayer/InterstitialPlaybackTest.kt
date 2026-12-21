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
                assertEquals("ad-1", playing.dateRange.id)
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

    private suspend fun awaitOutput(phase: String, player: KitePlayer, output: CapturingOutput, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(30.seconds) {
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
