package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.PixelImage
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.field.Flow
import io.github.yuroyami.kiteplayer.audioviz.viz.field.Flows
import io.github.yuroyami.kiteplayer.audioviz.viz.field.MemoryField
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A gas giant at the right edge of a fixed view, its ring a loop seen a little from above: the far
 * side runs along the top behind the planet, and the near side crosses in front lower down.
 *
 * The planet barely moves, so the music has fixed places to show. Each latitude belt is one band's
 * recent past: the newest column sits on a lit meridian in view and streams away from it on both
 * sides, neighbouring belts the other way. The 64 ringlet levels set the density of a fixed, finely
 * striped ring. A low hit sends one wave out across the ring. The highs light a few fixed glints on
 * the ring's edges. A drop eases the sun round to a thin sunrise over eight heard seconds, a section
 * swings it between that and a partial eclipse, and a breakdown takes it further into shadow. A
 * birth seeds a storm in a loud belt, and a morph tilts the pole a little.
 *
 * The view is fitted by [OrbitPose]; the picture is [OdysseyShader]. The original drawing, with its
 * orbiting camera, moons and comets, was replaced by this fixed view (#1068).
 */
internal class Odyssey : ShaderPreset(
    source = OdysseyShader.SOURCE,
    name = "Odyssey",
    bucket = VizEnergy.Mid,
    seed = 29f,
    kit = Kit(seed = 2_029L, detailKind = null,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 2_029)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        // The ringlets set the ring's density; the belts keep each band's past.
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.SlowLevel, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.lifetime(OrbitPose.WAVE_SECONDS * 1.5f)),
        VizDrive(VizDriver.Treble, VizProperty.Brightness),
        // The sun eases over eight heard seconds from rest, so a pixel shows the move a few frames in.
        VizDrive(VizDriver.Drop, VizProperty.Brightness, VizCurve.Discrete, VizResponse.envelope(SUN_SECONDS, SUN_SHOWS)),
        VizDrive(VizDriver.Section, VizProperty.Brightness, VizCurve.Discrete, VizResponse.envelope(SUN_SECONDS, SUN_SHOWS)),
        VizDrive(VizDriver.Breakdown, VizProperty.Brightness, VizCurve.Discrete, VizResponse.envelope(SUN_SECONDS, SUN_SHOWS)),
        silence = VizSilence.Still,
    )

    // The planet is lit inside the drawing, so no finishing pass is added on top.
    override val post: PostSpec get() = PostSpec.Off

    override val forms: FormReadout get() = FormReadout(FORM_NAMES[sunForm], evolution.morphs, evolution.births)

    private val planetSize = VizParam("Planet size", 0.8f, 1.2f, 1f)
    private val ringLight = VizParam("Ring light", 0.4f, 1.5f, 1f)
    /** The drift of the belts and the churn of their edges; the belts themselves stream with the history. */
    private val cloudSpeed = VizParam("Cloud speed", 0f, 2f, 1f)
    private val starLight = VizParam("Stars", 0f, 1.5f, 0.4f)
    override val params: List<VizParam> = listOf(planetSize, ringLight, cloudSpeed, starLight)

    /** The fitted view, for tests and for the stand-in. */
    internal val pose = OrbitPose()

    // The cloud history: one column of belt levels every eighth of a second of music, in a ring.
    private val history = FloatArray(COLUMNS * BELTS)
    private val historyImage = PixelImage(COLUMNS, BELTS)
    private var head = 0
    private var columnCredit = 0f
    private var historyDirty = true
    private val ringlets = FloatArray(RINGLETS)
    private val ringletImage = PixelImage(RINGLETS, 1)
    private val profileImage = PixelImage(PROFILE, 1).also { image ->
        for (i in 0 until PROFILE) {
            val r = (PROFILE_FINE[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g = (PROFILE_MEDIUM[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b = (PROFILE_BROAD[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            image.pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    private val beltLevels = FloatArray(BELTS)

    // Four ring waves, each an age in heard seconds and a strength.
    private val waveAge = FloatArray(WAVES) { LONG_AGO }
    private val waveStrength = FloatArray(WAVES)

    // The sun: its angle behind the planet now, where its ease started, and how far into it.
    private var sunForm = START_FORM
    private var sunAngle = SUN_ANGLES[START_FORM]
    private var sunFrom = SUN_ANGLES[START_FORM]
    private var sunSeconds = SUN_SECONDS
    // Heard seconds since the last drop, which lifts the sunlight a little for a while.
    private var dropSeconds = LONG_AGO
    private val sun = FloatArray(3)

    // A morph leans the pole a little; the lean eases rather than jumps.
    private var leanIndex = 0
    private var lean = 0f

    private var lift = IDLE_LIGHT
    private var treble = 0f
    private var stir = 0.3f
    private var drift = 0f
    private var swirl = 0f
    private var faceLon = 0f
    private val east = FloatArray(3)
    private val north = FloatArray(3)
    private val face = FloatArray(3)
    private val anchorScreen = FloatArray(4)

    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    private val colours = Array(5) { FloatArray(3) }
    private var colourFor: VizPalette? = null

    // The weather: a cloud field in the belts' frame, x the longitude from the newest meridian and y the latitude.
    private val clouds = MemoryField(rows = FIELD_ROWS).also { it.halfLife = STORM_HALF_LIFE }
    override val field: MemoryField get() = clouds
    private val stormX = FloatArray(STORMS)
    private val stormY = FloatArray(STORMS)
    private val stormSpeed = FloatArray(STORMS)
    private val stormAge = FloatArray(STORMS) { LONG_AGO }
    private val stormDrift = FloatArray(STORMS)

    /** How many storms live now; they sit at the front of the pools. */
    internal var stormCount = 0
        private set
    private val vortices = Flows.Vortices({ stormCount }, stormX, stormY, stormSpeed, core = STORM_CORE)
    private val spin2 = FloatArray(2)

    /** The belts' stream away from the newest meridian; near a storm the flow takes the storm's drift. */
    private val cloudFlow = Flow { x, y, a, out ->
        var nearest = -1
        var best = Float.MAX_VALUE
        for (i in 0 until stormCount) {
            val dx = x - stormX[i]
            val dy = y - stormY[i]
            val squared = dx * dx + dy * dy
            if (squared < best) {
                best = squared
                nearest = i
            }
        }
        val stream = if (x < 0f) -STREAM else STREAM
        var flowX = stream
        if (nearest >= 0) {
            val hold = exp(-best / (2f * STORM_HOLD * STORM_HOLD))
            flowX = stream * (1f - hold) + stormDrift[nearest] * hold
        }
        vortices.at(x, y, a, spin2)
        out[0] = flowX + spin2[0]
        out[1] = spin2[1]
    }

    init {
        startingClouds()
    }

    /** Belts and ringlets at a gentle middle level, so the planet shows its colours from the first frame. */
    private fun startingClouds() {
        for (belt in 0 until BELTS) for (column in 0 until COLUMNS) {
            history[belt * COLUMNS + column] = 0.35f + 0.2f * sin(belt * 1.7f + column * 0.13f)
        }
        ringlets.fill(0.3f)
        for (belt in 0 until BELTS) beltLevels[belt] = history[belt * COLUMNS]
        historyDirty = true
    }

    /** Belt levels written since the start, for tests. */
    internal var columns = 0L
        private set

    /** Each ringlet's level now, 0 to 1, for tests. */
    internal fun ringletLevels(): FloatArray = ringlets.copyOf()

    /** Each belt's newest level, 0 to 1, for tests. */
    internal fun newestBelts(): FloatArray = FloatArray(BELTS) { history[it * COLUMNS + head] }

    /** The sun's angle behind the planet in radians: 0 is straight behind, a right angle beside it. */
    internal val sunBehind: Float get() = sunAngle

    /** The current form's index in [FORM_NAMES]. */
    internal val form: Int get() = sunForm

    /** The light lift before the guard's allowance, for tests. */
    internal val liftValue: Float get() = lift

    /** The pole's lean in radians, for tests. */
    internal val leanValue: Float get() = lean

    /** The strength and age of ring wave [i], for tests. */
    internal fun wave(i: Int): Pair<Float, Float> = waveStrength[i] to waveAge[i]

    /** Where storm [i] sits in the cloud field, in field units across. */
    internal fun stormX(i: Int): Float = stormX[i]

    /** The share of the cloud field's cells holding ink above a tenth. */
    internal fun cloudInkShare(): Float {
        var lit = 0
        var count = 0
        var y = -0.95f
        while (y < 1f) {
            var x = -FIELD_ASPECT + 0.05f
            while (x < FIELD_ASPECT) {
                count++
                if (clouds.inkAt(x, y) > 0.1f) lit++
                x += 0.1f
            }
            y += 0.1f
        }
        return if (count == 0) 0f else lit.toFloat() / count
    }

    /** The ink weighted mean of x over the cloud field, 0 when it is empty. */
    internal fun cloudInkCentroidX(): Float {
        var total = 0f
        var weighted = 0f
        for (row in 0 until clouds.rows) for (column in 0 until clouds.columns) {
            val x = clouds.xOf(column)
            val ink = clouds.inkAt(x, clouds.yOf(row))
            total += ink
            weighted += ink * x
        }
        return if (total <= 0f) 0f else weighted / total
    }

    /** Where the newest meridian meets the visible disc, in shares of the screen from the top left. */
    internal fun faceScreen(): Pair<Float, Float> {
        val c = pose.centre
        val r = pose.radius * planetSize.value
        val out = FloatArray(2)
        screenOf(c[0] + r * face[0], c[1] + r * face[1], c[2] + r * face[2], out)
        return out[0] to out[1]
    }

    /** Seeds a storm, as the music's own birth does. */
    internal fun birth() = breedStorm(0.8f)

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        val motion = state.motionScale.coerceIn(0f, 1f)

        // A seek, a new analysis or a jump back clears the past before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped) {
            history.fill(0f)
            beltLevels.fill(0f)
            historyDirty = true
            waveAge.fill(LONG_AGO)
            waveStrength.fill(0f)
            treble = 0f
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        // The light follows the long loudness; the idle share stands only while nothing is heard.
        val wanted = max(IDLE_LIGHT * (1f - frame.audible), lightFor(frame.loudLong).pow(LIGHT_POWER))
        if (!frame.held) lift += (wanted - lift) * (1f - exp(-state.deltaSeconds / LIGHT_SECONDS))
        updateColours(state.palette)

        // The forms: a drop brings the sunrise, a breakdown the shadow, and a section swings the sun
        // between the sunrise and a partial eclipse.
        when {
            gestures.surge -> {
                moveSun(SUNRISE)
                dropSeconds = 0f
            }
            gestures.breakdown -> moveSun(SHADOW)
            gestures.section -> moveSun(if (sunForm == SUNRISE) ECLIPSE else SUNRISE)
        }
        dropSeconds = (dropSeconds + step).coerceAtMost(LONG_AGO)
        if (sunSeconds < SUN_SECONDS) {
            sunSeconds = (sunSeconds + step).coerceAtMost(SUN_SECONDS)
            val t = sunSeconds / SUN_SECONDS
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            sunAngle = sunFrom + (SUN_ANGLES[sunForm] - sunFrom) * eased
        }
        if (evolution.morph) leanIndex = (leanIndex + 1) % LEANS.size
        // Reduced motion holds the pose.
        val leanGoal = LEANS[leanIndex] * motion
        val most = step * LEAN_PER_SECOND
        lean += (leanGoal - lean).coerceIn(-most, most)
        if (evolution.birth) birth()

        // The belts drift on heard time at the music's pace, and nothing moves in a silence.
        drift += step * (0.02f + 0.12f * frame.energy) * cloudSpeed.value * (0.3f + 0.7f * motion)
        swirl += step * SWIRL_PER_SECOND * cloudSpeed.value * (0.3f + 0.7f * motion)
        stir += (frame.bass - stir) * (1f - exp(-step / 0.4f))
        treble += (frame.treble.coerceIn(0f, 1f) - treble) * (1f - exp(-step / 0.12f))

        recordHistory(frame.bands, step)
        readRinglets(frame.bands, step)
        clouds.size(FIELD_ASPECT)
        followWeather(step)

        // A low hit sends one wave across the ring, taking the oldest of the four slots.
        for (i in 0 until WAVES) waveAge[i] += step
        if (gestures.kick > 0f && frame.audible > 0f) {
            var slot = 0
            for (i in 1 until WAVES) if (waveAge[i] > waveAge[slot]) slot = i
            waveAge[slot] = 0f
            waveStrength[slot] = gestures.kick.coerceIn(0f, 1f) * (WAVE_CALM + (1f - WAVE_CALM) * motion)
        }
        for (i in 0 until WAVES) if (waveAge[i] > WAVE_LIFE) waveStrength[i] = 0f

        placeScene()
    }

    /** Puts the sun at [form] at once, for tests. */
    internal fun showForm(form: Int) {
        sunForm = form
        sunAngle = SUN_ANGLES[form]
        sunFrom = sunAngle
        sunSeconds = SUN_SECONDS
    }

    /** A drop's extra light: up over a second, then back down by the end of the sun's ease. */
    private fun dropGlow(): Float {
        val t = dropSeconds
        if (t >= SUN_SECONDS) return 0f
        val up = (t / DROP_RISE).coerceIn(0f, 1f)
        val down = ((t - DROP_RISE) / (SUN_SECONDS - DROP_RISE)).coerceIn(0f, 1f)
        return up * up * (3f - 2f * up) * (1f - down * down * (3f - 2f * down))
    }

    /** Starts the sun's ease toward [form] from wherever it is now. */
    private fun moveSun(form: Int) {
        sunFrom = sunAngle
        sunForm = form
        sunSeconds = 0f
    }

    /** The cloud field on heard time: it streams, and the storms drift, slow and die. */
    private fun followWeather(step: Float) {
        clouds.advance(cloudFlow, step)
        val slowing = 2f.pow(-step / STORM_SLOWING)
        var i = 0
        while (i < stormCount) {
            stormX[i] += stormDrift[i] * step
            stormAge[i] += step
            stormSpeed[i] *= slowing
            if (stormAge[i] > STORM_LIFE || abs(stormX[i]) > FIELD_ASPECT) {
                val last = stormCount - 1
                stormX[i] = stormX[last]; stormY[i] = stormY[last]; stormSpeed[i] = stormSpeed[last]
                stormAge[i] = stormAge[last]; stormDrift[i] = stormDrift[last]
                stormAge[last] = LONG_AGO; stormSpeed[last] = 0f
                stormCount--
            } else {
                i++
            }
        }
    }

    /** A storm at the newest meridian, in the loudest low belt, north or south. */
    private fun breedStorm(strength: Float) {
        var loudest = 0
        for (belt in 1 until BELTS / 4) if (beltLevels[belt] > beltLevels[loudest]) loudest = belt
        val side = if (random.next() < 0.5f) 1f else -1f
        val y = side * (loudest + 0.5f) / BELTS
        val way = if (loudest % 2 == 0) 1f else -1f
        clouds.disc(0f, y, STORM_RADIUS + 0.1f * strength, 0.9f)
        clouds.markChanged()
        var slot = stormCount
        if (slot >= STORMS) {
            slot = 0
            for (other in 1 until STORMS) if (stormAge[other] > stormAge[slot]) slot = other
        } else {
            stormCount++
        }
        stormX[slot] = 0f
        stormY[slot] = y
        stormSpeed[slot] = STORM_SPIN * strength
        stormAge[slot] = 0f
        stormDrift[slot] = way * STREAM
    }

    /** A column of belt levels every eighth of a second of music: the belts' recent past. */
    private fun recordHistory(bands: FloatArray, step: Float) {
        val ease = 1f - exp(-step / 0.2f)
        for (belt in 0 until BELTS) {
            val level = bandMean(bands, belt, BELTS)
            val t = ((level - 0.04f) / 0.45f).coerceIn(0f, 1f)
            beltLevels[belt] += (t * t * (3f - 2f * t) - beltLevels[belt]) * ease
        }
        columnCredit += step * COLUMNS_PER_SECOND
        while (columnCredit >= 1f) {
            columnCredit -= 1f
            head = (head + 1) % COLUMNS
            for (belt in 0 until BELTS) history[belt * COLUMNS + head] = beltLevels[belt]
            columns++
            historyDirty = true
        }
    }

    /** The ringlets follow the bands now, each easing a little so a single frame does not flicker. */
    private fun readRinglets(bands: FloatArray, step: Float) {
        val ease = 1f - exp(-step / RINGLET_SECONDS)
        for (ringlet in 0 until RINGLETS) {
            val level = bandMean(bands, ringlet, RINGLETS)
            val t = ((level - 0.03f) / 0.45f).coerceIn(0f, 1f).pow(0.8f)
            ringlets[ringlet] += (t - ringlets[ringlet]) * ease
        }
    }

    private fun bandMean(bands: FloatArray, index: Int, count: Int): Float {
        if (bands.isEmpty()) return 0f
        val first = (index * bands.size / count).coerceAtMost(bands.size - 1)
        val last = ((index + 1) * bands.size / count).coerceIn(first + 1, bands.size)
        var sum = 0f
        for (band in first until last) sum += bands[band]
        return sum / (last - first)
    }

    /** Fits the view, the sun, the longitudes and the anchors for this frame. */
    private fun placeScene() {
        pose.fit(kit.aspect, lean)
        pose.sunAt(sunAngle, sun)
        // Longitude zero faces the camera, so the seam of the longitudes is behind the planet.
        val pole = pose.pole
        val to = pose.toPlanet
        val along = -(to[0] * pole[0] + to[1] * pole[1] + to[2] * pole[2])
        normalize(-to[0] - along * pole[0], -to[1] - along * pole[1], -to[2] - along * pole[2], east)
        north[0] = pole[1] * east[2] - pole[2] * east[1]
        north[1] = pole[2] * east[0] - pole[0] * east[2]
        north[2] = pole[0] * east[1] - pole[1] * east[0]
        // The newest meridian runs through a lit point inside the visible limb that the ring does not
        // cover: the search walks in from the bright limb, and along it to either side.
        val limb = pose.toLimb
        val c = pose.centre
        val r = pose.radius * planetSize.value
        val side = FloatArray(3)
        normalize(to[1] * limb[2] - to[2] * limb[1], to[2] * limb[0] - to[0] * limb[2], to[0] * limb[1] - to[1] * limb[0], side)
        var found = false
        search@ for (k in 0 until FACE_TRIES) for (b in FACE_SIDES) {
            val angle = FACE_ANGLE - k * FACE_ANGLE_STEP
            val ax = limb[0] * cos(b) + side[0] * sin(b)
            val ay = limb[1] * cos(b) + side[1] * sin(b)
            val az = limb[2] * cos(b) + side[2] * sin(b)
            normalize(-to[0] * cos(angle) + ax * sin(angle), -to[1] * cos(angle) + ay * sin(angle),
                -to[2] * cos(angle) + az * sin(angle), face)
            screenOf(c[0] + r * face[0], c[1] + r * face[1], c[2] + r * face[2], anchorScreen)
            val inView = anchorScreen[0] in 0.05f..0.95f && anchorScreen[1] in 0.05f..0.95f
            if (inView && pose.classify(anchorScreen[0], anchorScreen[1]) == OrbitPose.PLANET) {
                found = true
                break@search
            }
        }
        // With the whole lit disc behind the ring, the meridian sits under it, just inside the limb.
        if (!found) {
            normalize(-to[0] * cos(FACE_ANGLE) + limb[0] * sin(FACE_ANGLE), -to[1] * cos(FACE_ANGLE) + limb[1] * sin(FACE_ANGLE),
                -to[2] * cos(FACE_ANGLE) + limb[2] * sin(FACE_ANGLE), face)
        }
        faceLon = pose.longitude(face, east, north)
        // The anchors: the bright point of the limb, and the lit edge of the ring's far arc.
        limbPoint(anchorScreen)
        kit.place(0, anchorScreen[0], anchorScreen[1], parallax = 0f)
        ringEdgePoint(anchorScreen)
        kit.place(1, anchorScreen[0], anchorScreen[1], parallax = 0f)
    }

    /** The screen point, in shares from the top left, where the limb is nearest the sun. */
    private fun limbPoint(into: FloatArray) {
        val c = pose.centre
        val r = pose.radius * planetSize.value
        val l = pose.toLimb
        // The limb point on the side toward the sun, seen from the camera.
        val dist = sqrt(c[0] * c[0] + c[1] * c[1] + c[2] * c[2])
        val half = kotlin.math.asin((r / dist).coerceIn(0f, 1f))
        val x = pose.toPlanet[0] * cos(half) + l[0] * sin(half)
        val y = pose.toPlanet[1] * cos(half) + l[1] * sin(half)
        val z = pose.toPlanet[2] * cos(half) + l[2] * sin(half)
        screenOf(x, y, z, into)
    }

    /** A point of the ring's outer edge in front and in view, nearest the upper left of the screen. */
    private fun ringEdgePoint(into: FloatArray) {
        val c = pose.centre
        val r = pose.radius * planetSize.value * (pose.ringOut - 0.05f)
        var bestX = 0.2f
        var bestY = 0.2f
        var best = Float.MAX_VALUE
        for (i in 0 until 64) {
            val phi = i * 2f * PI.toFloat() / 64f
            val x = c[0] + r * (cos(phi) * east[0] + sin(phi) * north[0])
            val y = c[1] + r * (cos(phi) * east[1] + sin(phi) * north[1])
            val z = c[2] + r * (cos(phi) * east[2] + sin(phi) * north[2])
            if (z >= -0.1f) continue
            screenOf(x, y, z, into)
            if (into[0] !in 0.02f..0.98f || into[1] !in 0.02f..0.98f) continue
            val score = (into[0] - 0.15f) * (into[0] - 0.15f) + (into[1] - 0.2f) * (into[1] - 0.2f)
            if (score < best) { best = score; bestX = into[0]; bestY = into[1] }
        }
        into[0] = bestX
        into[1] = bestY
    }

    private fun screenOf(x: Float, y: Float, z: Float, into: FloatArray) {
        val depth = (-z).coerceAtLeast(1e-3f)
        val across = x / depth * pose.focal
        val up = y / depth * pose.focal
        into[0] = 0.5f + across / (2f * kit.aspect)
        into[1] = 0.5f - up / 2f
    }

    private fun normalize(x: Float, y: Float, z: Float, into: FloatArray) {
        val l = sqrt(x * x + y * y + z * z).coerceAtLeast(1e-6f)
        into[0] = x / l; into[1] = y / l; into[2] = z / l
    }

    /**
     * The five colours in linear light: space, umber, amber, pale gold and the ring's ice. Under the
     * Artist palette they are the look's own; under any other the planet takes the palette's ramp
     * and the ring stays a neutral ice, so a cold gap stays between them.
     */
    private fun updateColours(palette: VizPalette) {
        if (palette === colourFor) return
        colourFor = palette
        val own = palette.ownShare
        if (own < 1f) {
            linear(palette.background, colours[0])
            linear(palette.vividRamp(0.15f), colours[1])
            linear(palette.vividRamp(0.55f), colours[2])
            linear(palette.vividRamp(0.95f), colours[3])
            linear(palette.vividRamp(0.9f), colours[4])
            val grey = 0.2126f * colours[4][0] + 0.7152f * colours[4][1] + 0.0722f * colours[4][2]
            val ice = FloatArray(3)
            linear(ICE, ice)
            for (c in 0..2) colours[4][c] = ice[c] * 0.85f + grey * 0.15f
        }
        if (own > 0f) {
            // All of the look, or its share in the middle of a change of palette (#1463).
            val look = FloatArray(3)
            for ((index, colour) in listOf(LOOK.background, LOOK.low, LOOK.mid, LOOK.high, LOOK.material("ice", ICE)).withIndex()) {
                linear(colour, look)
                for (c in 0..2) colours[index][c] = if (own >= 1f) look[c] else colours[index][c] + (look[c] - colours[index][c]) * own
            }
        }
    }

    /** The ring's ice in linear light under [palette], for tests. */
    internal fun iceColour(palette: VizPalette): FloatArray {
        colourFor = null
        updateColours(palette)
        return colours[4].copyOf()
    }

    private fun linear(colour: Color, into: FloatArray) {
        into[0] = colour.red.pow(GAMMA)
        into[1] = colour.green.pow(GAMMA)
        into[2] = colour.blue.pow(GAMMA)
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        if (historyDirty) {
            for (belt in 0 until BELTS) for (column in 0 until COLUMNS) {
                val byte = (history[belt * COLUMNS + column] * 255f + 0.5f).toInt()
                historyImage.pixels[belt * COLUMNS + column] = (0xFF shl 24) or (byte shl 16)
            }
            historyImage.upload()
            historyDirty = false
        }
        // Red is each ringlet's level, which sets the ring's density. Green is its level against the
        // mean of all, which moves light around the ring without lifting all of it; 0.5 is average.
        var mean = 0f
        for (level in ringlets) mean += level
        mean /= RINGLETS
        for (ringlet in 0 until RINGLETS) {
            val level = (ringlets[ringlet].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val shape = 0.5f + (ringlets[ringlet] - mean) * SHAPE_GAIN
            val lean = (shape.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            ringletImage.pixels[ringlet] = (0xFF shl 24) or (level shl 16) or (lean shl 8)
        }
        ringletImage.upload()
        profileImage.upload()
        program.child("uHistory", historyImage.image, tiled = true)
        program.child("uRinglets", ringletImage.image)
        program.child("uProfile", profileImage.image)
        val c = pose.centre
        program.uniform("uPlanet", c[0], c[1], c[2], pose.radius * planetSize.value)
        program.uniform("uPole", pose.pole[0], pose.pole[1], pose.pole[2])
        program.uniform("uEast", east[0], east[1], east[2])
        program.uniform("uNorth", north[0], north[1], north[2])
        program.uniform("uSun", sun[0], sun[1], sun[2], NIGHT)
        val detail = if (state.poolShare < 1f) 0f else 1f
        program.uniform("uLens", pose.focal, pose.ringIn, pose.ringOut, detail)
        program.uniform("uWaveA", waveAge[0], waveStrength[0], waveAge[1], waveStrength[1])
        program.uniform("uWaveB", waveAge[2], waveStrength[2], waveAge[3], waveStrength[3])
        program.uniform("uRing", ringLight.value * (1f + TREBLE_LIFT * treble), treble, RING_DEPTH, BAND_DENSITY)
        // The head moves smoothly between columns; it trails the newest column by one, so "now"
        // never reads past it into the oldest.
        program.uniform("uLook", lift * EXPOSURE * (1f + DROP_LIFT * dropGlow()), state.lightScale.coerceIn(0f, 1f), head + columnCredit - 1f, starLight.value)
        program.uniform("uClouds", drift, faceLon, CHURN + CHURN_BASS * stir, swirl)
        program.uniform("uSpace", colours[0][0], colours[0][1], colours[0][2])
        program.uniform("uUmber", colours[1][0], colours[1][1], colours[1][2])
        program.uniform("uAmber", colours[2][0], colours[2][1], colours[2][2])
        program.uniform("uGold", colours[3][0], colours[3][1], colours[3][2])
        program.uniform("uIce", colours[4][0], colours[4][1], colours[4][2])
    }

    /**
     * The stand-in where a runtime shader cannot run: a shaded disc and the ring's edges as arcs,
     * split where the planet hides them. Odyssey is not offered there (#1048), so this only shows in
     * a snapshot taken during a change of drawing.
     */
    override fun DrawScope.drawFallback(state: VizRenderState) {
        pose.fit(size.width / size.height.coerceAtLeast(1f), lean)
        val allowed = state.lightScale.coerceIn(0f, 1f) * lift
        drawRect(LOOK.background)
        val c = pose.centre
        val depth = -c[2]
        val cx = size.width * (0.5f + c[0] / depth * pose.focal / (2f * pose.aspect))
        val cy = size.height * (0.5f - c[1] / depth * pose.focal / 2f)
        val radius = pose.radius * planetSize.value / depth * pose.focal / 2f * size.height
        val lx = pose.toLimb[0]
        val ly = -pose.toLimb[1]
        drawCircle(
            Brush.radialGradient(
                listOf(LOOK.high.copy(alpha = allowed), LOOK.mid.copy(alpha = allowed * 0.8f), LOOK.low.copy(alpha = 0.5f), Color.Black),
                center = Offset(cx + lx * radius * 0.9f, cy + ly * radius * 0.9f),
                radius = radius * 1.1f,
            ),
            radius = radius, center = Offset(cx, cy),
        )
        val ray = FloatArray(3)
        val ice = LOOK.material("ice", ICE).copy(alpha = 0.5f * allowed)
        for (k in 0..4) {
            val r = pose.radius * planetSize.value * (pose.ringIn + (pose.ringOut - pose.ringIn) * (k + 0.5f) / 5f)
            var last: Offset? = null
            for (i in 0..96) {
                val phi = i * 2f * PI.toFloat() / 96f
                val x = c[0] + r * (cos(phi) * east[0] + sin(phi) * north[0])
                val y = c[1] + r * (cos(phi) * east[1] + sin(phi) * north[1])
                val z = c[2] + r * (cos(phi) * east[2] + sin(phi) * north[2])
                val l = sqrt(x * x + y * y + z * z)
                ray[0] = x / l; ray[1] = y / l; ray[2] = z / l
                val tP = pose.planetHit(ray)
                val point = Offset(size.width * (0.5f + x / -z * pose.focal / (2f * pose.aspect)), size.height * (0.5f - y / -z * pose.focal / 2f))
                val hidden = z > -0.1f || (tP > 0f && tP < l)
                if (!hidden && last != null) drawLine(ice, last, point, strokeWidth = 1.5f)
                last = if (hidden) null else point
            }
        }
    }

    override fun onReset() {
        head = 0
        columnCredit = 0f
        startingClouds()
        waveAge.fill(LONG_AGO); waveStrength.fill(0f)
        sunForm = START_FORM; sunAngle = SUN_ANGLES[START_FORM]; sunFrom = sunAngle; sunSeconds = SUN_SECONDS
        dropSeconds = LONG_AGO
        leanIndex = 0; lean = 0f
        lift = IDLE_LIGHT; treble = 0f; stir = 0.3f; drift = 0f; swirl = 0f
        lastGeneration = null; lastRevision = 0L; lastPts = Long.MIN_VALUE
        colourFor = null
        columns = 0L
        clouds.clear()
        stormCount = 0
        stormAge.fill(LONG_AGO); stormSpeed.fill(0f)
    }

    internal companion object {
        const val COLUMNS = 96
        const val BELTS = 24
        const val RINGLETS = 64
        const val PROFILE = 1024
        const val COLUMNS_PER_SECOND = 8f
        const val WAVES = 4
        /** A wave is gone once its trough has left the ring. */
        const val WAVE_LIFE = 1.2f
        /** The share of a wave's strength that reduced motion keeps. */
        const val WAVE_CALM = 0.35f

        /** The share of full light the planet keeps in a silence, and the night side's reflected light. */
        const val IDLE_LIGHT = 0.35f
        const val NIGHT = 0.012f
        const val LIGHT_SECONDS = 0.6f
        /** The share of the sunlit picture shown at full light, so a loud song looks like the target and does not clip. */
        const val EXPOSURE = 0.8f
        const val LIGHT_POWER = 1.4f
        const val GAMMA = 2.2f

        // The sun's forms, its angles behind the planet, and the seconds an ease takes.
        const val SUNRISE = 0
        const val ECLIPSE = 1
        const val SHADOW = 2
        const val START_FORM = SUNRISE
        val FORM_NAMES = arrayOf("Sunrise", "Eclipse", "Shadow")
        val SUN_ANGLES = floatArrayOf(95f * PI.toFloat() / 180f, 45f * PI.toFloat() / 180f, 12f * PI.toFloat() / 180f)
        const val SUN_SECONDS = 8f
        /** The share a drop adds to the sunlight at its height, and the seconds it takes to get there. */
        const val DROP_LIFT = 0.25f
        const val DROP_RISE = 1f
        /** The seconds before the eased sun moves a pixel of a small picture. */
        const val SUN_SHOWS = 0.05f

        /** The pole's leans in radians, one per morph in turn, and how fast it leans. */
        val LEANS = floatArrayOf(0f, 0.035f, -0.03f)
        const val LEAN_PER_SECOND = 0.01f

        // Where the newest meridian sits: the first point, from the bright limb inward, that the ring leaves clear.
        const val FACE_ANGLE = 0.98f
        const val FACE_ANGLE_STEP = 0.08f
        const val FACE_TRIES = 10
        val FACE_SIDES = floatArrayOf(0f, 0.35f, -0.35f, 0.7f, -0.7f)

        const val RING_DEPTH = 0.28f
        /** How much of the ring's density the bands set; the rest is the fixed material. */
        const val BAND_DENSITY = 0.9f
        /** How fast the ringlets follow the bands: slow enough that a beat does not pump the ring's light. */
        const val RINGLET_SECONDS = 0.1f
        const val TREBLE_LIFT = 0.35f
        /** How strongly a ringlet above or below the mean of all ringlets brightens or dims it. */
        const val SHAPE_GAIN = 7f
        const val CHURN = 0.3f
        const val CHURN_BASS = 0.5f
        const val SWIRL_PER_SECOND = 0.01f

        // The cloud field: 96 by 48 cells over the longitude from the newest meridian and the latitude.
        const val FIELD_ROWS = 48
        const val FIELD_ASPECT = 2f
        const val STORM_HALF_LIFE = 6f
        const val STREAM = 2f * COLUMNS_PER_SECOND / COLUMNS
        const val STORMS = 6
        const val STORM_CORE = 0.12f
        const val STORM_HOLD = 0.3f
        const val STORM_LIFE = 12f
        const val STORM_RADIUS = 0.12f
        const val STORM_SPIN = 0.6f
        const val STORM_SLOWING = 4f
        const val LONG_AGO = 99f
        private const val SEEK_MICROS = 250_000L

        private val ICE = Color(0xFFCFCDD3)

        /** Space, umber, amber and pale gold, with a neutral ice for the ring. */
        val LOOK = ArtistLook(
            background = Color(0xFF050609), low = Color(0xFF67504A), mid = Color(0xFFD28C48), high = Color(0xFFFFE3B3),
            cap = Color(0xFFFFE3B3), materials = mapOf("ice" to ICE),
        )

        /**
         * The ring's fixed material across its width, inner edge to outer: a soft inner rise, an even
         * band and fine ringlets of even contrast. The shader cuts the dark division near the outer edge.
         */
        val PROFILE_FINE: FloatArray = FloatArray(PROFILE) { i ->
            val q = (i + 0.5f) / PROFILE
            val base = 0.62f + 0.04f * sin(q * 37f)
            val rise = 0.35f + 0.65f * smooth(0f, 0.3f, q)
            val fall = 1f - smooth(0.95f, 1f, q)
            // Many narrow ringlets with thin dark lanes between them, a few samples each.
            val t = ((streak(i) - 0.3f) / 0.4f).coerceIn(0f, 1f)
            base * rise * fall * (0.55f + 0.6f * t * t * (3f - 2f * t))
        }
        val PROFILE_MEDIUM: FloatArray = boxed(PROFILE_FINE, 3)
        val PROFILE_BROAD: FloatArray = boxed(PROFILE_FINE, 24)

        /** Narrow streaks correlated over a few samples: value noise at four widths, 0 to 1. */
        private fun streak(i: Int): Float {
            var total = 0f
            var weight = 0f
            for ((width, amount) in listOf(3 to 0.4f, 6 to 0.4f, 17 to 0.15f, 61 to 0.05f)) {
                val at = i.toFloat() / width
                val cell = at.toInt()
                val t = at - cell
                val s = t * t * (3f - 2f * t)
                total += (hash(cell, width) * (1f - s) + hash(cell + 1, width) * s) * amount
                weight += amount
            }
            return total / weight
        }

        private fun smooth(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun hash(i: Int, salt: Int): Float {
            var x = i * 374_761_393 + salt * 668_265_263
            x = (x xor (x ushr 13)) * 1_274_126_177
            x = x xor (x ushr 16)
            return (x and 0xFFFF) / 65_535f
        }

        private fun boxed(source: FloatArray, half: Int): FloatArray = FloatArray(source.size) { i ->
            var sum = 0f
            var count = 0
            for (j in (i - half).coerceAtLeast(0)..(i + half).coerceAtMost(source.size - 1)) {
                sum += source[j]
                count++
            }
            sum / count
        }
    }
}
