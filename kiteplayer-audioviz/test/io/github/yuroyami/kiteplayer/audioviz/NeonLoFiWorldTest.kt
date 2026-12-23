package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.*
import kotlin.math.*
import kotlin.test.*

class NeonLoFiWorldTest {
    private fun state(frame: SpectrumFrame, time: Float, dt: Float = 1f / 60f, motion: Float = 1f) =
        VizRenderState(frame, time, dt, VizPalette.Vapor).also { it.motionScale = motion }
    private fun run(world: NeonLoFiWorld, seconds: Float, fps: Int = 60, value: Float = 0.6f, start: Float = 0f,
        motion: Float = 1f, settings: FloatArray = world.controls.copyOf()) {
        for (i in 1..(seconds * fps).toInt()) {
            val t = start + i.toFloat() / fps
            world.advance(state(neonFrame((t * 1e6).toLong(), value), t, 1f / fps, motion), settings, 0.37f)
        }
    }
    private fun bandsFrame(t: Float, bands: FloatArray, held: Boolean = false) = SpectrumFrame(
        (t * 1e6).toLong(), bands, bands, FloatArray(0), 0.5f, 0f, 0f, 0f, 0f, 0f, held = held)

    /** A world fed [bands] for [seconds], with the car stopped. */
    private fun fed(bands: FloatArray, seconds: Float, w: NeonLoFiWorld = NeonLoFiWorld(), start: Float = 0f): NeonLoFiWorld {
        val settings = w.controls.copyOf().apply { this[6] = 0f }
        for (i in 1..(seconds * 60).toInt()) {
            val t = start + i / 60f
            w.advance(state(bandsFrame(t, bands), t), settings, 0.37f)
        }
        return w
    }

    @Test fun theHillsRiseWithTheHeardSongAndAPauseLeavesThem() {
        val quiet = fed(FloatArray(BAND_COUNT) { 0.05f }, 6f)
        val loud = fed(FloatArray(BAND_COUNT) { 0.9f }, 6f)
        // The left third holds the hills; the newest history stands in the middle of the table.
        val column = NeonLoFiWorld.RIDGE_COLUMNS / 5
        assertTrue(loud.profile[column] > quiet.profile[column] * 1.3f,
            "loud hills ${loud.profile[column]} against quiet ${quiet.profile[column]}")
        // The sea side stays level.
        assertTrue(loud.profile[NeonLoFiWorld.RIDGE_COLUMNS - 1] < 0.02f)
        val before = loud.profile.copyOf()
        repeat(120) { loud.advance(state(bandsFrame(6f, FloatArray(BAND_COUNT) { 0.1f }, held = true), 6f + it / 60f), loud.controls, 0.37f) }
        assertContentEquals(before, loud.profile)
    }

    @Test fun louderMusicDrivesTheCarFaster() {
        fun travelled(energy: Float): Double {
            val w = NeonLoFiWorld(); val bands = FloatArray(BAND_COUNT) { 0.4f }
            for (i in 1..600) {
                val t = i / 60f
                val frame = SpectrumFrame((t * 1e6).toLong(), bands, bands, FloatArray(0), energy, 0f, 0f, 0f, 0f, 0f)
                w.advance(state(frame, t), w.controls, 0.37f)
            }
            return w.flight.travel
        }
        val calm = travelled(0.1f); val loud = travelled(0.9f)
        assertTrue(calm > 0.0, "a calm song still drives")
        assertTrue(loud > calm * 1.4, "loud travelled $loud against calm $calm")
    }

    @Test fun theBandsStainTheirOwnLanesOfTheRoad() {
        val left = fed(FloatArray(BAND_COUNT) { if (it < BAND_COUNT / 8) 0.9f else 0.02f }, 2f)
        val right = fed(FloatArray(BAND_COUNT) { if (it >= BAND_COUNT * 7 / 8) 0.9f else 0.02f }, 2f)
        assertTrue(NeonLoFiFallback.stainOf(left, 0) > NeonLoFiFallback.stainOf(left, 7) + 0.3f)
        assertTrue(NeonLoFiFallback.stainOf(right, 7) > NeonLoFiFallback.stainOf(right, 0) + 0.3f)
    }

