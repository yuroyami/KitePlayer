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
    /** The bands in 16 lanes, live and eased, for the wet stains across the road. */
    val lanes = FloatArray(16)
    val slowLanes = FloatArray(16)
    /** The eased low lanes and high lanes, the sources of [skyLows] and [skyHighs]. */
    val lows: Float get() = (slowLanes[0] + slowLanes[1] + slowLanes[2] + slowLanes[3]) * 0.25f
    val highs: Float get() { var s = 0f; for (i in 7 until 16) s += slowLanes[i]; return s / 9f }
    /** [lows] and [highs] over several seconds, which shape the column and tint the sky without following a beat. */
    var skyLows = 0f; private set
    var skyHighs = 0f; private set
    /** The puddle's light on the column and the lamp lines, which rises over [FLARE_RISE_SECONDS] so a hit never flashes. */
    var flare = 0f; private set
    /**
     * The land across the screen, in shares of the view's height above the horizon: [RIDGE_COLUMNS]
     * columns of the near ridge, then as many of the far ridge. Both paths read this one table.
     */
    val profile = FloatArray(RIDGE_COLUMNS * 2)
    val accents = Array(8) { Accent() }
    val controls = floatArrayOf(0f, 1f, 1f, 1f, 0.5f, 1f, 1f, 1f, 0.6f, 1f, 0.7f, 1f, 1.1f)
    /** The form: the region with the most weight, an index into [FORMS]. */
    val form: Int get() = (0 until 4).maxBy { regions.weights[it] }
    var slowLevel = 0f; private set
    var bass = 0f; private set
    var air = 0f; private set
    var body = 0f; private set
    var texture = 0f; private set
    /** How wet the road is, 0 to 1: a base sheen, raised by a breakdown and by a quiet passage. */
    var wet = BASE_WET; private set
    /** The warm wet patch low hits leave on the road: it lifts the sun's reflection, then dries. */
    var puddle = 0f; private set
    /** The rail's own light from body hits, and how open the view stands after a drop. */
    var railLight = 0f; private set
    var open = 0f; private set
    private var openTarget = 0f
    private var openHold = 0f
    /** A breakdown's rain, which lasts until the next section or drop, however loud the music is. */
    var rain = 0f; private set
    /** How far the hills' rock has been carried, which stands still with the land in a silence. */
    private var rockAt = 0.0
    /** The spectrum's mean as last heard at full audibility, which the land breathes with. */
    private var landNow = NOW_PIVOT
    /**
     * The headland pass: how far it has come, 0 to 1, or below 0 when none runs. At 0.5 the near
     * silhouette stands over the lower sun; at 1 it has slid back out and the sea lies open.
     */
    var headlandAge = -1f; private set
    var headlandSeed = 0.37f; private set
    /** Where the headland's tip stands now, as a share of the width. */
    var headlandTip = HEADLAND_REST; private set
    /** How many births have seeded a new headland. */
    var headlandsSeen = 0; private set
    /**
     * Heard seconds at the surface's motion allowance, in a Double: a Float clock stops adding a 144 Hz step after about 36 hours
     * (#349, #960).
     */
    var time = 0.0; private set
    var eventCount = 0L; private set
    var compoundCount = 0L; private set
    var acceptedStrength = 0f; private set
    var available = false; private set
    private var quiet = 0f
    private var rainWanted = false
    private var breakdownRain = false
    private var lastEvents: AudioEventDelivery? = null
    private val seen = arrayOfNulls<AudioEvent>(96)
    private var seenAt = 0
    private var epoch = 0L
    private var lastTime = Double.NaN
    private var lastFrame: SpectrumFrame? = null
    private var settingsInitialized = false
    private var layoutInitialized = false
    private var morphCount = 0
    private val wanted = FloatArray(16)
    /** The recent travel by media time, so a late hit lands where the car was when it sounded. */
    private val travelTimes = LongArray(TRAVEL_RING) { Long.MIN_VALUE }
    private val travelAt = DoubleArray(TRAVEL_RING)
    private var travelHead = 0
    private var trackSide = 0

    /**
     * One hit's mark in the world. A low hit is a warm streak on a wheel track; a body hit is a short
     * lit run of the rail. Each stays at its world place [z] while the car drives over or past it.
     */
    class Accent {
        var age = 10f
        var strength = 0f
        /** 0 a low hit's streak, 1 a body hit's rail run, 2 a high hit, 3 anything else. */
        var region = 0
        var timestamp = Long.MIN_VALUE
        /** World distance of the mark's middle, its road-local x, its length and the road's wetness at birth. */
        var z = 0.0
        var lateral = 0f
        var length = 0f
        var wetness = 0f
    }

    fun advance(state: VizRenderState, values: FloatArray, layout: Float, beatSeconds: Float = 0f,
        evolution: Evolution? = null) {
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
        if (evolution != null) {
            if (!evolution.bloom && !evolution.collapse && evolution.morph) { flight.morph(morphCount); morphCount++ }
            if (evolution.birth) birth()
        }
        available = f.availability == AnalysisAvailability.Ready
        val audible = if (available) f.audible else 0f
        if (available) NeonLoFiHistory.resample(f.bands, wanted)
        // Missing analysis is not silence or a musical boundary. Relax only the live foreground.
        if (!available) for (i in wanted.indices) wanted[i] *= exp(-dt * 1.5f)
        for (i in lanes.indices) {
            val before = lanes[i]
            lanes[i] = NeonLoFiFlight.approach(before, wanted[i], dt, if (wanted[i] > before) 0.035f else 0.18f)
            slowLanes[i] = NeonLoFiFlight.approach(slowLanes[i], wanted[i], dt, STAIN_SECONDS)
        }
        for (a in accents) a.age += dt
        // Every hit light rises at once and fades slower than a flash's half, so it never flashes.
        puddle *= exp(-dt / PUDDLE_SECONDS)
        flare = if (puddle > flare) NeonLoFiFlight.approach(flare, puddle, dt, FLARE_RISE_SECONDS) else puddle
        railLight *= exp(-dt / RAIL_SECONDS)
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
                    when (d.kind) {
                        // A drop picks the open end: the land lowers and a headland in view slides away.
                        AudioEventKind.Drop -> {
                            openTarget = 1f; openHold = OPEN_SECONDS; breakdownRain = false
                            if (headlandAge in 0f..0.5f) headlandAge = 1f - headlandAge
                        }
                        AudioEventKind.Breakdown -> breakdownRain = true
                        else -> { breakdownRain = false; startHeadland() }
                    }
                }
            }
        }
        lastEvents = delivery
        texture = NeonLoFiFlight.approach(texture, if (available) f.flatness else texture, dt, 0.35f)
        slowLevel = NeonLoFiFlight.approach(slowLevel, if (available) f.loudLong else 0f, dt, 1f)
        bass = NeonLoFiFlight.approach(bass, if (available) f.bass else 0f, dt, BASS_SECONDS)
        skyLows = NeonLoFiFlight.approach(skyLows, lows, dt, SKY_SECONDS)
        skyHighs = NeonLoFiFlight.approach(skyHighs, highs, dt, SKY_SECONDS)
        air = NeonLoFiFlight.approach(air, if (available) f.treble else 0f, dt, TREBLE_SECONDS)
        body = NeonLoFiFlight.approach(body, if (available) f.mid else 0f, dt, 0.15f)
        quiet = if (audible <= 0f) quiet + dt else 0f
        // The land follows the heard song only at full audibility, so a fade into silence leaves it still.
        if (available && audible >= 1f) { history.project(); rockAt = flight.travel; landNow = 0.6f * lows + 0.4f * slowLanes.average().toFloat() }
        flight.layout = if (layoutInitialized) NeonLoFiFlight.approach(flight.layout, layout, dt, 0.7f) else layout
        layoutInitialized = true
        flight.motion = state.motionScale.coerceIn(0f, 1f)
        // The music sets the pace: louder drives faster, a drop faster still, rain slows the car.
        val drive = (DRIVE_FLOOR + DRIVE_RANGE * (if (available) f.level.coerceIn(0f, 1f) else 0f)) *
            (1f + DROP_SPEED * open) * (1f - RAIN_SLOW * rain)
        flight.advance(dt, audible, if (available) f.mood else 0f, controls[6] * drive, beatSeconds)
        rememberTravel(f.ptsMicros)
        if (available && audible > 0f) regions.advance(dt, audible, controls[0].toInt() - 1,
            controls[5], layout, f.level, f.density, f.centroid, structural)
        time += (dt * audible * flight.motion).toDouble()
        // The headland eases past over HEADLAND_SECONDS of heard time.
        if (headlandAge >= 0f) {
            headlandAge += dt * audible / HEADLAND_SECONDS
            if (headlandAge >= 1f) headlandAge = -1f
        }
        val pass = if (headlandAge < 0f) 0f else sin(PI.toFloat() * headlandAge)
        headlandTip = HEADLAND_REST + (HEADLAND_PEAK - HEADLAND_REST) * pass * pass * (3f - 2f * pass)
        openHold -= dt * audible
        if (openHold <= 0f) openTarget = 0f
        open = NeonLoFiFlight.approach(open, openTarget, dt * audible, OPEN_EASE)
        if (available && audible > 0f && f.level < 0.22f && f.density < 0.2f) rainWanted = true
        if (available && f.level > 0.42f) rainWanted = false
        val targetRain = if (audible > 0f && (rainWanted || breakdownRain)) 1f else 0f
        rain = NeonLoFiFlight.approach(rain, targetRain, dt, if (targetRain > rain) (if (breakdownRain) BREAKDOWN_RAIN_SECONDS else 8f) else 10f)
        wet = (BASE_WET + RAIN_WET * rain * controls[9]).coerceIn(0f, 1f)
        if (quiet > 3f) for (a in accents) a.age = 10f
        shapeLand()
    }

    /** A birth seeds a new headland and brings it past. */
    fun birth() {
        headlandsSeen++
        headlandSeed = NeonLoFiDecor.hash(headlandsSeen.toFloat(), 13f)
        if (headlandAge < 0f) startHeadland()
    }

    private fun startHeadland() { if (headlandAge < 0f || headlandAge > 0.5f) headlandAge = 0f }

    /** The near and far ridges, from the history's land, the region, the drop and the headland. */
    private fun shapeLand() {
        val influence = controls[2]
        val mountain = regions.weights[NeonLoFiRegions.MOUNTAIN]
        // The land breathes with the spectrum heard now, over the shape the history gives it.
        val now = 1f + influence * NOW_LIFT * (landNow - NOW_PIVOT)
        val lower = (1f - OPEN_LOWER * open) * now
        val tip = headlandTip
        val tall = HEADLAND_HEIGHT * (0.8f + 0.4f * headlandSeed)
        for (i in 0 until RIDGE_COLUMNS) {
            val x = i / (RIDGE_COLUMNS - 1f)
            val music = history.profile[i * (NeonLoFiHistory.PROFILE - 1) / (RIDGE_COLUMNS - 1)]
            val swell = 1f + influence * RIDGE_MUSIC * (music - 0.25f)
            val left = max(0f, 1f - x / NEAR_REACH)
            var near = NEAR_HEIGHT * left.pow(1.25f) * swell
            var far = FAR_HEIGHT * max(0f, 1f - x / FAR_REACH).pow(1.1f) * (1f + influence * 0.5f * RIDGE_MUSIC * (music - 0.25f))
            // A mountain pass closes the far side with hills as well; the sea side stays level otherwise.
            val right = max(0f, (x - 0.66f) / 0.34f)
            near += mountain * 0.10f * right.pow(1.4f) * swell
            far += mountain * 0.07f * right * swell + 0.004f * (1f - left) * (1f - NeonLoFiHistory.smooth(0.5f, 0.62f, x))
            near *= (1f + 0.5f * mountain) * lower
            far *= (1f + 0.4f * mountain) * lower
            // Rock: a crest line of its own over the music's shape, which the drive carries slowly past.
            val rock = 1f + ROCK * (crest(x * 9f + rockAt * ROCK_DRIFT) + 0.45f * crest(x * 23f + 40.0 + rockAt * ROCK_DRIFT * 2.5))
            near *= rock
            far *= 1f + 0.5f * ROCK * crest(x * 14f + 90.0 + rockAt * ROCK_DRIFT * 0.5)
            // The headland: land up to its tip, falling steeply at the tip into the sea.
            val head = tall * NeonLoFiHistory.smooth(tip, tip - HEADLAND_SLOPE, x) * (1f + HEADLAND_MUSIC * influence * (music - 0.25f)) * lower * rock
            profile[i] = max(near, head).coerceIn(0f, 0.6f)
            profile[RIDGE_COLUMNS + i] = far.coerceIn(0f, 0.6f)
        }
    }

    /** A smooth line of peaks and saddles, -1 to 1, that never repeats. */
    private fun crest(at: Double): Float {
        val cell = kotlin.math.floor(at)
        val into = (at - cell).toFloat()
        val eased = into * into * (3f - 2f * into)
        val from = NeonLoFiDecor.hash((cell % 4096.0).toFloat(), 41f)
        val to = NeonLoFiDecor.hash(((cell + 1.0) % 4096.0).toFloat(), 41f)
        return (from + (to - from) * eased) * 2f - 1f
    }

    private fun rememberTravel(pts: Long) {
        travelHead = (travelHead + 1) % TRAVEL_RING
        travelTimes[travelHead] = pts; travelAt[travelHead] = flight.travel
    }

    /** Where the car was at media time [pts], read from the recent travel. */
    fun travelWhen(pts: Long): Double {
        var newer = travelHead
        for (k in 0 until TRAVEL_RING) {
            val i = (travelHead - k + TRAVEL_RING) % TRAVEL_RING
            val t = travelTimes[i]
            if (t == Long.MIN_VALUE) break
            if (t <= pts) {
                val tn = travelTimes[newer]
                if (newer == i || tn <= t) return travelAt[i]
                val mix = (pts - t).toDouble() / (tn - t)
                return travelAt[i] + (travelAt[newer] - travelAt[i]) * mix
            }
            newer = i
        }
        return travelAt[newer]
    }

    private fun applyHit(d: AudioDetection, lateness: Float) {
        eventCount++; acceptedStrength += d.strength
        val region = when (d.kind) { AudioEventKind.LowTransient -> 0; AudioEventKind.BodyTransient -> 1
            AudioEventKind.HighTransient -> 2; else -> 3 }
        val strength = d.strength * exp(-lateness * 5f)
        // Generic and regional descriptions of one attack share a bounded visual accent.
        val compound = accents.firstOrNull { it.age < 2.5f && abs(it.timestamp - d.ptsMicros) <= 25_000L }
        if (compound != null) {
            compound.strength = max(compound.strength, strength)
            if (region != 3 && compound.region == 3) compound.region = region
            return
        }
        compoundCount++
        if (region > 1) return
        val accent = accents.firstOrNull { it.age >= 2.5f } ?: accents.minBy { it.strength * exp(-it.age * 2f) }
        accent.age = lateness; accent.strength = strength; accent.region = region; accent.timestamp = d.ptsMicros
        val hitTravel = travelWhen(d.ptsMicros)
        accent.wetness = wet
        if (region == 0) {
            // A low hit's streak lands on one wheel track, ahead of where the car was when it sounded.
            trackSide = 1 - trackSide
            accent.z = hitTravel + STREAK_AHEAD
            accent.lateral = NeonLoFiFlight.CAMERA_X + if (trackSide == 0) -WHEEL_TRACK else WHEEL_TRACK
            accent.length = 2f + 1.5f * strength.coerceIn(0f, 1f)
            puddle = max(puddle, strength * controls[10])
        } else {
            accent.z = hitTravel + RUN_AHEAD
            accent.lateral = RAIL_X
            accent.length = RUN_LENGTH
            railLight = max(railLight, strength)
        }
    }

    companion object {
        /** The forms, the names of the Scene control's regions in the order of their weights. */
        val FORMS = listOf("Highway", "Mountain pass", "City", "Coast")
        /** Columns of the ridge table, a ridge. */
        const val RIDGE_COLUMNS = 256
        /** The near hill's height at the left edge and the share of the width it reaches, as for the far one. */
        const val NEAR_HEIGHT = 0.19f
        const val NEAR_REACH = 0.44f
        const val FAR_HEIGHT = 0.10f
        const val FAR_REACH = 0.52f
        /** How much the heard song raises and lowers the land at full Musical mountains. */
        const val RIDGE_MUSIC = 1.4f
        /** The headland's height, its tip at rest and at the peak of a pass, and its slope's width. */
        const val HEADLAND_HEIGHT = 0.17f
        /** How much the heard song raises and lowers the headland at full Musical mountains. */
        const val HEADLAND_MUSIC = 0.8f
        /** How much the spectrum heard now raises the land at full Musical mountains. */
        const val NOW_LIFT = 1.6f
        /** The spectrum mean at which the land stands at its own height; a quiet song sits near it. */
        const val NOW_PIVOT = 0.15f
        /** How rugged the hills are, and how fast the drive carries their peaks past, in peaks a world unit. */
        const val ROCK = 0.34f
        const val ROCK_DRIFT = 0.006
        const val HEADLAND_REST = 0.30f
        const val HEADLAND_PEAK = 0.74f
        const val HEADLAND_SLOPE = 0.16f
        const val HEADLAND_SECONDS = 7f
        /** A drop lowers the land by this share, eases in over [OPEN_EASE] and stays [OPEN_SECONDS]. */
        const val OPEN_LOWER = 0.9f
        const val OPEN_EASE = 0.2f
        /** How fast a breakdown wets the road. */
        const val BREAKDOWN_RAIN_SECONDS = 0.12f
        /** How slowly the bass that widens the reflection follows the music. */
        const val BASS_SECONDS = 0.6f
        /** How slowly the sky's tint follows the low and high lanes. */
        const val SKY_SECONDS = 2f
        const val FLARE_RISE_SECONDS = 0.04f
        /** The pace at silence and what full energy adds, as shares of the beat's pace. */
        const val DRIVE_FLOOR = 0.7f
        const val DRIVE_RANGE = 0.9f
        /** How much faster an open drop drives, and how much rain slows the car. */
        const val DROP_SPEED = 0.5f
        const val RAIN_SLOW = 0.4f
        const val OPEN_SECONDS = 8f
        /** The road's wetness at rest and how much a breakdown's rain adds. */
        const val BASE_WET = 0.6f
        const val RAIN_WET = 0.35f
        /** How slowly the stains follow the bands, the treble the glints, and how long hit light lasts. */
        const val STAIN_SECONDS = 0.35f
        const val TREBLE_SECONDS = 0.12f
        const val PUDDLE_SECONDS = 1.2f
        const val RAIL_SECONDS = 0.6f
        /** A low hit's streak: how far ahead it lands and how far off the lane's middle each wheel track runs. */
        const val STREAK_AHEAD = 5.5f
        const val WHEEL_TRACK = 0.85f
        /** A body hit's run of rail: how far ahead, how long, and the rail's inlay x. */
        const val RUN_AHEAD = 14f
        const val RUN_LENGTH = 8f
        const val RAIL_X = 3.8f
        const val TRAVEL_RING = 64
    }

    private fun clearActors() {
        lanes.fill(0f); slowLanes.fill(0f); profile.fill(0f)
        accents.forEach { it.age = 10f; it.timestamp = Long.MIN_VALUE }
        seen.fill(null); seenAt = 0; flight.reset(); regions.reset(); quiet = 0f; time = 0.0
        eventCount = 0; compoundCount = 0; acceptedStrength = 0f; rain = 0f; rainWanted = false
        slowLevel = 0f; bass = 0f; air = 0f; body = 0f; texture = 0f; wanted.fill(0f)
        puddle = 0f; flare = 0f; skyLows = 0f; skyHighs = 0f; railLight = 0f; open = 0f; openTarget = 0f; openHold = 0f; landNow = NOW_PIVOT
        lastEvents = null; layoutInitialized = false; breakdownRain = false; wet = BASE_WET
        headlandAge = -1f; headlandTip = HEADLAND_REST; morphCount = 0
        travelTimes.fill(Long.MIN_VALUE); travelHead = 0
    }
    fun reset() {
        rockAt = 0.0
        history.clear(); clearActors(); epoch = history.epoch; lastFrame = null; lastTime = Double.NaN
        settingsInitialized = false; headlandSeed = 0.37f; headlandsSeen = 0
    }
}
