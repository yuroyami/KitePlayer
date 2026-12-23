package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchFields
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchScene
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rules of the clean signal and its faults, checked on its numbers without drawing it. */
class GlitchSceneTest {

    @Test
    fun theHistoryFollowsHeardTimeAtAnyDisplayRate() {
        val readings = ArrayList<Float>()
        for (rate in listOf(30, 60, 90, 120)) {
            val run = Run(rate = rate)
            // One second of quiet, then a loud second: the loud edge sits 1 s back after two seconds.
            repeat(rate * 2) { frame ->
                run.next(bands = FloatArray(BAND_COUNT) { if (frame < rate) 0.02f else 0.6f })
            }
            val values = FloatArray(GlitchFields.GROUPS)
            run.scene.fields.read(0.5, upper = false, values)
            val recent = values[10]
            run.scene.fields.read(1.5, upper = false, values)
            val old = values[10]
            assertTrue(recent > 0.8f && old < 0.2f, "at $rate Hz the edge is not 1 s back: $recent and $old")
            readings += recent
        }
        assertTrue(readings.max() - readings.min() < 0.02f, "the rate changes the history: $readings")
    }

    @Test
    fun aPauseWritesNoRowsAndASeekClearsThem() {
        val run = Run()
        repeat(120) { run.next(bands = FloatArray(BAND_COUNT) { 0.6f }) }
        val heard = run.scene.fields.heard
        repeat(60) { run.next(bands = FloatArray(BAND_COUNT) { 0.6f }, held = true) }
        assertEquals(heard, run.scene.fields.heard, "a pause wrote heard time")
        run.jumpBack()
        run.next(bands = FloatArray(BAND_COUNT))
        val values = FloatArray(GlitchFields.GROUPS)
        run.scene.fields.read(0.5, upper = true, values)
        assertTrue(values.all { it == 0f }, "a seek left the old rows")
    }

    @Test
    fun theTearHoldsThenEasesBackAndIsGoneBy90Milliseconds() {
        val run = Run(rate = 240)
        repeat(10) { run.next() }
        run.next(hits = listOf(AudioEventKind.BodyTransient to 1f))
        val start = run.scene.tearShift
        assertEquals(GlitchScene.SHIFT_MOST, start, 1e-5f, "a full hit shifts by the most")
        val shifts = ArrayList<Float>()
        repeat(30) { run.next(); shifts += run.scene.tearShift }
        // 240 steps a second: step k is k / 240 s after the hit.
        assertEquals(start, shifts[2], 1e-5f, "the shift holds through 12 ms")
        assertTrue(shifts[10] in 0.001f..start * 0.9f, "the shift eases back at 46 ms: ${shifts[10]}")
        assertTrue(shifts.drop(21).all { it == 0f }, "the tear is not gone by 90 ms: $shifts")
    }

    @Test
    fun aSoftHitDoesNotTearAndTheLockoutHoldsTheNext() {
        val run = Run()
        repeat(10) { run.next() }
        run.next(hits = listOf(AudioEventKind.BodyTransient to 0.2f))
        assertEquals(0, run.scene.tears, "a soft hit tore")
        run.next(hits = listOf(AudioEventKind.BodyTransient to 0.8f))
        repeat(5) { run.next() }
        run.next(hits = listOf(AudioEventKind.BodyTransient to 0.8f))
        assertEquals(1, run.scene.tears, "a hit 0.1 s later tore again")
        repeat(10) { run.next() }
        run.next(hits = listOf(AudioEventKind.BodyTransient to 0.8f))
        assertEquals(2, run.scene.tears, "a hit after the lockout did not tear")
    }

