package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import io.github.yuroyami.kiteplayer.audioviz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import kotlin.math.*

/** The only simulation owner. Both render paths consume this same snapshot. */
internal class NeonLoFiWorld {
    val history = NeonLoFiHistory()
    val flight = NeonLoFiFlight()
    val regions = NeonLoFiRegions()
    val lanes = FloatArray(16)
    val slowLanes = FloatArray(16)
    val impulses = FloatArray(16)
    /**
     * The impulses as the terraces' heights show them, eased over [CREST_SECONDS] both ways. A hit
     * that raised every terrace of its lanes at once lifted black faces over a red sky across the
     * frame on every beat, which is saturated red flashing (#972).
     */
    val crests = FloatArray(16)
    val profile = FloatArray(512)
    val accents = Array(8) { Accent() }
    val controls = floatArrayOf(0f, 1f, 1f, 1f, 0.5f, 1f, 1f, 1f, 0.6f, 1f, 0.7f, 1f, 1.1f)
    /** The sun's gaps, bass at the bottom: the bands sampled at [GAPS] places. */
    val gaps = FloatArray(GAPS)
    /**
     * The terraces back in time: a ring of [TERRACE_ROWS] rows of the 16 lanes, one row stamped every
     * [TERRACE_STEP] seconds of heard time. [terraceHead] is the newest row.
     */
    val terrace = FloatArray(TERRACE_ROWS * 16)
    private var terraceHead = 0
    private var terraceRows = 0
    private var terraceClock = 0f
    /** The form: the region with the most weight, an index into [FORMS]. */
    val form: Int get() = (0 until 4).maxBy { regions.weights[it] }
    /**
     * A morph relays the lanes or swaps the towers' sides, in turn. [laneMix] and [towerMix] ease from 0
     * to 1 over a cycle; at 1 the mirror flips and the mix starts again from 0.
     */
    var laneMix = 0f; private set
    var laneMirror = false; private set
    var towerMix = 0f; private set
    var towerSwap = false; private set
    private var lanesEasing = false
    private var towersEasing = false
    private var morphCount = 0
    /** How far the latest birth's cluster of four towers has risen, 0 to 1, or below 0 before any birth. */
    var clusterAge = -1f; private set
    private var cycleSeconds = 2f
    /** How strongly each note name, C to B, sounds now: the twelve towers' windows. */
    val notes = FloatArray(12)
    /** The waveform now, 0 to 1 either side of a half: the coast's reflection stripes. */
    val wave = FloatArray(NeonLoFiHistory.PROFILE) { 0.5f }
    /** A kick's pulse, and a hat's twinkle, each fading within a fraction of a second. */
    var kick = 0f; private set
    var hat = 0f; private set
    /** A shooting star's age in seconds, below zero when none is in the sky, and where it started. */
    var starAge = -1f; private set
    var starSeed = 0f; private set
    private var sinceStar = 99f
    private var barSeconds = 2f
    private val wanted = FloatArray(16)
    var slowLevel = 0f; private set
    var bass = 0f; private set
    var air = 0f; private set
    var body = 0f; private set
    var texture = 0f; private set
    var release = 0f; private set
    var retreat = 0f; private set
    private var projectedRevision = -1L
    var rain = 0f; private set
    /**
     * Heard seconds, in a Double: a Float clock stops adding a 144 Hz step after about 36 hours
     * (#349, #960). The shader takes [shaderTime] instead.
     */
    var time = 0.0; private set

    /**
     * [time] wrapped at [SHADER_TIME_PERIOD], for the shader, which reads it only through
     * sin(t * 0.5) and sin(t * 0.4). Both repeat every 20 pi seconds, so the wrap shows nothing.
     */
    val shaderTime: Float get() = (time % SHADER_TIME_PERIOD).toFloat()
    var eventCount = 0L; private set
    var compoundCount = 0L; private set
    var acceptedStrength = 0f; private set
    var profileRevision = 0L; private set
    var available = false; private set
    private var quiet = 0f
    private var rainWanted = false
    /** A breakdown's rain, which lasts until the next section or drop, however loud the music is. */
    private var breakdownRain = false
    private var lastEvents: AudioEventDelivery? = null
    private val seen = arrayOfNulls<AudioEvent>(96)
    private var seenAt = 0
    private var epoch = 0L
    private var lastTime = Double.NaN
    private var lastFrame: SpectrumFrame? = null
    private var settingsInitialized = false
    private var layoutInitialized = false

