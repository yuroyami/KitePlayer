package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.Color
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.CalmLight
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.lift
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * An electric blue figure of lace that the music slowly takes apart.
 *
 * The figure is a Julia set, drawn by the traps of its orbit, inside a ring that is the waveform. It
 * starts in perfect order. Each second of music adds [disorder], and louder music adds it faster. The
 * disorder eats the figure from the rim inward: the lace bends, breaks into grains, and the grains
 * stream away and turn from blue to violet and gold. The ring frays into threads. At a morph or a drop
 * the disorder stops and runs back fast, and another figure grows in order from the middle.
 *
 * The figure itself never holds still. Its constant walks along the edge of the main cardioid, where
 * the finest lace is, and the bass and the level set the pace. A low hit pushes a ring of the picture
 * outward.
 *
 * The control is Decay, how fast the music makes disorder.
 */
internal class Entropy : ShaderPreset(
    source = EntropyShader.SOURCE,
    name = "Entropy",
    bucket = VizEnergy.High,
    seed = 7.932f,
    // The figure drifts and breathes itself, so the camera holds still.
    kit = Kit(7_932L, detailKind = null,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 7_932)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    // The lace needs its black ground, and a glow would fill it.
    override val post: PostSpec get() = PostSpec.Off
    override val frontParallax: Float get() = 0f

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Waveform, VizProperty.Shape),
        VizDrive(VizDriver.Bands, VizProperty.Shape),
        VizDrive(VizDriver.Level, VizProperty.Texture, response = VizResponse.Rate),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        VizDrive(VizDriver.Bass, VizProperty.Speed),
        VizDrive(VizDriver.Mid, VizProperty.Shape),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(SHOCK_LIFE)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(ORDER_SECONDS)),
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(ORDER_SECONDS)),
        VizDrive(VizDriver.Breakdown, VizProperty.Texture, VizCurve.Discrete, VizResponse.envelope(4f)),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.MonoScope),
    )

    private val decay = VizParam("Decay", 0.4f, 2f, 1f)
    override val params: List<VizParam> = listOf(decay)

    private val rayGene = genes.number("Ray density", 0.6f, 1.6f, 1f)

    /** How far the figure has come apart, 0 in perfect order to 1. */
    internal var disorder: Float = 0f
        private set

    /** True while a new figure is growing and the disorder runs back. */
    internal var ordering: Boolean = false
        private set

    /** The place of the constant along the cardioid, in radians. */
    internal var walk: Float = START_WALK
        private set
    private var walkTarget = START_WALK
    private var walkSign = 1f

    private var turn = 0f
    private var rayTurn = 0f
    private var swayPhase = 0f
    private var drift = 0f
    private var churn = 0f
    private var bass = 0f
    private var mid = 0f
    private var level = 0f
    private var treble = 0f
    private val bands = FloatArray(BANDS)
    private val soft = PixelImage(BANDS, 1)
    private var shockAge = SHOCK_LIFE
    private var shockPush = 0f
    private val calm = CalmLight()
    private var light = LEAST_LIGHT
    private var motion = 1f
    private var fine = 173f
    private var wide = 51f

    override val forms: FormReadout
        get() = FormReadout(if (ordering) "Order" else if (disorder > 0.6f) "Dust" else "Decay", evolution.morphs, evolution.births)

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val heard = state.stepSeconds
        motion = state.motionScale.coerceIn(0f, 1f)
        if (evolution.morph || gestures.surge) {
            ordering = true
            walkSign = if (random.next() < 0.5f) -1f else 1f
            walkTarget = walk + walkSign * (0.7f + 1.1f * random.next())
            // A whole number of strands closes the turn with no seam. It changes while the rays are gone.
            fine = (173f * rayGene.value).roundToInt().toFloat()
            wide = (51f * rayGene.value).roundToInt().toFloat()
        }
        if (heard <= 0f) return
        if (ordering) {
            disorder -= heard / ORDER_SECONDS * (0.4f + 0.6f * motion)
            if (disorder <= 0f) {
                disorder = 0f
                ordering = false
            }
        } else {
            val asked = (DECAY_BASE + DECAY_LEVEL * frame.level) * decay.value + if (gestures.breakdown) 0.1f else 0f
            disorder = min(1f, disorder + heard * asked * (0.4f + 0.6f * motion))
        }
        val ease = 1f - exp(-heard / CALM_SECONDS)
        bass += (frame.bass - bass) * ease
        mid += (frame.mid - mid) * ease
        level += (frame.level - level) * ease
        treble += (frame.treble - treble) * ease
        for (b in 0 until BANDS) {
            val at = frame.bands.getOrElse(b * frame.bands.size / BANDS) { 0f }
            bands[b] += (at - bands[b]) * ease
        }
        // The new figure is found while the old one is dust, so the change has no cut.
        walkTarget += walkSign * heard * (0.012f + 0.05f * bass) * motion
        walk += (walkTarget - walk) * (1f - exp(-heard / WALK_SECONDS))
        turn += heard * (0.03f + 0.09f * frame.level) * walkSign * motion
        rayTurn += heard * (0.15f + 0.9f * bass) * motion
        swayPhase += heard * 0.3f * motion
        drift += heard * (0.03f + 0.12f * bass) * motion
        churn += heard * (0.06f + 0.22f * frame.level) * motion
        shockAge = min(shockAge + heard, SHOCK_LIFE)
        if (gestures.kick > 0f && shockAge >= SHOCK_REST) {
            shockAge = 0f
            shockPush = SHOCK_PUSH * (0.4f + 0.6f * gestures.kick) * motion
        }
        light = calm.next(LEAST_LIGHT + (1f - LEAST_LIGHT) * state.lift, heard)
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        val aspect = kit.aspect
        // Just outside the main cardioid.
        val x = (0.5f * cos(walk) - 0.25f * cos(2f * walk)) * EDGE
        val y = (0.5f * sin(walk) - 0.25f * sin(2f * walk)) * EDGE
        val reach = min(aspect, 1.6f)
        program.uniform("uFigure", x, y, 0.16f * reach * sin(swayPhase), 0.09f * sin(swayPhase * 1.37f + 0.8f))
        val fit = if (aspect >= 1f) 1f else 0.42f + 0.58f * aspect
        program.uniform("uState", fit * (0.98f + 0.1f * sin(swayPhase * 0.8f) + 0.05f * bass), turn,
            FRONT_FAR - (FRONT_FAR + 0.25f) * disorder.pow(1.35f), disorder)
        program.uniform("uRays", rayTurn, wide, fine, 0f)
        val age = (shockAge / SHOCK_LIFE).coerceIn(0f, 1f)
        program.uniform("uShock", 0.1f + 1.7f * age, shockPush * (1f - age) * (1f - age), drift, churn)
        program.uniform("uLight", light * state.lightScale)
        program.uniform("uCalm", bass, mid, level, treble)
        for (b in 0 until BANDS) soft.pixels[b] = (0xFF shl 24) or ((bands[b].coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16)
        soft.upload()
        program.child("uSoft", soft.image)
        val palette = state.palette
        put(program, "uDeep", ownOr(palette.ownShare, { DEEP }, { palette.vividAt(0.05f, 0.46f, headroom = 0f) }))
        put(program, "uBright", ownOr(palette.ownShare, { BRIGHT }, { palette.vividAt(0.45f, 0.68f, headroom = 0f) }))
        put(program, "uPale", ownOr(palette.ownShare, { PALE }, { palette.vividAt(0.5f, 0.93f) }))
        put(program, "uHot", ownOr(palette.ownShare, { HOT }, { palette.vividAt(0.95f, 0.74f, headroom = 0f) }))
        put(program, "uVoid", ownOr(palette.ownShare, { VOID }, { palette.background }))
    }

    private fun put(program: ShaderProgram, name: String, colour: Color) = program.uniform(name, colour.red, colour.green, colour.blue)

    override fun onReset() {
        disorder = 0f
        ordering = false
        walk = START_WALK
        walkTarget = START_WALK
        walkSign = 1f
        turn = 0f
        rayTurn = 0f
        swayPhase = 0f
        drift = 0f
        churn = 0f
        bass = 0f
        mid = 0f
        level = 0f
        treble = 0f
        bands.fill(0f)
        shockAge = SHOCK_LIFE
        shockPush = 0f
        calm.reset()
        light = LEAST_LIGHT
        fine = 173f
        wide = 51f
    }

    internal companion object {
        private const val START_WALK = 0.75f * PI.toFloat()

        /** How far outside the cardioid the constant walks. */
        private const val EDGE = 1.03f
        private const val WALK_SECONDS = 1.1f

        /** Disorder added in a second of quiet music, and the most that the level adds to it. */
        const val DECAY_BASE = 0.03f
        const val DECAY_LEVEL = 0.07f

        /** How long a full disorder takes to run back. */
        const val ORDER_SECONDS = 2.6f

        /** Where the disorder starts, outside the picture. */
        private const val FRONT_FAR = 1.75f

        /** How slowly the light and the ring follow the music. The waveform and the hits stay quick. */
        private const val CALM_SECONDS = 0.45f
        private const val BANDS = 64
        const val SHOCK_LIFE = 1f
        private const val SHOCK_REST = 0.5f
        private const val SHOCK_PUSH = 0.07f
        private const val LEAST_LIGHT = 0.62f

        private val DEEP = Color(0xFF0416FF)
        private val BRIGHT = Color(0xFF0C8CFF)
        private val PALE = Color(0xFFBCEBFF)
        private val HOT = Color(0xFFE052FF)
        private val VOID = Color(0xFF02060F)
        private val LOOK = ArtistLook(background = VOID, low = DEEP, mid = BRIGHT, high = HOT, cap = PALE)
    }
}
