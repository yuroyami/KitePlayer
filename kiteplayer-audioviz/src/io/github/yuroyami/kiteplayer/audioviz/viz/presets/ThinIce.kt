package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Impulses
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Thin Ice: dark ice in raking light, with two fixed sources of rings whose crossings leave frost.
 *
 * Two silver pins sit in the ice, upper left and lower right. A low hit sends a ring out from
 * source A and a body hit one from source B, each a soft dark trough, a hairline and faint echoes
 * that lose their energy as they spread. Where a ring of A crosses a ring of B the crossing is the
 * brightest mark of the picture, and as it moves it leaves a fine trail of frost that fades over
 * two heard seconds. Rings of equal age cross on the milky fault that runs between the sources, and
 * the fault remembers those crossings for a few seconds. Rings of different ages cross off the
 * fault and leave fine forks.
 *
 * The bands at each hit shade its ring round its circle, and the live bands texture the standing
 * waves at the sources and the buried ice. The bass lights source A from below and the mids
 * source B, so a held sound brightens its source without any hit. The treble catches the frost and
 * the new contacts. A drop sends one reveal along the whole fault, which is then erased from both
 * ends toward the middle, a breakdown heals the fault, a morph turns the grazing light and a birth
 * reveals a buried branch where contacts built up. Nothing moves the view.
 */
