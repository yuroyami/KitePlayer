@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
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

    /** A decoder with a worker of its own refuses packets while it catches up (#1275). */
    @Test
    fun aSoundDecoderThatRefusesForAMomentPlaysOn() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, hasVideo = false), faults = faults)
        harness.open("song.flac")
        harness.core.play()
        harness.run(2.seconds)
        faults.audioSendsRefused = true
        harness.run(0.1.seconds)
        faults.audioSendsRefused = false
        harness.run(12.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status, "${harness.core.snapshots.value.error}")
        val refusals = harness.sink.framesPlayed
        assertTrue(refusals >= 480_000L, "a packet was lost: $refusals frames of 480000")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    /** An exact seek whose picture is there first still plays nothing from before its target. */
    @Test
    fun aSlowSoundDecoderPlaysNothingFromBeforeTheTarget() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000), faults = faults)
        harness.openWithRenderer("film.mp4")
        harness.core.play()
        harness.run(1.seconds)
        faults.audioSendsRefused = true
        val seek = launch { harness.core.seek(Pts(5_370_000), SeekMode.Precise) }
        harness.run(1.seconds)
        faults.audioSendsRefused = false
        seek.join()
        var least = harness.core.position()
        repeat(20) {
            harness.run(20.milliseconds)
            least = minOf(least, harness.core.position())
        }
        assertTrue(least >= 5_340.milliseconds, "the position went back to $least")
        val drift = harness.core.stats.value.avDrift
        assertTrue(drift.absoluteValue < 100.milliseconds, "picture and sound are $drift apart")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aSoundDecoderThatStopsAnsweringFails() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, hasVideo = false), faults = faults)
        harness.open("song.flac")
        harness.core.play()
        harness.run(2.seconds)
        faults.audioSendsRefused = true
        harness.run(7.seconds)
        assertTrue(harness.core.snapshots.value.status != PlaybackStatus.Failed, "the sound gets one new decoder first")
        harness.run(6.seconds)
        assertEquals(PlaybackStatus.Failed, harness.core.snapshots.value.status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    /** An output that takes no more sound and says nothing is opened again, once for each time it played (#1147). */
    @Test
    fun anOutputThatStopsWithoutAWordIsOpenedAgain() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.openWithRenderer("film.mp4")
        harness.core.play()
        harness.run(3.seconds)
        val second = ScriptedSink()
        harness.output.laterSinks += second
        harness.stopDevice()
        harness.run(8.seconds)
        assertEquals(0, second.openCount, "eight seconds are not enough")
        harness.run(4.seconds)
        assertEquals(1, second.openCount, "nothing noticed that the output stands")
        assertTrue(harness.sink.closed)
        // Nothing drives the second output either, and it is not replaced for ever.
        val stood = harness.core.position()
        harness.run(30.seconds)
        assertEquals(1, second.openCount)
        assertTrue(!second.closed)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        val device = backgroundScope.launch { second.runDevice(harness.clock) }
        harness.run(2.seconds)
        assertTrue(harness.core.position() > stood + 1.seconds, "the new output does not play on: $stood to ${harness.core.position()}")
        assertTrue(harness.core.stats.value.avDrift.absoluteValue < 100.milliseconds, "the sound came back ${harness.core.stats.value.avDrift} from the picture")
        device.cancel()
        harness.close()
    }

    /** The picture ran ahead at half speed while the sound stood. Both go on from where the viewer was. */
    @Test
    fun aNewOutputGoesOnWhereTheSoundStopped() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.openWithRenderer("film.mp4")
        harness.core.play()
        harness.run(3.seconds)
        val second = ScriptedSink()
        harness.output.laterSinks += second
        val device = backgroundScope.launch { second.runDevice(harness.clock) }
        harness.stopDevice()
        harness.run(9.seconds)
        val stood = harness.core.position()
        harness.run(5.seconds)
        assertEquals(1, second.openCount)
        val moved = harness.core.position() - stood
        assertTrue(moved in 2.seconds..4.seconds, "the position went from $stood to ${harness.core.position()}")
        assertTrue(harness.core.stats.value.avDrift.absoluteValue < 100.milliseconds, "the sound came back ${harness.core.stats.value.avDrift} from the picture")
        device.cancel()
        harness.close()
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
