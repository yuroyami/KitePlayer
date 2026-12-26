package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.WebAudioAnalyser
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderProgram
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Honeycomb: a hive of 127 glass tiles that lights up like a meter, over a deep wine ground where
 * star streaks rush outward.
 *
 * Credits. Honeycomb is a port of "Soundcloud Visualizer" by Michael Bromley.
 *
 * - Title: Soundcloud Visualizer
 * - Author: Michael Bromley
 * - URL: https://www.michaelbromley.co.uk/experiments/soundcloud-vis/
 * - Repository: https://github.com/michaelbromley/soundcloud-visualizer
 * - Licence as found: MIT, `LICENSE.txt`: "Copyright (c) 2013 Michael Bromley"
 * - Year: 2013
 * - The README names the artwork of Muse's album "The Resistance" as its inspiration.
 *
 * Kept from the page: the 127 tiles in six rings, its analyser (FFT 256, smoothing 0.8, -100 to
 * -30 dB) rebuilt by [WebAudioAnalyser] and read every 20 ms of heard time, its `volume` (the sum of
 * the lowest 80 bins), the slow fall of a tile from its peak, the white edge of a loud tile, the
 * order of its colours and its star streaks.
 *
 * The picture. The lowest frequency sits in the middle and the rings climb the spectrum. A tile takes
 * its colour from its level, from magenta through violet, blue, teal, green and mint to pale blue and
 * pink. [HoneycombShader] draws each tile as a glass plate whose light fills the joint round it.
 *
 * The shapes. The hive turns a notch on each beat. A morph bends it into another of its [FORMS]: the
 * flat Disc, the Dome that swells toward the viewer, the Tunnel that sinks away in the middle and the
 * Spiral. The shares of the forms ease, so a change never jumps. A low hit sends a wave outward that
 * pushes the tiles as it passes. A drop throws the tiles apart, and they come back within a cycle.
 *
 * Flash safety. The page jumps its corners from one side of the screen to the other when the music is
 * loud, which flashed six times a second. That push is gone. The tiles fall slowly, the ground keeps
 * one brightness, and a wave moves tiles and does not light them.
 *
 * A device with no runtime shaders draws the flat hive with paths ([drawFallback]).
 */
