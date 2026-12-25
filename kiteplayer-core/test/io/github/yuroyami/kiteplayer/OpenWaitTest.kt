@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An open and a seek go on when there is enough to play, not at the end of a poll (#1794, #1819). */
class OpenWaitTest {

    @Test
    fun aFileThatIsReadyAtOnceOpensAtOnce() = runTest {
        val harness = CoreHarness(this)
        val before = currentTime
        harness.openWithRenderer()
        val took = currentTime - before
        harness.close()
        assertTrue(took <= 10, "the open of a file that answers at once took $took ms")
    }

    @Test
    fun playbackGoesOnRightAfterASeek() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val waits = (1..5).map { round ->
            harness.core.seek(Pts(round * 3_000_000L), SeekMode.Precise)
            val landed = harness.core.position()
            val before = currentTime
            while (harness.core.position() <= landed) harness.run(1.milliseconds)
            harness.run(300.milliseconds)
            currentTime - before - 300
        }
        harness.close()
        assertTrue(waits.all { it <= 25 }, "playback stood still for $waits ms after the seeks")
    }
}
