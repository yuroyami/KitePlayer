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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A low-latency DASH stream plays with the delay its manifest asks for (#1406).
 * [LowLatencyDashServer] writes segments of four seconds in parts of half a second, with an
 * `availabilityTimeOffset` of 3.5 and a `Latency@target` of three seconds. The whole player plays it
 * over real HTTP with a silent clock-paced sound device, and its position is compared with the time
 * of day the server encodes at. The open starts at the head of a segment, so the live catch-up
 * may have four seconds to win back at a tenth of a second each second.
 */
class LowLatencyDashPlaybackTest {

    @Test
    fun aLowLatencyStreamPlaysAtTheDelayItsManifestAsksFor() = playing(PLAYED_SECONDS + 10) { player, server ->
        val delays = delays(player, server, PLAYED_SECONDS)
        assertAtTheTarget(delays)
        assertEquals(emptyList(), server.tooEarly.toList(), "segments were asked for before they existed")
        val twice = server.asked.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue(twice.isEmpty(), "segments were read more than once: $twice")
    }

    /** A segment written again for a change in place is read as it arrives too, or the stream would stop at each one. */
    @Test
    fun aChangeOfVariantKeepsTheDelay() = playing(70) { player, server ->
        delay(5.seconds)
        val tracks = player.state.value.tracks
        val other = tracks.variants.first { it.index != tracks.selectedVariant }.index
        player.selectVariant(other)
        // The open starts up to seven seconds behind, as the segments fall, and at a tenth of a second each
        // second the way back can take longer than any fixed watch (#1868).
        var waited = 0
        while (server.nowSeconds() - player.position().inWholeMicroseconds / 1e6 > LowLatencyDashServer.TARGET_MILLIS / 1_000.0 + 0.5) {
            check(player.state.value.error == null) { "the player failed: ${player.state.value.error}" }
            assertTrue(waited++ < 500, "the stream did not come back to its delay in 50 seconds")
            delay(100)
        }
        val delays = delays(player, server, 15)
        assertEquals(other, player.state.value.tracks.selectedVariant)
        assertAtTheTarget(delays)
    }

    /** #1582: the link is gone for nine seconds, and the stream allows six behind and 1.04 times the speed. */
    @Test
    fun aStreamStaysInTheRangeOfItsManifest() = playing(
        70, limits = """min="2000" max="6000" """, rates = """<PlaybackRate min="0.96" max="1.04"/>""", mayStop = true,
    ) { player, server ->
        delay(12.seconds)
        val calm = delays(player, server, 5)
        assertTrue(calm.all { it in 1.8..6.3 }, "before the outage from ${calm.min()} to ${calm.max()}")
        server.stuck = true
        delay(9.seconds)
        val worst = server.nowSeconds() - player.position().inWholeMicroseconds / 1e6
        server.stuck = false
        delay(5.seconds)
        val after = delays(player, server, 20)
        println("range: worst $worst, after it from ${after.min()} to ${after.max()}")
        assertTrue(worst > 7, "the outage did not take it out of the range: $worst")
        assertTrue(after.all { it in 1.8..6.3 }, "after the outage from ${after.min()} to ${after.max()}")
        // At 1.04 it wins 0.2 s in five seconds, and at 1.1 it won half a second.
        val gained = after.windowed(51).maxOf { it.first() - it.last() }
        assertTrue(gained < 0.35, "it caught up by $gained s in five seconds")
    }

    /** #1895: each segment answered 404 at its time, was skipped, and the stream stood still. */
    @Test
    fun aStreamWhoseSegmentsComeLatePlaysOn() = playing(60, late = 2.5) { player, server ->
        val delays = delays(player, server, 30)
        assertTrue(delays.max() - delays.min() < 1.0, "the delay ran from ${delays.min()} to ${delays.max()} s")
        val asked = server.tooEarly.groupingBy { it }.eachCount()
        assertTrue(asked.size <= 6, "it went on asking too early: $asked")
    }

    @Test
    fun aStreamWhoseSegmentsNeverComeEndsWithAnError() = runBlocking<Unit> {
        val dir = File(System.getProperty("java.io.tmpdir"), "kiteplayer-ll-dash-parts")
        requireTestMedia(LowLatencyDashServer.make(dir, seconds = 100), "no ffmpeg on PATH to make the low-latency segments")
        val client = HttpClient()
        val resolver = KtorMediaIoResolver(client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0))
        val output = CapturingOutput()
        LowLatencyDashServer(dir, historySeconds = 18, lateSeconds = 1_000.0).use { server ->
            val config = PlayerConfig(
                backends = Backends(ObservedBackend(), output),
                network = NetworkConfig(ioResolver = resolver),
                buffer = BufferPolicy(stallTimeout = 5.seconds),
            )
            val player = KitePlayer.create(config)
            try {
                val failure = withTimeout(60.seconds) { runCatching { player.open(MediaItem("${server.root}/live.mpd")) }.exceptionOrNull() }
                val error = (failure as? PlaybackException)?.error
                assertTrue(error is PlaybackError.SourceStalled || error is PlaybackError.SourceUnavailable, "$failure")
            } finally {
                withTimeout(10.seconds) { player.closeAndAwait() }
                output.close()
                resolver.close()
                client.close()
            }
        }
    }

    /** The last ten seconds of [delays] lie within a second of what the manifest asks for. */
    private fun assertAtTheTarget(delays: List<Double>) {
        val last = delays.takeLast(100)
        println("low-latency DASH delay: first ${delays.first()}, over the last ten seconds from ${last.min()} to ${last.max()}")
        val target = LowLatencyDashServer.TARGET_MILLIS / 1_000.0
        assertTrue(last.all { it in target - 1.0..target + 1.0 }, "the delay ran from ${last.min()} to ${last.max()} s, not within a second of $target")
    }

    /** The delay behind the server's clock every 100 ms for [seconds], in seconds. */
    private suspend fun delays(player: KitePlayer, server: LowLatencyDashServer, seconds: Int): List<Double> {
        val delays = ArrayList<Double>()
        repeat(seconds * 10) {
            check(player.state.value.error == null) { "the player failed: ${player.state.value.error}" }
            delays += server.nowSeconds() - player.position().inWholeMicroseconds / 1e6
            delay(100)
        }
        return delays
    }

    /** Plays the stream from the first picture for [use], and fails when it stopped to wait after that. */
    private fun playing(limitSeconds: Int, late: Double? = null, limits: String = "", rates: String = "", mayStop: Boolean = false, use: suspend (KitePlayer, LowLatencyDashServer) -> Unit) = runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "kiteplayer-ll-dash-parts")
        requireTestMedia(LowLatencyDashServer.make(dir, seconds = 100), "no ffmpeg on PATH to make the low-latency segments")
        val server = LowLatencyDashServer(dir, historySeconds = 18, lateSeconds = late, limits = limits, rates = rates)
        val client = HttpClient()
        val resolver = KtorMediaIoResolver(client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0))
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
            delay((limitSeconds + 30).seconds)
            timedOut = true
            backend.source.get()?.interrupt()
        }
        val warnings = CopyOnWriteArrayList<PlaybackWarning>()
        try {
            watching.launch { player.events.collect { if (it is PlayerEvent.Warning) warnings += it.warning } }
            withTimeout(30.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem("${server.root}/live.mpd"))
            }
            player.play()
            withTimeout(30.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
            val stops = CopyOnWriteArrayList<PlaybackStatus>()
            watching.launch { player.state.collect { if (it.status != PlaybackStatus.Playing) stops += it.status } }
            use(player, server)
            assertTrue(!timedOut, "the watchdog ended the stream")
            if (!mayStop) assertEquals(emptyList(), stops.toList(), "the stream stopped to wait; it warned $warnings")
            if (!mayStop) assertEquals(emptyList(), warnings.filter { it is PlaybackWarning.VariantLowered || it is PlaybackWarning.SegmentSkipped })
            assertTrue(output.nonSilentFrames.get() > 48_000 * 10, "the stream was not heard")
        } finally {
            watchdog.cancel()
            watching.cancel()
            backend.source.get()?.interrupt()
            try {
                withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
            } finally {
                output.close()
                screen.close()
                resolver.close()
                client.close()
                server.close()
            }
        }
    }

    private companion object {
        /** How long the delay is watched: long enough to win four seconds back and hold the rest. */
        const val PLAYED_SECONDS = 55
    }
}