    class Accent {
        var age = 10f
        var strength = 0f
        var region = 0
        var timestamp = Long.MIN_VALUE
        val applied = FloatArray(16)
    }

    /** A morph: the lanes relay to their mirror, or the towers swap sides, in turn. */
    fun morph() {
        if (morphCount % 2 == 0) { lanesEasing = true; laneMix = 0f } else { towersEasing = true; towerMix = 0f }
        morphCount++
    }

    /** A birth: a cluster of four towers rises ahead over a cycle. */
    fun birth() { clusterAge = 0f }

    fun advance(state: VizRenderState, values: FloatArray, layout: Float, beatSeconds: Float = 0f,
        evolution: Evolution? = null, cycle: Float = 2f) {
        if (state.instant == lastTime && state.frame === lastFrame) return
        val dt = if (state.instant == lastTime) 0f else state.deltaSeconds.coerceIn(0f, 0.25f)
        lastTime = state.instant; lastFrame = state.frame
        val f = state.frame
        history.record(f)
        if (epoch != history.epoch) { clearActors(); epoch = history.epoch }
        // The controls follow the sliders while the player is paused, so a change shows at once.
        for (i in controls.indices) controls[i] = if (!settingsInitialized || i == 0 ||
            ((i == 6 || i == 9) && values[i] == 0f)) values[i]
            else NeonLoFiFlight.approach(controls[i], values[i], dt, 0.35f)
        settingsInitialized = true
        if (f.held) return
        cycleSeconds = cycle.coerceIn(0.5f, 8f)
        // A drop's lift-off and a breakdown's rain are their own moments, so only a plain morph changes the form.
        if (evolution != null) {
            if (!evolution.bloom && !evolution.collapse && evolution.morph) morph()
            if (evolution.birth) birth()
        }
        if (lanesEasing) {
            laneMix += dt / cycleSeconds
            if (laneMix >= 1f) { laneMirror = !laneMirror; laneMix = 0f; lanesEasing = false }
        }
        if (towersEasing) {
            towerMix += dt / cycleSeconds
            if (towerMix >= 1f) { towerSwap = !towerSwap; towerMix = 0f; towersEasing = false }
        }
        if (clusterAge >= 0f) clusterAge = min(1f, clusterAge + dt / cycleSeconds)
        available = f.availability == AnalysisAvailability.Ready
        val audible = if (available) f.audible else 0f
        if (available) NeonLoFiHistory.resample(f.bands, wanted)
        // Missing analysis is not silence or a musical boundary. Relax only the live foreground.
        if (!available) for (i in wanted.indices) wanted[i] *= exp(-dt * 1.5f)
        for (i in lanes.indices) {
            val before = lanes[i]
            lanes[i] = NeonLoFiFlight.approach(before, wanted[i], dt, if (wanted[i] > before) 0.035f else 0.18f)
            slowLanes[i] = NeonLoFiFlight.approach(slowLanes[i], wanted[i], dt, 0.35f)
            impulses[i] *= exp(-dt * 7f)
            crests[i] = NeonLoFiFlight.approach(crests[i], impulses[i], dt, CREST_SECONDS)
        }
        for (a in accents) a.age += dt
        release *= exp(-dt * 2.5f)
        retreat *= exp(-dt * 0.25f)
        kick *= exp(-dt / 0.18f)
        hat *= exp(-dt / 0.3f)
        sinceStar += dt * audible
        if (starAge >= 0f) { starAge += dt; if (starAge > STAR_SECONDS) starAge = -1f }
        barSeconds = if (beatSeconds > 0.15f) beatSeconds * 4f else 2f
        var structural = false
        val delivery = f.events
        if (available && audible > 0f && delivery != null && delivery !== lastEvents && !delivery.reset) {
            for (i in 0 until delivery.size) {
                val event = delivery[i].event
                if (seen.any { event.sameIdentity(it) }) continue
                seen[seenAt] = event; seenAt = (seenAt + 1) % seen.size
                val d = event.detection
                if (d.isHit) applyHit(d, (f.ptsMicros - d.ptsMicros).coerceAtLeast(0L) / 1_000_000f)
                if (d.confidence >= 0.55f && (d.kind == AudioEventKind.SectionBoundary ||
                    d.kind == AudioEventKind.Drop || d.kind == AudioEventKind.Breakdown)) {
                    structural = true
                    if (d.kind == AudioEventKind.Drop) {
                        release = max(release, d.strength * 0.45f)
                        for (b in 3..6) impulses[b] = (impulses[b] + d.strength * 0.16f).coerceAtMost(0.85f)
                    }
                    if (d.kind == AudioEventKind.Breakdown) {
                        retreat = max(retreat, d.strength * 0.7f)
                        breakdownRain = true
                    } else breakdownRain = false
                }
            }
        }
        lastEvents = delivery
        texture = NeonLoFiFlight.approach(texture, if (available) f.flatness else texture, dt, 0.35f)
        slowLevel = NeonLoFiFlight.approach(slowLevel, if (available) f.loudLong else 0f, dt, 1f)
        bass = NeonLoFiFlight.approach(bass, if (available) f.bass else 0f, dt, 0.1f)
        air = NeonLoFiFlight.approach(air, if (available) f.treble else 0f, dt, 0.12f)
        body = NeonLoFiFlight.approach(body, if (available) f.mid else 0f, dt, 0.15f)
        quiet = if (audible <= 0f) quiet + dt else 0f
        if (available && audible > 0f) {
            if (projectedRevision != history.revision) { history.project(); projectedRevision = history.revision }
            var changed = false
            for (i in profile.indices) {
                val v = NeonLoFiFlight.approach(profile[i], history.profile[i], dt, 0.35f)
                if (abs(v - profile[i]) > 0.00001f) changed = true
                profile[i] = v
            }
            if (changed) profileRevision++
        }
        // Measured zeros continue entering the ring while the last audible ridge holds still.
        flight.layout = if (layoutInitialized) NeonLoFiFlight.approach(flight.layout, layout, dt, 0.7f) else layout
        layoutInitialized = true
        flight.motion = state.motionScale.coerceIn(0f, 1f)
        flight.advance(dt, audible, if (available) f.mood else 0f, controls[6] * (1f - 0.45f * retreat), f.pulse, beatSeconds)
        // The terraces take a row of the lanes every quarter second of heard time, so back is time.
        terraceClock += dt
        while (terraceClock >= TERRACE_STEP) {
            terraceClock -= TERRACE_STEP
            terraceHead = (terraceHead + 1) % TERRACE_ROWS
            lanes.copyInto(terrace, terraceHead * 16)
            terraceRows = min(terraceRows + 1, TERRACE_ROWS)
        }
        // The sun's gaps are the bands at 32 places, bass at the bottom. Silence closes them to thin, even lines.
        for (g in 0 until GAPS) {
            val level = if (available) bandAt(f.bands, g / (GAPS - 1f)) else 0f
            gaps[g] = NeonLoFiFlight.approach(gaps[g], level * audible, dt, 0.06f)
        }
        // A tower's windows light while its note sounds: each note against the loudest one now.
        val chroma = f.chroma
        var loudest = 0f
        for (n in 0 until min(12, chroma.size)) loudest = max(loudest, chroma[n])
        for (n in 0..11) {
            val share = if (available && loudest > 0.05f && n < chroma.size) chroma[n] / loudest else 0f
            val lit = ((share - 0.55f) / 0.35f).coerceIn(0f, 1f) * audible
            notes[n] = NeonLoFiFlight.approach(notes[n], lit, dt, if (lit > notes[n]) 0.04f else 0.25f)
        }
        if (available && audible > 0f && f.scope.size > 1) {
            val gain = f.waveformGain
            for (i in wave.indices) wave[i] = (0.5f + 0.5f * f.scope[i * (f.scope.size - 1) / (wave.size - 1)] * gain).coerceIn(0f, 1f)
        }
        if (available && audible > 0f) regions.advance(dt, audible, controls[0].toInt() - 1,
            controls[5], layout, f.energy, f.density, f.centroid, structural)
        time += (dt * audible * state.motionScale).toDouble()
        if (available && audible > 0f && f.energy < 0.22f && f.density < 0.2f && layout > 0.45f) rainWanted = true
        if (available && f.energy > 0.42f) rainWanted = false
        val targetRain = if (audible > 0f && (rainWanted || breakdownRain)) 0.65f else 0f
        // A breakdown's rain arrives within a bar or so; a quiet passage's gathers slowly.
        rain = NeonLoFiFlight.approach(rain, targetRain, dt, if (quiet > 0f) 0.45f else if (targetRain > rain) (if (breakdownRain) 1.5f else 8f) else 14f)
        if (quiet > 3f) { flight.advance(0.25f, 0f, 0f, 0f, 0f); for (a in accents) a.age = 10f }
    }

