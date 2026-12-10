package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.VizQualityStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The render scale drops when frames run slow and climbs back slowly when they do not. */
class RenderQualityTest {

    @Test
    fun fiveSlowFramesTakeATenthOff() {
        val quality = RenderQuality()
        repeat(4) { quality.afterFrame(millis = 20f, deltaSeconds = 1f / 60f) }
        assertEquals(1f, quality.current, "four slow frames are not yet a pattern")
        quality.afterFrame(millis = 20f, deltaSeconds = 1f / 60f)
        assertEquals(0.9f, quality.current, 1e-4f, "the fifth takes a tenth off")
    }

    @Test
    fun quickFramesClimbBackTwoPercentASecond() {
        val quality = RenderQuality()
        repeat(15) { quality.afterFrame(millis = 20f, deltaSeconds = 1f / 60f) }
        val low = quality.current
        repeat(60) { quality.afterFrame(millis = 5f, deltaSeconds = 1f / 60f) }
        println("after three drops ${low}, a second of quick frames later ${quality.current}")
        assertEquals(low + 0.02f, quality.current, 1e-3f, "a second of quick frames should add two percent")
    }

    @Test
    fun itNeverGoesAboveWhatWasAskedFor() {
        val quality = RenderQuality(scale = 0.5f)
        repeat(600) { quality.afterFrame(millis = 1f, deltaSeconds = 1f / 60f) }
        assertTrue(quality.current <= 0.5f, "it should stay at or under the chosen scale, was ${quality.current}")
        val fixed = RenderQuality(dynamic = false)
        repeat(20) { fixed.afterFrame(millis = 40f, deltaSeconds = 1f / 60f) }
        assertEquals(1f, fixed.current, "with dynamic off it should never move")
    }

    @Test
    fun aSeverelyOverBudgetFrameReducesWorkImmediately() {
        val quality = RenderQuality()
        quality.afterFrame(millis = 500f, deltaSeconds = 0.1f)
        assertTrue(quality.current < 0.2f, "a half-second frame must not wait for four more stalls")
        assertTrue(quality.stepped < 0.25f, "dynamic feedback must be able to go below quarter scale")
        assertTrue(500f * quality.stepped * quality.stepped < 14f, "the next frame's estimated pixel work should fit")
    }

    @Test
    fun explicitFullResolutionStillWinsOverTheBudget() {
        val quality = RenderQuality(scale = 1f, dynamic = false)
        quality.afterFrame(millis = 500f, deltaSeconds = 0.1f)
        assertEquals(1f, quality.stepped)
    }

    /** On a 120 Hz screen 11 ms of trail work is more than a frame, so the buffer shrinks (#658). */
    @Test
    fun aFasterDisplayHasAShorterBudget() {
        val slow = RenderQuality()
        repeat(600) { slow.afterFrame(millis = 11f, deltaSeconds = 1f / 120f) }
        assertTrue(slow.current < 1f, "11 ms frames at 120 Hz kept the buffer at ${slow.current}")

        // 9 ms at 120 Hz is past its quick limit, so the buffer does not grow back.
        val held = RenderQuality()
        repeat(600) { held.afterFrame(millis = 30f, deltaSeconds = 1f / 120f) }
        val after = held.current
        repeat(600) { held.afterFrame(millis = 9f, deltaSeconds = 1f / 120f) }
        assertTrue(held.current <= after, "9 ms frames at 120 Hz grew the buffer from $after to ${held.current}")
    }

    /** The 60 Hz limits are the ones they always were, and a stall's long step does not raise them. */
    @Test
    fun theSixtyHertzLimitsAndAStallAreAsBefore() {
        val steady = RenderQuality()
        repeat(600) { steady.afterFrame(millis = 11f, deltaSeconds = 1f / 60f) }
        assertEquals(1f, steady.current, "11 ms at 60 Hz is inside its frame")
        val stalled = RenderQuality()
        repeat(10) { stalled.afterFrame(millis = 15f, deltaSeconds = 0.1f) }
        assertTrue(stalled.current < 1f, "a run of slow frames with stalled steps did not shrink the buffer")
    }

    /** The governor gives up soft detail in its order and takes it back in the reverse one (#682). */
    @Test
    fun theStepsGoInOrderAndComeBackInReverse() {
        val quality = RenderQuality()
        val all = RenderQuality.STEP_GLOW or RenderQuality.STEP_ECHO or RenderQuality.STEP_POOL or RenderQuality.STEP_RATE
        val seen = ArrayList<VizQualityStep>()
        repeat(120) {
            quality.afterFrame(millis = 20f, deltaSeconds = 1f / 60f, offered = all)
            for (step in quality.givenUp) if (step !in seen) seen += step
        }
        assertEquals(VizQualityStep.entries.toList(), seen, "the order of giving up")
        assertTrue(quality.current <= 0.5f, "the echo went to its step floor first, it is at ${quality.current}")

        val back = ArrayList<VizQualityStep>()
        var before = quality.givenUp
        repeat(60 * 60) {
            quality.afterFrame(millis = 5f, deltaSeconds = 1f / 60f, offered = all)
            for (step in before) if (step !in quality.givenUp) back += step
            before = quality.givenUp
        }
        assertEquals(VizQualityStep.entries.reversed(), back, "the order of taking back")
        assertTrue(quality.givenUp.isEmpty(), "still given up after a minute of quick frames: ${quality.givenUp}")
    }

    /** A step the frame does not offer is never given up, and a frame that offers nothing changes nothing. */
    @Test
    fun onlyWhatAFrameOffersIsGivenUp() {
        val fixed = RenderQuality()
        repeat(100) { fixed.afterFrame(millis = 20f, deltaSeconds = 1f / 60f, offered = 0) }
        assertTrue(fixed.givenUp.isEmpty(), "a fixed cost frame gave up ${fixed.givenUp}")
        assertEquals(1f, fixed.current)

        val noGlow = RenderQuality()
        repeat(5) { noGlow.afterFrame(millis = 20f, deltaSeconds = 1f / 60f, offered = RenderQuality.STEP_ECHO or RenderQuality.STEP_POOL) }
        assertEquals(setOf(VizQualityStep.EchoResolution), noGlow.givenUp, "without a glow the echo goes first")

        val off = RenderQuality(dynamic = false)
        repeat(100) { off.afterFrame(millis = 40f, deltaSeconds = 1f / 60f, offered = RenderQuality.STEP_GLOW or RenderQuality.STEP_POOL) }
        assertTrue(off.givenUp.isEmpty(), "with the governor off it gave up ${off.givenUp}")
    }

    /** A step whose saving the frame could not afford again stays given up, so the picture does not flicker. */
    @Test
    fun aStepThatWouldNotFitIsNotTakenBack() {
        val quality = RenderQuality()
        val glow = RenderQuality.STEP_GLOW
        // 20 ms with the glow and 9 ms without, as a measured frame would read.
        fun frame() = quality.afterFrame(if (VizQualityStep.Glow in quality.givenUp) 9f else 20f, 1f / 60f, glow)
        var changes = 0
        var was = quality.givenUp
        repeat(60 * 30) {
            frame()
            if (quality.givenUp != was) changes++
            was = quality.givenUp
        }
        // Without the glow the frame is 9 ms, and the 11 ms it saved would take it past the budget,
        // so it is given up once and never taken back.
        assertEquals(1, changes, "the glow came and went $changes times in thirty seconds")
    }
}
