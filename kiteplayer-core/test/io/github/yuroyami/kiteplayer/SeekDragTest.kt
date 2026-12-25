package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A finger on the seek bar asks for a new place 60 times a second, and the viewer watches the picture (#1854). */
class SeekDragTest {

    @Test
    fun aDragOverKeyframesShowsAPictureForNearlyEverySeek() = runTest {
        val shown = picturesOfADrag(SeekMode.Keyframe, decode = 40)
        assertTrue(shown >= 20, "a decoder that needs 40 ms for a picture showed $shown in two seconds")
    }

    @Test
    fun aDragWithTheRefiningModeShowsItsKeyframes() = runTest {
        val shown = picturesOfADrag(SeekMode.KeyframeThenRefine, decode = 40)
        assertTrue(shown >= 20, "a decoder that needs 40 ms for a picture showed $shown in two seconds")
    }

    @Test
    fun aPreciseDragShowsPicturesOnTheWayToAFarTarget() = runTest {
        // The keyframes are eight seconds apart, so the decoder needs seconds for most targets.
        val shown = picturesOfADrag(SeekMode.Precise, decode = 40)
        assertTrue(shown >= 4, "the picture stood still: $shown in two seconds")
    }

    @Test
    fun aPreciseSeekThatGaveWayIsAnsweredAsSuperseded() = runTest {
        val harness = harness(decode = 40)
        val before = harness.renderer?.count ?: 0
        val first = async { harness.core.seek(Pts(7_000_000), SeekMode.Precise) }
        harness.run(50.milliseconds)
        harness.core.seekLater(Pts(15_000_000), SeekMode.Precise)
        harness.run(700.milliseconds)
        assertTrue(first.isCompleted, "the older seek went on past its time")
        assertIs<SeekResult.Superseded>(first.await())
        assertEquals(1, (harness.renderer?.count ?: 0) - before, "the older seek shows one picture and gives way")
        harness.run(10.seconds)
        assertTrue(harness.renderer!!.presentations.last().pts.micros >= 15_000_000, "the last request lands exactly")
        harness.close()
    }

    private suspend fun TestScope.harness(decode: Int): CoreHarness {
        val faults = FaultPlan()
        val script = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 8_000_000)
        val harness = CoreHarness(this, script = script, faults = faults)
        harness.openWithRenderer()
        faults.videoDecodeSendDelay = decode.milliseconds
        return harness
    }

    /** The pictures that a paused player shows in a drag of two seconds. */
    private suspend fun TestScope.picturesOfADrag(mode: SeekMode, decode: Int): Int {
        val harness = harness(decode)
        val before = harness.renderer?.count ?: 0
        var target = 5_000_000L
        repeat(125) {
            target += 160_000
            harness.core.seekLater(Pts(target), mode)
            harness.run(16.milliseconds)
        }
        val shown = (harness.renderer?.count ?: 0) - before
        harness.run(15.seconds)
        if (mode != SeekMode.Keyframe) {
            val last = harness.renderer!!.presentations.last().pts.micros
            assertTrue(last in target..target + 40_000, "the drag ended at $target and the picture is of $last")
        }
        harness.close()
        return shown
    }
}
