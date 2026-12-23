@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A video decoder that hangs without an error is noticed, and a slow one is left alone (#1147). */
class DecoderWatchTest {

    @Test
    fun aDecoderThatStopsAnsweringFailsTheItem() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000), faults = faults)
        harness.openWithRenderer("film.mp4")
        harness.core.play()
        harness.run(3.seconds)
        faults.videoSendsRefused = true
        harness.run(8.seconds)
        assertEquals(PlaybackStatus.Failed, harness.core.snapshots.value.status)
        assertIs<PlaybackError.DecoderFailed>(harness.core.snapshots.value.error)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aHardwareDecoderThatStopsAnsweringGivesWayToSoftware() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), faults = faults)
        harness.backend.videoDecoderStatus.value = HwdecStatus.HardwareWithDownload(HwdecKind.VideoToolbox)
        harness.openWithRenderer("film.mp4")
        harness.core.play()
        harness.run(3.seconds)
        faults.videoSendsRefused = true
        val opened = harness.backend.openCalls
        var waited = 0
        while (harness.backend.openCalls == opened && waited++ < 100) harness.run(0.1.seconds)
        assertEquals(opened + 1, harness.backend.openCalls, "nothing noticed that the decoder hangs")
        faults.videoSendsRefused = false
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    /** Three seconds for each picture is slow, and not broken. */
    @Test
    fun aSlowDecoderIsLeftAlone() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), faults = faults)
        harness.openWithRenderer("film.mp4")
        faults.videoDecodeSendDelay = 3.seconds
        harness.core.play()
        harness.run(20.seconds)
        assertTrue(harness.core.snapshots.value.status != PlaybackStatus.Failed, "${harness.core.snapshots.value.error}")
        harness.close()
    }
}
