package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.HeardRows
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.TAU
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.glow
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import io.github.yuroyami.kiteplayer.audioviz.viz.responseOf
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * A night sea under a fixed moon, where each sound travels out to sea.
 *
 * The sea is a history of the waveform: 96 rows, 30 for each heard second, written by [HeardRows].
 * The newest row lies at the bottom edge and each older row lies farther out, so a row reaches the
 * horizon about three seconds after it was heard. Each row keeps what was captured with it: its
 * waveform, its share of a low hit's lift, its part of the spectrum, its treble and its level.
 * Nothing scales the whole sea by the music of the moment, so a kick shows as a crest that rises in
 * front and rolls away to the horizon.
 *
 * The sea is inked in families of fine teal lines read from the rows at fractional ages. A nearer
 * line hides what lies behind it, so the crests stand over dark troughs. The moon's reflection is a
 * broken strip of silver slivers on the lines under the moon: narrow at the horizon, wider in front,
 * and as wide on each row as that row's part of the spectrum, the bass in front and the treble far
 * out. Loud treble breaks the strip apart and a pad lets it close again.
 *
 * A low hit also leaves light on its crest, which travels out with the rows and fades in about two
 * seconds. Faint fixed stars stand in the sky, and treble makes them glint. A tall view shows a
 * narrower piece of the same water, so its waves keep their shape.
 *
 * A drop puts one broad crest across the front of the sea, which cuts the moonlight for about half a
 * second; the reflection then returns from the horizon to the front. The forms are Clear, Hazy and
 * Crossed: a morph turns the chop the other way and clears or thickens the mist on the horizon, a
 * breakdown brings the haze, and a birth adds a second swell train from the other side. The moon,
 * the horizon and the camera never move.
 */
