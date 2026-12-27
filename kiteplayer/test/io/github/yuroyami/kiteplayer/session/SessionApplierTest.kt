package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The doing half, which is where a reversible duck either works or quietly does not.
 *
 * The order inside a single event matters as much as the calls themselves, so these assert the
 * whole recorded sequence rather than the final volume.
 */
class SessionApplierTest {

    private fun applier(target: FakeTarget, policy: InterruptionPolicy = InterruptionPolicy()) =
        InterruptionApplier(target, policy)

    @Test
    fun `ducking lowers the sound by a factor and lifts it on gain`() {
        val target = FakeTarget(volume = 0.6f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        assertEquals(0.2f, target.duckLevel)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(1f, target.duckLevel)
        assertEquals(listOf("duck 0.2", "duck 1.0"), target.calls)
        assertEquals(0.6f, target.volume, "a duck never writes the listener's volume")
    }

    @Test
    fun `a second duckable loss does not duck twice`() {
        val target = FakeTarget(volume = 0.8f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(listOf("duck 0.2", "duck 1.0"), target.calls)
    }

    @Test
    fun `a permanent loss while ducked lifts the duck before it pauses`() {
        val target = FakeTarget(volume = 0.9f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        target.calls.clear()
        applier.handle(InterruptionEvent.Lost)
        assertEquals(listOf("duck 1.0", "pause"), target.calls)
    }

    // A duck multiplies the volume, so quiet playback gets quieter, never louder (#280).
    @Test
    fun `a duck never raises a quiet volume`() {
        val target = FakeTarget(volume = 0.05f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        assertEquals(0.05f, target.volume, "the duck wrote the volume")
        assertEquals(true, target.volume * target.duckLevel <= 0.05f, "the duck made quiet playback louder")
    }

    @Test
    fun `a volume the listener sets while ducked survives the end of the duck`() {
        val target = FakeTarget(volume = 0.5f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        target.userSetsVolume(0f)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(0f, target.volume, "the end of the duck overwrote the listener's own change")
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        applier.release()
        assertEquals(1f, target.duckLevel, "closing left the player ducked")
    }

    // A policy resumes only the pause it made (#278).
    @Test
    fun `a regained focus does not resume a player the listener played and paused meanwhile`() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        target.userPlays()
        target.userPauses()
        target.calls.clear()
        applier.handle(InterruptionEvent.Gained)
        assertEquals(emptyList(), target.calls, "the listener's own pause was undone")
    }

    @Test
    fun `a regained focus still resumes a pause nobody touched`() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(listOf("pause", "play"), target.calls)
    }

    @Test
    fun `closing lifts the duck`() {
        val target = FakeTarget(volume = 0.5f)
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransientCanDuck)
        applier.release()
        assertEquals(1f, target.duckLevel)
        assertEquals(0.5f, target.volume)
    }

    @Test
    fun `a short loss pauses and then plays again`() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(listOf("pause", "play"), target.calls)
    }

    // A play during a call starts when the call ends (#451).
    @Test
    fun `a delayed focus pauses the player and the gain that arrives plays it`() {
        val target = FakeTarget()
        val applier = applier(target, InterruptionPolicy(resumeAfterTransient = false))
        applier.focusDelayed()
        applier.handle(InterruptionEvent.Gained)
        assertEquals(listOf("pause", "play"), target.calls, "the gain after the wait did not start the sound")
    }

    @Test
    fun `a pause while waiting for focus cancels the wait`() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.focusDelayed()
        target.userPauses()
        target.calls.clear()
        applier.handle(InterruptionEvent.Gained)
        assertEquals(emptyList(), target.calls, "the gain played over the listener's pause")
    }

    @Test
    fun `a delayed focus on a paused player plays nothing later`() {
        val target = FakeTarget(playing = false)
        val applier = applier(target)
        applier.focusDelayed()
        applier.handle(InterruptionEvent.Gained)
        assertEquals(emptyList(), target.calls)
    }

    // The snapshot tells the app why it paused, and whether it goes on (#1758).
    @Test
    fun aGuardNamesTheReasonAndWhetherItPlaysAgain() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        assertEquals(PauseReason.Interruption to true, target.reason to target.resumes)
        applier.handle(InterruptionEvent.Gained)
        applier.handle(InterruptionEvent.BecameNoisy)
        assertEquals(PauseReason.HeadphonesUnplugged to false, target.reason to target.resumes)
        target.userPlays()
        applier.handle(InterruptionEvent.Lost)
        assertEquals(PauseReason.Interruption to false, target.reason to target.resumes)
    }

    @Test
    fun aShortLossWithNoResumeInThePolicyPromisesNothing() {
        val target = FakeTarget()
        applier(target, InterruptionPolicy(resumeAfterTransient = false)).handle(InterruptionEvent.LostTransient)
        assertEquals(PauseReason.Interruption to false, target.reason to target.resumes)
    }

    @Test
    fun aLossForGoodDuringACallTakesThePromiseBack() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        applier.handle(InterruptionEvent.Lost)
        assertEquals(PauseReason.Interruption to false, target.reason to target.resumes)
        assertEquals(listOf("pause"), target.calls)
    }

    @Test
    fun aCallThatEndsWithNoRightToPlayTakesThePromiseBack() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        applier.endedForGood()
        assertEquals(PauseReason.Interruption to false, target.reason to target.resumes)
        applier.handle(InterruptionEvent.Gained)
        assertEquals(listOf("pause"), target.calls)
    }

    @Test
    fun aPromiseThatTheListenerOverrodeIsNotTouched() {
        val target = FakeTarget()
        val applier = applier(target)
        applier.handle(InterruptionEvent.LostTransient)
        target.userPauses()
        val mark = target.transportMark
        applier.handle(InterruptionEvent.Lost)
        assertEquals(mark, target.transportMark)
    }

    @Test
    fun aTripToTheBackgroundIsAReasonThatEndsWithTheReturn() {
        val target = FakeTarget()
        val applier = BackgroundApplier(target, BackgroundPolicy.PauseAll)
        applier.handle(foreground = false)
        assertEquals(PauseReason.Background to true, target.reason to target.resumes)
        applier.release()
        assertEquals(false, target.resumes)
    }

    /** The silence between two rounds and the wait at a marker end by themselves, so the sound stays held (#1763). */
    @Test
    fun aSilenceThatEndsByItselfCountsAsPlayback() {
        val silent = PlayerSnapshot(status = PlaybackStatus.Ended, pauseReason = PauseReason.LoopRounds, resumesByItself = true)
        assertTrue(silent.waitsToGoOn)
        assertEquals(PlaybackStatus.Paused, silent.statusForFocus)
        assertFalse(silent.copy(resumesByItself = false).waitsToGoOn)
        assertEquals(PlaybackStatus.Ended, silent.copy(resumesByItself = false).statusForFocus)
        // A call in the silence of a repeated item keeps the sound, or its end is not told and nothing goes on.
        assertEquals(PlaybackStatus.Paused, silent.copy(pauseReason = PauseReason.Interruption).statusForFocus)
        // A guard's own pause for a call is a pause, or the next guard would take it over.
        assertFalse(silent.copy(status = PlaybackStatus.Paused, pauseReason = PauseReason.Interruption).waitsToGoOn)
    }
}
