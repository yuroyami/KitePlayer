@file:OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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

    /**
     * An aborted seek releases the lane with its kept frame. A picture turned off right behind it
     * parks the lane again before the lane leaves its park, so the lane never gets to close the
     * frame itself. The actor must close it before the decoder closes. The test holds the video
     * decode lane from the seek's park until the second park is asked, which fixes that order.
     */
    @Test
    fun aParkRightAfterAnAbortedSeekClosesTheKeptFrame() = runTest(timeout = 60.seconds) {
        val script = MediaScript(durationUs = 20_000_000)
        val lane = HeldLane(StandardTestDispatcher(testScheduler))
        val harness = CoreHarness(
            this,
            script = script,
            faults = FaultPlan().apply { readWedgesAfter = 200 },
            config = PlayerConfig(buffer = BufferPolicy(stallTimeout = 10.minutes)),
            videoDecodeDispatcher = lane,
        )
        harness.openWithRenderer()
        harness.core.play()
        repeat(3_000) {
            if (harness.source.wedgedAtNanos != null) return@repeat
            harness.run(10.milliseconds)
        }
        assertTrue(harness.source.wedgedAtNanos != null, "the scripted read never wedged")
        harness.core.pause()
        harness.run(500.milliseconds)
        script.videoProbe.clear()

        val seek = async { harness.core.seek(Pts(12_000_000), SeekMode.Precise) }
        // The lane parks for the seek, which then waits for the wedged demux lane.
        harness.run(50.milliseconds)
        lane.held = true
        val off = async { harness.core.selectTrack(TrackKind.Video, null) }
        repeat(3_000) {
            if (seek.isCompleted) return@repeat
            harness.run(5.milliseconds)
        }
        assertIs<SeekResult.Rejected>(seek.await())
        // The actor goes on to the picture off and asks the lane to park again.
        harness.run(10.milliseconds)
        lane.held = false
        harness.run(500.milliseconds)
        off.await()
        assertTrue(script.videoProbe.lastFrameOpenAt.isEmpty(), "a kept frame outlived its decoder: ${script.videoProbe.lastFrameOpenAt}")
        harness.source.releaseWedge()
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "a frame or a packet leaked")
        assertEquals(0, harness.ledger.doubleCloseCount, "a frame or a packet was closed twice")
    }

    /** A lane that queues its work while [held], and keeps the test's virtual timers. */
    private class HeldLane(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay {
        private val waiting = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        var held = false
            set(value) {
                field = value
                if (!value) while (waiting.isNotEmpty()) waiting.removeFirst().let { (context, block) -> inner.dispatch(context, block) }
            }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (held) waiting += context to block else inner.dispatch(context, block)
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
            (inner as Delay).scheduleResumeAfterDelay(timeMillis, continuation)

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
            (inner as Delay).invokeOnTimeout(timeMillis, block, context)
    }
}