    private fun applyHit(d: AudioDetection, lateness: Float) {
        eventCount++; acceptedStrength += d.strength
        val region = when (d.kind) { AudioEventKind.LowTransient -> 0; AudioEventKind.BodyTransient -> 1
            AudioEventKind.HighTransient -> 2; else -> 3 }
        val strength = d.strength * exp(-lateness * 5f)
        when (region) {
            0 -> kick = max(kick, strength)
            // A snare sends a shooting star across the sky, one a bar at most.
            1 -> if (sinceStar >= barSeconds && starAge < 0f) {
                starAge = 0f; sinceStar = 0f; starSeed = NeonLoFiDecor.hash(eventCount.toFloat(), 5f)
            }
            2 -> hat = max(hat, strength)
        }
        // Generic and regional descriptions of one attack share a bounded visual accent.
        val compound = accents.firstOrNull { it.age < 2.5f && abs(it.timestamp - d.ptsMicros) <= 25_000L }
        val accent = compound ?: accents.firstOrNull { it.age >= 2.5f }
            ?: accents.minBy { it.strength * exp(-it.age * 2f) }
        if (compound == null) {
            compoundCount++; accent.age = lateness; accent.strength = strength
            accent.region = region; accent.timestamp = d.ptsMicros; accent.applied.fill(0f)
        } else { accent.strength = max(accent.strength, strength); if (region != 3) accent.region = region }
        val first = when (region) { 0 -> 0; 1 -> 4; 2 -> 10; else -> wanted.indices.maxBy { wanted[it] } }
        val end = when (region) { 0 -> 4; 1 -> 10; 2 -> 16; else -> first + 1 }
        for (i in first until end) {
            val contribution = strength * 0.32f
            impulses[i] = (impulses[i] + max(0f, contribution - accent.applied[i])).coerceAtMost(0.85f)
            accent.applied[i] = max(accent.applied[i], contribution)
        }
    }

