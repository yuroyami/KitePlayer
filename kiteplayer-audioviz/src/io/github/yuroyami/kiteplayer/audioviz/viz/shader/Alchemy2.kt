package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.field.MemoryField
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A view down into the throat of an emerald ink eddy. A tilted black opening sits a little right
 * of the middle, and translucent layers of mint ink fold round it and run off every edge.
 *
 * The lip of the opening ([InkRim]) is shaped by the waveform, the bands and slow harmonics. Each
 * step the old ink moves out of the opening and round it through one flow ([FoldFlow]), then the
 * newest lip is written into a memory field: a soft wash every step and a dense crest at a fixed
 * spacing in heard time or on a low hit, so each new sound leaves a layer that can be told apart
 * from the last. The shader lays a faint folded skirt from the same lip under that history, so the
 * first frame and a rest already show the eddy. The skirt turns with the ink and drifts outward,
 * and the shader lights the folds as jade glass with a narrow mint edge on the lit side. A drop lays one gold filament ([LeafTracer]) on the upper left
 * fold, which the same flow carries away.
 *
 * A morph turns the circulation and changes the shear; a birth adds a small counter-eddy near the
 * lip. The controls are Viscosity (slower, longer layers), Curl (how hard the ink turns) and
 * Transparency (how much light the ink lets through).
 *
 * Positions are the field's centred units, with y pointing down the screen. The memory field world
 * of #391 is kept: the field, its shader helpers and the outward push.
 */
