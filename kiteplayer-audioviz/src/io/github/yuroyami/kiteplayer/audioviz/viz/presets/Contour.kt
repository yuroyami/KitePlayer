package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.linearScale
import io.github.yuroyami.kiteplayer.audioviz.viz.responseOf
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderProgram
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * A coastline cut from layered blue paper, with one red shoreline.
 *
 * Contour began as Marble, an ink marbling tray, and later became a living map of islands. It is
 * now one coastline: a navy channel winds from the upper left to the lower right and opens
 * into black-blue water at the bottom edge. Terraces of cobalt and marine paper rise from both
 * banks, a thin vermilion line traces the waterline of the upper bank, and cream lips mark every
 * second or third sheet. Each sheet casts one thin soft shadow on the sheet below. The height map
 * is [PaperRelief]; the shader draws it in [ContourShader] and the canvas path in [PaperMarch].
 *
 * The music shapes the land, never a camera. The bass moves the coast and the big hills, the middle
 * the terraces and the treble the fine wrinkles, faster the louder the music is, and a kick pushes
 * the big shapes on. So islands grow, join and part, and silence holds the map still. The bands are grouped onto 24 hills, the lower half
 * of the spectrum along the upper bank and the upper half along the lower bank. A sustained group
 * raises its hill, so new contours close round a summit, and two sustained neighbours join their
 * terraces over a saddle. The slow level sets how tall the hills stand and how lit the paper is. A
 * low hit pushes the red bank into the water for a moment, swells the red line, lifts the terraces
 * and sends a thin ring over the water. Each stretch of coast lights for its own bands, and that
 * light climbs inland. A breakdown separates the terraces, a
 * morph reshapes the bay, and a birth grows one low fold near the shore from the strongest group.
 * Reduced motion freezes the land, and a hit then widens the red line and the shadows instead.
 */
