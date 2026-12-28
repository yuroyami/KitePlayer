package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a network that costs by the amount holds back, with a network that the test switches (#1541). */
class MeteredLimitsTest {

    private class FakeNetwork(var costs: Boolean?) : NetworkStatus {
        override fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable = AutoCloseable { }
        override fun isMetered(): Boolean? = costs
    }

    private val ladder = listOf(
        StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
        StreamVariant(index = 1, bitrate = 2_000_000, width = 1280, height = 720),
        StreamVariant(index = 2, bitrate = 800_000, width = 640, height = 360),
    )
    private val stream = MediaScript(durationUs = 300_000_000, variants = ladder, variantsMovedInPlace = setOf(0, 1, 2), linkBitsPerSecond = { 20_000_000 })

    private fun config(network: NetworkStatus, limits: MeteredLimits?, own: PlayerConfig = PlayerConfig()) =
        own.copy(meteredLimits = limits, network = own.network.copy(recovery = NetworkRecovery(status = network)))

    private suspend fun TestScope.playing(config: PlayerConfig): CoreHarness {
        val harness = CoreHarness(this, script = stream, config = config)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", io = { LinkIo(stream, harness.clock) }))
        harness.core.play()
        return harness
    }

    private val CoreHarness.plays get() = core.snapshots.value.tracks.selectedVariant

    private suspend fun CoreHarness.until(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(100.milliseconds)
            waited += 100.milliseconds
        }
        return true
    }

    @Test
    fun theQualityFollowsTheNetworkWhileItPlays() = runTest {
        val network = FakeNetwork(costs = false)
        val harness = playing(config(network, MeteredLimits(maxVideoHeight = 720)))
        harness.run(5.seconds)
        assertEquals(0, harness.plays, "a free network has no limit")
        network.costs = true
        assertTrue(harness.until(4.seconds) { harness.plays == 1 }, "down at once: ${harness.plays}")
        harness.run(60.seconds)
        assertEquals(1, harness.plays, "and it stays there")
        network.costs = false
        assertTrue(harness.until(60.seconds) { harness.plays == 0 }, "up again: ${harness.plays}")
        harness.close()
    }

    @Test
    fun aStreamOpensInsideTheStricterLimit() = runTest {
        val limits = MeteredLimits(maxBitrate = 3_000_000)
        val network = FakeNetwork(costs = true)
        val one = playing(config(network, limits))
        assertEquals(1, one.plays)
        one.close()
        val both = playing(config(network, limits, PlayerConfig(maxVideoHeight = 360)))
        assertEquals(2, both.plays)
        both.close()
    }

    @Test
    fun aNetworkThatDoesNotTellAndNoLimitsChangeNothing() = runTest {
        val silent = playing(config(FakeNetwork(costs = null), MeteredLimits(maxVideoHeight = 360)))
        silent.run(5.seconds)
        assertEquals(0, silent.plays)
        silent.close()
        val none = playing(config(FakeNetwork(costs = true), null))
        none.run(5.seconds)
        assertEquals(0, none.plays)
        none.close()
    }

    @Test
    fun aStatusThatFailsChangesNothing() = runTest {
        val broken = object : NetworkStatus {
            override fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable = AutoCloseable { }
            override fun isMetered(): Boolean? = error("no permission")
        }
        val harness = playing(config(broken, MeteredLimits(maxVideoHeight = 360)))
        harness.run(5.seconds)
        assertEquals(0, harness.plays)
        assertNull(harness.core.snapshots.value.error)
        harness.close()
    }

    @Test
    fun lessIsReadAhead() = runTest {
        val network = FakeNetwork(costs = true)
        val harness = playing(config(network, MeteredLimits(readAhead = 6.seconds)))
        harness.run(20.seconds)
        val saving = harness.ahead()
        assertTrue(saving in 4.seconds..8.seconds, "read ahead $saving")
        network.costs = false
        harness.run(20.seconds)
        assertTrue(harness.ahead() > 15.seconds, "read ahead ${harness.ahead()} on a free network")
        harness.close()
    }

    private fun CoreHarness.ahead(): Duration = core.progress.value.bufferedAhead

    @Test
    fun theNextItemWaitsForItsTurn() = runTest {
        val network = FakeNetwork(costs = true)
        val limits = MeteredLimits(preloadNext = false)
        suspend fun preloaded(second: String, costs: Boolean): Int? {
            network.costs = costs
            val harness = CoreHarness(this, script = MediaScript(durationUs = 8_000_000), config = config(network, limits))
            harness.attachRenderer()
            harness.core.openQueue(listOf(MediaItem("https://a.test/1.mp4"), MediaItem(second)), 0)
            harness.core.play()
            harness.run(6.seconds)
            val found = harness.core.snapshots.value.preloadedIndex
            assertTrue(harness.until(10.seconds) { harness.core.snapshots.value.queueIndex == 1 }, "the queue goes on")
            harness.close()
            return found
        }
        assertNull(preloaded("https://a.test/2.mp4", costs = true))
        assertNotNull(preloaded("https://a.test/2.mp4", costs = false))
        assertNotNull(preloaded("/films/2.mp4", costs = true), "a file costs nothing")
    }
}
