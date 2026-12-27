package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An app that chooses the quality of a stream by its own rule (#1579). */
class VariantPolicyTest {

    private val ladder = listOf(
        StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
        StreamVariant(index = 1, bitrate = 2_000_000, width = 1280, height = 720),
        StreamVariant(index = 2, bitrate = 800_000, width = 640, height = 360),
    )

    private val stream = MediaScript(durationUs = 120_000_000, variants = ladder, variantsMovedInPlace = setOf(0, 1, 2), linkBitsPerSecond = { 9_000_000 })

    private suspend fun TestScope.playing(policy: VariantPolicy, script: MediaScript = stream, config: PlayerConfig = PlayerConfig(), item: MediaItem? = null): CoreHarness {
        val harness = CoreHarness(this, script = script, config = config.copy(variantPolicy = policy))
        harness.attachRenderer()
        harness.core.open(item ?: measured(harness, script))
        harness.core.play()
        return harness
    }

    private fun measured(harness: CoreHarness, script: MediaScript, name: String = "film") =
        MediaItem("scripted://$name", io = { LinkIo(script, harness.clock) })

    private val CoreHarness.plays get() = core.snapshots.value.tracks.selectedVariant

    @Test
    fun theStreamFollowsAPlanWithoutAGap() = runTest {
        val plan = listOf(2, 1, 0, 1, 2)
        lateinit var harness: CoreHarness
        val told = mutableListOf<PlaybackStatus>()
        harness = playing({ state ->
            if (state.current == null) VariantChoice(plan.first(), "the plan")
            else VariantChoice(plan[(harness.core.position() / 4.seconds).toInt().coerceIn(plan.indices)], "the plan")
        })
        assertEquals(2, harness.plays, "the open starts on the plan")
        val opens = harness.backend.openCalls
        for ((step, wanted) in plan.withIndex()) {
            while (harness.core.position() < 4.seconds * step + 2.seconds) {
                harness.run(50.milliseconds)
                told += harness.core.snapshots.value.status
            }
            assertEquals(wanted, harness.plays, "step $step")
        }
        assertEquals(setOf(PlaybackStatus.Playing), told.dropWhile { it != PlaybackStatus.Playing }.toSet())
        assertEquals(opens, harness.backend.openCalls)
        val lowered = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()
        assertEquals(listOf(0 to 1, 1 to 2), lowered.map { it.from to it.to })
        assertTrue(lowered.all { "the plan" in it.toString() }, "$lowered")
        harness.close()
    }

    @Test
    fun thePlayersOwnAnswerPlaysAsWithNoPolicy() = runTest {
        // A link that is too slow for the best variant for a while, and then fast.
        fun script(startUs: Long) = MediaScript(durationUs = 180_000_000, variants = ladder, readDelayUsByVariant = mapOf(0 to 200_000L), linkBitsPerSecond = { if (it - startUs < 20_000_000) 1_500_000 else 3_500_000 })
        suspend fun changes(policy: VariantPolicy?): List<Int?> {
            // Both runs share one clock.
            val script = script(testScheduler.currentTime * 1_000)
            val harness = CoreHarness(this, script = script, config = PlayerConfig(variantPolicy = policy))
            harness.attachRenderer()
            harness.core.open(measured(harness, script))
            harness.core.play()
            val seen = mutableListOf(harness.plays)
            repeat(900) {
                harness.run(100.milliseconds)
                if (harness.plays != seen.last()) seen += harness.plays
            }
            harness.close()
            return seen
        }
        val own = changes(null)
        assertTrue(own.size >= 3, "it steps down and up: $own")
        assertEquals(own, changes { it.playerChoice })
    }

    @Test
    fun aStepThatThePolicyRefusesIsNotMade() = runTest {
        val asked = mutableListOf<VariantState>()
        val slow = MediaScript(durationUs = 60_000_000, variants = ladder, readDelayUsByVariant = mapOf(0 to 200_000L))
        val harness = playing({ state -> asked += state; VariantChoice(state.current?.index ?: 0) }, slow)
        harness.run(25.seconds)
        assertEquals(0, harness.plays)
        val wanted = asked.filter { it.current != null && it.playerChoice.variant != 0 }
        assertTrue(wanted.isNotEmpty(), "the player wanted a step down")
        assertTrue(wanted.all { it.playerChoice.reason != null })
        // Twice a second at the most.
        assertTrue(asked.size in 20..60, "asked ${asked.size} times")
        harness.close()
    }

    @Test
    fun thePolicyHearsWhatItNeeds() = runTest {
        val asked = mutableListOf<VariantState>()
        val harness = playing(
            { state -> asked += state; state.playerChoice },
            config = PlayerConfig(maxBitrate = 3_000_000),
        )
        val first = asked.single()
        assertNull(first.current)
        assertNull(first.networkBitsPerSecond, "nothing was measured yet")
        assertEquals(listOf(1, 2), first.variants.map { it.index }, "the limit of the player holds")
        harness.core.setSpeed(2.0)
        harness.run(5.seconds)
        val later = asked.last()
        assertEquals(1, later.current?.index)
        assertEquals(9_000_000, later.networkBitsPerSecond)
        assertEquals(2.0, later.speed)
        assertTrue(later.bufferedAhead > Duration.ZERO)
        assertTrue(later.showsPicture)
        harness.core.stop()
        harness.core.open(measured(harness, stream, "next"))
        assertEquals(9_000_000, asked.last { it.current == null }.networkBitsPerSecond, "the speed of the item before")
        harness.close()
    }

    @Test
    fun aPolicyThatFailsGivesWayToThePlayerAndIsToldOnce() = runTest {
        for (broken in listOf(VariantPolicy { error("no answer") }, VariantPolicy { VariantChoice(7) })) {
            val harness = playing(broken)
            harness.run(10.seconds)
            assertEquals(0, harness.plays)
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
            val told = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.CommandRefused>()
            assertEquals(1, told.size, "$told")
            assertTrue("variantPolicy" in told.single().toString())
            harness.close()
        }
    }

    @Test
    fun aVariantTheViewerChoseIsNotAskedAbout() = runTest {
        var asked = 0
        val harness = playing({ asked++; VariantChoice(2) }, item = MediaItem("scripted://film", demux = DemuxPolicy(variant = 1)))
        harness.run(3.seconds)
        assertEquals(0, asked)
        assertEquals(1, harness.plays)
        harness.core.selectVariant(null)
        harness.run(3.seconds)
        assertTrue(asked > 0)
        assertEquals(2, harness.plays)
        harness.close()
    }

    @Test
    fun eachChangeIsInTheTraceWithItsReason() = runTest {
        val seen = mutableListOf<Map<String, String>>()
        KiteTrace.install(object : KiteTrace.Sink {
            override fun span(category: String, name: String, beginNanos: Long, endNanos: Long, args: Map<String, String>) = Unit
            override fun instant(category: String, name: String, atNanos: Long, args: Map<String, String>) {
                if (name == "variant") seen += args
            }
        })
        try {
            val harness = playing({ state -> VariantChoice(if (state.bufferedAhead > Duration.ZERO) 1 else 2, "by the buffer") })
            harness.run(3.seconds)
            harness.close()
        } finally {
            KiteTrace.install(null)
        }
        assertEquals(listOf("none" to "2", "2" to "1"), seen.take(2).map { it["from"] to it["to"] })
        assertTrue(seen.all { it["reason"] == "by the buffer" })
    }
}
