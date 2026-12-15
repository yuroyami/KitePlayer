package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.Generation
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Silk: one translucent dyed scarf from edge to edge on warm paper, whose folds carry each hit
 * across the cloth.
 *
 * Silk began as a port of "Silk" (codevember, day 21: "3D audio visualizer") by Matt DesLauriers,
 * and later carried the stage of Fluctus. The cloth is now this library's own, and keeps from the
 * port its seeded coordinate noise and the idea of the spectrum's past laid across a cloth.
 *
 * - Original: http://mattdesl.github.io/codevember/21.html
 * - Repository: https://github.com/mattdesl/codevember (src/21.js, src/shaders/21-line.vert,
 *   src/shaders/21-line.frag, src/gl/gl-line-3d.js)
 * - Licence: MIT, LICENSE.md: "Copyright (c) 2015 Matt DesLauriers"
 * - Year: 2015
 * - Also ported: Ashima simplex noise (MIT, Copyright (C) 2011 Ashima Arts), in [AshimaNoise].
 *   The page's gl-vignette-background 1.0.4 (MIT, Copyright (c) 2014 Matt DesLauriers) and
 *   glsl-hsl2rgb 1.1.0 (MIT, Copyright (c) 2015 Jam3) were ported too, and left with the strand.
 *
 * The scarf rises out of the lower left, tightens where it twists just right of the middle, and
 * opens into a fan at the upper right. Its shape comes from [SilkCloth] and its dye from
 * [SilkWeave]: thin cloth reads peach over the ivory paper, folds vermilion, and only overlaps and
 * grazing folds a dark claret. Fine threads run along it.
 *
 * The music moves the cloth, never a camera. The bands of the last three seconds lie across the
 * width and lift the surface a little. A low hit sends a crest from one hem to the other in 0.9
 * heard seconds. The mids widen the cloth and open its pleats, and a body hit deepens them for a
 * moment. The treble lights chosen threads. The level sets how dense the dye is, so a quiet passage
 * is thinner and paler. A drop unfurls the width, a breakdown gathers it, a morph changes the drape,
 * and a birth starts a crest from the far hem. Reduced motion holds the twist and shortens the
 * crests, and keeps the changes of the dye.
 */