    companion object {
        /** The forms, the names of the Scene control's regions in the order of their weights. */
        val FORMS = listOf("Highway", "Mountain pass", "City", "Coast")
        const val GAPS = 32
        const val STAR_SECONDS = 0.9f

        /** The terrace ring: how many rows, how many heard seconds apart, and the depth that spans them. */
        const val TERRACE_ROWS = 16
        /** How slowly a terrace's crest follows a hit, as a time constant in heard seconds (#972). */
        const val CREST_SECONDS = 0.2f
        const val TERRACE_STEP = 0.25f
        const val FIELD_DEPTH = 48f
        const val FIELD_SECONDS = 4f

        /** [bands] at [position], 0 the lowest band and 1 the highest, between the two nearest. */
        fun bandAt(bands: FloatArray, position: Float): Float {
            if (bands.isEmpty()) return 0f
            val at = position.coerceIn(0f, 1f) * (bands.size - 1)
            val low = at.toInt().coerceAtMost(bands.size - 1)
            val high = min(low + 1, bands.size - 1)
            val v = bands[low] + (bands[high] - bands[low]) * (at - low)
            return if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        }
    }

    /**
     * A terrace's height at [worldZ]. Depth is time: the nearest quarter second is the live lanes, and
     * further back the terrace ring, blended between its rows so the field is continuous.
     */
    fun floorHeight(lane: Int, worldZ: Float, edge: Float = 1f): Float {
        // A relay mirrors the lanes across the band order, eased over a cycle.
        val from = if (laneMirror) 15 - lane else lane
        val here = laneHeight(from, worldZ, edge)
        return if (laneMix <= 0f) here else here + (laneHeight(15 - from, worldZ, edge) - here) * laneMix
    }