internal class OceanMist : Layered(
    name = "Ocean Mist",
    bucket = VizEnergy.Mid,
    kit = Kit(
        seed = 203L,
        // A fixed viewpoint: the shared camera's snare nudge and drop whip never reach this picture.
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 203),
    ),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Waveform, VizProperty.Shape),
        VizDrive(VizDriver.Bass, VizProperty.Shape, response = VizResponse.envelope(BASS_FALL)),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(LIFT_SETTLE)),
        // The bands and the stereo width set how far the reflection's glints spread on each row.
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.Width, VizProperty.Texture, response = VizResponse.envelope(WIDTH_SECONDS)),
        VizDrive(VizDriver.Treble, VizProperty.Texture, response = VizResponse.envelope(TREBLE_SECONDS)),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_RISE)),
        VizDrive(VizDriver.Mood, VizProperty.Shape, response = VizResponse.envelope(MOOD_SECONDS)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(HAZE_SECONDS)),
        // The morph: the chop turns and the horizon clears or thickens.
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(HAZE_SECONDS)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(DROP_SETTLE)),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.StereoTraces, VizNeed.MonoScope),
    )

    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true

    override val forms: FormReadout get() = FormReadout(formName, evolution.morphs, evolution.births)

    private val waveHeight = VizParam("Wave height", 0.3f, 1.8f, 1f)
    private val mistAmount = VizParam("Mist", 0f, 2f, 1f)
    private val stereo = VizParam("Stereo traces", 0f, 1f, 0f).apply { step = 1f; toggle = true }
    override val params: List<VizParam> = listOf(waveHeight, mistAmount, stereo)

    /** The sea's memory: one row each thirtieth of a heard second, the newest at the front. */
    private val rows = HeardRows(CHANNELS, ROWS_PER_SECOND, ROWS + 2, heldFrom = HELD_FROM)

    /** The live sample that [rows] writes from and reads at age 0. */
    private val now = FloatArray(CHANNELS)
    private val rowBuffer = FloatArray(CHANNELS)

    /** Heard seconds since the drawing started: the clock the lines and the carrier ride on. */
    private var heard = 0.0

    // The live front row of each channel, and this frame's readings of the waveform.
    private val liveLeft = FloatArray(POINTS)
    private val liveRight = FloatArray(POINTS)
    private val reading = FloatArray(POINTS)
    private val readingLeft = FloatArray(POINTS)
    private val readingRight = FloatArray(POINTS)

    private val projector = BandProjector()
    private val bandsNow = FloatArray(BANDS_KEPT)

    // Smoothed readings of the music.
    private var mood = 0.5f
    private var bass = 0f
    private var energy = 0f
    private var slowEnergy = 0f

    /** The level the sound has kept without a dip, up slowly and down at once. */
    private var sustained = 0f
    private var width = 0f
    private var treble = 0f

    // The low hit's lift as captured, where its lobe sits, and the drop's broad crest.
    private var lift = 0f
    private var lobe = 0.5f
    private var hits = 0
    private var lastHit = Double.NaN
    private var crestX = 0.5f
    private var dropCrest = 0f
    private var dropAge = -1f

    // The forms: the chop's direction, the haze on the horizon and the second swell train.
    private var chop = 1f
    private var hazeTarget = 0f
    private var haze = 0f
    private var crossTarget = 0f
    private var cross = 0f
    private var crossSign = -1f

    // What the last frame came from, so a seek or a new song clears the sea.

    private var motion = 1f

    // Colours, worked out once for each palette, at full light.
    private var cachedPalette: VizPalette? = null
    private var skyTop = 0
    private var skyLow = 0
    private var seaTop = 0
    private var seaLow = 0
    private var deep = 0
    private var teal = 0
    private var foam = 0
    private var silver = 0
    private var moonCream = 0
    private var moonLimb = 0
    private var mistColour = 0
    private var hitColour = 0
    private var sheen = 0

    // Lines of the sea as laid out for the last view, nearest first.
    private val lineAge = DoubleArray(MAX_LINES)
    private val lineId = LongArray(MAX_LINES)
    private val lineAlpha = FloatArray(MAX_LINES)
    private val lineEnergy = FloatArray(MAX_LINES)
    private val lineTreble = FloatArray(MAX_LINES)
    private val lineWidth = FloatArray(MAX_LINES)
    private val lineBand = FloatArray(MAX_LINES)
    private val ys = FloatArray(MAX_LINES * MAX_POINTS)
    private val crests = FloatArray(MAX_LINES * MAX_POINTS)
    /** The light a low hit left on each point, 0 to 1. */
    private val glows = FloatArray(MAX_LINES * MAX_POINTS)
    private val visible = BooleanArray(MAX_LINES * MAX_POINTS)
    /** The highest a point may stand and still show above the lines in front of it. */
    private val cover = FloatArray(MAX_LINES * MAX_POINTS)
    private val runAt = FloatArray(MAX_POINTS + 2)
    private val envelope = FloatArray(MAX_POINTS)
    private val xs = FloatArray(MAX_POINTS)
    private var lineCount = 0
    private var pointCount = 0

    private val mesh = TriangleMesh(maxVertices = MESH_VERTICES)

    /** The reflection as drawn in the last frame: its light, the light it would have unhidden, and its centre. */
    private var shownLight = 0f
    private var possibleLight = 0f
    private var shownX = 0f

    /** The front row as it is now, in swell units, from the left channel. */
    internal val frontRow: FloatArray get() = liveLeft

    /** The form on screen: Crossed while a second swell train runs, else Hazy or Clear. */
    internal val formName: String
        get() = when {
            cross > 0.5f -> FORMS[2]
            haze > 0.5f -> FORMS[1]
            else -> FORMS[0]
        }

    internal val chopValue: Float get() = chop
    internal val hazeValue: Float get() = haze
    internal val crossValue: Float get() = cross

    /** Share of the reflection's light the last frame showed, against all it could show unhidden. */
    internal val reflectionShown: Float get() = if (possibleLight > 0f) shownLight / possibleLight else 0f

    /** The x of the reflection's light-weighted centre in the last frame, as a share of the width. */
    internal val reflectionCentre: Float get() = shownX

    /** The drop mask on a line at [nearness], 0 hidden to 1 shown. */
    internal fun reflectionMask(nearness: Float): Float = dropMask(nearness)

    /** The lift a low hit left on the sea at [ageSeconds] back, 0 to 1. */
    internal fun liftAt(ageSeconds: Double): Float = rows.read(ageSeconds, LIFT, now)

    /** Row [row] of the sea at its 48 points: row 0 is the live row, row k is the front row k thirtieths of a second ago. */
    internal fun rowSamples(row: Int): FloatArray = FloatArray(POINTS) { rows.read(row / ROWS_PER_SECOND.toDouble(), LEFT + it, now) }

    /** Turns the chop the other way, changes the horizon from clear to hazy or back, and ends a second train. */
    internal fun morph() {
        chop = -chop
        hazeTarget = if (hazeTarget > 0.5f) 0f else 1f
        crossTarget = 0f
    }

    /** Adds a second swell train from the other side, as the music's own birth does. */
    internal fun birth() {
        crossTarget = 1f
        crossSign = -crossSign
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val own = if (frame.held) 0f else state.deltaSeconds.coerceIn(0f, 0.1f)
        val step = state.stepSeconds.coerceIn(0f, 0.25f)
        motion = state.motionScale.coerceIn(0f, 1f)

        mood += (frame.mood - mood) * settle(own, MOOD_SECONDS)
        bass += (frame.bass - bass) * settle(own, if (frame.bass > bass) BASS_RISE else BASS_FALL)
        energy += (frame.level - energy) * settle(own, if (frame.level > energy) LIGHT_RISE else LIGHT_FALL)
        sustained = if (frame.level < sustained) frame.level else sustained + (frame.level - sustained) * settle(own, SUSTAINED_SECONDS)
        slowEnergy += (frame.level - slowEnergy) * settle(own, SLOW_LIGHT_SECONDS)
        width += (frame.width - width) * settle(own, WIDTH_SECONDS)
        treble += (frame.treble - treble) * settle(own, TREBLE_SECONDS)

        readRows(frame, own)
        findCrest()

        // A low hit is captured once, into the rows written from now on, and travels out with them.
        lift *= exp(-step / LIFT_TAU)
        dropCrest *= exp(-step / DROP_TAU)
        if (dropAge >= 0f) dropAge += step
        if (gestures.kick > 0f) {
            lift = max(lift, gestures.kick.coerceIn(0f, 1f))
            hits++
            lobe = lobeFor(hits)
            lastHit = heard
        }

        // One structure event at most a frame: a drop first, then a breakdown, then the morph a section brings.
        if (gestures.drop) {
            dropCrest = 1f
            dropAge = 0f
        } else if (gestures.breakdown) {
            // A breakdown draws half the haze in at once, so the horizon answers on its frame.
            hazeTarget = 1f
            haze = max(haze, HAZE_JUMP)
        } else if (evolution.morph) {
            morph()
        }
        if (evolution.birth) birth()
        // The haze comes in quickly and clears slowly.
        haze += (hazeTarget - haze) * settle(step, if (hazeTarget > haze) HAZE_RISE else HAZE_SECONDS / 3f)
        cross += (crossTarget - cross) * settle(step, HAZE_SECONDS / 3f)

        projector.project(frame.bands, bandsNow)
        liveLeft.copyInto(now, LEFT)
        liveRight.copyInto(now, RIGHT)
        bandsNow.copyInto(now, BAND)
        now[ENERGY] = energy
        now[WIDTH] = width
        now[TREBLE] = treble
        now[LIFT] = lift
        now[LOBE] = lobe
        now[DROP] = dropCrest
        now[TURNED] = chop
        rows.push(now, step.toDouble())
        heard += step
        placeAnchor()
    }

    /** Reads this frame's waveform into the live front row of each channel. */
    private fun readRows(frame: SpectrumFrame, own: Float) {
        val swell = SWELL_FLOOR + SWELL_BASS * bass
        val gain = frame.waveformGain * COMPRESS
        val follow = settle(own, LIVE_SECONDS) * frame.audible
        if (stereo.value >= 0.5f) {
            // The mix is taken from the same two traces, so it always lies between them.
            val left = frame.scopeLeft
            val right = frame.scopeRight
            val count = min(SCOPE_USE, min(left.size, right.size))
            if (count >= MIN_SCOPE) {
                extract(left, count, gain, swell, readingLeft)
                extract(right, count, gain, swell, readingRight)
                if (chop < 0f) {
                    readingLeft.reverse()
                    readingRight.reverse()
                }
                blendInto(liveLeft, readingLeft, follow)
                blendInto(liveRight, readingRight, follow)
            }
        } else if (frame.scope.size >= MIN_SCOPE) {
            extract(frame.scope, min(SCOPE_USE, frame.scope.size), gain, swell, reading)
            // A turned chop enters the front row mirrored, and rolls out to the horizon with the rows.
            if (chop < 0f) reading.reverse()
            blendInto(liveLeft, reading, follow)
            liveLeft.copyInto(liveRight)
        }
    }

    /**
     * One row from the newest samples. It starts at a rising zero crossing, as an oscilloscope does, so
     * a held note draws the same swell every frame. Calm music reads fewer samples and smooths them
     * more, which draws a long swell; lively music reads more and keeps its detail, which draws chop.
     */
    private fun extract(source: FloatArray, available: Int, gain: Float, swell: Float, out: FloatArray) {
        var start = 0
        var previous = smoothed(source, available, 0)
        for (index in 1 until TRIGGER_SEARCH) {
            val current = smoothed(source, available, index)
            if (previous <= 0f && current > 0f) {
                start = index
                break
            }
            previous = current
        }
        val length = (LONG_SWELL + (SHORT_CHOP - LONG_SWELL) * mood).coerceAtMost((available - start).toFloat())
        val sigma = length / (POINTS - 1) * (SMOOTH_CALM + (SMOOTH_LIVELY - SMOOTH_CALM) * mood)
        val reach = (GAUSS_REACH * sigma).toInt() + 1
        for (point in 0 until POINTS) {
            val centre = start + point * (length - 1f) / (POINTS - 1)
            val from = max(0, centre.toInt() - reach)
            val to = min(available - 1, centre.toInt() + reach + 1)
            var sum = 0f
            var weight = 0f
            for (index in from..to) {
                val w = gaussian((index - centre) / sigma)
                sum += source[index] * w
                weight += w
            }
            out[point] = if (weight > 0f) sum / weight else 0f
        }
        // Both ends pinned to the level, so a row that repeats across the width meets itself, and a
        // slice of a slow bass cycle reads as a swell rather than as a slope.
        val first = out[0]
        val last = out[POINTS - 1]
        for (point in 0 until POINTS) {
            val chord = first + (last - first) * point / (POINTS - 1)
            out[point] = tanh((out[point] - chord) * gain) * swell
        }
    }

    private fun smoothed(source: FloatArray, available: Int, at: Int): Float {
        var sum = 0f
        for (offset in -2..2) sum += source[(at + offset).coerceIn(0, available - 1)]
        return sum
    }

    /** Where the live front row stands highest, inside the middle of the width. */
    private fun findCrest() {
        var best = POINTS / 8
        for (point in POINTS / 8 until POINTS - POINTS / 8) {
            if (max(liveLeft[point], liveRight[point]) > max(liveLeft[best], liveRight[best])) best = point
        }
        crestX = best.toFloat() / (POINTS - 1)
    }

    /** The centre of the [count]th hit's lobe: half the live crest, half a fixed walk, so successive hits spread out. */
    private fun lobeFor(count: Int): Float {
        val walk = 0.5f + 0.618034f * count
        val spread = LOBE_LOW + (LOBE_HIGH - LOBE_LOW) * (walk - floor(walk))
        return (0.5f * spread + 0.5f * crestX).coerceIn(LOBE_LOW, LOBE_HIGH)
    }

    /** The one anchor: the crest of the newest low hit as it travels out, or the front crest without one. */
    private fun placeAnchor() {
        val land = landscapeShare(kit.aspect)
        val horizon = HORIZON_PORTRAIT + (HORIZON_WIDE - HORIZON_PORTRAIT) * land
        val age = if (lastHit.isNaN()) 0.0 else (heard - lastHit).coerceAtLeast(0.0)
        val tracked = !lastHit.isNaN() && age < AGE_SPAN
        val n = if (tracked) (1f - (age / AGE_SPAN).toFloat()) else 1f
        val x = if (tracked) rows.read(age, LOBE, now) else crestX
        val y = horizon + (BOTTOM - horizon) * n.pow(BASE_POWER) - LIFT_HEIGHT * amplitude(n) / amplitude(1f) * rows.read(age, LIFT, now)
        kit.place(0, x, min(y, 0.99f), parallax = 0f)
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        val w = size.width
        val h = size.height
        if (w < 2f || h < 2f) return
        prepareColours(state.palette)
        val ls = state.lightScale.coerceIn(0f, 1f)
        val land = landscapeShare(w / h)
        val horizon = (HORIZON_PORTRAIT + (HORIZON_WIDE - HORIZON_PORTRAIT) * land) * h
        val unit = min(w, h)
        mesh.clear()
        flushScope = this
        poolShareSeen = state.poolShare
        val skyLight = ls * (SKY_FLOOR + (1f - SKY_FLOOR) * nightLight(slowEnergy))
        addSky(w, horizon, skyLight)
        addStars(w, h, horizon, unit, land, ls)
        addMoon(w, h, unit, land, ls)
        addSeaGround(w, h, horizon, skyLight)
        addSheen(w, h, horizon, land, ls)
        layoutLines(w, h)
        addLines(w, h, unit, ls)
        addMist(w, h, horizon, unit, land, ls)
        drawMesh(mesh)
        mesh.clear()
        flushScope = null
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    /** A midnight gradient, lighter towards the horizon, so the upper quarter stays almost empty. */
    private fun addSky(w: Float, horizon: Float, light: Float) {
        val top = scaled(skyTop, light)
        val low = scaled(skyLow, light)
        val mid = blend(top, low, 0.35f)
        val bend = horizon * 0.55f
        val a = mesh.vertex(0f, 0f, top)
        val b = mesh.vertex(w, 0f, top)
        val c = mesh.vertex(w, bend, mid)
        val d = mesh.vertex(0f, bend, mid)
        val e = mesh.vertex(w, horizon + 1f, low)
        val f = mesh.vertex(0f, horizon + 1f, low)
        mesh.quad(a, b, c, d)
        mesh.quad(d, c, e, f)
    }

    /** Faint fixed stars, fewer near the moon and the horizon. Treble makes them glint, and a pause holds them. */
    private fun addStars(w: Float, h: Float, horizon: Float, unit: Float, land: Float, ls: Float) {
        val moonX = moonShareX(land) * w
        val moonY = moonShareY(land) * h
        for (star in 0 until STARS) {
            val x = hash01(star * 3 + 11) * w
            val high = hash01(star * 3 + 12)
            val y = high * horizon * 0.86f
            val away = ((sqrt((x - moonX) * (x - moonX) + (y - moonY) * (y - moonY)) / unit - 0.10f) / 0.32f).coerceIn(0f, 1f)
            val size = hash01(star * 3 + 13)
            val glint = 0.5f + 0.5f * sin((heard * (0.7 + 1.6 * size)).toFloat() + star * 2.4f)
            val light = (0.16f + 0.5f * size * size * size) * (0.55f + 0.45f * glint + 0.9f * treble * glint) * away * (1f - 0.75f * high)
            if (light < 0.03f) continue
            mesh.glow(x, y, (0.0013f + 0.0021f * size * size) * unit, withAlpha(scaled(silver, ls), light), sides = 8)
        }
    }

    /** The fixed moon: a cream ball with a warmer limb, and a wide soft halo that breathes a little with the bass. */
    private fun addMoon(w: Float, h: Float, unit: Float, land: Float, ls: Float) {
        val x = moonShareX(land) * w
        val y = moonShareY(land) * h
        val radius = MOON_DIAMETER * 0.5f * unit
        val breath = 1f + 0.10f * bass * motion
        mesh.glow(x, y, radius * 8f * breath, withAlpha(scaled(teal, ls), 0.13f), sides = 48)
        mesh.glow(x, y, radius * 3.4f * breath, withAlpha(scaled(moonLimb, ls), 0.15f), sides = 48)
        mesh.glow(x, y, radius * 1.7f, withAlpha(scaled(moonCream, ls), 0.30f), sides = 48)
        // A ball, not a coin: the limb is warmer and the light comes from the upper left.
        disc(x, y, radius, blend(scaled(moonLimb, ls), scaled(moonCream, ls), 0.35f))
        for (step in 1..6) disc(x - radius * 0.018f * step, y - radius * 0.018f * step, radius * (1f - 0.035f * step), blend(scaled(moonLimb, ls), scaled(moonCream, ls), 0.35f + 0.108f * step))
        for (sea in MARIA_X.indices) {
            mesh.glow(x + MARIA_X[sea] * radius, y + MARIA_Y[sea] * radius, MARIA_R[sea] * radius,
                withAlpha(scaled(moonLimb, ls * 0.9f), MARIA_ALPHA[sea]), sides = 18)
        }
    }

    /** The moonlight that lies on the water under the slivers, as wide on each row as that row's part of the spectrum. */
    private fun addSheen(w: Float, h: Float, horizon: Float, land: Float, ls: Float) {
        val first = mesh.vertexCount
        val moonX = moonShareX(land) * w
        for (line in 0..SHEEN_ROWS) {
            val n = line / SHEEN_ROWS.toFloat()
            rows.readRow((1.0 - n) * AGE_SPAN, now, rowBuffer)
            val band = bandAt(1f - n)
            val reach = (0.05f + 0.13f * n) * (0.6f + 1.1f * band) * w * (1.6f - 0.6f * land)
            val y = horizon + (BOTTOM * h - horizon) * n.pow(BASE_POWER)
            val strength = SHEEN * (0.35f + 0.65f * band) * (1f - 0.45f * n) * dropMask(n)
            for (column in 0..SHEEN_COLUMNS) {
                val d = column / SHEEN_COLUMNS.toFloat() * 2f - 1f
                val g = (1f - d * d) * (1f - d * d)
                mesh.vertex(moonX + d * reach * 2f, y, withAlpha(scaled(sheen, ls), strength * g))
            }
        }
        val wide = SHEEN_COLUMNS + 1
        for (line in 0 until SHEEN_ROWS) for (column in 0 until SHEEN_COLUMNS) {
            val a = first + line * wide + column
            mesh.quad(a, a + 1, a + 1 + wide, a + wide)
        }
    }

    private fun disc(x: Float, y: Float, radius: Float, argb: Int) {
        val sides = 40
        if (mesh.vertexCount + sides * 2 + 1 > mesh.maxVertices) return
        val clear = argb and 0x00FFFFFF
        val middle = mesh.vertex(x, y, argb)
        val first = mesh.vertexCount
        for (side in 0 until sides) {
            val angle = TAU * side / sides
            val c = kotlin.math.cos(angle)
            val s = sin(angle)
            mesh.vertex(x + c * radius, y + s * radius, argb)
            mesh.vertex(x + c * (radius + 0.8f), y + s * (radius + 0.8f), clear)
        }
        for (side in 0 until sides) {
            val a = first + side * 2
            val b = first + ((side + 1) % sides) * 2
            mesh.triangle(middle, a, b)
            mesh.quad(a, b, b + 1, a + 1)
        }
    }

    /** The water's own dark body under the lines, a little lighter at the horizon where the mist lies. */
    private fun addSeaGround(w: Float, h: Float, horizon: Float, light: Float) {
        val top = scaled(seaTop, light)
        val low = scaled(seaLow, light)
        val a = mesh.vertex(0f, horizon, top)
        val b = mesh.vertex(w, horizon, top)
        val c = mesh.vertex(w, h, low)
        val d = mesh.vertex(0f, h, low)
        mesh.quad(a, b, c, d)
    }

    /**
     * Lays out the lines of the sea for a [w] by [h] view, nearest first, and marks where each one
     * shows above every line in front of it.
     *
     * The lines sit on a grid of fixed birth times, so each one travels with its rows and keeps its
     * identity. Near the front a row gets several lines at fractional ages; farther out only the
     * lines on a coarser grid stay, and the others fade out before they would crowd closer than
     * [MERGE_PIXELS].
     */
    internal fun layoutLines(w: Float, h: Float) {
        val land = landscapeShare(w / h)
        val horizonShare = HORIZON_PORTRAIT + (HORIZON_WIDE - HORIZON_PORTRAIT) * land
        val horizon = horizonShare * h
        val depth = (BOTTOM - horizonShare) * h
        val unit = min(w, h)
        val points = (w / PIXELS_PER_POINT).toInt().coerceIn(MIN_POINTS, MAX_POINTS)
        pointCount = points
        for (index in 0 until points) xs[index] = w * (EDGE_FROM + (1f - 2f * EDGE_FROM) * index / (points - 1))

        // The wanted gap between lines, wider when the surface asks for less detail.
        val gap = max(MIN_GAP_PIXELS, max(unit * LINE_GAP, depth * DEPTH_GAP)) * if (poolShareSeen < 1f) 1.5f else 1f
        val rowPixels = depth * BASE_POWER / AGE_SPAN.toFloat() / ROWS_PER_SECOND
        var fine = 1
        while (fine < MAX_FINE && rowPixels / (fine * 2) >= gap) fine *= 2
        val spacing = 1.0 / (ROWS_PER_SECOND * fine)
        val newest = floor(heard / spacing).toLong()

        val written = (rows.count - 1).coerceAtLeast(0) / ROWS_PER_SECOND.toDouble()
        val stereoOn = stereo.value >= 0.5f
        val soft = SOFT_FLOOR + (1f - SOFT_FLOOR) * motion
        val waves = waveHeight.value * soft
        // A tall view shows a narrower piece of the same water, not the whole of it squeezed into spikes.
        val tall = min(h, w * TALL_WAVES)
        val view = (w / h / VIEW_ASPECT).coerceIn(VIEW_LEAST, 1f)
        val front = amplitude(1f)
        var count = 0
        var j = 0L
        while (count < MAX_LINES) {
            val id = newest - j
            j++
            val age = heard - id * spacing
            if (age > AGE_SPAN) break
            val n = (1f - (age / AGE_SPAN).toFloat()).coerceIn(0f, 1f)
            // Fine lines a gap needs here, and whether this line's place on the grid keeps it.
            val local = depth * BASE_POWER * n.pow(BASE_POWER - 1f) / AGE_SPAN.toFloat() * spacing.toFloat()
            val needed = log2((gap / local.coerceAtLeast(1e-4f)).coerceAtLeast(1e-3f))
            val alpha = (levelOf(id) - needed + 1f).coerceIn(0f, 1f) * smoothstep(0f, FAR_FADE, n)
            if (alpha <= 0.02f) continue
            val base = horizon + depth * n.pow(BASE_POWER)
            val amp = amplitude(n) * tall * waves
            if (base - amp * 2.5f - LIFT_HEIGHT * tall > h + 2f) continue

            rows.readRow(age, now, rowBuffer)
            val birth = heard - age
            lineAge[count] = age
            lineId[count] = id
            lineAlpha[count] = alpha
            // Water older than anything heard yet takes the light of now, so a young history still reads as sea.
            lineEnergy[count] = if (age > written) max(rowBuffer[ENERGY], energy) else rowBuffer[ENERGY]
            lineTreble[count] = rowBuffer[TREBLE]
            lineWidth[count] = rowBuffer[WIDTH]
            lineBand[count] = bandAt(1f - n)

            val repeats = (1f + (REPEAT_FAR - 1f) * (1f - n)) * view
            val phase = PHASE_SWAY * sin(TAU * (birth * PHASE_RATE).toFloat())
            val shift = SHIFT * n * sin(TAU * (birth * SHIFT_RATE + 0.31).toFloat())
            val ratio = amp / (front * tall * waves).coerceAtLeast(1e-6f)
            val lifted = LIFT_HEIGHT * tall * ratio * rowBuffer[LIFT] * soft
            val dropped = DROP_HEIGHT * tall * ratio * rowBuffer[DROP] * soft
            val lobeCentre = rowBuffer[LOBE]
            val lobeSpread = LOBE_SIGMA * (0.55f + 0.45f * n)
            val mix = if (stereoOn) (id % 3L).toFloat() * 0.5f else 0f
            val ripple = RIPPLE * tall * n * rowBuffer[TREBLE] * soft
            val second = cross * CROSS_SHARE
            val row = count * MAX_POINTS
            val birthF = (birth % 1000.0).toFloat()
            val turned = if (rowBuffer[TURNED] < 0f) -1f else 1f
            for (index in 0 until points) {
                val u = xs[index] / w
                // The stored samples are already mirrored under a turned chop, so only the carrier turns here.
                var at = repeats * (u + shift - 0.5f) + 0.5f + phase
                at -= floor(at)
                val left = periodic(rowBuffer, LEFT, at)
                val value = if (mix == 0f) left else left + (periodic(rowBuffer, RIGHT, at) - left) * mix
                val wave = repeats * (u - 0.5f) * turned
                val carrier = CARRIER * (0.6f * sin(TAU * (1.1f * wave + 0.23f * birthF)) +
                    0.4f * sin(TAU * (2.3f * wave - 0.17f * birthF + 0.4f)) +
                    second * sin(TAU * (2.3f * crossSign * wave - 0.19f * birthF + 0.15f)))
                val swell = value + carrier
                val d = (u - lobeCentre) / lobeSpread
                val lobeShare = exp(-0.5f * d * d)
                val raise = lifted * lobeShare + dropped
                val crest = (swell + raise / (amp.coerceAtLeast(1e-3f) * 4f)).coerceIn(-2f, 2f)
                val fine = ripple * smoothstep(-0.3f, 0.6f, crest) * sin(TAU * (u * RIPPLE_WAVES * view + birthF * 1.3f))
                ys[row + index] = base - amp * swell - raise - fine
                crests[row + index] = crest
                glows[row + index] = (rowBuffer[LIFT] * lobeShare.pow(0.6f) + 0.8f * rowBuffer[DROP]).coerceIn(0f, 1f) * exp(-age.toFloat() / GLOW_SECONDS)
            }
            count++
        }
        lineCount = count

        // Front to back: a line shows only where it rises clear of every line in front of it.
        envelope.fill(Float.MAX_VALUE, 0, points)
        for (line in 0 until count) {
            val row = line * MAX_POINTS
            for (index in 0 until points) {
                val y = ys[row + index]
                val limit = min(envelope[index] - MERGE_PIXELS, h + 1f)
                cover[row + index] = limit
                visible[row + index] = y < limit
                if (y < envelope[index]) envelope[index] = y
            }
        }
    }

    /** How many stored rows show somewhere on a [width] by [height] picture of the sea as it stands. */
    internal fun visibleRows(width: Float, height: Float): Int {
        layoutLines(width, height)
        var shown = 0
        var lastRow = -1
        for (line in 0 until lineCount) {
            val row = floor(lineAge[line] * ROWS_PER_SECOND).toInt()
            if (row == lastRow) continue
            var any = false
            for (index in 0 until pointCount) if (visible[line * MAX_POINTS + index]) { any = true; break }
            if (any) {
                shown++
                lastRow = row
            }
        }
        return shown
    }

    /** The lines far to near, each in its visible runs, and the moon's slivers on them. */
    private fun addLines(w: Float, h: Float, unit: Float, ls: Float) {
        val points = pointCount
        val scale = max(unit / REFERENCE_SIZE, MIN_SCALE)
        val land = landscapeShare(w / h)
        val moonX = moonShareX(land)
        // Reduced motion flattens the sea, so a whole row of light passes a place at once: the lines hold less light.
        val most = (1f - (1f - SUSTAINED_LIGHT) * ((sustained - SUSTAINED_FROM) / (SUSTAINED_TO - SUSTAINED_FROM)).coerceIn(0f, 1f)) *
            (CALM_LIGHT + (1f - CALM_LIGHT) * motion)
        hitLight = most * ls
        var light = 0f
        var possible = 0f
        var weightedX = 0f
        for (line in lineCount - 1 downTo 0) {
            if (mesh.vertexCount + points * 8 + points * 30 + 1_200 > mesh.maxVertices) flush()
            val row = line * MAX_POINTS
            val n = (1f - (lineAge[line] / AGE_SPAN).toFloat()).coerceIn(0f, 1f)
            val alpha = lineAlpha[line]
            val night = nightLight(lineEnergy[line]).coerceAtMost(most)
            val lit = (AMBIENT + (1f - AMBIENT) * nightLight(lineEnergy[line])).coerceAtMost(most) * ls
            val fog = (1f - n) * (1f - n) * (FOG + HAZE_FOG * haze)
            val thinnest = (THIN_PIXELS * scale).coerceAtLeast(MIN_HALF * 2f)
            val thickest = (THICK_PIXELS * scale).coerceAtLeast(thinnest)
            var runStart = -1
            for (index in 0..points) {
                val shown = index < points && visible[row + index]
                if (shown && runStart < 0) runStart = index
                if (!shown && runStart >= 0) {
                    addRun(row, runStart, index - 1, n, alpha, lit, night, fog, thinnest, thickest)
                    runStart = -1
                }
            }

            // The moon's path on this line: short broken slivers where the light falls, on lit faces only.
            val strip = (STRIP_FAR + (STRIP_NEAR - STRIP_FAR) * n.pow(1.3f)) * (STRIP_REST + STRIP_BAND * lineBand[line]) *
                (1f + STRIP_STEREO * lineWidth[line].coerceIn(0f, 1f))
            val sigma = min(strip, STRIP_MOST) * 0.4f
            val mask = dropMask(n)
            val keep = KEEP_CALM - KEEP_TREBLE * lineTreble[line].coerceIn(0f, 1f)
            val sliverLight = (SLIVER_FLOOR + (1f - SLIVER_FLOOR) * nightLight(lineEnergy[line])).coerceAtMost(most) * ls
            val thick = (SLIVER_PIXELS * (0.45f + 1.15f * n)) * scale
            for (index in 0 until points - 1) {
                val x0 = xs[index]
                val x1 = xs[index + 1]
                val slope = (ys[row + index + 1] - ys[row + index]) / (x1 - x0)
                val centre = (x0 + x1) * 0.5f / w
                val d = (centre - moonX + slope * SLOPE_SHIFT) / sigma
                if (abs(d) > 3f) continue
                val g = exp(-0.5f * d * d)
                val facing = 1f - (abs(slope) * FACING).coerceIn(0f, 1f)
                val strength = g * facing * (0.45f + 1.4f * lineBand[line]) * alpha
                if (strength < 0.02f) continue
                for (cell in 0 until 2) {
                    if (hash01((lineId[line] * 977L + index * 2L + cell).toInt()) > keep) continue
                    possible += strength
                    if (!visible[row + index] || !visible[row + index + 1]) continue
                    val shown = strength * mask
                    if (shown < 0.02f) continue
                    light += shown
                    weightedX += shown * centre
                    // Each sliver starts and ends at its own place, so the slivers of near lines never line up.
                    val key = (lineId[line] * 7919L + index * 31L + cell).toInt()
                    val start = cell * 0.5f + 0.3f * hash01(key)
                    val from = x0 + (x1 - x0) * start
                    val to = x0 + (x1 - x0) * (start + 0.25f + 0.45f * hash01(key + 17))
                    val y0 = ys[row + index] + (ys[row + index + 1] - ys[row + index]) * (from - x0) / (x1 - x0)
                    val y1 = ys[row + index] + (ys[row + index + 1] - ys[row + index]) * (to - x0) / (x1 - x0)
                    // Many small slivers and a few long bright ones, as broken moonlight has.
                    val size = hash01(key + 53)
                    val big = 0.6f + 0.75f * size * size
                    val stretch = (to - from) * 0.9f * size * size * (0.4f + 0.6f * n)
                    addSliver(from - stretch, y0 - thick * 0.4f, to + stretch, y1 - thick * 0.4f, thick * big, withAlpha(scaled(silver, sliverLight), (shown * (0.75f + 1.2f * size)).coerceAtMost(1f)))
                    if (size > GLINT_FROM && n > 0.12f && shown > 0.2f) {
                        val spot = (3f + 13f * n) * scale * (0.7f + 0.6f * lineTreble[line].coerceIn(0f, 1f))
                        mesh.glow((from + to) * 0.5f, (y0 + y1) * 0.5f, spot, withAlpha(scaled(silver, sliverLight), 0.24f * shown * night), sides = 14)
                    }
                }
            }
        }
        shownLight = light
        possibleLight = possible
        shownX = if (light > 0f) weightedX / light else moonX
    }

    /**
     * One visible run of a line: a thin stroke with a soft edge, brighter and a little thicker on its
     * crests. Both ends stop where the line passes behind the water in front, not at the last point.
     */
    private fun addRun(row: Int, from: Int, to: Int, n: Float, alpha: Float, lit: Float, night: Float, fog: Float, thinnest: Float, thickest: Float) {
        var count = 0
        if (from > 0) runAt[count++] = crossing(row, from - 1, from)
        for (index in from..to) runAt[count++] = index.toFloat()
        if (to < pointCount - 1) runAt[count++] = crossing(row, to, to + 1)
        if (count < 2) return
        addBody(row, count, n, alpha, lit, night, thickest)
        val first = mesh.vertexCount
        for (k in 0 until count) {
            val at = runAt[k]
            val before = runAt[max(k - 1, 0)]
            val after = runAt[min(k + 1, count - 1)]
            val dx = sampleX(after) - sampleX(before)
            val dy = sampleY(row, after) - sampleY(row, before)
            val length = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
            val nx = -dy / length
            val ny = dx / length
            val glow = sampleGlow(row, at)
            val crest = max(smoothstep(CREST_FROM, CREST_TO, sampleCrest(row, at)), glow)
            val ridge = blend(deep, teal, (0.35f + 0.65f * crest) * (0.7f + 0.3f * n))
            val colour = blend(blend(ridge, foam, smoothstep(0.55f, 1f, crest) * n * FOAM_SHARE), hitColour, glow)
            val bright = max(lit * (0.55f + 0.45f * crest), glow * hitLight)
            val argb = withAlpha(blend(scaled(colour, bright), scaled(mistColour, lit * MIST_TINT), fog), alpha)
            val clear = argb and 0x00FFFFFF
            val thick = thinnest + (thickest - thinnest) * n * (0.4f + 0.6f * crest) + glow * n * thickest * 0.9f
            val half = (thick * 0.5f).coerceAtLeast(MIN_HALF)
            // A solid core of at least half a pixel, so the far hairlines still read after smoothing.
            val core = (half - 0.35f).coerceAtLeast(0.25f)
            val edge = core + 0.7f
            val x = sampleX(at)
            val y = sampleY(row, at)
            mesh.vertex(x + nx * edge, y + ny * edge, clear)
            mesh.vertex(x + nx * core, y + ny * core, argb)
            mesh.vertex(x - nx * core, y - ny * core, argb)
            mesh.vertex(x - nx * edge, y - ny * edge, clear)
        }
        for (k in 0 until count - 1) {
            val a = first + k * 4
            val b = a + 4
            mesh.quad(a, b, b + 1, a + 1)
            mesh.quad(a + 1, b + 1, b + 2, a + 2)
            mesh.quad(a + 2, b + 2, b + 3, a + 3)
        }
    }

    /** The water under one run: a soft fall of light below the line, and a halo where a low hit passed. */
    private fun addBody(row: Int, count: Int, n: Float, alpha: Float, lit: Float, night: Float, thickest: Float) {
        val first = mesh.vertexCount
        val fall = thickest * (3f + 15f * n)
        val halo = thickest * (1.5f + 6f * n)
        for (k in 0 until count) {
            val at = runAt[k]
            val x = sampleX(at)
            val y = sampleY(row, at)
            val glow = sampleGlow(row, at)
            val crest = smoothstep(CREST_FROM, CREST_TO, sampleCrest(row, at))
            val body = blend(scaled(teal, lit), scaled(hitColour, hitLight), glow)
            val strength = alpha * (BODY * crest * (0.35f + 0.65f * n) * night + GLOW_BODY * glow)
            mesh.vertex(x, y - halo, withAlpha(body, 0f))
            mesh.vertex(x, y, withAlpha(body, strength))
            mesh.vertex(x, y + fall * (0.4f + 0.6f * crest), withAlpha(body, 0f))
            // The halo above the line belongs to the hit alone, so a calm crest keeps its clean edge.
            mesh.vertex(x, y, withAlpha(body, alpha * GLOW_BODY * glow))
        }
        for (k in 0 until count - 1) {
            val a = first + k * 4
            val b = a + 4
            mesh.quad(a, b, b + 3, a + 3)
            mesh.quad(a + 1, b + 1, b + 2, a + 2)
        }
    }

    private fun sampleGlow(row: Int, at: Float): Float {
        val low = at.toInt().coerceIn(0, pointCount - 1)
        val high = min(low + 1, pointCount - 1)
        return glows[row + low] + (glows[row + high] - glows[row + low]) * (at - low)
    }

    /** Where between points [a] and [b] the line passes behind the water in front, as a point position. */
    private fun crossing(row: Int, a: Int, b: Int): Float {
        val d0 = ys[row + a] - cover[row + a]
        val d1 = ys[row + b] - cover[row + b]
        val t = if (d0 == d1) 0.5f else (d0 / (d0 - d1)).coerceIn(0f, 1f)
        return a + (b - a) * t
    }

    private fun sampleX(at: Float): Float {
        val low = at.toInt().coerceIn(0, pointCount - 1)
        val high = min(low + 1, pointCount - 1)
        return xs[low] + (xs[high] - xs[low]) * (at - low)
    }

    private fun sampleY(row: Int, at: Float): Float {
        val low = at.toInt().coerceIn(0, pointCount - 1)
        val high = min(low + 1, pointCount - 1)
        return ys[row + low] + (ys[row + high] - ys[row + low]) * (at - low)
    }

    private fun sampleCrest(row: Int, at: Float): Float {
        val low = at.toInt().coerceIn(0, pointCount - 1)
        val high = min(low + 1, pointCount - 1)
        return crests[row + low] + (crests[row + high] - crests[row + low]) * (at - low)
    }

    private fun addSliver(x0: Float, y0: Float, x1: Float, y1: Float, thick: Float, argb: Int) {
        // A thin lens with a soft edge: it swells in the middle and ends in two points.
        val clear = argb and 0x00FFFFFF
        val from = mesh.vertex(x0, y0, clear)
        for (station in 1..3) {
            val t = station * 0.25f
            val half = (thick * (if (station == 2) 0.5f else 0.38f)).coerceAtLeast(MIN_HALF)
            // The core keeps a small picture's slivers solid enough to see.
            val core = max(half * 0.45f, min(half, SLIVER_CORE))
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            mesh.vertex(x, y - half - 0.6f, clear)
            mesh.vertex(x, y - core, argb)
            mesh.vertex(x, y + core, argb)
            mesh.vertex(x, y + half + 0.6f, clear)
        }
        val to = mesh.vertex(x1, y1, clear)
        for (layer in 0 until 3) {
            mesh.triangle(from, from + 1 + layer, from + 2 + layer)
            for (station in 0 until 2) {
                val a = from + 1 + station * 4 + layer
                mesh.quad(a, a + 4, a + 5, a + 1)
            }
            mesh.triangle(to, from + 9 + layer, from + 10 + layer)
        }
    }

    /**
     * Two banks of mist from one stable density tile: a ragged one on the horizon and a thin, patchy
     * one a little nearer. Both are lighter under the moon. The haze form thickens them.
     */
    private fun addMist(w: Float, h: Float, horizon: Float, unit: Float, land: Float, ls: Float) {
        val strength = (MIST_CLEAR + (MIST_HAZY - MIST_CLEAR) * haze) * mistAmount.value
        if (strength <= 0.002f) return
        if (mesh.vertexCount + (MIST_COLUMNS + 1) * 12 > mesh.maxVertices) flush()
        val light = ls * (MIST_FLOOR + (1f - MIST_FLOOR) * nightLight(slowEnergy))
        val colour = scaled(mistColour, light)
        val moon = moonShareX(land)
        val drift = (heard * MIST_DRIFT % 1.0).toFloat()
        mistView = (w / h / VIEW_ASPECT).coerceIn(VIEW_LEAST, 1f)
        bank(w, horizon - h * 0.004f, h * (MIST_UP + MIST_UP_HAZE * haze), h * MIST_DOWN, strength, drift, 0f, false, moon, colour)
        bank(w, horizon + h * NEAR_BANK, h * NEAR_UP, h * NEAR_DOWN, strength * NEAR_SHARE, -0.6f * drift, 0.37f, true, moon, colour)
    }

    private fun bank(
        w: Float, base: Float, up: Float, down: Float, strength: Float, drift: Float, offset: Float,
        broken: Boolean, moon: Float, colour: Int,
    ) {
        val start = mesh.vertexCount
        for (column in 0..MIST_COLUMNS) {
            val across = column.toFloat() / MIST_COLUMNS
            val view = mistView
            // Two scales of the tile: the body sets the bank's light, the crown its ragged top.
            val body = smoothstep(0.25f, 0.75f, densityAt(across * view * MIST_REPEAT + drift + offset))
            val crown = densityAt(across * view * MIST_REPEAT * 1.4f + offset + 0.5f - drift)
            val patch = if (broken) smoothstep(0.5f, 0.9f, body) else 0.2f + 0.8f * body
            val off = (across - moon) / MOON_SPREAD
            val moonlit = 1f + MOONLIT * exp(-off * off)
            val alpha = (strength * patch * moonlit).coerceAtMost(MIST_MOST)
            val x = across * w
            val top = up * (0.25f + 0.75f * body + 0.35f * crown)
            mesh.vertex(x, base - top, withAlpha(colour, 0f))
            mesh.vertex(x, base - top * 0.66f, withAlpha(colour, alpha * 0.22f))
            mesh.vertex(x, base - top * 0.33f, withAlpha(colour, alpha * 0.66f))
            mesh.vertex(x, base - top * 0.06f, withAlpha(colour, alpha))
            mesh.vertex(x, base + down * (0.3f + 0.4f * body), withAlpha(colour, alpha * MIST_LOW))
            mesh.vertex(x, base + down * (1.2f + 0.5f * body), withAlpha(colour, 0f))
        }
        for (column in 0 until MIST_COLUMNS) {
            val a = start + column * 6
            val b = a + 6
            for (layer in 0 until 5) mesh.quad(a + layer, b + layer, b + layer + 1, a + layer + 1)
        }
    }

    private var flushScope: DrawScope? = null
    private var mistView = 1f

    /** The light a crest takes from a low hit, under the same cap as the lines, so a loud chord cannot flash. */
    private var hitLight = 1f
    private var poolShareSeen = 1f

    private fun flush() {
        flushScope?.drawMesh(mesh)
        mesh.clear()
    }

    /** The reflection's mask after a drop on a line at [nearness]: hidden first, then back from the horizon to the front. */
    private fun dropMask(nearness: Float): Float {
        if (dropAge < 0f) return 1f
        val back = DROP_HIDE + DROP_RESTORE * nearness
        return smoothstep(back - DROP_EASE, back, dropAge)
    }

    /** The kept band energy at [position], 0 the lowest band and 1 the highest, through the fixed F curve. */
    private fun bandAt(position: Float): Float {
        val at = position.coerceIn(0f, 1f) * (BANDS_KEPT - 1)
        val low = at.toInt().coerceAtMost(BANDS_KEPT - 2)
        val share = at - low
        val value = rowBuffer[BAND + low] + (rowBuffer[BAND + low + 1] - rowBuffer[BAND + low]) * share
        return responseOf(value, BAND_KNEE)
    }

    /** This palette's colours at full light: the look's own swatches, or the palette's hues read safely. */
    private fun prepareColours(palette: VizPalette) {
        if (palette === cachedPalette) return
        cachedPalette = palette
        // Prism has the look's own swatches too, and a fade mixes them in by its share (#1463).
        val own = (palette.ownShare + palette.circleShare).coerceIn(0f, 1f)
        if (own >= 1f) {
            skyTop = SKY.toArgb()
            skyLow = SKY_LOW.toArgb()
            seaTop = SEA_TOP.toArgb()
            seaLow = SEA_LOW.toArgb()
            deep = DEEP.toArgb()
            teal = TEAL.toArgb()
            foam = FOAM.toArgb()
            silver = SILVER.toArgb()
            moonCream = CREAM.toArgb()
            moonLimb = LIMB.toArgb()
            mistColour = MIST.toArgb()
            hitColour = HIT.toArgb()
            sheen = blend(silver, teal, SHEEN_TEAL)
            return
        }
        val ground = palette.background.toOklab().toOklch()
        val low = palette.low.toOklab().toOklch()
        val mid = palette.mid.toOklab().toOklch()
        val cap = palette.cap.toOklab().toOklch()
        val skyHue = if (ground.chroma > 0.02f) ground.hue else low.hue
        skyTop = safe(0.13f, min(ground.chroma, 0.035f), skyHue)
        skyLow = safe(0.22f, min(max(ground.chroma, low.chroma), 0.045f), skyHue)
        seaTop = safe(0.18f, min(low.chroma, 0.04f), low.hue)
        seaLow = safe(0.09f, min(low.chroma, 0.03f), low.hue)
        deep = safe(0.42f, min(low.chroma, 0.09f), low.hue)
        teal = safe(0.72f, min(mid.chroma, 0.12f), mid.hue)
        foam = safe(0.86f, min(mid.chroma, 0.07f), mid.hue)
        silver = safe(0.92f, min(cap.chroma, 0.04f), cap.hue)
        moonCream = safe(0.96f, min(cap.chroma, 0.035f), cap.hue)
        moonLimb = safe(0.86f, min(cap.chroma + 0.02f, 0.06f), cap.hue)
        mistColour = safe(0.66f, min(mid.chroma, 0.03f), mid.hue)
        hitColour = safe(0.88f, min(mid.chroma, 0.11f), mid.hue)
        sheen = blend(silver, teal, SHEEN_TEAL)
        if (own <= 0f) return
        skyTop = towards(skyTop, SKY, own)
        skyLow = towards(skyLow, SKY_LOW, own)
        seaTop = towards(seaTop, SEA_TOP, own)
        seaLow = towards(seaLow, SEA_LOW, own)
        deep = towards(deep, DEEP, own)
        teal = towards(teal, TEAL, own)
        foam = towards(foam, FOAM, own)
        silver = towards(silver, SILVER, own)
        moonCream = towards(moonCream, CREAM, own)
        moonLimb = towards(moonLimb, LIMB, own)
        mistColour = towards(mistColour, MIST, own)
        hitColour = towards(hitColour, HIT, own)
        sheen = blend(silver, teal, SHEEN_TEAL)
    }

    private fun towards(read: Int, own: Color, share: Float): Int = lerp(Color(read), own, share).toArgb()

    override fun onReset() {
        rows.clear()
        now.fill(0f)
        heard = 0.0
        liveLeft.fill(0f)
        liveRight.fill(0f)
        mood = 0.5f
        bass = 0f
        energy = 0f
        slowEnergy = 0f
        sustained = 0f
        width = 0f
        treble = 0f
        lift = 0f
        lobe = 0.5f
        hits = 0
        lastHit = Double.NaN
        crestX = 0.5f
        dropCrest = 0f
        dropAge = -1f
        chop = 1f
        hazeTarget = 0f
        haze = 0f
        crossTarget = 0f
        cross = 0f
        crossSign = -1f
        cachedPalette = null
        shownLight = 0f
        possibleLight = 0f
        lineCount = 0
    }

    internal companion object {
        // The frame. Heights are shares of the picture's height, x positions of its width.
        const val HORIZON_WIDE = 0.48f
        const val HORIZON_PORTRAIT = 0.35f
        /** Where the newest row lies before its swell lifts it: just under the bottom edge. */
        const val BOTTOM = 1.02f
        const val BASE_POWER = 1.65f
        const val MOON_X_WIDE = 0.255f
        const val MOON_Y_WIDE = 0.295f
        const val MOON_X_PORTRAIT = 0.29f
        const val MOON_Y_PORTRAIT = 0.215f
        /** The moon's diameter, as a share of the picture's shorter side. */
        const val MOON_DIAMETER = 0.12f

        /** Rows of the sea, and rows for each heard second: the row at the horizon is about three seconds old. */
        const val ROWS = 96
        const val ROWS_PER_SECOND = 30f
        val AGE_SPAN: Double = (ROWS - 1) / ROWS_PER_SECOND.toDouble()
        const val POINTS = 48

        // The channels of one row: the two traces, the kept bands, then the readings, then the held impulses.
        const val BANDS_KEPT = 8
        const val LEFT = 0
        const val RIGHT = POINTS
        const val BAND = 2 * POINTS
        const val ENERGY = BAND + BANDS_KEPT
        const val WIDTH = ENERGY + 1
        const val TREBLE = WIDTH + 1
        const val HELD_FROM = TREBLE + 1
        const val LIFT = HELD_FROM
        const val LOBE = LIFT + 1
        const val DROP = LOBE + 1

        /** Which way the chop ran when the row was written, 1 or -1: the carrier wave keeps it (#1468). */
        const val TURNED = DROP + 1
        const val CHANNELS = TURNED + 1

        // The lines.
        const val MAX_LINES = 240
        const val MAX_POINTS = 136
        const val MIN_POINTS = 40
        const val PIXELS_PER_POINT = 8f
        /** The lines run a little past both side edges. */
        const val EDGE_FROM = -0.04f
        /** The wanted gap between two lines, as a share of the shorter side, and never under this many pixels. */
        const val LINE_GAP = 1f / 190f
        const val MIN_GAP_PIXELS = 1.5f
        /** Lines closer than this to the one in front merge into it. */
        const val MERGE_PIXELS = 1.3f
        const val MAX_FINE = 8
        /** The last stretch before the horizon over which the lines fade into the mist. */
        const val FAR_FADE = 0.06f
        /** How the swell's height falls with distance: (0.006 + 0.068 n^1.4) of the height. */
        const val AMP_NEAR = 0.1f
        const val AMP_FAR = 0.006f
        const val AMP_POWER = 1.4f
        /** How many times the farthest row repeats its waveform across the width. */
        const val REPEAT_FAR = 3f
        const val SHIFT = 0.018f
        const val SHIFT_RATE = 0.045
        const val PHASE_SWAY = 0.12f
        const val PHASE_RATE = 0.07
        /** The carrier swell that keeps a sea with an empty history reading as water, in swell units. */
        const val CARRIER = 0.45f
        const val CROSS_SHARE = 0.8f
        /** Reduced motion keeps this share of the vertical swell. */
        const val SOFT_FLOOR = 0.35f
        const val RIPPLE = 0.012f
        const val RIPPLE_WAVES = 29f
        const val REFERENCE_SIZE = 1080f
        const val MIN_SCALE = 0.5f
        const val THIN_PIXELS = 0.75f
        const val THICK_PIXELS = 1.8f
        const val MIN_HALF = 0.3f
        const val CREST_FROM = -0.15f
        const val CREST_TO = 0.85f
        const val FOG = 0.45f
        /** How much more the haze form fogs the far lines. */
        const val HAZE_FOG = 0.75f
        /** How far the nearest crests lighten from teal towards foam. */
        const val FOAM_SHARE = 0.6f
        const val MIST_TINT = 0.5f
        const val MESH_VERTICES = 32_000
        /** The least gap between two lines as a share of the depth of the sea, so the lines of a tall view reach the horizon. */
        const val DEPTH_GAP = 1f / 170f
        /** The tallest view that the waves grow with, in widths. A taller one keeps their height. */
        const val TALL_WAVES = 0.95f
        /** A view narrower than [VIEW_ASPECT] shows a narrower piece of the same water, down to [VIEW_LEAST] of it. */
        const val VIEW_ASPECT = 1.6f
        const val VIEW_LEAST = 0.36f
        /** How much light a crest and a low hit leave in the water under their line, and how long the light of a hit lasts. */
        const val BODY = 0.1f
        const val GLOW_BODY = 0.5f
        const val GLOW_SECONDS = 1.7f
        /** The moonlight that lies on the water under the slivers, how far it leans to teal, and its grid. */
        const val SHEEN = 0.08f
        const val SHEEN_TEAL = 0.45f
        const val SHEEN_ROWS = 24
        const val SHEEN_COLUMNS = 12
        /** The slivers above this share of their sizes get a soft glint. */
        const val GLINT_FROM = 0.93f
        const val STARS = 150

        // The low hit: its lift at the front, its lobe, and how long it lasts as rows are written.
        const val LIFT_HEIGHT = 0.045f
        const val LIFT_TAU = 0.07f
        const val LIFT_SETTLE = 0.3f
        const val LOBE_SIGMA = 0.102f
        const val LOBE_LOW = 0.15f
        const val LOBE_HIGH = 0.85f

        // The drop: one broad crest, the moonlight cut, then the reflection back from far to near.
        const val DROP_HEIGHT = 0.07f
        const val DROP_TAU = 0.15f
        const val DROP_SETTLE = 1.9f
        const val DROP_HIDE = 0.5f
        const val DROP_RESTORE = 1.4f
        const val DROP_EASE = 0.3f

        // The reflection: the strip's width as a share of the width, far and near, and its slivers.
        const val STRIP_FAR = 0.05f
        const val STRIP_NEAR = 0.15f
        /** The strip's width on a row with an empty part of the spectrum, and what a full part adds. */
        const val STRIP_REST = 0.3f
        const val STRIP_BAND = 1.45f
        const val STRIP_STEREO = 5f
        const val STRIP_MOST = 0.8f
        const val SLOPE_SHIFT = 0.03f
        const val FACING = 2.5f
        const val KEEP_CALM = 0.9f
        const val KEEP_TREBLE = 0.3f
        const val SLIVER_FLOOR = 0.85f
        const val SLIVER_CORE = 0.5f
        const val SLIVER_PIXELS = 2.4f
        const val BAND_KNEE = 0.45f

        // Reading the waveform.
        const val SCOPE_USE = 256
        const val MIN_SCOPE = 64
        const val TRIGGER_SEARCH = 32
        const val LONG_SWELL = 96f
        const val SHORT_CHOP = 224f
        const val SMOOTH_CALM = 2.6f
        const val SMOOTH_LIVELY = 0.85f
        const val GAUSS_REACH = 3f
        /** The waveform under the shared trace gain, through a soft limit: its median lands near half a swell. */
        const val COMPRESS = 2.2f
        const val SWELL_FLOOR = 0.55f
        const val SWELL_BASS = 1.2f
        /**
         * A loud sound that never dips lights every line of the sea alike, and the lines that roll past a
         * place then flash there. So the lines of such a sea give at most [SUSTAINED_LIGHT] of their light
         * (#1456). Music with a beat dips between its hits, and keeps most of it.
         */
        const val SUSTAINED_LIGHT = 0.5f
        const val SUSTAINED_FROM = 0.7f
        const val SUSTAINED_TO = 0.9f
        /** The share of their light that the lines keep under reduced motion. */
        const val CALM_LIGHT = 0.55f
        const val SUSTAINED_SECONDS = 0.7f
        const val LIVE_SECONDS = 0.07f

        // The light.
        /** The light the lines keep in a silence, against what the level adds. */
        const val AMBIENT = 0.35f
        const val SKY_FLOOR = 0.2f
        const val MIST_FLOOR = 0.5f
        const val LIGHT_RISE = 0.35f
        const val LIGHT_FALL = 1f
        const val SLOW_LIGHT_SECONDS = 1.5f
        const val BASS_RISE = 0.04f
        const val BASS_FALL = 0.2f
        const val MOOD_SECONDS = 1.5f
        const val WIDTH_SECONDS = 0.15f
        const val TREBLE_SECONDS = 0.2f
        const val HAZE_SECONDS = 2f
        const val HAZE_RISE = 0.1f
        const val HAZE_JUMP = 0.5f

        // The moon.
        const val HALO_REACH = 2.2f
        const val HALO_ALPHA = 0.12f
        val MARIA_X = floatArrayOf(-0.3f, 0.32f, -0.05f, 0.18f)
        val MARIA_Y = floatArrayOf(-0.25f, 0.05f, 0.42f, -0.42f)
        val MARIA_R = floatArrayOf(0.4f, 0.3f, 0.24f, 0.16f)
        val MARIA_ALPHA = floatArrayOf(0.22f, 0.2f, 0.18f, 0.14f)

        // The mist.
        const val MIST_COLUMNS = 64
        const val MIST_REPEAT = 2.2f
        const val MIST_CLEAR = 0.65f
        const val MIST_HAZY = 1f
        const val MIST_MOST = 0.85f
        const val MIST_UP = 0.19f
        const val MIST_UP_HAZE = 0.08f
        const val MIST_DOWN = 0.03f
        const val MIST_LOW = 0.55f
        const val NEAR_BANK = 0.07f
        const val NEAR_UP = 0.018f
        const val NEAR_DOWN = 0.018f
        const val NEAR_SHARE = 0.3f
        const val MOONLIT = 1f
        const val MOON_SPREAD = 0.18f
        const val MIST_DRIFT = 0.004

        val FORMS = listOf("Clear", "Hazy", "Crossed")

        /** The look's own colours: midnight, deep teal, teal and cream. */
        val SKY = Color(0xFF061525)
        val SKY_LOW = Color(0xFF0C2536)
        val SEA_TOP = Color(0xFF0A2230)
        val SEA_LOW = Color(0xFF020A12)
        val DEEP = Color(0xFF105061)
        val TEAL = Color(0xFF43B7C2)
        val FOAM = Color(0xFF8FDCE0)
        val CREAM = Color(0xFFFFF0D1)
        val LIMB = Color(0xFFE9CFA3)
        val SILVER = Color(0xFFFFEFCC)
        val MIST = Color(0xFFB2C3CF)
        val HIT = Color(0xFF7DF5E1)
        private val LOOK = ArtistLook(background = SKY, low = DEEP, mid = TEAL, high = CREAM, cap = CREAM,
            materials = mapOf("sky" to SKY, "deep" to DEEP, "teal" to TEAL, "moon" to CREAM, "mist" to MIST))

        /** The shared light curve, squared, so a quiet passage reads as a darker night than a loud one. */
        fun nightLight(energy: Float): Float = lightFor(energy).let { it * it }

        /** 0 for a tall view, 1 for a wide one, blended around square. */
        fun landscapeShare(aspect: Float): Float = smoothstep(0.8f, 1.25f, aspect)

        fun moonShareX(land: Float): Float = MOON_X_PORTRAIT + (MOON_X_WIDE - MOON_X_PORTRAIT) * land
        fun moonShareY(land: Float): Float = MOON_Y_PORTRAIT + (MOON_Y_WIDE - MOON_Y_PORTRAIT) * land

        /** The swell's height at [nearness], as a share of the picture's height. */
        fun amplitude(nearness: Float): Float = AMP_FAR + AMP_NEAR * nearness.coerceIn(0f, 1f).pow(AMP_POWER)

        /** How deep [id] sits in the grid of line births: 0 for odd, one more for each factor of two. */
        fun levelOf(id: Long): Float {
            if (id == 0L) return 16f
            return id.countTrailingZeroBits().coerceAtMost(16).toFloat()
        }

        fun log2(value: Float): Float = ln(value) / LN2
        private val LN2 = ln(2f)

        /** A colour that holds little red: a night sea was tuned well under the shared limit, and keeps its look. */
        fun safe(lightness: Float, chroma: Float, hue: Float): Int = redSafe(lightness, chroma, hue, SEA_RED_SHARE).toArgb()

        const val SEA_RED_SHARE = 0.6f

        private val DENSITY = FloatArray(DENSITY_SIZE) { index ->
            // Three octaves of smooth value noise round a loop, so the tile has no seam.
            var sum = 0f
            var weight = 0f
            var scale = 1f
            for (octave in 0 until 3) {
                val cells = 2 shl octave
                val at = index.toFloat() / DENSITY_SIZE * cells
                val cell = at.toInt()
                val t = at - cell
                val a = hash01(cell % cells * 131 + octave * 7919)
                val b = hash01((cell + 1) % cells * 131 + octave * 7919)
                val s = t * t * (3f - 2f * t)
                sum += (a + (b - a) * s) * scale
                weight += scale
                scale *= 0.5f
            }
            sum / weight
        }

        const val DENSITY_SIZE = 256

        /** The mist's density at [position], which wraps round once a unit. */
        fun densityAt(position: Float): Float {
            var at = position - floor(position)
            at *= DENSITY_SIZE
            val low = at.toInt().coerceIn(0, DENSITY_SIZE - 1)
            val share = at - low
            val a = DENSITY[low]
            val b = DENSITY[(low + 1) % DENSITY_SIZE]
            return a + (b - a) * share
        }

        private val GAUSS = FloatArray(GAUSS_STEPS + 1) { step ->
            val d = step.toFloat() / GAUSS_STEPS * GAUSS_REACH
            exp(-0.5f * d * d)
        }

        fun gaussian(d: Float): Float {
            val at = abs(d) / GAUSS_REACH * GAUSS_STEPS
            return if (at >= GAUSS_STEPS) 0f else GAUSS[at.toInt()]
        }

        const val GAUSS_STEPS = 256

        fun settle(dt: Float, seconds: Float): Float = if (dt <= 0f) 0f else 1f - exp(-dt / seconds.coerceAtLeast(1e-3f))

        fun smoothstep(from: Float, to: Float, value: Float): Float {
            val t = ((value - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** A value between 0 and 1 that stays the same for the same [value]. */
        fun hash01(value: Int): Float {
            var x = value * -0x61c88647
            x = x xor (x ushr 15)
            x *= 0x2c1b3c6d
            x = x xor (x ushr 12)
            x *= 0x297a2d39
            x = x xor (x ushr 15)
            return (x ushr 8) / 16_777_216f
        }

        /** The trace at [at], 0 to 1, read smoothly between its points from [offset] and wrapping round, since both ends are zero. */
        fun periodic(data: FloatArray, offset: Int, at: Float): Float {
            val position = at * (POINTS - 1)
            val index = position.toInt().coerceIn(0, POINTS - 2)
            val t = position - index
            val p0 = data[offset + wrapIndex(index - 1)]
            val p1 = data[offset + index]
            val p2 = data[offset + wrapIndex(index + 1)]
            val p3 = data[offset + wrapIndex(index + 2)]
            // Catmull-Rom through the four neighbours.
            return 0.5f * (2f * p1 + (-p0 + p2) * t + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t * t +
                (-p0 + 3f * p1 - 3f * p2 + p3) * t * t * t)
        }

        fun wrapIndex(index: Int): Int {
            val period = POINTS - 1
            return ((index % period) + period) % period
        }

        fun blendInto(target: FloatArray, source: FloatArray, share: Float) {
            if (share <= 0f) return
            for (index in target.indices) target[index] += (source[index] - target[index]) * share
        }

        fun withAlpha(argb: Int, alpha: Float): Int =
            ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or (argb and 0x00FFFFFF)

        /** [argb] with its colour scaled towards black by [factor], keeping its alpha. */
        fun scaled(argb: Int, factor: Float): Int {
            val f = factor.coerceIn(0f, 1f)
            val r = ((argb shr 16 and 0xFF) * f).toInt()
            val g = ((argb shr 8 and 0xFF) * f).toInt()
            val b = ((argb and 0xFF) * f).toInt()
            return (argb and -0x1000000) or (r shl 16) or (g shl 8) or b
        }

        /** The colour [share] of the way from [from] to [to], channel by channel. */
        fun blend(from: Int, to: Int, share: Float): Int {
            if (share <= 0f) return from
            if (share >= 1f) return to
            val a = mixChannel(from ushr 24, to ushr 24, share)
            val r = mixChannel(from shr 16 and 0xFF, to shr 16 and 0xFF, share)
            val g = mixChannel(from shr 8 and 0xFF, to shr 8 and 0xFF, share)
            val b = mixChannel(from and 0xFF, to and 0xFF, share)
            return (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        private fun mixChannel(from: Int, to: Int, share: Float): Int = (from + (to - from) * share + 0.5f).toInt()
    }
}
