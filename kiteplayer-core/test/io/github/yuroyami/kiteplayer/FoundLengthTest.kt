package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/** The length of a file that does not state it is found beside playback (#1826). */
class FoundLengthTest {
    private fun script(measured: Long?) = MediaScript(
        durationUs = 8_000_000, declaredDurationUs = 20_000_000, durationIsEstimate = true,
        measuredUs = measured, measureTakes = 2.seconds,
    )

    @Test
    fun theRealLengthComesOnceBesidePlayback() = runTest {
        val harness = CoreHarness(this, script = script(8_000_000))
        harness.openWithRenderer("/music/song.aac")
        assertEquals(20.seconds, harness.core.snapshots.value.duration)
        assertTrue(harness.core.snapshots.value.durationIsEstimate)
        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.core.position() > 0.5.seconds, "playback waited for the length")
        harness.run(2.seconds)
        assertEquals(8.seconds, harness.core.snapshots.value.duration)
        assertFalse(harness.core.snapshots.value.durationIsEstimate)
        assertEquals(2, harness.backend.openCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aFileOnAServerIsNotReadTwice() = runTest {
        val harness = CoreHarness(this, script = script(8_000_000))
        harness.openWithRenderer("https://example.com/song.aac")
        harness.core.play()
        harness.run(4.seconds)
        assertEquals(1, harness.backend.openCalls)
        assertTrue(harness.core.snapshots.value.durationIsEstimate)
        harness.close()
    }

    @Test
    fun aCloseEndsTheSearch() = runTest {
        val harness = CoreHarness(this, script = script(8_000_000))
        harness.openWithRenderer("/music/song.aac")
        harness.run(1.seconds)
        assertEquals(2, harness.backend.openCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }
}
