package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.LiveLimits
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A stream that says how far behind its edge a player may be and how fast it may play stays inside that (#1582). */
class LiveLimitsTest {

    private val asked = LiveLimits(2.seconds, 6.seconds, 0.96, 1.04)

    /** A stream whose edge moves with the clock, [ahead] of its start, and whose link gives nothing during [outage]. */
    private inner class Live(scope: TestScope, val ahead: Duration, limits: LiveLimits?, outage: LongRange = LongRange.EMPTY) {
        private val scope = scope
        private val from = scope.testScheduler.currentTime
        private fun now() = scope.testScheduler.currentTime - from
        val edge get() = ahead + now().milliseconds
        val harness = CoreHarness(
            scope,
            config = PlayerConfig(buffer = BufferPolicy(totalDuration = 4.seconds)),
            script = MediaScript(
                durationUs = 600_000_000, hasVideo = false, seekable = false, liveHoldBack = 3.seconds, liveLimits = limits,
                liveWindowNow = { LiveWindow(0.seconds, edge) },
                readDelayAt = { if (now() in outage) outage.last - now() + 1 else 0 },
            ),
        )
        val delay get() = edge - harness.core.position()

        suspend fun play() {
            harness.core.open(MediaItem("scripted://live"))
            harness.core.play()
        }

        /** How fast it plays over the next five seconds. */
        suspend fun speed(): Double {
            val before = harness.core.position()
            harness.run(5.seconds)
            return (harness.core.position() - before) / 5.seconds
        }
    }

    @Test
    fun theSpeedStaysInsideTheLimits() = runTest {
        for ((ahead, limits, speeds) in listOf(
            Triple(5.seconds, null, 1.08..1.11), Triple(5.seconds, asked, 1.03..1.05), Triple(5.seconds, LiveLimits(maxSpeed = 1.0), 0.995..1.005),
            Triple(1.seconds, null, 0.995..1.005), Triple(1.seconds, asked, 0.95..0.97), Triple(1.seconds, LiveLimits(minDelay = 2.seconds, minSpeed = 1.0), 0.995..1.005),
        )) {
            val live = Live(this, ahead, limits)
            live.play()
            live.harness.run(1.seconds)
            val speed = live.speed()
            assertTrue(speed in speeds, "$ahead behind with $limits it played at $speed")
            live.harness.close()
        }
    }

    @Test
    fun aPlayerThatFellTooFarBehindJumps() = runTest {
        val live = Live(this, 3.seconds, asked, outage = 20_000L..45_000L)
        live.play()
        live.harness.run(46.seconds)
        live.harness.run(3.seconds)
        assertTrue(live.delay in 2.seconds..4500.milliseconds, "${live.delay} behind after the jump")
        assertEquals(PlaybackStatus.Playing, live.harness.core.snapshots.value.status)
        val without = Live(this, 3.seconds, null, outage = 20_000L..45_000L)
        without.play()
        without.harness.run(49.seconds)
        assertTrue(without.delay > 6.seconds, "the outage left it ${without.delay} behind, so this proves nothing")
        live.harness.close()
        without.harness.close()
    }

    @Test
    fun aPauseOfTheViewerIsNoReasonToJump() = runTest {
        val live = Live(this, 3.seconds, asked)
        live.play()
        live.harness.run(5.seconds)
        live.harness.core.pause()
        live.harness.run(1.minutes)
        val paused = live.harness.core.position()
        live.harness.core.play()
        live.harness.run(3.seconds)
        assertTrue(live.harness.core.position() - paused < 4.seconds, "it left the place of the pause")
        live.harness.close()
    }
}