    @Test fun theFormIsTheRegionAndAutoStartsOnTheCoast() {
        val w = fed(FloatArray(BAND_COUNT) { 0.5f }, 2f)
        assertEquals("Coast", NeonLoFiWorld.FORMS[w.form])
        assertEquals((0 until 4).maxBy { w.regions.weights[it] }, w.form)
    }

    @Test fun aMorphTurnsTheBendAndABirthBringsANewHeadlandPast() {
        val w = fed(FloatArray(BAND_COUNT) { 0.5f }, 1f)
        val bend = w.flight.curvature(50f)
        w.flight.morph(0)
        fed(FloatArray(BAND_COUNT) { 0.5f }, 8f, w, 1f)
        assertTrue(w.flight.curvature(50f) > bend + 0.0004f, "the bend tightened from $bend to ${w.flight.curvature(50f)}")
        assertTrue(w.headlandAge < 0f)
        val rest = w.headlandTip
        val seed = w.headlandSeed
        w.birth()
        assertEquals(0f, w.headlandAge)
        assertTrue(w.headlandSeed != seed, "a birth seeds a new headland")
        var most = rest
        fed(FloatArray(BAND_COUNT) { 0.5f }, NeonLoFiWorld.HEADLAND_SECONDS * 0.5f, w, 9f)
        most = max(most, w.headlandTip)
        assertTrue(most > rest + 0.3f, "halfway the tip stands at $most, from $rest")
        fed(FloatArray(BAND_COUNT) { 0.5f }, NeonLoFiWorld.HEADLAND_SECONDS * 0.6f, w, 9f + NeonLoFiWorld.HEADLAND_SECONDS * 0.5f)
        assertTrue(w.headlandAge < 0f)
        assertEquals(rest, w.headlandTip, 0.001f)
    }