    @Test
    fun aRollEasesOutAndEndsAtExactlyZero() {
        val run = Run()
        repeat(10) { run.next() }
        run.next(structure = AudioEventKind.Drop)
        assertEquals(1, run.scene.rolls)
        val offsets = ArrayList<Float>()
        repeat(40) { run.next(); offsets += run.scene.rollOffset }
        assertTrue(offsets[0] < 0.05f, "the roll starts slowly: ${offsets[0]}")
        assertTrue(offsets.zipWithNext().take(26).all { (a, b) -> b >= a }, "the roll goes one way: $offsets")
        assertEquals(0f, offsets.last(), "the roll did not end at zero")
        // Another drop during a roll does not start a second one.
        run.next(structure = AudioEventKind.Drop)
        run.next(structure = AudioEventKind.Drop)
        assertEquals(2, run.scene.rolls)
    }

    @Test
    fun theTraceKeepsTheShapeInTimeOrderAndItsPolarity() {
        val run = Run()
        // One cycle of a tone: the crest comes first, the trough second.
        val scope = FloatArray(256) { 0.06f * sin(2f * PI.toFloat() * it / 256f) }
        repeat(60) { run.next(scope = scope) }
        val trace = run.scene.trace.copyOf(run.scene.points)
        val high = trace.indices.maxBy { trace[it] }
        val low = trace.indices.minBy { trace[it] }
        assertTrue(high < low, "time runs left to right: crest at $high, trough at $low")
        assertTrue(trace[high] > 0.25f && trace[low] < -0.25f, "the shape is too small: ${trace[high]} and ${trace[low]}")
        assertTrue(trace.all { it in -1f..1f }, "the trace left its range")
    }

    @Test
    fun theTraceDropsTheHissAndEasesFromOneWindowToTheNext() {
        // The old trace followed every sample, so hiss jittered it and each window replaced the last.
        val hiss = Run()
        val noise = Rng(3L)
        repeat(60) { hiss.next(scope = FloatArray(256) { 0.08f * (noise.next() * 2f - 1f) }) }
        val jitter = hiss.scene.trace.take(hiss.scene.points).maxOf { abs(it) }
        assertTrue(jitter < 0.15f, "hiss still shakes the trace: $jitter")

        val run = Run()
        val tone = FloatArray(256) { 0.06f * sin(2f * PI.toFloat() * it / 256f) }
        val flipped = FloatArray(256) { -tone[it] }
        repeat(60) { run.next(scope = tone) }
        val settled = run.scene.trace.copyOf(run.scene.points)
        val crest = settled.indices.maxBy { settled[it] }
        run.next(scope = flipped)
        val moved = (settled[crest] - run.scene.trace[crest]) / (2f * settled[crest])
        assertTrue(moved in 0.05f..0.35f, "one frame moved the shape by $moved of the way")
        repeat(30) { run.next(scope = flipped) }
        assertEquals(-settled[crest], run.scene.trace[crest], 0.05f * settled[crest], "the shape did not settle within half a second")
        // A pause holds the shape.
        val before = run.scene.trace[crest]
        repeat(10) { run.next(scope = tone, held = true) }
        assertEquals(before, run.scene.trace[crest], "a pause moved the trace")
    }

    @Test
    fun aLowHitIsTheClearestMoveOfTheTrace() {
        val tone = FloatArray(256) { 0.03f * sin(2f * PI.toFloat() * it / 256f) }
        val calm = Run()
        val kicked = Run()
        repeat(60) { calm.next(scope = tone); kicked.next(scope = tone) }
        calm.next(scope = tone)
        kicked.next(scope = tone, hits = listOf(AudioEventKind.LowTransient to 1f))
        repeat(3) { calm.next(scope = tone); kicked.next(scope = tone) }
        val still = calm.scene.trace.take(calm.scene.points).maxOf { abs(it) }
        val swollen = kicked.scene.trace.take(kicked.scene.points).maxOf { abs(it) }
        assertTrue(swollen > still * 1.25f, "a low hit did not swell the trace: $still against $swollen")
    }

