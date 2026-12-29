package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.NetworkSpeeds
import io.github.yuroyami.kiteplayer.internal.isBehindNetwork
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A stream starts in a quality that the network carries, and goes up as soon as it can (#1694). */
class StartQualityTest {

    private val ladder = listOf(
        StreamVariant(index = 0, bitrate = 8_000_000, width = 1920, height = 1080),
        StreamVariant(index = 1, bitrate = 2_000_000, width = 1280, height = 720),
        StreamVariant(index = 2, bitrate = 500_000, width = 640, height = 360),
    )

    private class FakeNetwork(var costs: Boolean) : NetworkStatus {
        override fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable = AutoCloseable { }
        override fun isMetered(): Boolean = costs
    }

    private suspend fun TestScope.film(
        link: Long, speeds: NetworkSpeeds = NetworkSpeeds(), config: PlayerConfig = PlayerConfig(), uri: String = "https://films.test/a.m3u8",
    ): CoreHarness {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, variantsMovedInPlace = setOf(0, 1, 2), linkBitsPerSecond = { link })
        val harness = CoreHarness(this, script = script, config = config, networkSpeeds = speeds)
        harness.attachRenderer()
        harness.core.open(MediaItem(uri, io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        return harness
    }

    private val CoreHarness.plays get() = core.snapshots.value.tracks.selectedVariant

    @Test
    fun aSlowNetworkStartsLowAndStaysThere() = runTest {
        val harness = film(link = 1_000_000)
        val seen = mutableSetOf(harness.plays)
        repeat(600) {
            harness.run(100.milliseconds)
            seen += harness.plays
        }
        assertEquals(setOf<Int?>(2), seen)
        harness.close()
    }

    @Test
    fun aFastNetworkReachesTheBestInOneStep() = runTest {
        val harness = film(link = 60_000_000)
        assertEquals(2, harness.plays, "nothing is known yet")
        val seen = mutableListOf(harness.plays)
        while (harness.core.position() < 10.seconds) {
            harness.run(50.milliseconds)
            if (harness.plays != seen.last()) seen += harness.plays
        }
        assertEquals(listOf<Int?>(2, 0), seen)
        harness.close()
    }

    /** The quality that the player chose fits this network, and the restored item may play on another (review of #1694). */
    @Test
    fun aMementoLeavesOutTheQualityThatThePlayerChose() = runTest {
        val harness = film(link = 1_000_000)
        val player = KitePlayer(harness.core)
        assertEquals(2, harness.plays)
        assertEquals(null, player.memento().queue.single().demux.variant)
        // The first queue edit writes the item into the queue, where it must not be held either.
        harness.core.addToQueue(listOf(MediaItem("next.mp4")))
        assertEquals(null, player.memento().queue.first().demux.variant)
        harness.close()
    }

    @Test
    fun aMementoKeepsTheQualityThatTheAppNamed() = runTest {
        val harness = film(link = 60_000_000)
        harness.core.selectVariant(1)
        assertEquals(1, KitePlayer(harness.core).memento().queue.single().demux.variant)
        harness.close()
    }

    @Test
    fun aReaderThatMeasuresNothingGoesUpToo() = runTest {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, variantsMovedInPlace = setOf(0, 1, 2), readDelayUsByVariant = mapOf(2 to 200L))
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("https://films.test/a.m3u8", io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        assertEquals(2, harness.plays)
        harness.run(12.seconds)
        assertEquals(0, harness.plays)
        harness.close()
    }

    @Test
    fun theNextFilmStartsWithWhatWasMeasured() = runTest {
        val speeds = NetworkSpeeds()
        val first = film(link = 4_000_000, speeds)
        first.run(5.seconds)
        assertEquals(4_000_000, first.core.measuredStartQuality().freeBitsPerSecond)
        val stored = first.core.measuredStartQuality()
        first.close()
        val second = film(link = 4_000_000, speeds)
        assertEquals(1, second.plays)
        second.close()
        val nextRun = film(link = 4_000_000, config = PlayerConfig(startQuality = stored))
        assertEquals(1, nextRun.plays, "the app gave the figure back")
        nextRun.close()
    }

    @Test
    fun eachKindOfNetworkHasItsOwnSpeed() = runTest {
        val speeds = NetworkSpeeds()
        val network = FakeNetwork(costs = false)
        val config = PlayerConfig(network = NetworkConfig(recovery = NetworkRecovery(status = network)))
        val home = film(link = 60_000_000, speeds, config)
        home.run(5.seconds)
        home.close()
        network.costs = true
        val train = film(link = 700_000, speeds, config)
        assertEquals(2, train.plays, "nothing is known of this network")
        train.run(5.seconds)
        assertEquals(700_000, train.core.measuredStartQuality().meteredBitsPerSecond)
        train.close()
        network.costs = false
        val back = film(link = 60_000_000, speeds, config)
        assertEquals(0, back.plays)
        back.close()
    }

    @Test
    fun theBestAtAnyPriceAndAServerOnTheDeviceStartWithTheBest() = runTest {
        val best = film(link = 1_000_000, config = PlayerConfig(startQuality = null))
        assertEquals(0, best.plays)
        best.close()
        val here = film(link = 1_000_000, uri = "http://127.0.0.1:8080/a.m3u8")
        assertEquals(0, here.plays)
        here.close()
        val asked = film(link = 1_000_000, config = PlayerConfig(startQuality = StartQuality(cautiousBitsPerSecond = 20_000_000)))
        assertEquals(0, asked.plays, "the app is less cautious")
        asked.close()
    }

    @Test
    fun onlyAnotherServerIsBehindANetwork() {
        for (uri in listOf("https://a.test/x", "http://10.0.0.2:80/x", "HTTPS://me:pw@a.test/x", "http://[fe80::1]/x")) assertTrue(isBehindNetwork(uri), uri)
        for (uri in listOf("/x.mp4", "file:///x", "http://localhost/x", "http://127.0.0.1:9/x", "http://[::1]:9/x", "http://me@app.localhost:1/x", "scripted://x")) {
            assertFalse(isBehindNetwork(uri), uri)
        }
    }
}