internal class Contour : ShaderPreset(
    source = ContourShader.SOURCE,
    name = "Contour",
    bucket = VizEnergy.Calm,
    seed = 4.03f,
    kit = Kit(seed = 403L, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false,
        minZoom = 1f, maxZoom = 1f, seed = 403)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Bands, VizProperty.Shape, response = VizResponse.envelope(ATTACK_SECONDS)),
        VizDrive(VizDriver.SlowLevel, VizProperty.Size),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(PUSH_SECONDS * 3f)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f)),
        silence = VizSilence.Still,
    )

    // The paper is lit inside the drawing, so no finishing pass is added on top.
    override val post: PostSpec get() = PostSpec.Off
    override val hasFallback: Boolean get() = true
    override val frontParallax: Float get() = 0f
    override val fallbackParallax: Float get() = 0f
    override val useRuntimeShader: Boolean get() = !forcePortable

    /** Draws the canvas path even where shaders run, so a test can see what an older phone shows. */
    internal var forcePortable: Boolean = false

    private val bayGene = genes.number("Bay depth", 0.07f, 0.16f, 0.11f)
    private val foldGene = genes.number("Fold height", 0.03f, 0.06f, 0.045f)
    private val leanGene = genes.number("Terrace lean", 0.5f, 1.3f, 1f)
    private val saddleGene = genes.number("Saddle reach", 0.6f, 1f, 0.8f)

    private val reliefParam = VizParam("Relief", 0.5f, 1.5f, 1f)
    private val channelParam = VizParam("Channel width", 0.7f, 1.4f, 1f)
    private val depthParam = VizParam("Paper depth", 0f, 2f, 1f)
    override val params: List<VizParam> = listOf(reliefParam, channelParam, depthParam)

    internal val relief = PaperRelief()
    private val march = PaperMarch()
    private val ink = PaperInk()
    private val paper = PaperLook()
    private val projector = BandProjector()
    private val groups = FloatArray(PaperRelief.GROUPS)

    /** Each group's sustained strength, 0 to 1, with a 0.18 s attack and a 0.55 s release. */
    private val strength = FloatArray(PaperRelief.GROUPS)

    /** How far each pair of neighbouring hills is joined, 0 to 1, rising in 0.45 s and falling in 0.9 s. */
    private val joined = FloatArray(PaperRelief.GROUPS)

    // What is new in each group's sound, over its own recent mean: the light that climbs the land.
    private val usual = FloatArray(PaperRelief.GROUPS)
    private val fresh = FloatArray(PaperRelief.GROUPS)
    private val lights = FloatArray(PaperRelief.GROUPS)
    private var swell = 0f
    private var kickLight = 0f
    private var kickShown = 0f
    private var sinceKick = KICK_APART

    // The rings on the water: how long ago each left the shores, and how hard its kick was.
    private val ringAge = FloatArray(RINGS) { RING_SECONDS }
    private val ringForce = FloatArray(RINGS)
    private var nextRing = 0

    // The land's own motion: the shove of the kicks still to come, and the slow bass that deepens the bends.
    private var shove = 0f
    private var deep = 0f

    private var slowLevel = 0f
    private var apartSeconds = 0f
    private var gathered = 1f
    private var push = 0f
    private var pushArc = 0f
    private var beat = 0f
    private var light = Float.NaN
    private var glow = Float.NaN

    // The bay's forms, and a morph's glide from one to the next.
    private var formFrom = BAY
    private var formTo = BAY
    private var morph = 1f
    private var morphSeconds = 1f

    // Births: the fold slots growing in, and the next slot to use.
    private val foldGrow = FloatArray(PaperRelief.FOLDS)
    private val foldGoal = FloatArray(PaperRelief.FOLDS)
    private var nextFold = 0

    private val landscape by lazy { PixelImage(PaperRelief.LONG, PaperRelief.SHORT) }
    private val portrait by lazy { PixelImage(PaperRelief.SHORT, PaperRelief.LONG) }
    private var built = 0L
    private var uploaded = -1L
    private var uploadedTo: PixelImage? = null
    private var viewWidth = 1f
    private var viewHeight = 1f
    private val point = FloatArray(2)

    override val forms: FormReadout
        get() = FormReadout(FORMS[if (morph < 0.5f) formFrom else formTo], evolution.morphs, evolution.births)

    /** The light the paper is drawn at, after the guard and the slow level. */
    internal val lightNow: Float get() = shownLight()

    /** How far a low hit has pushed the red bank, in D, before reduced motion. */
    internal val pushNow: Float get() = push

    /** Group [index]'s sustained strength. */
    internal fun strengthOf(index: Int): Float = strength[index]

    /** How far the hills of group [index] and the next are joined. */
    internal fun joinedOf(index: Int): Float = joined[index]

    /** Starts a morph to [form], as the music's own morph does. */
    internal fun morphTo(form: Int) {
        formFrom = if (morph < 0.5f) formFrom else formTo
        formTo = form
        morph = 0f
        morphSeconds = gestures.cycleSeconds.coerceAtLeast(0.5f) * (2f + 2f * random.next())
    }

    /** Grows a low fold from the strongest group, as the music's own birth does. */
    internal fun birth() {
        var best = 0
        for (group in 1 until PaperRelief.GROUPS) if (strength[group] > strength[best]) best = group
        val slot = nextFold
        nextFold = (nextFold + 1) % PaperRelief.FOLDS
        // The fold in the next slot flattens as this one grows, so it is low before its slot is used again.
        foldGoal[nextFold] = 0f
        relief.foldBank[slot] = if (best < PaperRelief.HILLS_PER_BANK) 1 else 0
        relief.foldArc[slot] = relief.hillArc(best)
        foldGrow[slot] = 0f
        foldGoal[slot] = 1f
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        val motion = state.motionScale.coerceIn(0f, 1f)
        val cycle = gestures.cycleSeconds.coerceAtLeast(0.5f)
        relief.layout(kit.aspect)

        projector.project(frame.bands, groups)
        val rise = ease(step, ATTACK_SECONDS)
        val fall = ease(step, RELEASE_SECONDS)
        for (group in 0 until PaperRelief.GROUPS) {
            val wanted = responseOf(groups[group], BAND_FULL)
            strength[group] += (wanted - strength[group]) * if (wanted > strength[group]) rise else fall
        }
        slowLevel += (responseOf(frame.loudLong, LEVEL_FULL) - slowLevel) * ease(step, LEVEL_SECONDS)

        // A breakdown separates the terraces until the music lifts again.
        if (gestures.breakdown) apartSeconds = 2f * cycle
        else if (gestures.drop || gestures.surge) apartSeconds = 0f
        apartSeconds = (apartSeconds - step).coerceAtLeast(0f)
        val apart = apartSeconds > 0f
        gathered += ((if (apart) APART_HEIGHT else 1f) - gathered) * ease(step, GATHER_SECONDS)

        val scale = HILL_MOST * reliefParam.value * (SIZE_FLOOR + (1f - SIZE_FLOOR) * slowLevel) * gathered
        val joinRise = ease(step, JOIN_RISE)
        val joinFall = ease(step, JOIN_FALL)
        for (group in 0 until PaperRelief.GROUPS) {
            relief.hills[group] = scale * strength[group]
            val last = group % PaperRelief.HILLS_PER_BANK == PaperRelief.HILLS_PER_BANK - 1
            val wanted = if (last || apart) 0f else min(strength[group], strength[group + 1])
            joined[group] += (wanted - joined[group]) * if (wanted > joined[group]) joinRise else joinFall
            relief.saddles[group] = scale * saddleGene.value * joined[group]
        }

        // A low hit pushes the red bank into the water on the frame it lands, at the strongest low group.
        push *= exp(-step / PUSH_SECONDS)
        beat *= exp(-step / PUSH_SECONDS)
        if (gestures.kick > 0f) {
            var best = 0
            for (group in 1 until PaperRelief.HILLS_PER_BANK) if (strength[group] > strength[best]) best = group
            pushArc = relief.hillArc(best)
            push = max(push, PUSH_MOST * gestures.kick.coerceIn(0f, 1f))
            beat = max(beat, gestures.kick.coerceIn(0f, 1f))
        }
        relief.push = push * motion

        // The music moves the land: the bass its coast and its big hills, the middle its terraces, the
        // treble the fine wrinkles. A kick shoves the big shapes on. In silence the land stands still.
        val heardNow = slowLevel * motion
        shove += SHOVE * gestures.kick.coerceIn(0f, 1f) * heardNow
        val shoved = shove * ease(step, SHOVE_SECONDS)
        shove -= shoved
        deep += (responseOf(frame.bass, LEVEL_FULL) - deep) * ease(step, DEEP_SECONDS)
        relief.flow[0] += step * heardNow * (FLOW_LOW + FLOW_LOW_HEARD * deep) + shoved
        relief.flow[1] += step * heardNow * (FLOW_MID + FLOW_MID_HEARD * responseOf(frame.mid, LEVEL_FULL)) + 0.6f * shoved
        relief.flow[2] += step * heardNow * (FLOW_HIGH + FLOW_HIGH_HEARD * responseOf(frame.treble, LEVEL_FULL))
        relief.snake += (step * heardNow * SNAKE_PACE + 0.8f * shoved).toDouble()
        relief.bendDepth = 1f + BEND_HEARD * deep * motion

        // The sound lands on the shores and climbs: each stretch of coast lights for its own notes.
        for (group in 0 until PaperRelief.GROUPS) {
            val heard = responseOf(groups[group], BAND_FULL)
            usual[group] += (heard - usual[group]) * ease(step, USUAL_SECONDS)
            val new = ((heard - usual[group]) * FRESH_GAIN + heard * HELD_SHARE).coerceIn(0f, 1f)
            fresh[group] += (new - fresh[group]) * ease(step, if (new > fresh[group]) FRESH_RISE else FRESH_FALL)
        }
        // A kick lights the red bank with it, and not again before the land it lit has gone dim.
        sinceKick += step
        if (gestures.kick > 0.25f && sinceKick >= KICK_APART) {
            sinceKick = 0f
            kickLight = gestures.kick.coerceIn(0f, 1f)
        }
        kickLight *= exp(-step / PUSH_SECONDS)
        kickShown += (kickLight - kickShown) * ease(step, SWELL_SECONDS)
        for (group in 0 until PaperRelief.GROUPS) lights[group] =
            if (group < PaperRelief.HILLS_PER_BANK) max(fresh[group], KICK_SHARE * kickShown) else fresh[group]
        swell += (beat - swell) * ease(step, SWELL_SECONDS)
        relief.remember(lights, swell, step)
        relief.swell = SWELL_HEIGHT * motion
        for (ring in 0 until RINGS) ringAge[ring] = min(ringAge[ring] + step, RING_SECONDS)
        if (gestures.kick > 0.25f && ringAge[(nextRing + RINGS - 1) % RINGS] > RING_APART) {
            ringAge[nextRing] = 0f
            ringForce[nextRing] = gestures.kick.coerceIn(0f, 1f)
            nextRing = (nextRing + 1) % RINGS
        }
        for (ring in 0 until RINGS) {
            val t = ringAge[ring] / RING_SECONDS
            paper.ringAt[ring] = 0.15f + 1.5f * (1f - (1f - t) * (1f - t))
            paper.ringLight[ring] = RING_LIGHT * motion * ringForce[ring] * (1f - t) * min(1f, 8f * t)
        }
        relief.pushArc = pushArc

        if (evolution.morph) morphTo((formTo + 1) % FORMS.size)
        if (evolution.birth) birth()
        morph = (morph + step / morphSeconds).coerceAtMost(1f)
        val eased = morph * morph * (3f - 2f * morph)
        relief.bayAt = mix(BAY_AT[formFrom], BAY_AT[formTo], eased)
        relief.bayWidth = mix(BAY_WIDTH[formFrom], BAY_WIDTH[formTo], eased)
        relief.bayDepth = mix(BAY_DEPTH[formFrom], BAY_DEPTH[formTo], eased) * bayGene.value / BAY_GENE_START
        for (slot in 0 until PaperRelief.FOLDS) {
            val most = step / cycle
            foldGrow[slot] += (foldGoal[slot] - foldGrow[slot]).coerceIn(-most, most)
            val shown = foldGrow[slot] * foldGrow[slot] * (3f - 2f * foldGrow[slot])
            relief.foldHeight[slot] = foldGene.value * shown
        }

        relief.channelScale = channelParam.value
        relief.lean = leanGene.value
        relief.build()
        built++

        // The slow level lights the paper, inside what the guard allows.
        light = state.linearScale
        val lift = lightFor(frame.loudLong).pow(GLOW_POWER)
        glow = if (glow.isNaN()) lift else glow + (lift - glow) * ease(step, LIGHT_SECONDS)

        // Reduced motion keeps the land still and shows the beat in the width of ink and shadow.
        val calmBeat = beat * (1f - motion)
        paper.shadow = (SHADOW_DARK * min(1f, depthParam.value) * (1f + 0.4f * calmBeat)).coerceAtMost(0.9f)
        paper.lit = LIT_LIFT * min(1f, depthParam.value)
        paper.creamUpper = 2
        paper.creamLower = 1
        inkScale = 1f + CALM_INK * calmBeat
        shoreScale = 1f + SHORE_SWELL * swell * motion
        shadowScale = depthParam.value * (1f + CALM_SHADOW * calmBeat)

        // Anchors on real points: the red shore where the last hit landed, and the strongest summit.
        relief.viewPoint(pushArc, relief.upperShore(pushArc), point)
        kit.place(0, point[0], point[1])
        var top = 0
        for (group in 1 until PaperRelief.GROUPS) if (strength[group] > strength[top]) top = group
        val upper = top < PaperRelief.HILLS_PER_BANK
        val arc = relief.hillArc(top)
        val offset = if (upper) relief.upperShore(arc) + PaperRelief.HILL_INSIDE else -(relief.lowerShore(arc) + PaperRelief.HILL_INSIDE)
        relief.viewPoint(arc, offset, point)
        kit.place(1, point[0], point[1])
    }

    private var inkScale = 1f
    private var shoreScale = 1f
    private var shadowScale = 1f

    private fun shownLight(): Float {
        val guard = if (light.isNaN()) 1f else light
        val lit = if (glow.isNaN()) 1f else glow
        return guard * (AMBIENT + (1f - AMBIENT) * lit)
    }

    /** Sets the pixel widths of the paper's lines and shadows for a view [width] by [height]. */
    private fun sizePaper(width: Float, height: Float) {
        val unit = min(width, height)
        paper.shadowPx = max(0.6f, SHADOW_REACH * unit * shadowScale)
        paper.redPx = max(1.2f, RED_WIDTH * unit * inkScale * shoreScale)
        paper.lipPx = max(0.7f, LIP_WIDTH * unit)
        paper.litPx = max(0.8f, LIT_WIDTH * unit * shadowScale)
        paper.creamPx = max(0.9f, CREAM_WIDTH * unit * inkScale)
    }

    override fun shaderSize(width: Float, height: Float) {
        viewWidth = width.coerceAtLeast(1f)
        viewHeight = height.coerceAtLeast(1f)
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        ink.prepare(state.palette, shownLight())
        sizePaper(viewWidth, viewHeight)
        val picture = if (relief.wide) landscape else portrait
        if (uploaded != built || uploadedTo !== picture) {
            pack(picture)
            picture.upload()
            uploaded = built
            uploadedTo = picture
        }
        program.child("uGrid", picture.image)
        program.uniform("uGridSize", relief.columns.toFloat(), relief.rows.toFloat())
        program.uniform("uCode", CODE_FROM, CODE_SPAN)
        program.uniform("uTopSheet", PaperInk.TOP_SHEET)
        program.uniform("uDeep", ink.deep[0], ink.deep[1], ink.deep[2])
        program.uniform("uWater", ink.water[0], ink.water[1], ink.water[2])
        program.uniform("uUpLow", ink.upLow[0], ink.upLow[1], ink.upLow[2])
        program.uniform("uUpMid", ink.upMid[0], ink.upMid[1], ink.upMid[2])
        program.uniform("uUpHigh", ink.upHigh[0], ink.upHigh[1], ink.upHigh[2])
        program.uniform("uLoLow", ink.loLow[0], ink.loLow[1], ink.loLow[2])
        program.uniform("uLoHigh", ink.loHigh[0], ink.loHigh[1], ink.loHigh[2])
        program.uniform("uCream", ink.cream[0], ink.cream[1], ink.cream[2])
        program.uniform("uRed", ink.red[0], ink.red[1], ink.red[2])
        program.uniform("uInk", paper.redPx / 2f, paper.lipPx / 2f, paper.creamPx / 2f, paper.shadowPx)
        program.uniform("uLightDir", paper.lightX, paper.lightY)
        val grain = if (state.poolShare < 1f) 0f else GRAIN
        program.uniform("uPaper", paper.shadow, PaperInk.LIP_LIFT, grain, min(viewWidth, viewHeight))
        program.uniform("uCreamEvery", paper.creamUpper.toFloat(), paper.creamLower.toFloat())
        program.uniform("uRelief", paper.litPx, paper.lit)
        program.uniform("uSound", PaperLook.LIP_REST, PaperLook.SOUND_LIFT)
        program.uniform("uRingAt", paper.ringAt[0], paper.ringAt[1], paper.ringAt[2])
        program.uniform("uRingLight", paper.ringLight[0], paper.ringLight[1], paper.ringLight[2])
    }

    /** The relief as a picture: sixteen bits of height over red and green, the bank and the sound's light in blue. */
    private fun pack(picture: PixelImage) {
        val height = relief.height
        val bank = relief.bank
        for (k in 0 until relief.columns * relief.rows) {
            val code = (((height[k] - CODE_FROM) / CODE_SPAN).coerceIn(0f, 1f) * 65535f + 0.5f).toInt()
            val sound = (relief.glow[k] * SOUND_CODES + 0.5f).toInt()
            val side = if (bank[k] >= 0.5f) 0xFF - SOUND_CODES + sound else SOUND_CODES - sound
            picture.pixels[k] = OPAQUE or ((code shr 8) shl 16) or ((code and 0xFF) shl 8) or side
        }
    }

    override fun DrawScope.drawFallback(state: VizRenderState) {
        ink.prepare(state.palette, shownLight())
        sizePaper(size.width, size.height)
        val stride = if (state.poolShare < 1f) 3 else 2
        march.draw(this, relief, ink, stride, paper)
    }

    override fun onReset() {
        strength.fill(0f)
        joined.fill(0f)
        slowLevel = 0f
        shove = 0f
        deep = 0f
        apartSeconds = 0f
        gathered = 1f
        push = 0f
        pushArc = 0f
        beat = 0f
        light = Float.NaN
        glow = Float.NaN
        formFrom = BAY
        formTo = BAY
        morph = 1f
        morphSeconds = 1f
        foldGrow.fill(0f)
        foldGoal.fill(0f)
        nextFold = 0
        relief.clearMusic()
        built = 0L
        uploaded = -1L
        uploadedTo = null
        inkScale = 1f
        shoreScale = 1f
        shadowScale = 1f
        usual.fill(0f)
        fresh.fill(0f)
        swell = 0f
        kickLight = 0f
        kickShown = 0f
        sinceKick = KICK_APART
        ringAge.fill(RING_SECONDS)
        ringForce.fill(0f)
        nextRing = 0
        ink.reset()
    }

    internal companion object {
        /** The bay's forms: a wide bay, a narrow cove and a shallow strait, in that order. */
        val FORMS = listOf("Bay", "Cove", "Strait")
        const val BAY = 0
        const val COVE = 1
        const val STRAIT = 2
        private val BAY_AT = floatArrayOf(0.62f, 0.78f, 0.45f)
        private val BAY_WIDTH = floatArrayOf(0.24f, 0.13f, 0.32f)
        private val BAY_DEPTH = floatArrayOf(0.11f, 0.14f, 0.05f)
        private const val BAY_GENE_START = 0.11f

        /** The look's own colours, from the reference: navy, cobalt, cream and vermilion. */
        private val LOOK = ArtistLook(
            background = PaperInk.NAVY, low = PaperInk.UP_LOW, mid = PaperInk.MARINE, high = PaperInk.UP_HIGH,
            cap = PaperInk.CREAM,
            materials = mapOf(
                "deep water" to PaperInk.DEEP, "water" to PaperInk.NAVY, "cream" to PaperInk.CREAM,
                "shore" to PaperInk.VERMILION, "lower bank" to PaperInk.LO_LOW,
            ),
        )

        // Band groups: F(x) = (x / 0.45)^0.8, attack 0.18 s and release 0.55 s.
        const val BAND_FULL = 0.45f
        const val ATTACK_SECONDS = 0.18f
        const val RELEASE_SECONDS = 0.55f

        /** The tallest a hill stands, in D, at full strength, relief and slow level. */
        const val HILL_MOST = 0.2f
        const val SIZE_FLOOR = 0.6f
        const val LEVEL_FULL = 0.6f
        const val LEVEL_SECONDS = 0.5f

        /** Saddles: joined in 0.45 s, apart in 0.9 s; a breakdown lowers the hills to this share. */
        const val JOIN_RISE = 0.45f
        const val JOIN_FALL = 0.9f
        const val APART_HEIGHT = 0.7f
        const val GATHER_SECONDS = 0.5f

        /** A low hit's push into the water, in D, and its recovery time constant. */
        const val PUSH_MOST = 0.035f
        const val PUSH_SECONDS = 0.167f

        /** The paper's light: a share it keeps in silence, and the curve of the slow level above it. */
        const val AMBIENT = 0.1f
        const val GLOW_POWER = 2.6f
        const val LIGHT_SECONDS = 0.5f

        /** How fast the land moves at full level, in radians a second: always, and more with its own part of the sound. */
        const val FLOW_LOW = 0.25f
        const val FLOW_LOW_HEARD = 0.45f
        const val FLOW_MID = 0.3f
        const val FLOW_MID_HEARD = 0.7f
        const val FLOW_HIGH = 0.4f
        const val FLOW_HIGH_HEARD = 1.6f
        const val SNAKE_PACE = 0.5f

        /** How far a kick shoves the big shapes, in radians, how fast they take it, and how bass deepens the bends. */
        const val SHOVE = 0.34f
        const val SHOVE_SECONDS = 0.09f
        const val DEEP_SECONDS = 0.25f
        const val BEND_HEARD = 0.2f

        /** What counts as new in a group's sound: its rise over a mean of this long, and a share of what is held. */
        const val USUAL_SECONDS = 0.9f
        const val FRESH_GAIN = 2.6f
        const val HELD_SHARE = 0.22f
        const val FRESH_RISE = 0.03f
        const val FRESH_FALL = 0.14f

        /** How much of a kick lights the red bank, and the least time between two such lights, in seconds. */
        const val KICK_SHARE = 1.2f
        const val KICK_APART = 0.36f

        /** How high a kick lifts the terraces it passes under, in D, and how it swells the shore's line. */
        const val SWELL_HEIGHT = 0.025f
        const val SWELL_SECONDS = 0.05f
        const val SHORE_SWELL = 0.55f

        /** The rings a kick sends over the water: how many at once, how long each lasts, and the least time between two. */
        const val RINGS = 3
        const val RING_SECONDS = 1.3f
        const val RING_APART = 0.3f
        const val RING_LIGHT = 0.5f

        /** The codes of blue that hold the sound's light on each bank. */
        private const val SOUND_CODES = 94

        /** Widths in D: the red shore, a plain lip, a cream lip, and the shadow's reach. */
        const val RED_WIDTH = 0.015f
        const val LIP_WIDTH = 0.004f
        const val CREAM_WIDTH = 0.005f
        const val SHADOW_REACH = 0.03f
        const val SHADOW_DARK = 0.65f
        const val LIT_WIDTH = 0.014f
        const val LIT_LIFT = 0.65f
        const val GRAIN = 0.07f

        /** How much a hit widens the ink and the shadows under reduced motion. */
        const val CALM_INK = 0.6f
        const val CALM_SHADOW = 0.8f

        /** The height code of the grid picture: sheets from -3 over a span of 20. */
        const val CODE_FROM = -3f
        const val CODE_SPAN = 20f

        private const val OPAQUE = -0x1000000

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)

        private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    }
}