internal class Alchemy2 : ShaderPreset(
    source = Alchemy2Shader.SOURCE,
    name = "Alchemy 2",
    bucket = VizEnergy.High,
    seed = 7.932f,
    // A locked camera: all motion is the ink's.
    kit = Kit(7_932L, detailKind = null,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 7_932)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Waveform, VizProperty.Shape),
        VizDrive(VizDriver.Bands, VizProperty.Shape),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        VizDrive(VizDriver.Bass, VizProperty.Speed),
        VizDrive(VizDriver.Mid, VizProperty.Speed),
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(HIT_SECONDS * 3f)),
        VizDrive(VizDriver.Drop, VizProperty.Spawn, VizCurve.Discrete, VizResponse.lifetime(LeafTracer.MOST_SECONDS)),
        // A section or a breakdown moves the genes, which reshape the folds.
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f, delaySeconds = 0.1f)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f, delaySeconds = 0.1f)),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.MonoScope),
    )

    // The light is in the ink itself, so no finishing pass runs.
    override val post: PostSpec get() = PostSpec.Off

    override val frontParallax: Float get() = 0f

    private val memory = MemoryField(rows = 108).also { it.halfLife = HALF_LIFE }
    override val field: MemoryField get() = memory

    private val rim = InkRim()
    private val flow = FoldFlow(rim)
    private val tracer = LeafTracer(rim)

    // The recipe the song changes.
    private val shearGene = genes.number("Shear", 0.7f, 1.4f, 1f)
    private val strataGene = genes.number("Strata spacing", 0.22f, 0.4f, 0.3f)
    private val foldGene = genes.number("Fold depth", 0.7f, 1.4f, 1f)

    private val viscosity = VizParam("Viscosity", 0.5f, 2f, 1f)
    private val curl = VizParam("Curl", 0f, 2f, 1f)
    private val transparency = VizParam("Transparency", 0.4f, 1.6f, 1f)
    override val params: List<VizParam> = listOf(viscosity, curl, transparency)

    /** The slow phase of the eddy, integrated over heard time. */
    internal var phase = 0f
        private set

    /** The angle the texture has turned round the opening, in radians, wrapped to one turn. */
    internal var spin = 0f
        private set

    /** Sheets of the skirt travelled outward, wrapped at 16 so the shader's sheet numbers stay small. */
    internal var skirt = 0f
        private set

    /** The low hit envelope, hit(k, 0.135). */
    internal var hit = 0f

    // The lip's answer to a hit, eased so the crisp lip swells over a sixth of a second instead of jumping.
    private var swell = 0f
        private set

    /** The treble, eased in heard time, so the roughened folds do not shimmer from frame to frame. */
    private var treble = 0f

    /** The light lift, eased in heard time so the ink brightens with the song rather than with each beat. */
    private var lift = lightFor(0f)

    // The eddy starts turning so the upper left fold drifts to the left edge.
    // The genes glide on wall time, so the picture reads copies taken only while something is heard.
    private var shearHeard = 1f
    private var strataHeard = 0.3f
    private var foldHeard = 1f

    private var circulation = START_TURN
    private var circulationTarget = START_TURN
    private var shear = 1f
    private var shearTarget = 1f
    private var sinceCrest = 99f
    private var morphs = 0
    private var births = 0
    private var nextEddy = 0
    private val eddySpinTarget = FloatArray(FoldFlow.MOST_EDDIES)
    private val eddyShare = FloatArray(FoldFlow.MOST_EDDIES)
    private val eddyAway = FloatArray(FoldFlow.MOST_EDDIES)
    private val point = FloatArray(2)
    private var placedFor = 0f

    // The soft wash, a little outside the lip.
    private val washX = FloatArray(InkRim.SAMPLES + 1)
    private val washY = FloatArray(InkRim.SAMPLES + 1)

    /** Crests written so far, for tests. */
    internal var crests = 0
        private set

    private val fallbackPath = Path()
    private val fallbackStroke = Stroke(1.5f)

    override val forms: FormReadout
        get() = FormReadout((if (circulationTarget > 0f) "Right turn" else "Left turn") + ", ${flow.eddies} eddies", morphs, births)

    override fun advance(state: VizRenderState) {
        memory.size(kit.aspect)
        rim.layout(kit.aspect)
        val heard = state.stepSeconds
        val frame = state.frame
        val motion = state.motionScale.coerceIn(0f, 1f)

        if (evolution.morph) {
            morphs++
            circulationTarget = -circulationTarget.let { if (it == 0f) 1f else it } * (0.8f + 0.4f * random.next())
            shearTarget = 0.7f + 0.6f * random.next()
        }
        if (evolution.birth) {
            births++
            addEddy()
        }
        if (heard > 0f) {
            shearHeard = shearGene.value
            strataHeard = strataGene.value
            foldHeard = foldGene.value
            hit *= exp(-heard / HIT_SECONDS)
            lift += (lightFor(frame.energy) - lift) * (1f - exp(-heard / LIFT_SECONDS))
            treble += (pace(frame.treble) - treble) * (1f - exp(-heard / TREBLE_SECONDS))
            if (gestures.kick > 0f) hit = max(hit, gestures.kick.coerceIn(0f, 1f))
            swell += (hit * SWELL_GAIN - swell) * (1f - exp(-heard / SWELL_SECONDS))
            val ease = (heard / EASE_SECONDS).coerceAtMost(1f)
            circulation += (circulationTarget - circulation) * ease
            shear += (shearTarget - shear) * ease
            for (e in 0 until flow.eddies) flow.eddySpin[e] += (eddySpinTarget[e] - flow.eddySpin[e]) * ease
            // Reduced motion holds the drift round the opening.
            phase += heard * (0.35f + 0.5f * pace(frame.mid)) * motion
        }

        val d = rim.d
        val thick = viscosity.value
        val outward = d * (0.13f + 0.085f * pace(frame.bass) + 0.15f * hit) / thick * (0.35f + 0.65f * motion)
        val turning = d * (0.10f + 0.19f * pace(frame.mid)) * curl.value * circulation / thick * motion
        flow.prepare(outward, turning, shear * shearHeard, phase)
        rim.evaluate(
            phase, frame.scope, frame.waveformGain, frame.bands, swell * (0.3f + 0.7f * motion), foldHeard,
            live = 0.3f + 0.7f * motion, ease = 1f - exp(-heard / BANDS_SECONDS),
        )
        // The eddies sit on this frame's lip, so a restart never reads the lip of the last showing.
        if (placedFor != kit.aspect) placeEddies()

        if (heard <= 0f) return
        // The bass drives the skirt outward and the turn drives the spin. Reduced motion holds both.
        skirt = (skirt + heard * (SKIRT_BASE + SKIRT_BASS * pace(frame.bass)) * motion) % 16f
        spin = (spin + heard * (turning / d * SPIN_SHARE + SPIN_BASS * pace(frame.bass) * sign(circulation) * motion)) % TURN
        // The old ink moves first, in steps of at most a sixtieth of a second, then the new lip is written.
        val steps = ceil(heard * 60f).toInt().coerceIn(1, 6)
        val sub = heard / steps
        memory.halfLife = HALF_LIFE * thick
        repeat(steps) {
            memory.advance(flow, sub)
            tracer.advance(flow, kit.aspect, sub)
        }
        val audible = frame.audible
        if (audible > 0f) {
            val wash = (0.15f + 0.3f * f(frame.energy)) * audible
            val offset = WASH_OFFSET_CELLS / (memory.rows * 0.5f)
            for (i in 0..InkRim.SAMPLES) {
                washX[i] = rim.xs[i] + rim.normalX[i] * offset
                washY[i] = rim.ys[i] + rim.normalY[i] * offset
            }
            memory.line(washX, washY, InkRim.SAMPLES + 1, 1.2f, wash)
            sinceCrest += heard
            val gap = strataHeard / (1f + 0.6f * pace(frame.bass))
            // Under reduced motion only the steady crests arrive, not one on every hit.
            val kicked = gestures.kick > 0f && sinceCrest >= LEAST_CREST_GAP && motion >= 0.5f
            if (sinceCrest >= gap || kicked) {
                val ink = ((0.45f + 0.3f * f(frame.energy)) * audible).coerceAtMost(0.75f)
                // 0.8 cells of full ink plus a cell of falloff: a crest about 1.8 cells wide.
                memory.line(rim.xs, rim.ys, InkRim.SAMPLES + 1, 0.8f, ink)
                sinceCrest = 0f
                crests++
            }
        }
        if (gestures.surge && audible > 0f) {
            tracer.spawn(rim.shareFacing(-0.45f, -0.89f), TRACER_SPAN, 1.5f / (memory.rows * 0.5f))
        }
    }

    /** F(x, 0.45): a fixed curve, never scaled by the song. */
    private fun f(x: Float): Float = (x / 0.45f).coerceIn(0f, 1f).pow(0.8f)

    /** The curve for the speed drivers, with its knee at 0.9 so a loud bass still speeds up more. */
    private fun pace(x: Float): Float = (x / 0.9f).coerceIn(0f, 1f).pow(0.8f)

    /** Two counter-eddies to start with, near the lip on either side. */
    private fun placeEddies() {
        placedFor = kit.aspect
        if (flow.eddies == 0) {
            eddyShare[0] = 0.62f; eddyAway[0] = 0.12f; eddySpinTarget[0] = -START_TURN * 1.4f
            eddyShare[1] = 0.12f; eddyAway[1] = 0.16f; eddySpinTarget[1] = -START_TURN * 1.1f
            flow.eddies = 2
            nextEddy = 2
            for (e in 0 until 2) flow.eddySpin[e] = eddySpinTarget[e]
        }
        for (e in 0 until flow.eddies) placeEddy(e)
    }

    private fun placeEddy(e: Int) {
        rim.pointAt(eddyShare[e], point)
        val dx = point[0] - rim.centreX
        val dy = point[1] - rim.centreY
        val n = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-4f)
        flow.eddyX[e] = point[0] + dx / n * eddyAway[e] * rim.d
        flow.eddyY[e] = point[1] + dy / n * eddyAway[e] * rim.d
        flow.eddyRadius[e] = 0.075f * rim.d
    }

    /** A birth: a third eddy, or the oldest one moved, easing in from still. */
    private fun addEddy() {
        val e = if (flow.eddies < FoldFlow.MOST_EDDIES) flow.eddies++ else nextEddy % FoldFlow.MOST_EDDIES
        nextEddy = e + 1
        eddyShare[e] = random.next()
        eddyAway[e] = 0.1f + 0.08f * random.next()
        eddySpinTarget[e] = -sign(circulationTarget) * (1.1f + 0.7f * random.next())
        flow.eddySpin[e] = 0f
        placeEddy(e)
    }

    private fun sign(x: Float): Float = if (x < 0f) -1f else 1f

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        rim.bindTo(program)
        program.uniform("uEll", rim.centreX, rim.centreY, rim.radiusA, rim.radiusB)
        program.uniform("uTilt", rim.tiltCos, rim.tiltSin, rim.d, if (rim.tall) 1f else 0f)
        program.uniform("uFlow", phase, treble, foldHeard, transparency.value)
        // Ambient times the light scale plus lit times the lift; low quality skips the slope reads.
        program.uniform("uLight", lift, state.lightScale, if (state.poolShare >= 0.75f) 1f else 0f, hit)
        val ground = state.palette.background
        program.uniform("uGround", ground.red, ground.green, ground.blue, 0f)
        program.uniform("uSkirt", skirt, spin, 0f, 0f)
    }

    override fun DrawScope.drawTop(state: VizRenderState) {
        val light = lift * state.lightScale
        with(tracer) { drawFilament(light, GOLD, GOLD_GLOW) }
    }

    /** Where shaders cannot run: dim layered offsets of the same lip, and the filament. Alchemy 2 is not listed there. */
    override fun DrawScope.drawFallback(state: VizRenderState) {
        drawRect(state.palette.background)
        val light = lift * state.lightScale
        val half = size.height * 0.5f
        val middle = size.width * 0.5f
        for (layer in 0 until 5) {
            val away = (0.04f + 0.07f * layer) * rim.d
            fallbackPath.reset()
            for (i in 0..InkRim.SAMPLES) {
                val x = middle + half * (rim.xs[i] + rim.normalX[i] * away)
                val y = half + half * (rim.ys[i] + rim.normalY[i] * away)
                if (i == 0) fallbackPath.moveTo(x, y) else fallbackPath.lineTo(x, y)
            }
            drawPath(fallbackPath, state.palette.ramp(0.8f - 0.12f * layer), alpha = (0.5f - 0.08f * layer) * light, style = fallbackStroke)
        }
        with(tracer) { drawFilament(light, GOLD, GOLD_GLOW) }
    }

    /** The share of cells holding ink above a tenth, for tests. */
    internal fun fieldInkShare(): Float {
        var lit = 0
        val step = 0.1f
        var count = 0
        var y = -0.95f
        while (y < 1f) {
            var x = -kit.aspect + 0.05f
            while (x < kit.aspect) {
                count++
                if (memory.inkAt(x, y) > 0.1f) lit++
                x += step
            }
            y += step
        }
        return if (count == 0) 0f else lit.toFloat() / count
    }

    internal fun fieldInkAt(x: Float, y: Float): Float = memory.inkAt(x, y)

    internal fun fieldAgeAt(x: Float, y: Float): Float = memory.ageAt(x, y)

    /** How far from the opening's centre the ink sits on average, weighted by how much there is, for tests. */
    internal fun fieldMeanRadius(): Float {
        var weighted = 0f
        var total = 0f
        var y = -0.975f
        while (y < 1f) {
            var x = -kit.aspect + 0.025f
            while (x < kit.aspect) {
                val ink = memory.inkAt(x, y)
                val dx = x - rim.centreX
                val dy = y - rim.centreY
                weighted += ink * sqrt(dx * dx + dy * dy)
                total += ink
                x += 0.05f
            }
            y += 0.05f
        }
        return if (total <= 0f) 0f else weighted / total
    }

    /** The lip, the flow and the filament, for tests. */
    internal val lip: InkRim get() = rim
    internal val currents: FoldFlow get() = flow
    internal val filament: LeafTracer get() = tracer

    /** Writes a stripe of ink into the field along the lip pushed out by [away] units, for tests. */
    internal fun paintStripe(away: Float) {
        for (i in 0..InkRim.SAMPLES) {
            washX[i] = rim.xs[i] + rim.normalX[i] * away
            washY[i] = rim.ys[i] + rim.normalY[i] * away
        }
        memory.line(washX, washY, InkRim.SAMPLES + 1, 1f, 1f)
    }

    override fun onReset() {
        memory.clear()
        tracer.clear()
        rim.reset()
        phase = 0f
        skirt = 0f
        spin = 0f
        shearHeard = 1f
        strataHeard = 0.3f
        foldHeard = 1f
        hit = 0f
        swell = 0f
        lift = lightFor(0f)
        treble = 0f
        circulation = START_TURN
        circulationTarget = START_TURN
        shear = 1f
        shearTarget = 1f
        sinceCrest = 99f
        morphs = 0
        births = 0
        crests = 0
        flow.eddies = 0
        nextEddy = 0
        placedFor = 0f
    }

    internal companion object {
        /** The ink's half life at a viscosity of 1, in heard seconds. */
        const val HALF_LIFE = 1.2f

        /** The low hit envelope's time constant: it settles in about 0.4 s. */
        const val HIT_SECONDS = 0.135f

        /** How fast the lip's swell follows the low hit, in heard seconds. */
        const val SWELL_SECONDS = 0.15f

        /** Makes up the peak the easing takes off the swell. */
        const val SWELL_GAIN = 2.5f

        /** The first circulation: negative turns the top of the opening to the left. */
        const val START_TURN = -1f

        /** Seconds over which a morph's new circulation and a birth's eddy ease in. */
        const val EASE_SECONDS = 1.5f

        /** The closest two crests may follow, in heard seconds, when a low hit asks for one. */
        const val LEAST_CREST_GAP = 0.34f

        /** The time constant of the light lift, in heard seconds. */
        const val LIFT_SECONDS = 0.6f

        /** The time constant of the eased treble, in heard seconds. */
        const val TREBLE_SECONDS = 0.3f

        /** The time constant of the band pressure that lights the sheets, in heard seconds. */
        const val BANDS_SECONDS = 0.25f

        /** How far outside the lip the soft wash is written, in field cells. */
        const val WASH_OFFSET_CELLS = 1.5f

        /** Sheets a heard second the skirt drifts outward, and the share the bass adds. */
        const val SKIRT_BASE = 0.6f
        const val SKIRT_BASS = 0.7f

        /** The share of the ink's turn that the shader's texture follows. */
        const val SPIN_SHARE = 4.5f

        /** Radians a heard second the bass adds to the texture's turn. */
        const val SPIN_BASS = 0.8f

        private const val TURN = 6.2831855f

        /** The share of a turn of the lip the gold filament is laid on. */
        const val TRACER_SPAN = 0.32f

        val GOLD = Color(0xFFE6B954)
        val GOLD_GLOW = Color(0xFFB8862E)

        /** Near-black ground, jade body, mint highlight, gold for the filament. */
        val LOOK = ArtistLook(
            background = Color(0xFF030B09),
            low = Color(0xFF04553E),
            mid = Color(0xFF0F8A50),
            high = Color(0xFF61DCA1),
            cap = GOLD,
            materials = mapOf("gold" to GOLD),
        )
    }
}
