package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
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
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Iris: a perfectly round black pupil in a dense field of fibre tissue that dilates on a kick.
 *
 * Round the pupil sit a dark amber furrow, a torn golden collar and a field of interlaced mineral
 * threads that turn petrol blue toward the outside. The outer ring lies beyond the view. A low hit
 * opens the pupil at once from a quarter of D across to about 0.45 D, and it relaxes over about a
 * third of a second; the bass holds it a little wider. The tissue moves with it: the inner bundles
 * compress and the outer texture stays (see [IrisStroma]).
 *
 * Each group of bands owns a fixed sector of the iris, the lows just clockwise of a quiet gap at
 * the top and the highs just before it. A group's energy closes up the fibres of its sector and
 * raises the gold near the pupil. The level is the light. A breakdown pulls the warmth back, and a
 * drop, or the first section after a breakdown, sends one warm front out from the pupil. A morph
 * turns the collar from a crown of peaks to a torn edge and back, and a birth reveals a dormant
 * braided bundle. Nothing moves the view.
 *
 * The drawing was once a port of Iris, one of the seven visualisers of Vissonance by Tariq Soliman
 * (#195). Page https://tariqksoliman.github.io/Vissonance/, repository
 * https://github.com/tariqksoliman/Vissonance (`scripts/visualizers/Iris.js`). Licence as found:
 * MIT, "Copyright (c) 2020 Tariq Soliman". Its later rings came from the Wavy Spiral of "Audible
 * Visuals" by Sonia Boller (https://github.com/soniaboller/audible-visuals, Apache License 2.0 text),
 * and its petals from this library's Kaleidoscope. The redraw keeps the name, the idea of an eye
 * whose pupil answers the kick, and these credits; no code of the ports remains.
 */
internal class Iris : Layered(
    name = "Iris",
    bucket = VizEnergy.Mid,
    kit = Kit(
        seed = 1_207L,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 1_207),
    ),
), HasArtistLook {

    override val artistLook: ArtistLook = IrisPaint.LOOK

    override val mapping: VizMapping by mappingOf(
        // A low hit opens the pupil at once and it relaxes over about a third of a second; the bass holds it wider.
        VizDrive(VizDriver.LowHit, VizProperty.Size, VizCurve.Scaled, VizResponse.envelope(HIT_SETTLE)),
        VizDrive(VizDriver.Bass, VizProperty.Size),
        // Each group of bands closes up the fibres of its own sector and raises the gold there.
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        // A breakdown pulls the warmth back; a drop sends a warm front out from the pupil.
        VizDrive(VizDriver.Breakdown, VizProperty.Colour, VizCurve.Discrete, VizResponse.envelope(COOL_SECONDS)),
        VizDrive(VizDriver.Drop, VizProperty.Colour, VizCurve.Discrete, VizResponse.lifetime(FRONT_SECONDS)),
        silence = VizSilence.Still,
    )

    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f

    private val dilationParam = VizParam("Dilation", 0f, 1.4f, 1f)
    private val reliefParam = VizParam("Fibre relief", 0f, 2f, 1f)
    private val oxidationParam = VizParam("Oxidation", 0f, 1f, 0.5f)
    override val params: List<VizParam> = listOf(dilationParam, reliefParam, oxidationParam)

    private val paint = IrisPaint()
    private val tissue = IrisTissue()
    internal val drive = IrisDrive()
    private val projector = BandProjector()
    private val groups = FloatArray(IrisStroma.SECTORS)

    /** The low hit envelope: decays with a time constant of [HIT_TAU] and takes the new hit's strength at once. */
    internal var hit = 0f
        private set

    private var light = Float.NaN
    private var allowed = 1f
    private var motion = 1f

    // The colour story: the warmth eases back on a breakdown; a front runs out on the return.
    private var cooled = false
    private var frontAge = -1f
    private var innerAge = -1f
    private var morphAim = 0f
    private var braidAim = FloatArray(IrisStroma.DORMANT)
    private var nextBraid = 0

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    override val forms: FormReadout get() = FormReadout(FORMS[if (drive.morph < 0.5f) 0 else 1], evolution.morphs, evolution.births)

    /** The pupil's diameter in D units, as last advanced. */
    internal val pupilDiameter: Float get() = drive.pupil * 2f

    /** A morph: the collar turns to the other corrugation. */
    internal fun morph() {
        morphAim = if (morphAim < 0.5f) 1f else 0f
    }

    /** A birth: the next dormant braided bundle comes out. */
    internal fun birth() {
        if (nextBraid < IrisStroma.DORMANT) braidAim[nextBraid++] = 1f
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        motion = state.motionScale.coerceIn(0f, 1f)

        // A seek, a new analysis or a jump back clears what the past left before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        val reset = frame.events?.reset == true
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped || reset) {
            clearPast()
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        // hit(k, 0.117): decay in heard time, then take the new hit at once. Reduced motion limits the dilation.
        hit *= exp(-step / HIT_TAU)
        if (!reset && gestures.kick > 0f) hit = maxOf(hit, gestures.kick * (0.4f + 0.6f * motion))
        drive.pupil = IrisStroma.pupilOf(f(frame.bass, BASS_FULL), hit, dilationParam.value)

        projector.project(frame.bands, groups)
        for (k in 0 until IrisStroma.SECTORS) {
            val target = f(groups[k], BAND_FULL)
            drive.sector[k] += (target - drive.sector[k]) * ease(step, BAND_SECONDS)
        }

        // One structure event a frame: a drop or a return after a breakdown sends the front, a breakdown cools.
        if (gestures.drop || (gestures.section && cooled)) startFront()
        else if (gestures.breakdown) {
            cooled = true
            frontAge = -1f
            innerAge = -1f
        }
        if (evolution.morph) morph()
        if (evolution.birth) birth()

        val reach = cornerReach()
        if (frontAge >= 0f) {
            frontAge += step
            drive.front = FRONT_FROM + (reach - FRONT_FROM) * (frontAge / FRONT_SECONDS)
            if (frontAge >= FRONT_SECONDS) {
                frontAge = -1f
                drive.front = -1f
                drive.warmth = 1f
            }
        } else drive.front = -1f
        if (innerAge >= 0f) {
            innerAge += step
            drive.inner = (innerAge / FRONT_SECONDS).coerceIn(0f, 1f)
            if (innerAge >= FRONT_SECONDS) {
                innerAge = -1f
                drive.inner = 0f
                drive.warmth = 1f
            }
        } else drive.inner = 0f
        if (cooled) drive.warmth += (COOL_WARMTH - drive.warmth) * ease(step, COOL_SECONDS / 3f)

        drive.morph += (morphAim - drive.morph) * ease(step, MORPH_SECONDS / 3f)
        if (kotlin.math.abs(morphAim - drive.morph) < 0.002f) drive.morph = morphAim
        for (k in 0 until IrisStroma.DORMANT) drive.braid[k] += (braidAim[k] - drive.braid[k]) * ease(step, BRAID_SECONDS / 3f)
        drive.relief = reliefParam.value
        drive.oxidation = oxidationParam.value

        // The light eases on the wall clock, so it settles in a pause and a silence alike.
        allowed = state.lightScale.coerceIn(0f, 1f)
        val wanted = lightFor(state.energy)
        light = if (light.isNaN()) wanted else light + (wanted - light) * ease(state.deltaSeconds, LIGHT_SECONDS)
        drive.lift = light * allowed
        drive.ambient = AMBIENT * allowed

        placeAnchors()
    }

    private fun startFront() {
        cooled = false
        if (motion < 0.5f) {
            innerAge = 0f
            frontAge = -1f
        } else {
            frontAge = 0f
            innerAge = -1f
        }
    }

    /** The farthest corner's distance from the middle, in D units. */
    private fun cornerReach(): Float {
        val aspect = kit.aspect
        val w = if (aspect >= 1f) aspect else 1f
        val h = if (aspect >= 1f) 1f else 1f / aspect
        return sqrt(w * w + h * h) * 0.5f
    }

    /** The lit edge of the pupil, toward the key light, and the collar where the strongest group sits. */
    private fun placeAnchors() {
        val aspect = kit.aspect
        val sx = if (aspect >= 1f) 1f / aspect else 1f
        val sy = if (aspect >= 1f) 1f else aspect
        val r = drive.pupil
        kit.place(0, 0.5f - 0.62f * r * sx, 0.5f - 0.78f * r * sy, parallax = 0f)
        var best = 0
        for (k in 1 until IrisStroma.SECTORS) if (drive.sector[k] > drive.sector[best]) best = k
        val turn = IrisStroma.sectorCentre(best)
        val collar = IrisStroma.radiusOf(IrisStroma.collarEdge(turn, drive.morph), drive.pupil)
        val angle = 2f * kotlin.math.PI.toFloat() * turn
        kit.place(1, 0.5f + kotlin.math.sin(angle) * collar * sx, 0.5f - kotlin.math.cos(angle) * collar * sy, parallax = 0f)
    }

    private fun clearPast() {
        hit = 0f
        frontAge = -1f
        innerAge = -1f
        drive.front = -1f
        drive.inner = 0f
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        if (size.width <= 0f || size.height <= 0f) return
        paint.prepare(state.palette)
        val low = state.poolShare < 1f || minOf(size.width, size.height) < TILE_SIDE
        drawRect(Color(paint.crevice[0].let { IrisPaint.encode(it * (drive.ambient + drive.lift)) } / 255f,
            IrisPaint.encode(paint.crevice[1] * (drive.ambient + drive.lift)) / 255f,
            IrisPaint.encode(paint.crevice[2] * (drive.ambient + drive.lift)) / 255f))
        with(tissue) { drawTissue(paint, drive, low) }
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    override fun onReset() {
        clearPast()
        light = Float.NaN
        allowed = 1f
        motion = 1f
        cooled = false
        drive.warmth = 1f
        drive.pupil = IrisStroma.PUPIL_REST
        drive.sector.fill(0f)
        drive.morph = 0f
        drive.braid.fill(0f)
        morphAim = 0f
        braidAim.fill(0f)
        nextBraid = 0
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
        paint.reset()
        tissue.forget()
    }

    internal companion object {
        val FORMS = listOf("Crown", "Torn")

        /** The hit envelope's time constant: it settles in 0.35 s. */
        const val HIT_TAU = 0.117f
        const val HIT_SETTLE = 0.35f

        /**
         * Full scales for F(x, k) = sat(x / k)^0.8. The bass knee sits at 0.9, not 0.56: at 0.56 an
         * ordinary bass of 0.5 already held the pupil near its widest, so the bass could not move it.
         */
        const val BASS_FULL = 0.9f
        const val BAND_FULL = 0.45f
        const val BAND_SECONDS = 0.12f

        const val LIGHT_SECONDS = 0.3f
        const val AMBIENT = 0.1f

        /** A breakdown cools the tissue to this much warmth over [COOL_SECONDS]. */
        const val COOL_WARMTH = 0.3f
        const val COOL_SECONDS = 0.64f

        /** The warm front: from 0.13 D to the far corner in [FRONT_SECONDS]. */
        const val FRONT_FROM = 0.13f
        const val FRONT_SECONDS = 1.05f

        const val MORPH_SECONDS = 1.5f
        const val BRAID_SECONDS = 2f
        const val SEEK_MICROS = 250_000L

        /** A view whose shorter side is under this many pixels is drawn as a tile. */
        const val TILE_SIDE = 120f

        /** F(x, k) = sat(x / k)^0.8, a fixed full scale and never the song's own. */
        fun f(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)
    }
}
