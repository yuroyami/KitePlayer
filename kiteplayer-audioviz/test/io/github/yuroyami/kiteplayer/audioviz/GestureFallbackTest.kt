package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The visual cadence a drawing falls back on when the detectors accept nothing. */
class GestureFallbackTest {

    private fun frame(index: Int, energy: Float, level: Float = 0.3f): SpectrumFrame = SpectrumFrame(
        index * 1_000_000L / 60, FloatArray(1), FloatArray(1), FloatArray(1),
        energy, level, level, level, 0f, 0f,
    )

    @Test
    fun everyEighthCycleWithoutABoundaryIsATurn() {
        val gestures = Gestures()
        repeat(60 * 240) { index ->
            gestures.update(VizRenderState(frame(index, 0.5f), index / 60f, 1f / 60f, VizPalette.Classic))
        }
        assertEquals(0, gestures.sections, "a hand-built frame carries no boundary")
        assertTrue(gestures.cycles >= 8, "four minutes of free motion should complete eight cycles, had ${gestures.cycles}")
        assertEquals(gestures.cycles / 8, gestures.turns, "one turn per eight cycles")
    }

    @Test
    fun aPausedPlayerDoesNotTurnTheCycles() {
        val gestures = Gestures()
        repeat(60 * 4) { index ->
            gestures.update(VizRenderState(frame(index, 0.5f), index / 60f, 1f / 60f, VizPalette.Classic))
        }
        val cycles = gestures.cycles
        val phase = gestures.cyclePhase
        val slowPhase = gestures.slowCyclePhase
        val turns = gestures.turns
        val paused = frame(240, 0.5f).withEvents(held = true)
        repeat(60 * 240) { index ->
            gestures.update(VizRenderState(paused, 4f + index / 60f, 1f / 60f, VizPalette.Classic))
            assertFalse(gestures.turn, "a paused picture must not turn over at ${index / 60f} seconds")
        }
        assertEquals(cycles, gestures.cycles)
        assertEquals(phase, gestures.cyclePhase)
        assertEquals(slowPhase, gestures.slowCyclePhase)
        assertEquals(turns, gestures.turns)
    }

    @Test
    fun aPausedCameraDoesNotShake() {
        val camera = Camera2D(wander = 0f, shake = 0.02f, seed = 5)
        val hatty = SpectrumFrame(
            0L, FloatArray(1), FloatArray(1), FloatArray(1), 0.3f, 0.3f, 0.3f, 0.3f, 0f, 0f,
            hatPulse = 1f,
        ).withEvents(held = true)
        var restX = Float.NaN
        var restY = Float.NaN
        repeat(60) { index ->
            camera.advance(VizRenderState(hatty, index / 60f, 1f / 60f, VizPalette.Classic))
            if (index == 0) { restX = camera.panX; restY = camera.panY }
            assertEquals(restX, camera.panX, "the camera shook under a paused player")
            assertEquals(restY, camera.panY, "the camera shook under a paused player")
        }
    }

    @Test
    fun aPauseKeepsTheCycleLengthAndThePulseFlag() {
        val gestures = Gestures()
        val player = SongPlayer(SyntheticSong.drumLoop(14f))
        var last: SpectrumFrame? = null
        repeat(60 * 9) { index ->
            val frame = player.next(1f / 60f).also { last = it }
            gestures.update(VizRenderState(frame, index / 60f, 1f / 60f, VizPalette.Classic))
        }
        assertTrue(gestures.pulseUsable, "the drum loop should have a usable pulse by now")
        val length = gestures.cycleSeconds
        val paused = checkNotNull(last).withPulseHeld().withEvents(held = true)
        repeat(120) { index ->
            gestures.update(VizRenderState(paused, 9f + index / 60f, 1f / 60f, VizPalette.Classic))
            assertEquals(length, gestures.cycleSeconds, "the cycle length changed under a pause")
            assertTrue(gestures.pulseUsable, "the pulse flag changed under a pause")
        }
    }

    @Test
    fun aLongPauseDoesNotArmASurgeForTheFirstLoudHitAfterIt() {
        val gestures = Gestures()
        var index = 0
        // Three quiet seconds are not the six that a surge needs.
        repeat(60 * 3) { gestures.update(VizRenderState(frame(index, 0.1f), index / 60f, 1f / 60f, VizPalette.Classic)); index++ }
        val quiet = frame(index, 0.1f).withEvents(held = true)
        repeat(60 * 30) { gestures.update(VizRenderState(quiet, index / 60f, 1f / 60f, VizPalette.Classic)); index++ }
        var surged = false
        repeat(60 * 3) {
            gestures.update(VizRenderState(frame(index, 0.9f), index / 60f, 1f / 60f, VizPalette.Classic))
            if (gestures.surge) surged = true
            index++
        }
        assertTrue(!surged, "thirty paused seconds counted as a quiet stretch")
    }

    @Test
    fun silenceNeverTurns() {
        val gestures = Gestures()
        repeat(60 * 240) { index ->
            gestures.update(VizRenderState(frame(index, 0f, level = 0f), index / 60f, 1f / 60f, VizPalette.Classic))
        }
        assertEquals(0, gestures.turns)
    }

    @Test
    fun theFirstRiseAfterAQuietStretchSurgesOnceAMinute() {
        val gestures = Gestures()
        var surges = 0
        var firstSurgeAt = -1
        // Ten quiet seconds, five loud, ten quiet, five loud (inside the minute), then the same after it.
        val plan = listOf(10 to 0.1f, 5 to 0.9f, 10 to 0.1f, 5 to 0.9f, 40 to 0.1f, 5 to 0.9f)
        var index = 0
        for ((seconds, energy) in plan) {
            repeat(seconds * 60) {
                gestures.update(VizRenderState(frame(index, energy), index / 60f, 1f / 60f, VizPalette.Classic))
                if (gestures.surge) {
                    surges++
                    if (firstSurgeAt < 0) firstSurgeAt = index
                }
                index++
            }
        }
        assertEquals(2, surges, "the first rise surges, the rise inside the minute does not, the rise after it does")
        assertTrue(firstSurgeAt in 600..660, "the surge lands on the rise, at frame $firstSurgeAt")
        assertEquals(0, gestures.sections)
    }
}