    @Test fun heldFreezesEveryActorWhileSilenceRecordsZerosAndSettles() {
        val w = NeonLoFiWorld(); run(w, 5f)
        val before = w.lanes.copyOf(); val profile = w.profile.copyOf(); val travel = w.flight.travel
        val time = w.time; val newest = w.history.newestMicros; val phase = w.flight.arcSin.copyOf()
        repeat(240) { w.advance(state(neonFrame(5_000_000, held = true), 6f + it / 60f), w.controls, 0.9f) }
        assertContentEquals(before, w.lanes); assertContentEquals(profile, w.profile)
        assertEquals(travel, w.flight.travel); assertEquals(time, w.time); assertEquals(newest, w.history.newestMicros)
        assertContentEquals(phase, w.flight.arcSin)
        run(w, 4f, value = 0f, start = 10f)
        assertTrue(w.lanes.all { it < 0.0001f }); assertEquals(0f, w.flight.velocity)
        assertContentEquals(profile, w.profile)
        assertEquals(0f, w.history.valueAt(14_000_000, 0))
    }
    @Test fun controlsFollowTheSlidersWhilePaused() {
        val w = NeonLoFiWorld(); run(w, 5f)
        val before = w.controls[3]
        val settings = w.controls.copyOf().apply { this[3] = before + 0.5f }
        repeat(180) { w.advance(state(neonFrame(5_000_000, held = true), 6f + it / 60f), settings, 0.9f) }
        assertEquals(settings[3], w.controls[3], 0.01f)
    }
    @Test fun seekingWhilePausedClearsOldHistoryWithoutReplayingHits() {
        val w = NeonLoFiWorld(); run(w, 5f)
        w.advance(state(neonFrame(1_000_000, held = true, revision = 2), 6f), w.controls, 0.37f)
        assertEquals(0, w.history.count)
        assertTrue(w.lanes.all { it == 0f }); assertTrue(w.profile.all { it == 0f })
        assertEquals(0L, w.eventCount)
    }
    @Test fun cameraStopAndReducedMotionPreserveLocalMusicAndHistory() {
        for (motion in listOf(0f, 0.3f, 1f)) {
            val w = NeonLoFiWorld(); val settings = w.controls.copyOf().apply { this[6] = 0f }
            run(w, 5f, motion = motion, settings = settings)
            assertEquals(0.0, w.flight.travel)
            assertTrue(w.lanes.sum() > 1f); assertTrue(w.history.count > 10)
        }
        val still = NeonLoFiWorld(); run(still, 5f, motion = 0f)
        assertEquals(0.0, still.flight.travel); assertEquals(0.0, still.time)
        val reduced = NeonLoFiWorld(); run(reduced, 5f, motion = 0.3f)
        val full = NeonLoFiWorld(); run(full, 5f)
        assertEquals(full.flight.travel * 0.3, reduced.flight.travel, 0.001)
    }
    @Test fun noRenderingOrRepeatedFrameCanConsumeAnEventTwice() {
        val w = NeonLoFiWorld(); run(w, 1f)
        fun event(sequence: Long, micros: Long, kind: AudioEventKind, strength: Float) = DeliveredAudioEvent(
            AudioEvent(Generation.Initial, 0, sequence, AudioDetection(kind, micros, micros, strength, 0.95f, 0.8f)), 0)
        val items = arrayOf(event(0, 1_010_000, AudioEventKind.LowTransient, 0.9f),
            event(1, 1_010_000, AudioEventKind.Onset, 0.9f),
            event(2, 1_042_000, AudioEventKind.LowTransient, 0.2f),
            event(3, 1_060_000, AudioEventKind.HighTransient, 0.6f))
        val bands = FloatArray(64) { 0.5f }
        val frame = SpectrumFrame(1_066_667, bands, bands, FloatArray(0), 0.5f, 0.5f, 0.5f, 0.5f, 0f, 0f,
            events = AudioEventDelivery(Generation.Initial, 0, 1_066_667, items))
        val sample = state(frame, 1.066667f, 1f / 15f)
        w.advance(sample, w.controls, 0.37f)
        assertEquals(4L, w.eventCount); assertEquals(2L, w.compoundCount)
        val live = w.accents.filter { it.age < 2.5f }
        assertEquals(2, live.size, "two attacks, two marks")
        assertEquals(0.9f * exp(-0.0567f * 5f), live.maxOf { it.strength }, 0.01f,
            "one attack's generic detection must not double its mark")
        val strengths = w.accents.map { it.strength }
        repeat(5) { w.advance(sample, w.controls, 0.37f) }
        assertEquals(strengths, w.accents.map { it.strength }); assertEquals(4L, w.eventCount)
        w.advance(state(frame, 1.08f), w.controls, 0.37f)
        assertEquals(4L, w.eventCount)
    }
    @Test fun theLanesFollowTheFullSpectrumWithNoTravelAndNoEvents() {
        val low = NeonLoFiWorld(); val high = NeonLoFiWorld()
        run(low, 2f, value = 0.2f, motion = 0f); run(high, 2f, value = 0.8f, motion = 0f)
        for (lane in 0..15) assertTrue(high.slowLanes[lane] > low.slowLanes[lane] * 1.8f)
        assertEquals(0L, low.eventCount); assertEquals(0L, high.eventCount)
        assertEquals(0.0, high.flight.travel)
    }

    private fun hit(w: NeonLoFiWorld, sequence: Long, micros: Long, kind: AudioEventKind, strength: Float = 0.9f) {
        val item = DeliveredAudioEvent(AudioEvent(Generation.Initial, 0, sequence,
            AudioDetection(kind, micros, micros, strength, 0.95f, 0.8f)), 0)
        val bands = FloatArray(64) { 0.5f }
        val frame = SpectrumFrame(micros, bands, bands, FloatArray(0), 0.5f, 0.5f, 0.5f, 0.5f, 0f, 0f,
            events = AudioEventDelivery(Generation.Initial, 0, micros, arrayOf(item)))
        w.advance(state(frame, micros / 1e6f), w.controls, 0.37f)
    }

