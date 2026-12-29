package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The sound fades at a pause, a play and a seek, and the volume moves over a time (#1759). */
class SoundFadesTest {

    private suspend fun TestScope.playing(fades: AudioFades): CoreHarness {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000), config = PlayerConfig(audio = AudioConfig(fades = fades)))
        harness.sink.cutsSound = true
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        return harness
    }

    /** The loudest sample of each step of 20 ms over the next [time]. */
    private suspend fun CoreHarness.levels(time: Duration): List<Float> = List((time / 20.milliseconds).toInt()) {
        sink.audibleValues.clear()
        run(20.milliseconds)
        sink.audibleValues.maxOfOrNull { abs(it) } ?: 0f
    }

    private val CoreHarness.shown get() = core.snapshots.value

    @Test
    fun aPauseFadesAndThenStopsThePictureAndThePositionTogether() = runTest {
        val harness = playing(AudioFades(pause = 500.milliseconds))
        val full = harness.levels(200.milliseconds).max()
        assertTrue(full > 0f, "nothing was heard, so this proves nothing")
        val pressedAt = harness.core.position()
        harness.core.pause()
        val fade = harness.levels(440.milliseconds)
        assertFalse(harness.shown.playRequested, "the button did not turn at the press")
        assertEquals(PlaybackStatus.Playing, harness.shown.status, "the player stopped before the fade ended")
        assertTrue(fade.zipWithNext().all { (a, b) -> b <= a + full * 0.01f }, "the level rose in the fade: $fade")
        assertTrue(fade.zipWithNext().all { (a, b) -> a - b < full * 0.1f }, "the level fell in a step: $fade")
        assertEquals(0.5f, fade[11] / full, 0.1f, "half way the level is not half: $fade")
        harness.run(300.milliseconds)
        assertEquals(PlaybackStatus.Paused, harness.shown.status)
        assertEquals(PauseReason.App, harness.shown.pauseReason)
        val stoppedAt = harness.core.position()
        assertTrue(stoppedAt - pressedAt in 440.milliseconds..560.milliseconds, "the fade took ${stoppedAt - pressedAt} of the item")
        harness.run(2.seconds)
        assertEquals(stoppedAt, harness.core.position(), "the position moved in the pause")
        harness.core.play()
        assertTrue(harness.levels(300.milliseconds).takeLast(5).all { it > full * 0.95f }, "the sound did not come back")
        harness.close()
    }

    /** What the player tells itself or is asked during the fade changes nothing of it (review of #1759). */
    @Test
    fun aQuestionLeavesTheFadeOfAPauseAlone() = runTest {
        val harness = playing(AudioFades(pause = 500.milliseconds))
        val full = harness.levels(200.milliseconds).max()
        harness.core.pause()
        harness.run(100.milliseconds)
        val asked = async { KitePlayer(harness.core).chapterPictureAt(1.seconds) }
        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.OverlayReached())
        val fall = harness.levels(200.milliseconds)
        assertTrue(asked.isCompleted)
        assertTrue(fall.zipWithNext().all { (a, b) -> a - b < full * 0.12f } && fall.last() > 0f, "the fade ended in a step: $fall")
        harness.close()
    }

    @Test
    fun aPlayDuringTheFadeTurnsItRound() = runTest {
        val harness = playing(AudioFades(pause = 600.milliseconds))
        val full = harness.levels(200.milliseconds).max()
        val before = harness.core.position()
        harness.core.pause()
        harness.run(300.milliseconds)
        harness.core.play()
        val rise = harness.levels(400.milliseconds)
        assertTrue(harness.shown.playRequested)
        assertEquals(0.5f, rise.first() / full, 0.12f, "the turn jumped: $rise")
        assertEquals(1f, rise.last() / full, 0.02f, "the sound did not come back: $rise")
        assertFalse(PlaybackStatus.Paused in harness.core.statusHistory.dropWhile { it != PlaybackStatus.Playing }, "the player paused")
        val moved = harness.core.position() - before
        assertTrue(abs((moved - 700.milliseconds).inWholeMilliseconds) < 60, "the position moved by $moved in 700 ms")
        harness.close()
    }

    @Test
    fun aPlayFadesIn() = runTest {
        val harness = playing(AudioFades(play = 400.milliseconds))
        val full = harness.levels(200.milliseconds).max()
        harness.core.pause()
        harness.run(300.milliseconds)
        assertEquals(PlaybackStatus.Paused, harness.shown.status)
        harness.core.play()
        val rise = harness.levels(600.milliseconds)
        val heard = rise.dropWhile { it == 0f }
        assertTrue(heard.first() < full * 0.15f, "the sound did not start in silence: $rise")
        assertTrue(rise.zipWithNext().all { (a, b) -> b - a < full * 0.12f }, "the level rose in a step: $rise")
        assertEquals(1f, rise.last() / full, 0.02f)
        harness.close()
    }

    @Test
    fun aSeekFadesOutAndIn() = runTest {
        val harness = playing(AudioFades(seek = 200.milliseconds))
        val full = harness.levels(200.milliseconds).max()
        val seek = async { harness.core.seek(Pts(10_000_000), SeekMode.Precise) }
        val levels = harness.levels(800.milliseconds)
        assertTrue(seek.isCompleted, "the seek still waits")
        val quiet = levels.indexOf(levels.min())
        assertTrue(quiet in 7..14 && levels[quiet] < full * 0.1f, "the sound went out after $quiet steps: $levels")
        assertTrue(levels.zipWithNext().all { (a, b) -> abs(a - b) < full * 0.25f }, "the level moved in a step: $levels")
        // The scripted sound after a seek has a level of its own.
        assertTrue(levels.takeLast(10).min() > full * 0.3f && levels.takeLast(10).toSet().size == 1, "the sound did not come back: $levels")
        assertTrue(harness.core.position() in 10.seconds..11.seconds, "${harness.core.position()}")
        harness.close()
    }

    @Test
    fun aCallPausesAtOnceAndASeekEndsTheFade() = runTest {
        val harness = playing(AudioFades(pause = 2.seconds))
        harness.core.pause(PauseReason.Interruption)
        harness.run(60.milliseconds)
        assertEquals(PlaybackStatus.Paused, harness.shown.status, "a call waited for the fade")
        harness.core.play()
        harness.run(300.milliseconds)
        harness.core.pause()
        harness.run(100.milliseconds)
        val seek = async { harness.core.seek(Pts(5_000_000), SeekMode.Precise) }
        harness.run(500.milliseconds)
        assertTrue(seek.isCompleted)
        assertEquals(PlaybackStatus.Paused, harness.shown.status)
        assertEquals(5.seconds, harness.core.position())
        harness.close()
    }

    @Test
    fun theVolumeMovesOverATimeAndTheSettingIsThereAtOnce() = runTest {
        val harness = playing(AudioFades.None)
        val full = harness.levels(200.milliseconds).max()
        harness.core.post(CoreCommand.SetVolume(0.2f, CompletableDeferred(), over = 1.seconds))
        val fall = harness.levels(500.milliseconds)
        assertEquals(0.2f, harness.shown.volume, "the setting crept with the sound")
        assertEquals(0.6f, fall.last() / full, 0.05f, "$fall")
        assertTrue(fall.zipWithNext().all { (a, b) -> a - b < full * 0.04f }, "the level fell in a step: $fall")
        harness.core.post(CoreCommand.SetVolume(1f, CompletableDeferred(), over = 400.milliseconds))
        val rise = harness.levels(500.milliseconds)
        assertEquals(0.6f, rise.first() / full, 0.1f, "the second change did not go on from the first: $rise")
        assertEquals(1f, rise.last() / full, 0.02f)
        harness.close()
    }

    @Test
    fun aFadeThatMakesNoSenseIsRefused() {
        assertFailsWith<IllegalArgumentException> { AudioFades(pause = (-1).milliseconds) }
        assertFailsWith<IllegalArgumentException> { AudioFades(seek = Duration.INFINITE) }
    }
}