    @Test
    fun aLowHitThickensTheTraceAndSettlesWithItsTimeConstant() {
        val run = Run()
        run.next(hits = listOf(AudioEventKind.LowTransient to 1f))
        assertEquals(1f, run.scene.lowHit, 1e-5f)
        repeat(3) { run.next() }
        assertEquals(exp(-3f / 60f / GlitchScene.LOW_HIT_TAU), run.scene.lowHit, 1e-3f)
    }

    @Test
    fun aMorphChangesTheMarksAndTheCarrier() {
        val scene = GlitchScene()
        val before = Triple(scene.markShare(), scene.gapCount(), scene.carrierReach())
        scene.morphTo(GlitchScene.FINE, 1f)
        repeat(200) { Run(scene).next() }
        val after = Triple(scene.markShare(), scene.gapCount(), scene.carrierReach())
        assertTrue(abs(before.second - after.second) > 1f, "the mark lengths did not change: $before against $after")
        assertTrue(before.third != after.third, "the carrier did not change")
    }

    @Test
    fun resetReplaysTheSameMusicTheSameWay() {
        val scene = GlitchScene()
        fun play(): List<Float> {
            val run = Run(scene)
            for (frame in 0 until 240) {
                val bands = FloatArray(BAND_COUNT) { band -> 0.25f + 0.2f * sin(frame * 0.1f + band * 0.2f) }
                val hits = when (frame % 30) {
                    0 -> listOf(AudioEventKind.LowTransient to 0.8f)
                    15 -> listOf(AudioEventKind.BodyTransient to 0.6f, AudioEventKind.HighTransient to 0.7f)
                    else -> emptyList()
                }
                run.next(bands = bands, hits = hits, structure = if (frame == 100) AudioEventKind.Drop else null)
            }
            val values = FloatArray(GlitchFields.GROUPS)
            scene.fields.read(0.7, upper = true, values)
            return values.toList() + listOf(scene.tearShift, scene.rollOffset, scene.lowHit, scene.tears.toFloat(), scene.tearAt)
        }
        val first = play()
        scene.reset()
        assertEquals(first, play())
    }

    /** One run of frames at [rate] a second, with the gestures the drawing's kit would keep. */
    private class Run(val scene: GlitchScene = GlitchScene(), private val rate: Int = 60) {
        private val gestures = Gestures()
        private val evolution = Evolution()
        private val random = Rng(5L)
        private var frame = 0
        private var sequence = 0L
        private var ptsOffset = 0L

        fun jumpBack() {
            ptsOffset -= frame * 1_000_000L / rate
        }

        fun next(
            bands: FloatArray = FloatArray(BAND_COUNT) { 0.25f },
            level: Float = 0.5f,
            hits: List<Pair<AudioEventKind, Float>> = emptyList(),
            structure: AudioEventKind? = null,
            held: Boolean = false,
            scope: FloatArray = FloatArray(128),
        ) {
            frame++
            val delta = 1f / rate
            val pts = frame * 1_000_000L / rate + ptsOffset
            val events = ArrayList<DeliveredAudioEvent>()
            for ((kind, strength) in hits) events += delivered(kind, pts, strength, AudioEventSource.LiveTransient)
            if (structure != null) events += delivered(structure, pts, 0.7f, AudioEventSource.LiveStructure)
            val analysis = SpectrumFrame(
                pts, bands, bands, scope, level, level, level, level, 0f, 0f,
                mood = 0.5f, density = 0.4f, held = held,
                events = AudioEventDelivery(Generation.Initial, 0L, pts, events.toTypedArray()),
            )
            val state = VizRenderState(analysis, frame * delta, delta, VizPalette.Prism)
            gestures.update(state)
            evolution.update(state, gestures)
            scene.advance(state, gestures, evolution, random, faultDepth = 1f)
        }

        private fun delivered(kind: AudioEventKind, pts: Long, strength: Float, source: AudioEventSource) =
            DeliveredAudioEvent(
                AudioEvent(Generation.Initial, 0L, ++sequence, AudioDetection(kind, pts, pts, strength, 0.9f, 0.5f), source),
                0L,
            )
    }
}