    @Test fun aLowHitLeavesAStreakAheadOnAWheelTrackThatStaysWhereItLanded() {
        val w = NeonLoFiWorld(); run(w, 2f)
        val travel = w.flight.travel
        hit(w, 0, 2_016_667, AudioEventKind.LowTransient)
        val streak = w.accents.single { it.age < 2.5f }
        assertEquals(0, streak.region)
        assertEquals(travel + NeonLoFiWorld.STREAK_AHEAD, streak.z, 0.5)
        assertEquals(NeonLoFiWorld.WHEEL_TRACK, abs(streak.lateral - NeonLoFiFlight.CAMERA_X), 0.001f)
        assertTrue(w.puddle > 0.3f, "the wet patch lifts the reflection: ${w.puddle}")
        val z = streak.z
        run(w, 0.5f, start = 2.02f)
        assertTrue(w.flight.travel > travel + 1.0, "the car drove on")
        assertEquals(z, streak.z, "the streak keeps its world place")
        hit(w, 1, 2_533_333, AudioEventKind.LowTransient)
        val second = w.accents.filter { it.age < 2.5f && it !== streak }.single()
        assertTrue(abs(second.lateral - streak.lateral) > 1f, "the next streak takes the other wheel track")
    }

    @Test fun aBodyHitLightsARunOfTheRailAhead() {
        val w = NeonLoFiWorld(); run(w, 2f)
        hit(w, 0, 2_016_667, AudioEventKind.BodyTransient)
        val run = w.accents.single { it.age < 2.5f }
        assertEquals(1, run.region)
        assertEquals(NeonLoFiWorld.RAIL_X, run.lateral)
        assertTrue(w.railLight > 0.5f)
        assertEquals(0f, w.puddle)
    }

    @Test fun automaticRegionsNeedEvidenceAndSixtySecondDwell() {
        val region = NeonLoFiRegions()
        repeat(240 * 60) { region.advance(1f / 60, 1f, -1, 2f, 0.37f, 0.5f, 0.5f, 0.5f, false) }
        assertEquals(0, region.starts, "A held texture never becomes a timed carousel")
        region.advance(0.016f, 1f, -1, 2f, 0.37f, 0.5f, 0.5f, 0.5f, true)
        assertEquals(1, region.starts)
        repeat(59 * 60) { region.advance(1f / 60, 1f, -1, 2f, 0.37f, 0.8f, 0.9f, 0.1f, true) }
        assertEquals(1, region.starts)
        repeat(2 * 60) { region.advance(1f / 60, 1f, -1, 2f, 0.37f, 0.8f, 0.9f, 0.1f, true) }
        assertEquals(2, region.starts)
    }
    @Test fun retargetsStayContinuousAndWeightsConserveTheScene() {
        val region = NeonLoFiRegions()
        var previous = region.weights.copyOf()
        repeat(1800) { i ->
            region.advance(1f / 60, 1f, (i / 137) % 4, 1f, 0.37f, 0.5f, 0.5f, 0.5f, false)
            assertEquals(1f, region.weights.sum(), 0.0001f)
            assertTrue(region.weights.all { it in -0.00001f..1.00001f })
            if (i > 0) for (j in 0..3) assertTrue(abs(region.weights[j] - previous[j]) < 0.01f)
            previous = region.weights.copyOf()
        }
    }
    @Test fun resetReplaysTheSameConfiguredWorldWithoutLeakingThePreviousRoute() {
        val w = NeonLoFiWorld()
        fun replay(): List<Float> {
            for (i in 0..900) w.advance(state(neonFrame(i * 16_667L), i / 60f), w.controls, 0.84f)
            return w.lanes.toList() + w.profile.toList() + w.regions.weights.toList() +
                listOf(w.flight.travel.toFloat(), w.flight.steer, w.flight.layout, w.time.toFloat(), w.headlandTip)
        }
        val first = replay(); w.reset(); assertEquals(first, replay())
    }
    @Test fun simulationCadenceKeepsHistoryAndLocalGeometryConsistent() {
        val runs = listOf(15, 30, 60, 120).map { fps -> NeonLoFiWorld().also { run(it, 10f, fps) } }
        for (w in runs.drop(1)) {
            assertEquals(runs[0].history.newestMicros, w.history.newestMicros)
            assertContentEquals(runs[0].history.bands, w.history.bands)
            for (i in 0..15) assertEquals(runs[0].lanes[i], w.lanes[i], 0.0001f)
            assertEquals(runs[0].flight.travel, w.flight.travel, 0.25)
        }
    }
}