    /**
     * How loud [lane] was where [worldZ] lies in the field: the same delayed rows the heights read,
     * without the crest. The terraces light from this, so a hit lights each row as the field carries
     * it past rather than every row of a lane at once (#972).
     */
    fun floorLevel(lane: Int, worldZ: Float): Float {
        val from = if (laneMirror) 15 - lane else lane
        val ago = ((worldZ - flight.travel.toFloat()) / FIELD_DEPTH * FIELD_SECONDS).coerceAtLeast(0f)
        val here = laneAgo(from, ago)
        return if (laneMix <= 0f) here else here + (laneAgo(15 - from, ago) - here) * laneMix
    }

    private fun laneHeight(lane: Int, worldZ: Float, edge: Float): Float {
        val regional = when { lane < 4 -> bass; lane < 10 -> body; else -> air }
        val local = laneAgo(lane, ((worldZ - flight.travel.toFloat()) / FIELD_DEPTH * FIELD_SECONDS).coerceAtLeast(0f)) * 0.72f +
            slowLanes[lane] * 0.18f + regional * 0.10f
        val crest = crests[lane] * controls[10]
        return ((local.pow(0.8f) * 2.3f + crest) * controls[1] * edge).coerceIn(0f, 6f)
    }

    /** [lane] as it was [ago] heard seconds back: the live lane blended into the ring's rows. */
    private fun laneAgo(lane: Int, ago: Float): Float {
        if (terraceRows == 0) return lanes[lane]
        // The newest row was stamped terraceClock ago, and each row before it a step earlier.
        if (ago <= terraceClock) {
            val newest = terrace[terraceHead * 16 + lane]
            return if (terraceClock <= 0f) newest else lanes[lane] + (newest - lanes[lane]) * (ago / terraceClock)
        }
        val back = (ago - terraceClock) / TERRACE_STEP
        val last = terraceRows - 1
        val near = min(back.toInt(), last)
        val far = min(near + 1, last)
        val t = if (far == near) 0f else back - near
        val a = terrace[((terraceHead - near + TERRACE_ROWS) % TERRACE_ROWS) * 16 + lane]
        val b = terrace[((terraceHead - far + TERRACE_ROWS) % TERRACE_ROWS) * 16 + lane]
        return a + (b - a) * t
    }
    private fun clearActors() {
        lanes.fill(0f); slowLanes.fill(0f); impulses.fill(0f); crests.fill(0f); profile.fill(0f)
        terrace.fill(0f); terraceHead = 0; terraceRows = 0; terraceClock = 0f
        accents.forEach { it.age = 10f; it.timestamp = Long.MIN_VALUE }
        seen.fill(null); seenAt = 0; flight.reset(); regions.reset(); quiet = 0f; time = 0.0
        eventCount = 0; compoundCount = 0; acceptedStrength = 0f; rain = 0f; rainWanted = false
        slowLevel = 0f; bass = 0f; air = 0f; body = 0f; texture = 0f; retreat = 0f; wanted.fill(0f)
        gaps.fill(0f); notes.fill(0f); wave.fill(0.5f); kick = 0f; hat = 0f; starAge = -1f; sinceStar = 99f
        profileRevision++; projectedRevision = -1L; lastEvents = null; release = 0f; layoutInitialized = false
        breakdownRain = false
        laneMix = 0f; laneMirror = false; towerMix = 0f; towerSwap = false
        lanesEasing = false; towersEasing = false; morphCount = 0; clusterAge = -1f
    }
    fun reset() {
        history.clear(); clearActors(); epoch = history.epoch; lastFrame = null; lastTime = Double.NaN
        slowLevel = 0f; air = 0f; body = 0f; settingsInitialized = false
    }
}

/** The period both of the shader's uses of the world time repeat at: 4 pi and 5 pi divide 20 pi. */
internal const val SHADER_TIME_PERIOD: Double = 20.0 * kotlin.math.PI
