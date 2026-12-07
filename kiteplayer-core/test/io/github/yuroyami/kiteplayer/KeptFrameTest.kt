package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The frame the video lane holds when a park comes never outlives its decoder (#1009). A seek's park
 * lets the lane keep that frame, so the seek closes it before the decoder flushes. Every other park
 * closes it before the lane parks, because a picture change can close the decoder during the park.
 *
 * Paused, the schedule takes no frame, so the lane fills it and then waits in the handover with the
 * frame the decoder handed out last. The scripted decoder notes that frame when it is still open as
 * the decoder flushes or closes.
 */
class KeptFrameTest {

    @Test
    fun aSeekClosesTheKeptFrameBeforeTheDecoderFlushes() = runTest(timeout = 60.seconds) {
        val script = MediaScript(durationUs = 20_000_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        harness.core.pause()
        harness.run(500.milliseconds)
        script.videoProbe.clear()

        assertIs<SeekResult.Applied>(harness.core.seek(Pts(12_000_000), SeekMode.Precise))
        assertTrue(script.videoProbe.lastFrameOpenAt.isEmpty(), "a kept frame outlived the decoder's flush: ${script.videoProbe.lastFrameOpenAt}")
        harness.core.play()
        harness.run(1.seconds)
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "a frame or a packet leaked")
        assertEquals(0, harness.ledger.doubleCloseCount, "a frame or a packet was closed twice")
    }

    @Test
    fun aPictureTurnedOffClosesTheHeldFrameBeforeItsDecoderCloses() = runTest(timeout = 60.seconds) {
        val script = MediaScript(durationUs = 20_000_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        harness.core.pause()
        harness.run(500.milliseconds)
        script.videoProbe.clear()

        harness.core.selectTrack(TrackKind.Video, null)
        harness.run(500.milliseconds)
        assertTrue(script.videoProbe.lastFrameOpenAt.isEmpty(), "a frame outlived its decoder: ${script.videoProbe.lastFrameOpenAt}")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "a frame or a packet leaked")
        assertEquals(0, harness.ledger.doubleCloseCount, "a frame or a packet was closed twice")
    }
}
