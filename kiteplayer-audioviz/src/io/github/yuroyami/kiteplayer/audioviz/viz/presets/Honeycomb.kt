package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.WebAudioAnalyser
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Honeycomb: a close view of a machined graphite hive, where a channel of glass cells rises and
 * glows with the music.
 *
 * Credits. Honeycomb began as a port of "Soundcloud Visualizer" by Michael Bromley.
 *
 * - Title: Soundcloud Visualizer
 * - Author: Michael Bromley
 * - URL: https://www.michaelbromley.co.uk/experiments/soundcloud-vis/
 * - Repository: https://github.com/michaelbromley/soundcloud-visualizer
 * - Licence as found: MIT, `LICENSE.txt`: "Copyright (c) 2013 Michael Bromley"
 * - Year: 2013
 * - The README names the artwork of Muse's album "The Resistance" as its inspiration.
 *
 * Kept from the port: the hexagon tiles, the page's analyser (FFT 256, smoothing 0.8, -100 to
 * -30 dB) rebuilt by [WebAudioAnalyser] and read every 20 ms of heard time, and its `volume`, the
 * sum of the lowest 80 bins, which now sets how much light the glass lets through. The page's
 * polar rings, its tangent push, its stars, its background and its turn are gone (#1056).
 *
 * The picture. [HiveLayout] lays a turned lattice of large pointy-top cells, about 4.4 across a
 * wide view, under a fixed steep oblique view, cropped through cells on every side. Each cell is a
 * graphite prism of its own idle height. [HiveField] runs a channel from the lower left, through
 * the middle, to the upper right, and each cell reads the band zone at its place along the
 * channel, over 12 zones. The level adds a faint pilot light to the whole channel, and a slow
 * swell of light drifts up the channel between hits. A lit cell rises up to 0.7 of a radius. Its
 * walls and the joint around its cap turn to glass, amber at the foot and gold at the top, warmer
 * toward the channel's high end. Dark walls catch the light of a lit cell in front. Every cap stays
 * dark brushed graphite. A low hit sends a wave along the cells from the channel's low end, one
 * hop every 70 ms. Treble puts a pale glint on the bevels of lifted cells. Reduced motion keeps a
 * fifth of the lift and moves the rest into the glass. A rim colour that would be saturated red
 * leans toward the palette's cap. [HiveMesh] draws it all as batches of triangles.
 *
 * The forms are Vein (the whole channel), Branches (the channel with a branch and the offshoots of
 * births) and Links (short pieces of the channel). A drop goes to Branches, a breakdown to Links,
 * and any other section or morph to the next form, easing over 1.4 s from the weights on screen.
 * A birth grows an offshoot. The camera never moves.
 */
internal class Honeycomb : Layered(
    name = "Honeycomb",
    bucket = VizEnergy.High,
    kit = Kit(seed = SEED, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = SEED.toInt())),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        // Each cell reads the band zone at its place: how far it rises and how its glass lights.
        VizDrive(VizDriver.Bands, VizProperty.Shape, response = VizResponse.envelope(RECOVERY)),
        VizDrive(VizDriver.Bands, VizProperty.Brightness, response = VizResponse.envelope(RECOVERY)),
        // A low hit sends a wave of lifted cells out from the channel's low end.
        VizDrive(VizDriver.LowHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(WAVE_SECONDS * 3f)),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.lifetime(WAVE_SECONDS * 3f)),
        // Treble catches on the bevels of lifted cells.
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        // The measured level lights the metal.
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        // A section, a drop or a breakdown moves the lit cells to another form.
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(FORM_SECONDS)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(FORM_SECONDS)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(FORM_SECONDS)),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.SpectrumBins),
    )
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true

    // The view is fixed: the kit's camera stays still and the front is not moved.
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f

    private val bevel = VizParam("Bevel", 0.86f, 0.94f, 0.91f)
    private val depth = VizParam("Depth", 0.5f, 1.5f, 1f)
    private val speed = VizParam("Wave speed (hops/s)", 8f, 20f, 1f / HOP_SECONDS)
    override val params: List<VizParam> = listOf(bevel, depth, speed)

    /** The page's analyser: `fftSize = 256`, and the Web Audio defaults for the rest. */
    internal val analyser = WebAudioAnalyser(fftSize = 256, smoothing = 0.8f, minDecibels = -100f, maxDecibels = -30f)

    /** `volume`: the sum of bins 0 to 79, taken at each 20 ms read. */
    internal var volume: Int = 0
        private set

    /** How many 20 ms reads have run since the last reset. */
    internal var ticks: Long = 0L
        private set
    private var owed = 0.0

    private val projector = BandProjector()
    private val zones = FloatArray(ZONES)

    /** The geometry and the channel of the size last drawn, or null before the first frame. */
    internal var layout: HiveLayout? = null
        private set
    internal var field: HiveField? = null
        private set
    private val mesh = HiveMesh()
    private val paint = HivePaint()
    private var offshoots = 0
    private var grown = 0

    // Per cell: the envelope, the shown rise and glow, the recent lift, the fixed relief and roughness.
    private var open = FloatArray(0)
    private var raise = FloatArray(0)
    private var glow = FloatArray(0)
    private var recent = FloatArray(0)
    private var relief = FloatArray(0)
    private var roughness = FloatArray(0)
    private var heightPx = FloatArray(0)
    private var sparkle = FloatArray(0)
    private var register = FloatArray(0)

    // Up to four waves, each with its age in seconds and its strength.
    private val waveAge = FloatArray(WAVES)
    private val waveStrength = FloatArray(WAVES)
    private var waveCount = 0

    // The form weights: where the last change started, the form it goes to and how far it has come.
    private val weightFrom = FloatArray(HiveField.FORM_COUNT).also { it[HiveField.VEIN] = 1f }
    private val weight = FloatArray(HiveField.FORM_COUNT).also { it[HiveField.VEIN] = 1f }
    private var formTo = HiveField.VEIN
    private var formSeconds = FORM_SECONDS

    private var motion = 1f
    private var light = Float.NaN
    private var volumeShare = 0f

    override val forms: FormReadout
        get() = FormReadout(FORMS[formTo], evolution.morphs, evolution.births)

    /** The weight of [form] on screen, 0 to 1. */
    internal fun weightOf(form: Int): Float = weight[form]

    /** How many cells the view holds. */
    internal val cellCount: Int get() = layout?.count ?: 0

    /** Cell [cell]'s rise after the last step, 0 to 1 of the relief. */
    internal fun raiseOf(cell: Int): Float = raise[cell]

    /** Cell [cell]'s glass light after the last step, 0 to 1. */
    internal fun glowOf(cell: Int): Float = glow[cell]

    /** Cell [cell]'s height above the plate in pixels, as last drawn. */
    internal fun heightOf(cell: Int): Float = heightPx[cell]

    /** The walls the last frame showed, and how many of them were lit glass. */
    internal val wallsShown: Int get() = mesh.walls
    internal val litWallsShown: Int get() = mesh.litWalls

    /** Starts a change to [form], as a section does. */
    internal fun changeTo(form: Int) {
        weight.copyInto(weightFrom)
        formTo = form
        formSeconds = 0f
        flare = 1f
    }

    // A change of form lights the new form's cells at once, then settles into the eased weights.
    private var flare = 0f

    // The phase of the light's drift along the channel, in cycles.
    private var drift = 0f

    /** Sends a low hit's wave of strength [k], as a kick does. */
    internal fun launch(k: Float) {
        var slot = waveCount
        if (waveCount < WAVES) {
            waveCount++
        } else {
            slot = 0
            for (i in 1 until WAVES) if (waveAge[i] > waveAge[slot]) slot = i
        }
        waveAge[slot] = 0f
        waveStrength[slot] = WAVE_GAIN * k.coerceIn(0f, 1f)
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        // A pause holds every cell and wave. A silence lets them settle.
        val dt = if (frame.held) 0f else state.deltaSeconds
        val heard = state.stepSeconds

        // The page's 20 ms reads, on heard time only.
        owed += heard
        var steps = 0
        while (owed >= TICK_SECONDS - 1e-9 && steps < MAX_TICKS) {
            owed -= TICK_SECONDS
            steps++
            ticks++
            analyser.read(frame)
            var total = 0
            for (bin in 0 until VOLUME_BINS) total += analyser.frequencyBytes[bin]
            volume = total
        }
        if (steps == MAX_TICKS) owed = min(owed, TICK_SECONDS)
        volumeShare = (volume / VOLUME_FULL).coerceIn(0f, 1f)

        // Structure first: a drop, a breakdown, then any other section or morph.
        when {
            evolution.bloom -> changeTo(HiveField.BRANCHES)
            evolution.collapse -> changeTo(HiveField.LINKS)
            evolution.morph -> changeTo((formTo + 1) % HiveField.FORM_COUNT)
        }
        if (evolution.birth) offshoots++
        formSeconds = min(FORM_SECONDS, formSeconds + dt)
        flare *= exp(-dt / FLARE_SECONDS)
        val eased = 1f - (1f - formSeconds / FORM_SECONDS).let { it * it }
        for (f in weight.indices) {
            val target = if (f == formTo) 1f else 0f
            weight[f] = weightFrom[f] + (target - weightFrom[f]) * eased
        }

        for (i in 0 until waveCount) waveAge[i] += dt
        if (gestures.kick > 0f) launch(gestures.kick)
        // Waves that have faded leave the list.
        var kept = 0
        for (i in 0 until waveCount) {
            if (waveAge[i] < WAVE_LIFE) {
                waveAge[kept] = waveAge[i]
                waveStrength[kept] = waveStrength[i]
                kept++
            }
        }
        waveCount = kept

        motion = state.motionScale.coerceIn(0f, 1f)
        val allowed = state.lightScale.coerceIn(0f, 1f)
        val wanted = lightFor(frame.energy) * allowed
        lastAllowance = allowed
        light = if (light.isNaN()) wanted else light + (wanted - light) * (1f - exp(-dt / LIGHT_SECONDS))
        // The flash guard's cut is never eased: it lands at once.
        light = min(light, allowed)

        projector.project(frame.bandsRel, zones)
        val field = field ?: return
        val layout = layout ?: return
        syncOffshoots(field)
        val attack = 1f - exp(-dt / ATTACK)
        val recover = 1f - exp(-dt / RECOVERY)
        val fade = exp(-dt / RECENT_SECONDS)
        val hop = 1f / speed.value
        val width = WAVE_WIDTH * (1f + 1.5f * (1f - motion))
        val treble = frame.trebleRel
        // The level keeps a faint pilot light in the channel, so its form shows in any music.
        val pilot = PILOT * frame.energy.coerceIn(0f, 1f)
        // Between hits a slow swell of light drifts up the channel, slower under reduced motion.
        drift = (drift + dt * DRIFT_RATE * (CALM_DRIFT + (1f - CALM_DRIFT) * motion)) % 1f
        for (cell in 0 until layout.count) {
            var target = 0f
            var channel = 0f
            var along = 0f
            for (f in 0 until HiveField.FORM_COUNT) {
                val w = weight[f]
                if (w <= 0f) continue
                val near = HiveField.falloff(field.distance[cell * HiveField.FORM_COUNT + f])
                if (near < 1e-3f) continue
                channel += w * near
                along += w * field.progress[cell * HiveField.FORM_COUNT + f]
                val zone = smooth(ZONE_LOW, ZONE_HIGH, zoneAt(field.progress[cell * HiveField.FORM_COUNT + f]))
                target += w * near * (pilot + (1f - pilot) * zone)
            }
            val swell = 0.5f - 0.5f * cos(TWO_PI * (field.fromOrigin[cell] / DRIFT_CELLS - drift))
            target *= 1f - DRIFT_DEPTH * swell
            val fresh = HiveField.falloff(field.distance[cell * HiveField.FORM_COUNT + formTo])
            target = max(target, FLARE * flare * fresh)
            val was = open[cell]
            open[cell] = was + (target - was) * if (target > was) attack else recover
            var wave = 0f
            for (i in 0 until waveCount) {
                val reach = waveAge[i] / hop
                val off = (field.fromOrigin[cell] - reach) / width
                wave += waveStrength[i] * exp(-waveAge[i] / WAVE_SECONDS) * exp(-0.5f * off * off)
            }
            wave *= WAVE_FLOOR + (1f - WAVE_FLOOR) * channel.coerceIn(0f, 1f)
            val full = (open[cell] + wave).coerceIn(0f, 1f)
            // Reduced motion keeps a fifth of the lift and moves the rest into the glass.
            val shown = full * (CALM_LIFT + (1f - CALM_LIFT) * motion)
            val before = raise[cell]
            raise[cell] = shown
            glow[cell] = (full + (full - shown) * CALM_GLASS).coerceIn(0f, 1f)
            recent[cell] = max(recent[cell] * fade, ((shown - before) * RECENT_GAIN).coerceIn(0f, 1f))
            register[cell] = along
            sparkle[cell] = max(recent[cell], STEADY_SPARKLE * shown)
            heightPx[cell] = layout.radius * (IDLE * relief[cell] + HiveMesh.RELIEF * depth.value * raise[cell])
        }
        paint.treble = treble
    }

    /** Grows the offshoots the births asked for since the last step. */
    private fun syncOffshoots(field: HiveField) {
        while (grown < offshoots) {
            field.addOffshoot()
            grown++
        }
    }

    /** The band zone at [progress] along the channel, between the 12 zones. */
    private fun zoneAt(progress: Float): Float {
        val at = progress.coerceIn(0f, 1f) * (ZONES - 1)
        val low = floor(at).toInt().coerceIn(0, ZONES - 1)
        val high = min(ZONES - 1, low + 1)
        val t = at - low
        return zones[low] + (zones[high] - zones[low]) * t
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        val wide = size.width
        val tall = size.height
        if (wide <= 0f || tall <= 0f) return
        val current = layout
        if (current == null || current.width != wide || current.height != tall) resize(wide, tall)
        val layout = checkNotNull(layout)
        prepare(state.palette)
        val m = paint.metal
        drawRect(Color(HiveMesh.PLATE * m * HiveMesh.GRAPHITE_R, HiveMesh.PLATE * m * HiveMesh.GRAPHITE_G, HiveMesh.PLATE * m * HiveMesh.GRAPHITE_B))
        // Heights follow the size drawn, so a rotation keeps every cell's rise.
        for (cell in 0 until layout.count) {
            heightPx[cell] = layout.radius * (IDLE * relief[cell] + HiveMesh.RELIEF * depth.value * raise[cell])
        }
        with(mesh) {
            draw(layout, heightPx, glow, sparkle, roughness, paint, bevel.value, detailed = state.poolShare >= 1f, register = register)
        }
    }

    private fun prepare(palette: VizPalette) {
        val bright = if (light.isNaN()) 0f else light
        // Metal reads the level; the glass reads the page's volume, under the guard's allowance.
        paint.metal = AMBIENT + (1f - AMBIENT) * bright
        paint.glass = (if (light.isNaN()) 0f else 1f) * lastAllowance * (GLASS_FLOOR + (1f - GLASS_FLOOR) * volumeShare)
        val foot = palette.mid
        val rim = palette.high
        // The foot leans a little to the rim, so the darkest glass is amber rather than a deep red.
        paint.footR = (foot.red + (rim.red - foot.red) * FOOT_LEAN) * FOOT_SHARE
        paint.footG = (foot.green + (rim.green - foot.green) * FOOT_LEAN) * FOOT_SHARE
        paint.footB = (foot.blue + (rim.blue - foot.blue) * FOOT_LEAN) * FOOT_SHARE
        // A saturated red rim would pulse as a red flash, so it leans toward the palette's cap until it is not.
        val cap = palette.cap
        var lean = 0f
        while (lean < 1f && redShare(
                rim.red + (cap.red - rim.red) * lean,
                rim.green + (cap.green - rim.green) * lean,
                rim.blue + (cap.blue - rim.blue) * lean,
            ) > RED_SAFE
        ) lean += 0.1f
        lean = min(lean, 1f)
        paint.rimR = rim.red + (cap.red - rim.red) * lean
        paint.rimG = rim.green + (cap.green - rim.green) * lean
        paint.rimB = rim.blue + (cap.blue - rim.blue) * lean
        val footLean = if (redShare(paint.footR, paint.footG, paint.footB) > RED_SAFE) lean else 0f
        paint.footR += (cap.red * FOOT_SHARE - paint.footR) * footLean
        paint.footG += (cap.green * FOOT_SHARE - paint.footG) * footLean
        paint.footB += (cap.blue * FOOT_SHARE - paint.footB) * footLean
        mesh.rim(paint)
    }

    private var lastAllowance = 1f

    /** Red's share of R + G + B in linear light, the measure of the red flash rule. */
    private fun redShare(r: Float, g: Float, b: Float): Float {
        val lr = r.coerceAtLeast(0f).pow(GAMMA)
        val sum = lr + g.coerceAtLeast(0f).pow(GAMMA) + b.coerceAtLeast(0f).pow(GAMMA)
        return if (sum > 0f) lr / sum else 0f
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    /** Builds the layout and the channel for a new size, keeping each cell's state by its id. */
    private fun resize(wide: Float, tall: Float) {
        val old = layout
        val next = HiveLayout(wide, tall)
        val nextField = HiveField(next, SEED)
        repeat(offshoots) { nextField.addOffshoot() }
        grown = offshoots
        val n = next.count
        val nextOpen = FloatArray(n)
        val nextRaise = FloatArray(n)
        val nextGlow = FloatArray(n)
        val nextRecent = FloatArray(n)
        if (old != null) {
            for (cell in 0 until n) {
                val was = old.find(next.q[cell], next.s[cell])
                if (was < 0) continue
                nextOpen[cell] = open[was]
                nextRaise[cell] = raise[was]
                nextGlow[cell] = glow[was]
                nextRecent[cell] = recent[was]
            }
        }
        open = nextOpen
        raise = nextRaise
        glow = nextGlow
        recent = nextRecent
        relief = FloatArray(n) { hash(next.q[it], next.s[it], 1) }
        roughness = FloatArray(n) { hash(next.q[it], next.s[it], 2) }
        heightPx = FloatArray(n)
        sparkle = FloatArray(n)
        register = FloatArray(n)
        layout = next
        field = nextField
    }

    override fun onReset() {
        analyser.reset()
        volume = 0
        ticks = 0L
        owed = 0.0
        zones.fill(0f)
        layout = null
        field = null
        offshoots = 0
        grown = 0
        open = FloatArray(0)
        raise = FloatArray(0)
        glow = FloatArray(0)
        recent = FloatArray(0)
        relief = FloatArray(0)
        roughness = FloatArray(0)
        heightPx = FloatArray(0)
        sparkle = FloatArray(0)
        register = FloatArray(0)
        waveCount = 0
        flare = 0f
        drift = 0f
        weightFrom.fill(0f)
        weightFrom[HiveField.VEIN] = 1f
        weight.fill(0f)
        weight[HiveField.VEIN] = 1f
        formTo = HiveField.VEIN
        formSeconds = FORM_SECONDS
        motion = 1f
        light = Float.NaN
        volumeShare = 0f
    }

    internal companion object {
        const val SEED = 20_131_231L

        /** The forms by name, in the order a plain section walks them. */
        val FORMS = listOf("Vein", "Branches", "Links")

        /** The hive's own colours: graphite, burnt amber and gold. */
        val GRAPHITE_DARK = Color(0xFF101114)
        val GRAPHITE = Color(0xFF353638)
        val AMBER = Color(0xFFBD621A)
        val GOLD = Color(0xFFFFC45E)
        private val LOOK = ArtistLook(background = GRAPHITE_DARK, low = GRAPHITE, mid = AMBER, high = GOLD, cap = GOLD,
            materials = mapOf("plate" to GRAPHITE_DARK, "metal" to GRAPHITE, "glass foot" to AMBER, "glass rim" to GOLD))

        /** Band zones along the channel. */
        const val ZONES = 12

        /** A zone opens its cells from this level and fully at the next. */
        const val ZONE_LOW = 0.07f
        const val ZONE_HIGH = 0.32f

        /** The channel's pilot light at full level, under the zones. */
        const val PILOT = 0.55f

        /** The envelope of a cell: a quick rise and a slower recovery, in seconds. */
        const val ATTACK = 0.045f
        const val RECOVERY = 0.34f

        /** A wave moves one hop in this many seconds, fades with this time constant and lives this long. */
        const val HOP_SECONDS = 0.070f
        const val WAVE_SECONDS = 0.36f
        const val WAVE_LIFE = 1.6f
        const val WAVE_GAIN = 0.35f
        const val WAVE_WIDTH = 0.8f
        const val WAVES = 4

        /** Away from the channel a wave keeps this share. */
        const val WAVE_FLOOR = 0.35f

        /** A section's change of form takes this long. */
        const val FORM_SECONDS = 1.4f

        /** A change of form lights the new form's cells to this, fading with this time constant. */
        const val FLARE = 0.75f
        const val FLARE_SECONDS = 0.5f

        /** A lifted cell keeps this share of its rise as a treble glint after the rise is over. */
        const val STEADY_SPARKLE = 0.7f

        /** The idle relief of a quiet cell, as a share of the radius. */
        const val IDLE = 0.5f

        /** Reduced motion keeps this share of the lift, and moves this share of the rest into the glass. */
        const val CALM_LIFT = 0.2f
        const val CALM_GLASS = 1f

        /** The slow drift of light along the channel: its depth, its wavelength in cells and its rate in cycles a second. */
        const val DRIFT_DEPTH = 0.4f
        const val DRIFT_CELLS = 4f
        const val DRIFT_RATE = 0.22f
        const val CALM_DRIFT = 0.4f
        const val TWO_PI = 6.2831855f

        /** How long the treble's catch on a lifted bevel lasts, and how fast a rise sets it. */
        const val RECENT_SECONDS = 0.3f
        const val RECENT_GAIN = 12f

        /** How fast the metal's light follows the level. */
        const val LIGHT_SECONDS = 0.15f

        /** The metal's light with no level at all, as a share. */
        const val AMBIENT = 0.04f

        /** The glass's light at no volume, as a share. */
        const val GLASS_FLOOR = 0.6f

        /** The glass foot's share of the palette's middle colour. */
        const val FOOT_SHARE = 0.6f
        const val FOOT_LEAN = 0.3f

        /** The highest red share a glass colour keeps, under the red rule's 0.8. */
        const val RED_SAFE = 0.72f
        const val GAMMA = 2.2f

        /** The page's two fast timers, `setInterval(..., 20)`. */
        const val TICK_SECONDS = 0.02
        const val MAX_TICKS = 10

        /** The bins `volume` adds up: 0 to 79 of 128. */
        const val VOLUME_BINS = 80

        /** A volume that lets all the glass's light through. *Judgement.* */
        const val VOLUME_FULL = 12_000f

        /** The cubic smoothstep from [a] to [b]. */
        fun smooth(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** A stable value from 0 to 1 for a cell, the same at every size. */
        fun hash(q: Int, s: Int, salt: Int): Float {
            var h = q * 374_761_393 + s * 668_265_263 + salt * 2_147_483_647
            h = (h xor (h ushr 13)) * 1_274_126_177
            h = h xor (h ushr 16)
            return (h and 0xFFFF) / 65_535f
        }
    }
}