internal class Honeycomb : ShaderPreset(
    source = HoneycombShader.SOURCE,
    name = "Honeycomb",
    bucket = VizEnergy.High,
    seed = 2.013f,
    // The hive moves itself, so the camera holds still.
    kit = Kit(20_131_231L, detailKind = null,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 2_013)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val post: PostSpec get() = PostSpec.Off
    override val frontParallax: Float get() = 0f
    override val hasFallback: Boolean get() = true

    override val mapping: VizMapping by mappingOf(
        // Each tile reads one bin of the page's analyser.
        VizDrive(VizDriver.Bands, VizProperty.Colour, response = VizResponse.envelope(ANALYSER_SECONDS)),
        VizDrive(VizDriver.Bands, VizProperty.Brightness, response = VizResponse.envelope(ANALYSER_SECONDS)),
        // The page's volume sets the length and the flight of the stars.
        VizDrive(VizDriver.Level, VizProperty.Size, response = VizResponse.envelope(ANALYSER_SECONDS)),
        VizDrive(VizDriver.Level, VizProperty.Speed, response = VizResponse.Rate),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(WAVE_LIFE)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(3f)),
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(MORPH_SECONDS * 2f)),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.SpectrumBins),
    )

    /** The page's analyser: `fftSize = 256`, and the Web Audio defaults for the rest. */
    internal val analyser = WebAudioAnalyser(fftSize = 256, smoothing = 0.8f, minDecibels = -100f, maxDecibels = -30f)

    /** `audioSource.volume`: the sum of bins 0 to 79, taken at each read. */
    internal var volume: Int = 0
        private set

    /** How many 20 ms steps have run since the last reset. */
    internal var ticks: Long = 0L
        private set

    /** Heard seconds not yet spent on 20 ms steps. */
    private var owed = 0.0

    /** The level of each tile on the page's scale, 0 to 255, falling slowly from its peak. */
    internal val level = FloatArray(TILES)

    /** The white edge of each tile, 1 when it was just loud. */
    internal val edge = FloatArray(TILES)

    private val tiles = PixelImage(GRID, GRID)
    private val ramp = PixelImage(RAMP, 1)
    private var rampFor: VizPalette? = null
    private var floorInk = Color.Black

    private var formTo = DISC
    private val share = FloatArray(FORMS.size).also { it[DISC] = 1f }

    /** The eased shares of the forms. They add up to 1. */
    internal val form = FloatArray(FORMS.size).also { it[DISC] = 1f }

    private var turnTarget = 0f
    private var turnSign = 1f
    private var lastQuarter = -1
    internal var turn: Float = 0f
        private set

    /** How far a drop has thrown the tiles apart, 0 to 1. */
    internal var burst: Float = 0f
        private set
    private var burstAge = BURST_OVER

    private var waveAge = WAVE_LIFE
    private var wavePush = 0f

    private var flown = 0f
    private var streak = 0f
    private var sheen = 0f
    private var swayPhase = 0f
    private var motion = 1f

    private val fallbackPath = Path()

    override val forms: FormReadout
        get() = FormReadout(if (burst > 0.5f) "Burst" else FORMS[formTo], evolution.morphs, evolution.births)

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val heard = state.stepSeconds
        motion = state.motionScale.coerceIn(0f, 1f)
        if (evolution.morph) {
            formTo = (formTo + 1 + (random.next() * (FORMS.size - 1)).toInt().coerceAtMost(FORMS.size - 2)) % FORMS.size
            turnSign = -turnSign
        }
        if (heard <= 0f) return
        owed += heard.toDouble()
        var steps = 0
        while (owed >= TICK_SECONDS - 1e-9 && steps < MAX_TICKS) {
            owed -= TICK_SECONDS
            steps++
            tick(state)
        }
        if (steps == MAX_TICKS) owed = min(owed, TICK_SECONDS)
        updateTiles(heard)

        val reach = heard / MORPH_SECONDS
        var sum = 0f
        for (f in share.indices) {
            share[f] += ((if (f == formTo) 1f else 0f) - share[f]).coerceIn(-reach, reach)
            form[f] = share[f] * share[f] * (3f - 2f * share[f])
            sum += form[f]
        }
        for (f in form.indices) form[f] /= max(sum, 1e-4f)

        val quarter = floor(gestures.cyclePhase * 4f).toInt()
        if (gestures.pulseUsable && lastQuarter >= 0 && quarter != lastQuarter) turnTarget += turnSign * NOTCH * motion
        lastQuarter = quarter
        turnTarget += turnSign * heard * DRIFT * frame.level * motion
        turn += (turnTarget - turn) * (1f - exp(-heard / NOTCH_SECONDS))

        if (gestures.surge) burstAge = 0f else burstAge = min(burstAge + heard, BURST_OVER)
        burst = if (burstAge >= BURST_OVER) 0f else {
            val out = (burstAge / BURST_OUT).coerceAtMost(1f)
            val back = ((burstAge - BURST_OUT) / (BURST_OVER - BURST_OUT)).coerceIn(0f, 1f)
            (1f - (1f - out) * (1f - out)) * (1f - back * back * (3f - 2f * back)) * motion
        }

        waveAge = min(waveAge + heard, WAVE_LIFE)
        // A wave that is still near the middle is not started again, so a fast kick keeps one clear front.
        if (gestures.kick > 0f && waveAge >= WAVE_REST) {
            waveAge = 0f
            wavePush = WAVE_PUSH * (0.4f + 0.6f * gestures.kick) * motion
        }

        val loud = (volume / FULL_VOLUME).coerceIn(0f, 1f)
        streak += (loud - streak) * (1f - exp(-heard / STREAK_SECONDS))
        flown = (flown + heard * (0.05f + 0.55f * streak * streak) * (0.2f + 0.8f * motion)) % 1_000f
        sheen = (sheen + heard * 0.07f * (0.3f + 0.7f * motion)) % 1f
        swayPhase = (swayPhase + heard * 0.45f) % (2f * PI.toFloat() * 100f)
    }

    /** What the page's 20 ms timer does. */
    private fun tick(state: VizRenderState) {
        ticks++
        analyser.read(state.frame)
        var total = 0
        for (bin in 0 until VOLUME_BINS) total += analyser.frequencyBytes[bin]
        volume = total
    }

    /** The page's reading and peak hold for every tile, then the fade of its white edge. */
    private fun updateTiles(heard: Float) {
        val frames = heard * 60f
        for (tile in 0 until TILES) {
            val share = analyser.frequencyBytes[bucketOf(tile)] / 255f
            var asked = share * share * 255f
            if (tile > 42) asked *= 1.1f
            // The page jumps to a new peak in one read. Two frames of rise look the same and shimmer less.
            level[tile] = if (asked > level[tile]) level[tile] + (asked - level[tile]) * (1f - exp(-heard / RISE_SECONDS))
            else max(asked, level[tile] - (if (tile > 42) 1.5f else 2f) * frames)
            edge[tile] = if (level[tile] > EDGE_LEVEL) 1f else max(0f, edge[tile] - 0.005f * frames)
        }
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        for (tile in 0 until TILES) {
            val loud = (level[tile].coerceIn(0f, 255f) + 0.5f).toInt()
            val rim = (edge[tile] * 255f + 0.5f).toInt()
            tiles.pixels[(tileR[tile] + 6) * GRID + tileQ[tile] + 6] = (0xFF shl 24) or (loud shl 16) or (rim shl 8) or dice[tile]
        }
        tiles.upload()
        program.child("uTiles", tiles.image)
        if (rampFor !== state.palette) {
            rampFor = state.palette
            for (step in 0 until RAMP) ramp.pixels[step] = inkOf(state.palette, step / (RAMP - 1f)).toArgb()
            ramp.upload()
            floorInk = groundOf(state.palette)
        }
        program.child("uRamp", ramp.image)
        val aspect = kit.aspect
        program.uniform("uForm", form[DISC], form[DOME], form[TUNNEL], form[SPIRAL])
        program.uniform("uHive", tileRadius(aspect), turn, burst, state.lightScale)
        val age = (waveAge / WAVE_LIFE).coerceIn(0f, 1f)
        // The middle of the hive sways, most of all in the tunnel, where it looks round a bend.
        val sway = (0.03f + 0.15f * form[TUNNEL]) * motion
        program.uniform("uWave", 0.1f + 2f * age, wavePush * (1f - age) * (1f - age),
            sway * min(aspect, 1.4f) * sin(swayPhase * 0.7f), sway * cos(swayPhase * 0.53f + 0.6f))
        program.uniform("uSky", flown, streak, sheen, streak)
        program.uniform("uGround", floorInk.red, floorInk.green, floorInk.blue)
    }

    /** The flat hive for a device with no runtime shaders. */
    override fun DrawScope.drawFallback(state: VizRenderState) {
        val light = state.lightScale
        val floor = groundOf(state.palette)
        drawRect(lerp(Color.Black, floor, 0.6f * light))
        val half = size.height * 0.5f
        for (star in 0 until 70) {
            val angle = star * 2.399963f
            val gone = (star * 0.618034f + flown) % 1f
            val head = 0.12f + 2.3f * gone * gone
            val tail = head * (0.96f - 0.5f * streak)
            drawLine(Color.White.copy(alpha = 0.5f * gone * light), center + Offset(cos(angle), sin(angle)) * (head * half),
                center + Offset(cos(angle), sin(angle)) * (tail * half), 1.5f, StrokeCap.Round)
        }
        val radius = tileRadius(kit.aspect) * half * (1f + 0.9f * burst)
        val turnCos = cos(turn)
        val turnSin = sin(turn)
        for (tile in 0 until TILES) {
            val x = ROOT3 * (tileQ[tile] + tileR[tile] * 0.5f) * radius
            val y = 1.5f * tileR[tile] * radius
            val far = level[tile] / 255f
            val reach = radius * (0.8f + 0.15f * far) / (1f + 0.9f * burst)
            fallbackPath.reset()
            for (corner in 0 until 6) {
                val a = (corner * PI / 3 + PI / 6).toFloat()
                val cx = x + reach * cos(a)
                val cy = y + reach * sin(a)
                val px = center.x + cx * turnCos + cy * turnSin
                val py = center.y - cx * turnSin + cy * turnCos
                if (corner == 0) fallbackPath.moveTo(px, py) else fallbackPath.lineTo(px, py)
            }
            fallbackPath.close()
            val ink = inkOf(state.palette, far)
            drawPath(fallbackPath, lerp(Color.Black, ink, light), alpha = (0.12f + 2.9f * far).coerceAtMost(1f))
            if (edge[tile] > 0f) drawPath(fallbackPath, Color.White, alpha = 0.6f * edge[tile] * light, style = Stroke(1.5f))
        }
    }

    override fun onReset() {
        analyser.reset()
        volume = 0
        ticks = 0L
        owed = 0.0
        level.fill(0f)
        edge.fill(0f)
        rampFor = null
        formTo = DISC
        share.fill(0f)
        share[DISC] = 1f
        form.fill(0f)
        form[DISC] = 1f
        turnTarget = 0f
        turnSign = 1f
        lastQuarter = -1
        turn = 0f
        burst = 0f
        burstAge = BURST_OVER
        waveAge = WAVE_LIFE
        wavePush = 0f
        flown = 0f
        streak = 0f
        sheen = 0f
        swayPhase = 0f
    }

    internal companion object {
        const val TILES = 127

        /** The rings by six each side of the middle, so the tiles fit a square of this side. */
        const val GRID = 13
        const val RAMP = 64

        const val DISC = 0
        const val DOME = 1
        const val TUNNEL = 2
        const val SPIRAL = 3
        val FORMS = listOf("Disc", "Dome", "Tunnel", "Spiral")

        /** The bins `volume` adds up, and a volume that reads as full. */
        const val VOLUME_BINS = 80
        const val FULL_VOLUME = 15_000f

        const val TICK_SECONDS = 0.02

        /** At most this many 20 ms steps in one frame, so a stalled frame does not spin. */
        const val MAX_TICKS = 10

        /** The analyser's time constant: smoothing 0.8 on every 20 ms read. */
        val ANALYSER_SECONDS: Float = (TICK_SECONDS / -ln(0.8)).toFloat()

        const val RISE_SECONDS = 0.05f

        /** A tile above this level, of 255, gets its white edge. */
        const val EDGE_LEVEL = 120f

        const val MORPH_SECONDS = 2.2f

        /** A beat turns the hive by a third of a ring tile, eased over this time. */
        const val NOTCH = 0.1745f
        const val NOTCH_SECONDS = 0.12f
        const val DRIFT = 0.12f

        const val BURST_OUT = 0.35f
        const val BURST_OVER = 2.4f

        const val WAVE_LIFE = 1.1f
        const val WAVE_REST = 0.45f
        const val WAVE_PUSH = 0.1f
        const val STREAK_SECONDS = 0.35f
        const val ROOT3 = 1.7320508f

        /** The page's colours by level, with the red start taken to magenta. Even steps from 0 to 1. */
        private val INK = intArrayOf(
            0x4A0E52, 0x8C0C78, 0x7A12C8, 0x3F38E0, 0x1C6FD6, 0x0A98A4, 0x06B868, 0x22DE5C, 0x52FFB4, 0x86ECFF, 0xBCB0FF, 0xFF52FF,
        ).map { Color(0xFF000000 or it.toLong()) }
        private val WINE = Color(0xFF6A0A38)
        private val LOOK = ArtistLook(background = Color(0xFF16040E), low = INK[1], mid = INK[5], high = INK[8], cap = INK[11],
            materials = mapOf("ground" to WINE, "loudest tile" to INK[11], "quiet tile" to INK[2]))

        /** The bin tile [num] reads: `Math.ceil(128 / 127 * num)`, so tile 0 reads bin 0 and bin 1 is never read. */
        fun bucketOf(num: Int): Int = ceil(128.0 / TILES * num).toInt()

        /** The radius of a tile in centred units: the page's 25 across the longer side, and a little more on a phone. */
        fun tileRadius(aspect: Float): Float = if (aspect >= 1f) max(0.105f, 2f * aspect / 25.5f).coerceAtMost(0.142f) else 0.086f + 0.019f * aspect

        /** The colour of a tile at [loud], 0 to 1. */
        fun inkOf(palette: VizPalette, loud: Float): Color = ownOr(palette.ownShare, {
            val at = loud.coerceIn(0f, 1f) * (INK.size - 1)
            val step = at.toInt().coerceAtMost(INK.size - 2)
            lerp(INK[step], INK[step + 1], at - step)
        }, { palette.vividAt(0.04f + 0.92f * loud, 0.3f + 0.56f * loud.pow(0.8f)) })

        fun groundOf(palette: VizPalette): Color =
            ownOr(palette.ownShare, { WINE }, { palette.vividAt(0.02f, 0.27f, headroom = 0.06f) })

        // The tiles in the page's order: the middle, then ring by ring, each tile beside the one across from it.
        val tileQ = IntArray(TILES)
        val tileR = IntArray(TILES)
        private val dice = IntArray(TILES)

        init {
            val places = ArrayList<Pair<Int, Int>>()
            for (q in -6..6) for (r in -6..6) if (abs(q + r) <= 6) places += q to r
            fun ring(p: Pair<Int, Int>) = max(max(abs(p.first), abs(p.second)), abs(p.first + p.second))
            fun turn(p: Pair<Int, Int>): Double {
                val a = atan2(1.5 * p.second, sqrt(3.0) * (p.first + p.second * 0.5))
                val half = a - PI * floor(a / PI + 1e-9)
                return half * 1000 + if (a < -1e-9) 0.001 else 0.0
            }
            places.sortWith(compareBy({ ring(it) }, { turn(it) }))
            for (i in 0 until TILES) {
                tileQ[i] = places[i].first
                tileR[i] = places[i].second
                dice[i] = (i * 97 + 41) % 256
            }
        }
    }
}