internal class Silk : Layered(
    name = "Silk",
    bucket = VizEnergy.Calm,
    kit = Kit(seed = 2_115L, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f,
        shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f)),
), HasArtistLook {

    override val artistLook: ArtistLook = SilkWeave.LOOK

    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true
    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Bands, VizProperty.Shape),
        VizDrive(VizDriver.Mid, VizProperty.Shape),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        // The crest and the pleat.
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(1f)),
        VizDrive(VizDriver.BodyHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(0.5f)),
        // The width eases out and in, so both show a few frames after they land. On light paper the
        // ink share of the survey cannot see a width, so the width counts as the cloth's shape.
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(1f)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f, delaySeconds = 0.15f)),
        silence = VizSilence.Still,
    )

    private val drapeParam = VizParam("Drape", 0f, 1f, 0.6f)
    private val dyeParam = VizParam("Dye density", 0.5f, 1.6f, 1f)
    private val pleatParam = VizParam("Pleat depth", 0f, 2f, 1f)
    override val params: List<VizParam> = listOf(drapeParam, dyeParam, pleatParam)

    internal val cloth = SilkCloth()
    internal val rows = SilkRows()
    internal val crests = SilkCrests()
    internal val pose = SilkPose()
    private val stage = SilkStage()
    private val weave = SilkWeave()
    private val projector = BandProjector()
    private val columns = FloatArray(SilkRows.COLUMNS)
    private val smoothed = FloatArray(SilkRows.COLUMNS)

    private val mesh = TriangleMesh(
        maxVertices = SilkCloth.ALONG * SilkCloth.ACROSS,
        maxIndices = (SilkCloth.ALONG - 1) * (SilkCloth.ACROSS - 1) * 6,
    )
    private val threads = TriangleMesh(
        maxVertices = MOST_THREADS * THREAD_SAMPLES * 2,
        maxIndices = MOST_THREADS * (THREAD_SAMPLES - 1) * 6,
    )
    /** Each corner's optical depth for the frame being drawn. */
    private val depth = FloatArray(SilkCloth.ALONG * SilkCloth.ACROSS)

    // What the music has set, eased on heard time.
    private var mid = 0f
    private var level = 0f
    private var treble = 0f
    private var pleatHit = 0f
    private var widthScale = 1f
    private var unfurlHold = 0f
    private var gathered = false
    private var birthFromLow = false
    private var light = Float.NaN

    // The forms: the one shown before the morph, the one it moves to, and how far it has gone.
    private var formFrom = DRIFT
    private var formTo = DRIFT
    private var morph = 1f
    private var morphSeconds = 1f

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    override val forms: FormReadout
        get() = FormReadout(FORMS[if (morph < 0.5f) formFrom else formTo], evolution.morphs, evolution.births)

    internal val widthValue: Float get() = widthScale
    internal val twistValue: Float get() = pose.twistPhase
    internal val morphValue: Float get() = morph

    /** How dense the dye is now, the level and the Dye density control together. */
    internal val density: Float get() = dyeParam.value * (DENSITY_FLOOR + (1f - DENSITY_FLOOR) * SilkCloth.f(level, LEVEL_FULL))

    /** Starts a morph to [form], as the music's own morph does. */
    internal fun morphTo(form: Int) {
        formFrom = if (morph < 0.5f) formFrom else formTo
        formTo = form
        morph = 0f
        morphSeconds = gestures.cycleSeconds.coerceAtLeast(0.5f) * (2f + 2f * random.next())
    }

    /** A new crest from a hem, as the music's own birth does; the hems take turns. */
    internal fun birth() {
        birthFromLow = !birthFromLow
        crests.add(BIRTH_CREST, fromLow = birthFromLow)
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        val motion = state.motionScale.coerceIn(0f, 1f)
        val cycle = gestures.cycleSeconds.coerceAtLeast(0.5f)

        // A seek, a new analysis or a jump back clears the past before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped) {
            rows.clear()
            crests.clear()
            pleatHit = 0f
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        // The bands onto the cloth's places along its length, smoothed with their neighbours.
        projector.project(frame.bands, columns)
        for (c in columns.indices) {
            val left = columns[max(c - 1, 0)]
            val right = columns[minOf(c + 1, columns.size - 1)]
            smoothed[c] = 0.25f * left + 0.5f * columns[c] + 0.25f * right
        }
        rows.push(smoothed, step)

        mid += (frame.mid - mid) * ease(step, MID_SECONDS)
        level += (frame.level - level) * ease(step, LEVEL_SECONDS)
        treble += (frame.treble - treble) * ease(step, TREBLE_SECONDS)

        crests.advance(step)
        if (gestures.kick > 0f) crests.add(gestures.kick, fromLow = true)
        pleatHit *= exp(-step / PLEAT_SECONDS)
        if (gestures.snare > 0f) pleatHit = max(pleatHit, gestures.snare)

        // One frame can carry several structure events, so they are read in one chain.
        if (evolution.bloom) {
            gathered = false
            unfurlHold = cycle
        } else if (evolution.collapse) {
            gathered = true
        } else if (evolution.morph) {
            morphTo((formTo + 1) % FORMS.size)
        }
        if (evolution.birth) birth()
        if (!evolution.collapse && gathered && (gestures.turn || gestures.surge)) gathered = false
        unfurlHold = (unfurlHold - step).coerceAtLeast(0f)
        val wanted = when {
            gathered -> GATHERED
            unfurlHold > 0f -> UNFURLED
            else -> 1f
        }
        widthScale += (wanted - widthScale) * ease(step, WIDTH_SECONDS)
        morph = (morph + step / morphSeconds).coerceAtMost(1f)

        // The twist moves on integrated drive and holds under reduced motion.
        pose.twistPhase += step * (TWIST_REST + TWIST_DRIVE * state.drive) * motion
        val midF = SilkCloth.f(mid, 0.55f)
        pose.pleatPhase += step * (PLEAT_TRAVEL * (0.3f + midF)) * motion
        pose.drift += step * DRIFT_RATE * motion
        pose.mid = midF
        pose.pleatDepth = pleatParam.value * (0.35f + 0.65f * midF + PLEAT_HIT * pleatHit)
        pose.widthScale = widthScale
        pose.drape = drapeParam.value
        pose.reach = 0.5f + 0.5f * motion
        pose.crestScale = 0.4f + 0.6f * motion
        val eased = morph * morph * (3f - 2f * morph)
        pose.tension = mix(TENSION[formFrom], TENSION[formTo], eased)
        pose.foldAt = mix(FOLD_AT[formFrom], FOLD_AT[formTo], eased)
        pose.broadside = mix(BROADSIDE[formFrom], BROADSIDE[formTo], eased)

        // The light eases toward what the guard allows, so the paper never flickers with it.
        val allowed = state.lightScale.coerceIn(0f, 1f)
        light = if (light.isNaN()) allowed else light + (allowed - light) * (1f - exp(-state.deltaSeconds / LIGHT_SECONDS))
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        weave.prepare(state.palette, if (light.isNaN()) state.lightScale else light)
        drawRect(weave.paperColour)
        val wide = size.width
        val tall = size.height
        if (wide <= 0f || tall <= 0f) return
        val low = state.poolShare < 1f
        cloth.detail(low)
        cloth.build(wide, tall, pose, rows, crests, stage, NOISE_SEED)
        val along = cloth.along
        val across = cloth.across
        val dense = density
        // The level also sets how much light the dye stops, so a quiet passage lets more paper through.
        val sheer = SHEER_FLOOR + (1f - SHEER_FLOOR) * SilkCloth.f(level, LEVEL_FULL)
        for (i in 0 until along) {
            // The fan spreads the same cloth wider, so it is thinner and lighter there.
            val thickness = THICKNESS / (1f + SilkCloth.FAN * cloth.s(i).let { it * it * it })
            for (j in 0 until across) {
                val k = cloth.index(i, j)
                depth[k] = SilkWeave.opticalDepth(thickness, dense, cloth.facing[k])
            }
        }

        // The warm wash, then the claret wash, each one mesh over the whole cloth.
        for (pass in 0..1) {
            mesh.clear()
            for (i in 0 until along) for (j in 0 until across) {
                val k = cloth.index(i, j)
                val hem = if (j == 0 || j == across - 1) HEM else 1f
                val d = depth[k]
                val colour = if (pass == 0) weave.wash(d, SilkWeave.washAlpha(d) * hem * sheer)
                    else weave.deep(SilkWeave.deepAlpha(d) * hem * sheer)
                mesh.vertex(cloth.sx[k], cloth.sy[k], colour)
            }
            for (i in 0 until along - 1) for (j in 0 until across - 1) {
                val a = cloth.index(i, j)
                mesh.quad(a, a + 1, a + 1 + across, a + across)
            }
            drawMesh(mesh)
        }
        drawThreads(if (low) FEW_THREADS else threadCount(size.minDimension))
    }

    /** Fine threads along constant width, which fade into a smooth weave where they crowd under two pixels. */
    private fun DrawScope.drawThreads(count: Int) {
        threads.clear()
        val along = cloth.along
        val across = cloth.across
        val stride = max(1, (along - 1) / (THREAD_SAMPLES - 1))
        val glintLift = GLINT_TREBLE * SilkCloth.f(treble, 0.45f)
        for (n in 0 until count) {
            val t = -1f + 2f * (n + 0.5f + 0.35f * jitter(n)) / count
            val at = (t + 1f) * 0.5f * (across - 1)
            val j0 = at.toInt().coerceIn(0, across - 2)
            val share = at - j0
            val glint = n % GLINT_EVERY == GLINT_EVERY / 2
            var before = -1
            var i = 0
            while (i < along) {
                val a = cloth.index(i, j0)
                val x = cloth.sx[a] + (cloth.sx[a + 1] - cloth.sx[a]) * share
                val y = cloth.sy[a] + (cloth.sy[a + 1] - cloth.sy[a]) * share
                // Across the thread: the width direction on screen, a pixel wide in all.
                var ox = cloth.sx[a + 1] - cloth.sx[a]
                var oy = cloth.sy[a + 1] - cloth.sy[a]
                val ol = sqrt(ox * ox + oy * oy)
                if (ol > 1e-4f) { ox = ox / ol * 0.5f; oy = oy / ol * 0.5f } else { ox = 0f; oy = 0.5f }
                val spacing = cloth.threadSpacing(i, j0, count)
                val crowd = SilkWeave.smooth(1.2f, 2.5f, spacing)
                val facing = cloth.facing[a]
                val colour = if (glint) weave.glint(crowd * (GLINT_BASE + glintLift) * (0.4f + 0.6f * (1f - facing)))
                    else weave.thread(crowd * THREAD_ALPHA * (0.5f + 0.5f * SilkWeave.washAlpha(depth[a]) / SilkWeave.WASH_MOST))
                val v = threads.vertex(x - ox, y - oy, colour)
                threads.vertex(x + ox, y + oy, colour)
                if (before >= 0 && v >= 0) threads.quad(before, v, v + 1, before + 1)
                before = v
                if (i == along - 1) break
                i = minOf(i + stride, along - 1)
            }
        }
        drawMesh(threads)
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    override fun onReset() {
        rows.clear()
        crests.clear()
        mid = 0f
        level = 0f
        treble = 0f
        pleatHit = 0f
        widthScale = 1f
        unfurlHold = 0f
        gathered = false
        birthFromLow = false
        light = Float.NaN
        formFrom = DRIFT
        formTo = DRIFT
        morph = 1f
        morphSeconds = 1f
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
        pose.twistPhase = 0f
        pose.pleatPhase = 0f
        pose.drift = 0f
        weave.reset()
    }

    internal companion object {
        /** The drapes the music moves through in turn; the drawing opens on Drift. */
        val FORMS = listOf("Drift", "Billow", "Furl")
        const val DRIFT = 0
        const val BILLOW = 1
        const val FURL = 2
        private val TENSION = floatArrayOf(0f, 0.05f, -0.04f)
        private val FOLD_AT = floatArrayOf(0.4f, 0.62f, 0.25f)
        private val BROADSIDE = floatArrayOf(-0.24f, 0f, -0.42f)

        /** The cloth's thickness in units of optical depth, as seen straight on. *Judgement.* */
        const val THICKNESS = 1.7f

        /** How much of the dye a silent level still shows: a quiet passage is paler, never gone. */
        const val DENSITY_FLOOR = 0.45f

        /** How much of the dye's cover a silent level keeps. */
        const val SHEER_FLOOR = 0.7f

        /** The level at which the dye is at its densest. */
        const val LEVEL_FULL = 0.9f

        /** The hems carry less dye, so the edge reads soft. */
        const val HEM = 0.45f

        const val MID_SECONDS = 0.25f
        const val LEVEL_SECONDS = 0.3f
        const val TREBLE_SECONDS = 0.2f
        const val WIDTH_SECONDS = 0.5f
        const val LIGHT_SECONDS = 0.4f

        /** A body hit's pleat settles in about 0.45 s. */
        const val PLEAT_SECONDS = 0.15f
        const val PLEAT_HIT = 1.2f
        const val PLEAT_TRAVEL = 0.9f

        const val UNFURLED = 1.22f
        const val GATHERED = 0.72f
        const val BIRTH_CREST = 0.7f

        // The twist's pace in radians of phase a heard second, at rest and at full drive.
        const val TWIST_REST = 0.05f
        const val TWIST_DRIVE = 0.3f
        const val DRIFT_RATE = 0.08f

        const val MOST_THREADS = 140
        const val FEW_THREADS = 40
        const val THREAD_SAMPLES = 65
        const val THREAD_ALPHA = 0.12f
        const val GLINT_EVERY = 6
        const val GLINT_BASE = 0.12f
        const val GLINT_TREBLE = 0.5f

        private const val NOISE_SEED = 21.5f
        private const val SEEK_MICROS = 250_000L

        /** Threads for a view whose short side is [shortest] pixels: one per three pixels, 40 to 140. */
        fun threadCount(shortest: Float): Int = (shortest / 3f).toInt().coerceIn(FEW_THREADS, MOST_THREADS)

        private fun jitter(n: Int): Float {
            val x = kotlin.math.sin(n * 12.9898f) * 43758.547f
            return (x - kotlin.math.floor(x)) * 2f - 1f
        }

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)

        private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    }
}
