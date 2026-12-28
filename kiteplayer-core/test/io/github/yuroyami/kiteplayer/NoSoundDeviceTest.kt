package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A film on a computer with no sound device plays its picture (#1929). */
class NoSoundDeviceTest {
    private fun CoreHarness.told() = core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.TrackDeselected>()

    @Test
    fun aFilmPlaysItsPicture() = runTest {
        val faults = FaultPlan().apply { sinkOpenFails = true }
        val harness = CoreHarness(this, script = MediaScript(durationUs = 4_000_000), faults = faults)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(2.seconds)
        assertTrue(harness.core.position() > 1_500.milliseconds, "at ${harness.core.position()}")
        assertTrue(harness.renderer!!.timestamps.size > 30, "${harness.renderer!!.timestamps.size} pictures")
        assertNull(harness.core.snapshots.value.tracks.selectedAudio)
        assertTrue("no sound device opened" in harness.told().single().toString(), "${harness.told()}")
        assertTrue(harness.sink.closed, "the refused output stays open")
        harness.run(4.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
        assertEquals(0, harness.ledger.doubleCloseCount)
    }

    @Test
    fun eachFilmOfAQueuePlaysItsPicture() = runTest {
        val faults = FaultPlan().apply { sinkOpenFails = true }
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000), faults = faults)
        harness.core.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two"), MediaItem("scripted://three")), 0)
        harness.core.play()
        harness.run(12.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(2, harness.core.snapshots.value.queueIndex)
        assertEquals(3, harness.told().size)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
        assertEquals(0, harness.ledger.doubleCloseCount)
    }
}