internal class ThinIce : Layered(
    name = "Thin Ice",
    bucket = VizEnergy.Mid,
    kit = Kit(
        seed = SEED,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 170),
    ),
), HasArtistLook {

    override val artistLook: ArtistLook = IcePaint.LOOK

    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true

    override val mapping: VizMapping by mappingOf(
        // A low hit rings source A and a body hit source B, each ring as strong as its hit.
        VizDrive(VizDriver.LowHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(IceFronts.TAPER_TO)),
        VizDrive(VizDriver.BodyHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(IceFronts.TAPER_TO)),
        // The bands shade each ring and texture the standing waves and the buried ice; the treble catches the frost.
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        // The bass lights source A from below and the mids source B; the level is the light.
        VizDrive(VizDriver.Bass, VizProperty.Brightness, response = VizResponse.envelope(HELD_SECONDS)),
        VizDrive(VizDriver.Mid, VizProperty.Brightness, response = VizResponse.envelope(HELD_SECONDS)),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        // A drop reveals the fault and a breakdown heals it.
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.lifetime(IceSeam.REVEAL_END)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(HEAL_SECONDS)),
        silence = VizSilence.Still,
    )

    private val reachParam = VizParam("Reach", 0.6f, 1.3f, 1f)
    private val retentionParam = VizParam("Frost retention", 0.5f, 2f, 1f)
    private val depthParam = VizParam("Surface depth", 0f, 2f, 1f)
    override val params: List<VizParam> = listOf(reachParam, retentionParam, depthParam)

    internal val layout = IceLayout(SEED)
    internal val fronts = IceFronts()
    internal val seam = IceSeam(SEED)
    internal val contacts = IceContacts()
    private val ice = IceGround(SEED, seam)
    private val surface = IceSurface()
    private val paint = IcePaint()

    // What the music has set, eased.
    private var light = Float.NaN
    private var allowed = 1f
    private var bass = 0f
    private var mid = 0f
    private var treble = 0f
    private var bandsLevel = 0f
    private val sector = FloatArray(SECTORS)
    private val flash = FloatArray(IceFronts.SOURCES)
    private var heal = 0f
    private val wavePhase = FloatArray(IceFronts.SOURCES)
    private var lightTurn = LIGHT_TURN
    private var lightAim = LIGHT_TURN
    private var motion = 1f
    private val revealed = FloatArray(IceGround.EMBEDDED)
    private val revealAim = FloatArray(IceGround.EMBEDDED)

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    // Strokes, made again only when the view's size changes.
    private var strokeUnit = -1f
    private var rimStroke = Stroke(1f)
    private var haloStroke = Stroke(3f)
    private var troughStroke = Stroke(4f)
    private var waveStroke = Stroke(1f)

    override val forms: FormReadout get() = FormReadout(FORMS[form], evolution.morphs, evolution.births)

    /** 0 while the ice lies still, 1 while a drop's reveal runs along the fault, 2 while a breakdown heals it. */
    internal val form: Int get() = when {
        seam.revealAge >= 0f -> FAULT
        heal > 0.05f -> THAW
        else -> STILL
    }

    /** The grazing light's direction, in radians. For tests. */
    internal val lightDirection: Float get() = lightTurn

    /** How far branch [branch] has been revealed by births, 0 to 1. For tests. */
    internal fun revealedShare(branch: Int): Float = revealed[branch]

    /** Branches a birth has chosen so far. For tests. */
    internal val revealedBranches: Int get() = revealAim.count { it > 0f }

    /** Hits in the shared impulse list now. For tests. */
    internal val impulseCount: Int get() = kit.impulses.count

    /** A birth: the buried branch nearest where contacts built up shows itself. */
    internal fun birth() {
        val bin = seam.brightestBin().let { if (it >= 0) it else IceSeam.BINS / 2 }
        var best = -1
        for (branch in 0 until IceGround.EMBEDDED) {
            if (revealAim[branch] > 0f) continue
            if (best < 0 || kotlin.math.abs(ice.branchBin[branch] - bin) < kotlin.math.abs(ice.branchBin[best] - bin)) best = branch
        }
        if (best >= 0) revealAim[best] = 1f
    }

    /** A morph: the grazing light turns to another side. */
    internal fun morph() {
        lightAim += MORPH_TURN
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        motion = state.motionScale.coerceIn(0f, 1f)
        layout.update(kit.aspect, 1f)
        seam.slope = layout.faultSlope
        fronts.reach = reachParam.value
        contacts.lifetime = IceContacts.LIFETIME * retentionParam.value
        seam.retention = retentionParam.value

        // A seek, a new analysis or a jump back clears the past before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        val reset = frame.events?.reset == true
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped || reset) {
            clearPast()
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        fronts.advance(step)
        if (!reset) {
            // Reduced motion holds the hits back, as the gestures do for every drawing.
            val calm = 0.25f + 0.75f * motion
            IceFronts.forEachHit(frame) { source, hit, late, micros ->
                fronts.add(source, hit * calm, late, micros, frame.bands)
                flash[source] = max(flash[source], hit * calm)
                kit.impulses.add(
                    if (source == 0) Impulses.LOW else Impulses.BODY, hit * calm,
                    (layout.sourceX(source) / layout.width - 0.5f) * 2f * kit.aspect,
                    (layout.sourceY(source) / layout.height - 0.5f) * 2f, random.next(),
                )
            }
        }
        contacts.advance(fronts, step, if (layout.coincident) 0f else layout.length, seam)
        seam.advance(step)

        // One structure event a frame: a drop reveals the fault, a breakdown heals it.
        if (gestures.drop) seam.reveal()
        else if (gestures.breakdown) {
            seam.heal()
            heal = 1f
        }
        if (evolution.morph) morph()
        if (evolution.birth) birth()

        heal *= exp(-step / HEAL_TAU)
        wavePhase[0] = (wavePhase[0] + step * WAVE_SPEED * (WAVE_IDLE + f(bass, BASS_FULL))) % 1f
        wavePhase[1] = (wavePhase[1] + step * WAVE_SPEED * (WAVE_IDLE + f(mid, MID_FULL))) % 1f
        for (source in 0 until IceFronts.SOURCES) flash[source] *= exp(-step / FLASH_SECONDS)
        lightTurn += (lightAim - lightTurn) * ease(step, TURN_SECONDS)
        for (branch in revealed.indices) revealed[branch] += (revealAim[branch] - revealed[branch]) * ease(step, REVEAL_SECONDS)

        bass += (frame.bass - bass) * ease(step, HELD_SECONDS)
        mid += (frame.mid - mid) * ease(step, HELD_SECONDS)
        treble += (frame.treble - treble) * ease(step, TREBLE_SECONDS)
        val bands = frame.bands
        var sum = 0f
        for (band in bands) sum += band
        val mean = if (bands.isEmpty()) 0f else sum / bands.size
        bandsLevel += (mean - bandsLevel) * ease(step, HELD_SECONDS)
        for (k in 0 until SECTORS) {
            val level = if (bands.isEmpty()) 0f else bands[(k * bands.size / SECTORS).coerceAtMost(bands.size - 1)]
            sector[k] += (level - sector[k]) * ease(step, HELD_SECONDS)
        }

        // The light eases on the wall clock, so it settles in a pause and a silence alike.
        allowed = state.lightScale.coerceIn(0f, 1f)
        val wanted = lightFor(state.energy)
        light = if (light.isNaN()) wanted else light + (wanted - light) * ease(state.deltaSeconds, LIGHT_SECONDS)

        placeAnchors()
    }

    /** The brightest contact is the first anchor, or the middle of the fault when none is lit; then the two sources. */
    private fun placeAnchors() {
        var bestU = seam.uFrom(seam.offsetAt(0f), 0f)
        var bestV = seam.vFrom(seam.offsetAt(0f), 0f)
        var best = 0f
        for (tracker in 0 until IceContacts.TRACKERS) {
            if (!contacts.trackerLive[tracker] || contacts.headStrength[tracker] <= best) continue
            best = contacts.headStrength[tracker]
            bestU = contacts.lastU[tracker * 2]
            bestV = contacts.lastV[tracker * 2]
        }
        kit.place(0, layout.xOf(bestU, bestV) / layout.width, layout.yOf(bestU, bestV) / layout.height, parallax = 0f)
        for (source in 0 until IceFronts.SOURCES) {
            kit.place(1 + source, layout.sourceX(source) / layout.width, layout.sourceY(source) / layout.height, parallax = 0f)
        }
    }

    private fun clearPast() {
        fronts.clear()
        contacts.clear()
        seam.clear()
        flash.fill(0f)
        heal = 0f
        wavePhase.fill(0f)
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        if (size.width <= 0f || size.height <= 0f) return
        layout.update(size.width, size.height)
        seam.slope = layout.faultSlope
        paint.prepare(state.palette)
        val unit = min(size.width, size.height)
        prepareStrokes(unit)
        val low = state.poolShare < 1f
        val lit = (if (light.isNaN()) lightFor(state.energy) else light)
        val lift = lit * allowed
        val depth = depthParam.value
        val bright = allowed * (BRIGHT_FLOOR + (1f - BRIGHT_FLOOR) * lit)
        val trebleF = f(treble, TREBLE_FULL)

        with(surface) {
            drawSurface(
                layout, paint, lightTurn,
                ambient = AMBIENT * allowed, lift = lift,
                glowA = f(bass, BASS_FULL) + 0.5f * flash[0], glowB = f(mid, MID_FULL) + 0.5f * flash[1],
                halo = HALO * (1f - HEAL_DIM * heal),
            )
        }
        val revealGlobal = revealShare()
        val frostGain = lift * depth * (FROST * (0.6f + 0.8f * trebleF) * (1f - HEAL_DIM * heal) + REVEAL_FROST * revealGlobal)
        val buriedGain = lift * depth * BURIED * (0.75f + 0.5f * f(bandsLevel, BAND_FULL))
        with(ice) { drawPicture(layout, paint, frostGain, buriedGain, low) }
        drawSeam(unit, lift, bright, depth)
        for (branch in 0 until IceGround.EMBEDDED) {
            if (revealed[branch] > 0.004f) with(ice) { drawBranch(branch, layout, paint.frost, lift * BRANCH * revealed[branch]) }
        }
        drawSlivers(unit, lift * depth, trebleF)
        drawFronts(unit, lift, low)
        drawSources(unit, lift, bright)
        drawContacts(unit, bright)
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    private fun prepareStrokes(unit: Float) {
        if (unit == strokeUnit) return
        strokeUnit = unit
        rimStroke = Stroke(max(1f, unit * RIM_WIDTH))
        haloStroke = Stroke(max(2.5f, unit * RIM_WIDTH * 3.5f))
        troughStroke = Stroke(max(2f, unit * TROUGH_WIDTH))
        waveStroke = Stroke(max(1f, unit * RIM_WIDTH * 0.8f))
    }

    /** How much of the fault a drop's reveal lights now, 0 to 1, with a quick attack. */
    private fun revealShare(): Float {
        val t = seam.revealAge
        if (t < 0f) return 0f
        val attack = (t / 0.05f).coerceAtMost(1f)
        val erase = IceSeam.REVEAL_RUN + IceSeam.REVEAL_HOLD
        val left = if (t < erase) 1f else 1f - (t - erase) / IceSeam.REVEAL_ERASE
        return attack * left.coerceIn(0f, 1f) * (0.4f + 0.6f * motion)
    }

    /** The fault: its blue shadow, the exposure the contacts left and a drop's reveal. */
    private fun DrawScope.drawSeam(unit: Float, lift: Float, bright: Float, depth: Float) {
        val core = max(1f, unit * 0.0026f)
        val wide = max(3f, unit * 0.011f)
        val sx = -cos(lightTurn) * SHADOW_OFFSET * unit
        val sy = -sin(lightTurn) * SHADOW_OFFSET * unit
        val shadow = lift * SHADOW * depth
        val calm = motion < 0.5f
        val revealLight = bright * REVEAL * (0.4f + 0.6f * motion)
        var px = 0f
        var py = 0f
        for (point in 0 until IceSeam.POINTS) {
            val u = seam.uOf(point)
            val v = seam.vOf(point)
            val x = layout.xOf(u, v) * unit
            val y = layout.yOf(u, v) * unit
            if (point > 0) {
                val s = (point - 0.5f) / (IceSeam.POINTS - 1)
                if (shadow > 0.003f) {
                    drawLine(colour(paint.body, shadow), Offset(px + sx, py + sy), Offset(x + sx, y + sy), wide * 0.6f, blendMode = BlendMode.Plus)
                }
                val exposure = min(1f, seam.exposure[seam.binOf(seam.bOf(point))])
                val reveal = if (calm) seam.revealCalm() else seam.revealAt(s)
                val k = lift * EXPOSE * exposure + revealLight * reveal
                if (k > 0.003f) {
                    drawLine(colour(paint.frost, k * 0.3f), Offset(px, py), Offset(x, y), wide, blendMode = BlendMode.Plus)
                    drawLine(colour(paint.frost, k), Offset(px, py), Offset(x, y), core, blendMode = BlendMode.Plus)
                }
            }
            px = x
            py = y
        }
    }

    /** Thin specular slivers that face the grazing light, darker than the rings, glinting with the treble. */
    private fun DrawScope.drawSlivers(unit: Float, lift: Float, trebleF: Float) {
        val width = max(1f, unit * 0.0014f)
        for (sliver in 0 until IceGround.SLIVERS) {
            val turn = ice.sliverTurn[sliver]
            val facing = sin(turn - lightTurn).let { it * it }.pow(3)
            val k = lift * SLIVER * facing * (0.35f + 0.9f * trebleF)
            if (k < 0.003f) continue
            val x = ice.sliverX[sliver] * size.width
            val y = ice.sliverY[sliver] * size.height
            val half = ice.sliverLength[sliver] * unit * 0.5f
            val dx = cos(turn) * half
            val dy = sin(turn) * half
            drawLine(colour(paint.frost, k), Offset(x - dx, y - dy), Offset(x + dx, y + dy), width, blendMode = BlendMode.Plus)
        }
    }

    /** Every front: a soft dark trough ahead, a hairline shaded by its bands, a trailing echo and two dim inner echoes. */
    private fun DrawScope.drawFronts(unit: Float, lift: Float, low: Boolean) {
        val shades = if (low) IceFronts.SHADES / 2 else IceFronts.SHADES
        for (slot in 0 until IceFronts.SLOTS) {
            if (!fronts.alive[slot]) continue
            val amplitude = fronts.amplitude(slot)
            if (amplitude < 0.004f) continue
            val source = fronts.sourceOf(slot)
            val cx = layout.sourceX(source) * unit
            val cy = layout.sourceY(source) * unit
            val r = fronts.radius(slot) * layout.length * unit
            val level = amplitude * lift * RING
            val troughR = r + unit * TROUGH_AHEAD
            drawCircle(Color(0f, 0f, 0f, (TROUGH * amplitude).coerceIn(0f, 1f)), troughR, Offset(cx, cy), style = troughStroke)
            drawCircle(colour(paint.ring, level * HALO_RING), r, Offset(cx, cy), style = haloStroke, blendMode = BlendMode.Plus)
            // The rim, an arc for each share of its circle, lit by the bands it was born with.
            val sweep = 360f / shades
            val topLeft = Offset(cx - r, cy - r)
            val box = Size(2f * r, 2f * r)
            for (k in 0 until shades) {
                val shade = fronts.shade[slot * IceFronts.SHADES + k * IceFronts.SHADES / shades]
                drawArc(colour(paint.ring, level * shade), -90f + k * sweep, sweep, false, topLeft, box, style = rimStroke, blendMode = BlendMode.Plus)
            }
            echo(cx, cy, r - unit * ECHO_TRAIL, level * ECHO_TRAIL_LIGHT, rimStroke)
            // The inner echoes, evenly spaced behind the front; a tile keeps every other one.
            var share = ECHO_LIGHT
            for (k in 1..ECHOES) {
                if (!low || k % 2 == 1) echo(cx, cy, r - unit * ECHO_SPACING * k, level * share, waveStroke)
                share *= ECHO_FALL
            }
        }
    }

    private fun DrawScope.echo(cx: Float, cy: Float, r: Float, level: Float, stroke: Stroke) {
        if (r <= 1f || level < 0.003f) return
        drawCircle(colour(paint.ring, level), r, Offset(cx, cy), style = stroke, blendMode = BlendMode.Plus)
    }

    /** The sources: a standing wave lit by the sound held there and textured by the bands, a rim and a silver pin. */
    private fun DrawScope.drawSources(unit: Float, lift: Float, bright: Float) {
        for (source in 0 until IceFronts.SOURCES) {
            val cx = layout.sourceX(source) * unit
            val cy = layout.sourceY(source) * unit
            val held = if (source == 0) f(bass, BASS_FULL) else f(mid, MID_FULL)
            // The waves drift outward while sound is held there, and fade in and out at their ends.
            for (wave in 0 until WAVES) {
                val place = wave + wavePhase[source]
                val r = unit * WAVE_SPACING * (place + 0.5f)
                val level = lift * (WAVE_REST + WAVE_HELD * held) * sin(PI_F * place / WAVES)
                val sweep = 360f / SECTORS
                for (k in 0 until SECTORS) {
                    val band = sector[(k + source * SECTORS / 2) % SECTORS]
                    val k2 = level * (0.6f + 0.8f * f(band, BAND_FULL))
                    if (k2 < 0.003f) continue
                    drawArc(colour(paint.ring, k2), k * sweep, sweep, false, Offset(cx - r, cy - r), Size(2f * r, 2f * r),
                        style = waveStroke, blendMode = BlendMode.Plus)
                }
            }
            val pin = bright * (PIN + PIN_HELD * held + PIN_FLASH * flash[source])
            // A soft glow as stacked discs that fall off outward, never a ball.
            for (disc in 0 until GLOW_DISCS) {
                val r = unit * GLOW_RADIUS * (1f - disc / GLOW_DISCS.toFloat())
                drawCircle(colour(paint.ring, pin * GLOW), r, Offset(cx, cy), blendMode = BlendMode.Plus)
            }
            drawCircle(colour(paint.frost, pin), max(1.2f, unit * PIN_RADIUS), Offset(cx, cy), blendMode = BlendMode.Plus)
        }
    }

    /** The trails the contacts left, and a fine bright highlight on every contact that moves now. */
    private fun DrawScope.drawContacts(unit: Float, bright: Float) {
        val width = max(1f, unit * CONTACT_WIDTH)
        val glowWidth = max(2.5f, unit * CONTACT_WIDTH * 3.5f)
        val bridge = IceContacts.BRIDGE_D / layout.length.coerceAtLeast(1e-3f)
        val trebleLift = TREBLE_CONTACT * f(treble, TREBLE_FULL)
        for (index in 0 until contacts.filled) {
            val age = contacts.markAge[index]
            if (age >= contacts.lifetime || !contacts.joined(index)) continue
            val prev = contacts.markPrev[index]
            val u0 = contacts.markU[prev]
            val v0 = contacts.markV[prev]
            val u1 = contacts.markU[index]
            val v1 = contacts.markV[index]
            if ((u1 - u0) * (u1 - u0) + (v1 - v0) * (v1 - v0) > bridge * bridge) continue
            val fresh = (1f - age / IceContacts.TREBLE_SECONDS).coerceIn(0f, 1f)
            val k = bright * CONTACT * contacts.fadeAt(age) * contacts.markStrength[index] * (1f + trebleLift * fresh)
            if (k < 0.003f) continue
            val a = Offset(layout.xOf(u0, v0) * unit, layout.yOf(u0, v0) * unit)
            val b = Offset(layout.xOf(u1, v1) * unit, layout.yOf(u1, v1) * unit)
            drawLine(colour(paint.contact, k * 0.22f), a, b, glowWidth, blendMode = BlendMode.Plus)
            drawLine(colour(paint.contact, k), a, b, width, blendMode = BlendMode.Plus)
        }
        for (tracker in 0 until IceContacts.TRACKERS) {
            if (!contacts.trackerLive[tracker]) continue
            val k = bright * HEAD * min(1f, contacts.headStrength[tracker] * 1.6f) * (1f + trebleLift)
            if (k < 0.003f) continue
            for (side in 0 until 2) {
                val u = contacts.lastU[tracker * 2 + side]
                val v = contacts.lastV[tracker * 2 + side]
                val at = Offset(layout.xOf(u, v) * unit, layout.yOf(u, v) * unit)
                drawCircle(colour(paint.contact, k * 0.18f), unit * HEAD_GLOW, at, blendMode = BlendMode.Plus)
                drawCircle(colour(paint.contact, k), max(1f, unit * HEAD_RADIUS), at, blendMode = BlendMode.Plus)
            }
        }
    }

    private fun colour(rgb: FloatArray, k: Float): Color =
        Color((rgb[0] * k).coerceIn(0f, 1f), (rgb[1] * k).coerceIn(0f, 1f), (rgb[2] * k).coerceIn(0f, 1f))

    override fun onReset() {
        clearPast()
        light = Float.NaN
        allowed = 1f
        bass = 0f
        mid = 0f
        treble = 0f
        bandsLevel = 0f
        sector.fill(0f)
        lightTurn = LIGHT_TURN
        lightAim = LIGHT_TURN
        motion = 1f
        revealed.fill(0f)
        revealAim.fill(0f)
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
        paint.reset()
        ice.forget()
    }

    internal companion object {
        const val SEED = 170L
        val FORMS = listOf("Still", "Fault", "Thaw")
        const val STILL = 0
        const val FAULT = 1
        const val THAW = 2

        /** The grazing light starts from the upper left, and each morph turns it on by this much. */
        const val LIGHT_TURN = -2.4f
        const val MORPH_TURN = 2.1f
        const val TURN_SECONDS = 1.2f
        const val REVEAL_SECONDS = 0.4f

        const val LIGHT_SECONDS = 0.3f
        const val HELD_SECONDS = 0.25f
        const val TREBLE_SECONDS = 0.12f
        const val FLASH_SECONDS = 0.15f
        /** A breakdown's healing settles in about 4 s. */
        const val HEAL_TAU = 1.3f
        const val HEAL_SECONDS = 4f
        const val HEAL_DIM = 0.6f
        const val SEEK_MICROS = 250_000L

        // Full scales for F(x, k) = sat(x / k)^0.8.
        const val BASS_FULL = 1.0f
        const val MID_FULL = 0.5f
        const val TREBLE_FULL = 0.45f
        const val BAND_FULL = 0.45f

        /** The light of the dark ice without music, and the floor of the pins and contacts. */
        const val AMBIENT = 0.12f
        const val BRIGHT_FLOOR = 0.45f

        // The ground's layers, as shares of their colours at full light. Tuned against the target still.
        const val HALO = 0.35f
        const val FROST = 0.6f
        const val REVEAL_FROST = 0.5f
        const val BURIED = 0.5f
        const val SHADOW = 0.22f
        const val SHADOW_OFFSET = 0.007f
        const val EXPOSE = 0.75f
        const val REVEAL = 0.9f
        const val BRANCH = 0.7f
        const val SLIVER = 0.32f

        // The fronts, in D units and shares of the ring colour.
        const val RIM_WIDTH = 0.003f
        const val RING = 1.25f
        const val HALO_RING = 0.16f
        const val TROUGH = 0.32f
        const val TROUGH_AHEAD = 0.011f
        const val TROUGH_WIDTH = 0.018f
        const val ECHO_TRAIL = 0.016f
        const val ECHO_TRAIL_LIGHT = 0.36f
        const val ECHOES = 5
        const val ECHO_SPACING = 0.042f
        const val ECHO_LIGHT = 0.6f
        const val ECHO_FALL = 0.72f

        // The sources.
        const val WAVES = 3
        /** Waves a heard second that leave a source, at rest and with its sound held. */
        const val WAVE_SPEED = 0.9f
        const val WAVE_IDLE = 0.15f
        const val PI_F = 3.1415927f
        const val WAVE_SPACING = 0.04f
        const val WAVE_REST = 0.04f
        const val WAVE_HELD = 0.3f
        const val SECTORS = 8
        const val PIN = 0.6f
        const val PIN_HELD = 0.25f
        const val PIN_FLASH = 0.3f
        const val PIN_RADIUS = 0.0055f
        const val GLOW_DISCS = 10
        const val GLOW = 0.035f
        const val GLOW_RADIUS = 0.085f

        // The contacts.
        const val CONTACT = 1.15f
        const val CONTACT_WIDTH = 0.0022f
        const val HEAD = 1f
        const val HEAD_RADIUS = 0.0035f
        const val HEAD_GLOW = 0.009f
        const val TREBLE_CONTACT = 0.8f

        /** F(x, k) = sat(x / k)^0.8, a fixed full scale and never the song's own. */
        fun f(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)
    }
}
