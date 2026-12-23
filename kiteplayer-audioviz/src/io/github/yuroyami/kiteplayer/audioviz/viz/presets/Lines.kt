package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.DisplayStep
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.SongJump
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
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
import io.github.yuroyami.kiteplayer.audioviz.viz.linearScale
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Lines: a fixed stack of ivory ridges on black, where a nearer ridge hides the ones behind it.
 *
 * Lines began as a port of "Lines" by Silvio Paganini (FLUUUID) and is now this library's own
 * drawing. It keeps from the port the stack of white lines on black and the cover art the page
 * named as its inspiration.
 *
 * - Title: Lines
 * - Author: Silvio Paganini (@silviopaganini), for the FLUUUID collective
 * - URL: https://labs.fluuu.id/lines/
 * - Repository: https://github.com/fluuuid/labs, folder `lines/`
 * - Licence as found: ISC declared in package.json, no license file
 * - Year: 2015
 * - The page names the cover art of Joy Division's Unknown Pleasures as its inspiration.
 *
 * The nearest row is the music now and each row behind it is the music a little earlier, up to
 * 1.2 heard seconds at the back. So a hit shows as one clean ridge that moves back through the
 * stack. [RidgeShaper] lays the bands across the view, the lows to the left of the middle and the
 * highs to the right, with level ends. [RidgeHistory] keeps the profiles of the last 1.2 s, and
 * [RidgeOcclusion] removes every line a nearer ridge hides. The view never moves: there is no
 * camera, tunnel, zoom, fan or mirror.
 *
 * A low hit adds a bounded bump on the left of the middle and a body hit one in the middle, both
 * stored with the sound. The level sets how bright the lines are. A morph or a drop changes the
 * width of the broad shoulder under each peak (Narrow and Broad), and a birth slowly adds harmonics
 * from the band an octave below. Reduced motion lowers the heights and the stagger and keeps the
 * history.
 */
internal class Lines : Visualization, HasArtistLook {

    override val name: String = "Lines"
    override val bucket: VizEnergy = VizEnergy.Calm
    override val post: PostSpec = PostSpec.Off
    override val artistLook: ArtistLook = RidgeInk.LOOK

    override val mapping: VizMapping = VizMapping(
        drives = listOf(
            VizDrive(VizDriver.Bands, VizProperty.Shape),
            // A hit is a bump stored with the sound, so it travels back with its row. It swells in
            // over HIT_RISE, so it shows within HIT_SHOWS.
            VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(DELAY, delaySeconds = HIT_SHOWS)),
            VizDrive(VizDriver.BodyHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(DELAY, delaySeconds = HIT_SHOWS)),
            // Taller ridges hide more lines, so the level shows as light rather than as ink.
            VizDrive(VizDriver.Level, VizProperty.Brightness),
            // A drop turns the shoulder to its other width, which shows within half a second.
            VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(1f, delaySeconds = 0.5f)),
        ),
        silence = VizSilence.Still,
    )

    private val shoulderParam = VizParam("Shoulder", 0f, 0.6f, RidgeShaper.SHOULDER)
    private val reliefParam = VizParam("Relief", 0.5f, 1.5f, 1f)
    private val wakeParam = VizParam("Wake", 0.4f, 1f, 1f)
    override val params: List<VizParam> = listOf(shoulderParam, reliefParam, wakeParam)

    private val step = DisplayStep()
    private val gestures = Gestures()
    private val evolution = Evolution()

    private val projector = BandProjector()
    private val shaper = RidgeShaper()
    internal val history = RidgeHistory()
    private val occlusion = RidgeOcclusion()
    private val ink = RidgeInk()

    private val bands = FloatArray(BANDS)
    private val standing = FloatArray(BANDS)
    private val input = FloatArray(RidgeShaper.SITES)
    private val accent = FloatArray(RidgeShaper.SITES)
    private val profile = FloatArray(RidgeShaper.SITES)
    private val slope = FloatArray(RidgeShaper.SITES)
    private val xs = FloatArray(RidgeOcclusion.MOST_VERTICES)
    private val ys = FloatArray(RidgeOcclusion.MOST_VERTICES)
    private val paths = Array(RidgeInk.MOST_ROWS) { Path() }
    private var stroke = Stroke(1f)

    // The forms: the shoulder's width moves from one to the other over a few cycles.
    private var formTo = NARROW
    private var broad = 0f
    private var morphSeconds = 1f

    // The share of the octave below that a birth has added, and where it is heading.
    private var harmonics = 0f
    private var harmonicsTarget = 0f

    // What the last frame was, to see a seek.
    private val jump = SongJump()

    // The bumps of the last hits, falling over HIT_FALL.
    private var kick = 0f
    private var snare = 0f

    // The line light the level asks for, followed slowly.
    private var glow = GLOW_REST

    // The reduced-motion share of the last step.
    private var motion = 1f

    /** How many rows the last frame drew. */
    internal var rowsDrawn = 0
        private set

    /** How many visible pieces the last frame drew, over all rows. */
    internal var piecesDrawn = 0
        private set

    /** How far the shoulder has gone from the narrow form to the broad one, 0 to 1. */
    internal val broadValue: Float get() = broad

    /** The line light the level has reached, [GLOW_REST] to 1. */
    internal val glowValue: Float get() = glow

    /** The share of the octave below that births have added. */
    internal val harmonicsValue: Float get() = harmonics

    override val forms: FormReadout get() = FormReadout(FORMS[if (broad < 0.5f) NARROW else BROAD], evolution.morphs, evolution.births)

    override fun DrawScope.draw(state: VizRenderState) {
        advance(state)
        ink.prepare(state.palette, state.linearScale, glow, rowsFor(size.width, size.height))
        drawRect(ink.ground)
    }

    override fun DrawScope.drawFront(state: VizRenderState) {
        advance(state)
        val wide = size.width
        val tall = size.height
        if (wide <= 1f || tall <= 1f) return
        val rows = rowsFor(wide, tall)
        ink.prepare(state.palette, state.linearScale, glow, rows)
        val width = strokeFor(wide, tall)
        if (stroke.width != width) stroke = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val vertices = verticesFor(wide, state.poolShare < 1f)
        for (v in 0 until vertices) xs[v] = wide * v / (vertices - 1f)
        val portrait = tall > wide
        val top = if (portrait) PORTRAIT_TOP * tall else 0f
        val span = if (portrait) PORTRAIT_SPAN * tall else tall
        val lift = HEIGHT_REST + (1f - HEIGHT_REST) * motion
        val stagger = SHEAR * (STAGGER_REST + (1f - STAGGER_REST) * motion)
        val oldest = min(DELAY * wakeParam.value, history.span)
        occlusion.begin(vertices)
        piecesDrawn = 0
        // From the nearest row to the farthest, so each row is tested against what stands in front.
        for (j in 0 until rows) {
            val a = if (rows > 1) j / (rows - 1f) else 0f
            history.profileAt(oldest * a, profile)
            slopes(profile, slope)
            val base = BASE_NEAR - BASE_RISE * a
            val reach = REACH_NEAR + REACH_RISE * a
            for (v in 0 until vertices) {
                val x = v / (vertices - 1f)
                val h = clamp(sample(profile, slope, x - stagger * (a - STAGGER_CENTRE))) * RidgeShaper.window(x) * lift
                ys[v] = top + span * (base - reach * h)
            }
            val path = paths[j]
            path.reset()
            occlusion.emit(xs, ys, width / 2f, path)
            piecesDrawn += occlusion.pieces
            drawPath(path, ink.row(j), style = stroke)
        }
        rowsDrawn = rows
    }

    private fun advance(state: VizRenderState) {
        jump.follow(state.frame) { reset() }
        val dt = step.of(state) ?: return
        gestures.update(state)
        evolution.update(state, gestures)
        val frame = state.frame
        val heard = dt * frame.audible
        motion = state.motionScale.coerceIn(0f, 1f)

        // A morph moves the shoulder to the other width; a birth adds more of the octave below.
        val cycle = gestures.cycleSeconds.coerceAtLeast(0.5f)
        if (evolution.morph || evolution.bloom) {
            formTo = if (formTo == NARROW) BROAD else NARROW
            morphSeconds = MORPH_CYCLES * cycle
        }
        if (evolution.birth) harmonicsTarget = if (harmonicsTarget >= 1f) 0f else harmonicsTarget + 0.5f
        val target = if (formTo == BROAD) 1f else 0f
        val reach = heard / morphSeconds
        broad += (target - broad).coerceIn(-reach, reach)
        val grow = heard / (BIRTH_CYCLES * cycle)
        harmonics += (harmonicsTarget - harmonics).coerceIn(-grow, grow)

        projector.project(frame.bands, bands)
        // A row keeps its shape as it travels back, so notes cut short would send rows of peaks and rows
        // of flat water through each place in turn. The peaks come down slowly instead (#1456).
        val keep = exp(-heard / STAND_SECONDS)
        for (b in 0 until BANDS) {
            standing[b] = maxOf(bands[b], standing[b] * keep)
        }
        shaper.shape(standing, input, shoulderParam.value, broad, harmonics, reliefParam.value)
        // The level sets the line light, slowly so that a hit never flashes it.
        val loud = GLOW_REST + (1f - GLOW_REST) * ((frame.level - LEVEL_QUIET) / (LEVEL_FULL - LEVEL_QUIET)).coerceIn(0f, 1f)
        glow += (loud - glow) * (1f - exp(-heard / GLOW_SECONDS))
        // The hits add bounded bumps stored with the sound, at once rather than through the smoothing.
        // Each bump swells and falls slowly, so a hit reads as one swell rather than a flicker.
        kick = swell(kick, gestures.kick.coerceIn(0f, 1f), heard)
        snare = swell(snare, gestures.snare.coerceIn(0f, 1f), heard)
        for (s in 0 until RidgeShaper.SITES) {
            val x = RidgeShaper.siteX(s)
            accent[s] = LOW_BUMP * kick * RidgeShaper.g(x - LOW_AT, LOW_WIDTH) +
                BODY_BUMP * snare * RidgeShaper.g(x - BODY_AT, BODY_WIDTH)
        }
        history.push(input, heard, accent)
    }

    private fun swell(now: Float, hit: Float, seconds: Float): Float =
        if (hit > now) now + (hit - now) * (1f - exp(-seconds / HIT_RISE)) else now * exp(-seconds / HIT_FALL)

    override fun reset() {
        step.reset()
        gestures.reset()
        evolution.reset()
        history.clear()
        standing.fill(0f)
        ink.reset()
        formTo = NARROW
        broad = 0f
        morphSeconds = 1f
        harmonics = 0f
        harmonicsTarget = 0f
        glow = GLOW_REST
        kick = 0f
        snare = 0f
        jump.reset()
        motion = 1f
        rowsDrawn = 0
        piecesDrawn = 0
    }

    internal companion object {
        val FORMS = listOf("Narrow", "Broad")
        const val NARROW = 0
        const val BROAD = 1

        /** The analyser bands the profile reads. */
        const val BANDS = 48

        /** The age of the farthest row, in heard seconds. */
        const val DELAY = 1.2f

        /** The near row's rest line, how much higher the far row rests, and how tall a full ridge is. */
        const val BASE_NEAR = 0.87f
        const val BASE_RISE = 0.40f
        const val REACH_NEAR = 0.21f
        const val REACH_RISE = 0.14f

        /**
         * The receding stagger: each row's profile sits further right the farther back it is, by this
         * share of the width over the whole stack. The row at [STAGGER_CENTRE] of the depth stays put.
         */
        const val SHEAR = 0.06f
        const val STAGGER_CENTRE = 0.75f

        /** A phone draws the stack in the middle half of its height. */
        const val PORTRAIT_TOP = 0.25f - 0.5f * 0.10f / 0.80f
        const val PORTRAIT_SPAN = 0.5f / 0.80f

        /** Reduced motion keeps this share of the heights and of the stagger. */
        const val HEIGHT_REST = 0.65f
        const val STAGGER_REST = 0.4f

        /** The line light at rest, the levels of rest and of full light, and how slowly the light follows. */
        const val GLOW_REST = 0.55f
        const val LEVEL_QUIET = 0.45f
        const val LEVEL_FULL = 0.95f
        const val GLOW_SECONDS = 0.6f

        /** How slowly a peak comes down once its band has gone, in heard seconds. */
        const val STAND_SECONDS = 0.3f

        /** How quickly a hit's bump rises and how slowly it falls, in seconds. */
        const val HIT_RISE = 0.05f
        const val HIT_SHOWS = 0.1f
        const val HIT_FALL = 0.35f

        /** The bumps of a low hit and a body hit: height, centre and width. */
        const val LOW_BUMP = 0.18f
        const val LOW_AT = 0.32f
        const val LOW_WIDTH = 0.16f
        const val BODY_BUMP = 0.15f
        const val BODY_AT = 0.52f
        const val BODY_WIDTH = 0.13f

        /** A morph takes this many cycles, and a birth's harmonics grow in over this many. */
        const val MORPH_CYCLES = 3f
        const val BIRTH_CYCLES = 4f

        /** A jump back of more than this is a seek. */

        /** The reference stack, and the most rows a phone draws. */
        const val REFERENCE_ROWS = 24
        const val PHONE_ROWS = 20

        /** Rows stay at least this many stroke widths apart at their ends. */
        const val SPACING = 2.6f

        /** The stroke in pixels: about 0.0026 of the shorter side, never under [THINNEST]. */
        const val STROKE_SHARE = 0.0026f
        const val THINNEST = 1.0f

        /** The stroke width for a view of [wide] by [tall] pixels. */
        fun strokeFor(wide: Float, tall: Float): Float = max(THINNEST, STROKE_SHARE * min(wide, tall))

        /** How many rows fit a view of [wide] by [tall] with their ends [SPACING] strokes apart. */
        fun rowsFor(wide: Float, tall: Float): Int {
            if (wide <= 0f || tall <= 0f) return REFERENCE_ROWS
            val portrait = tall > wide
            val span = if (portrait) PORTRAIT_SPAN * tall else tall
            val fit = 1 + floor(BASE_RISE * span / (SPACING * strokeFor(wide, tall))).toInt()
            return min(fit, if (portrait) PHONE_ROWS else REFERENCE_ROWS).coerceIn(4, RidgeInk.MOST_ROWS)
        }

        /** About one vertex a pixel, at most 512; low detail halves it before any row goes. */
        fun verticesFor(wide: Float, low: Boolean): Int {
            val full = ceil(wide).toInt().coerceIn(MIN_VERTICES, RidgeOcclusion.MOST_VERTICES)
            return if (low) max(MIN_VERTICES / 2, full / 2) else full
        }

        private const val MIN_VERTICES = 64

        /** Slope-limited tangents of [p], in units per site, so the curve never overshoots a site. */
        fun slopes(p: FloatArray, m: FloatArray) {
            val n = p.size
            for (k in 0 until n) {
                val before = if (k > 0) p[k] - p[k - 1] else 0f
                val after = if (k < n - 1) p[k + 1] - p[k] else 0f
                m[k] = if (k == 0) after else if (k == n - 1) before
                    else if (before * after <= 0f) 0f else 2f * before * after / (before + after)
            }
        }

        /** Where the soft clamp starts to bend a height toward its ceiling of 1. */
        const val KNEE = 0.85f

        /** Clamps a height to 0 to 1 with a smooth knee, so a loud ridge rounds off instead of creasing. */
        fun clamp(h: Float): Float = when {
            h <= 0f -> 0f
            h <= KNEE -> h
            else -> 1f - (1f - KNEE) * exp(-(h - KNEE) / (1f - KNEE))
        }

        /** The profile [p] with tangents [m] at [x], 0 to 1 across the sites, by cubic Hermite. */
        fun sample(p: FloatArray, m: FloatArray, x: Float): Float {
            val n = p.size
            val at = x.coerceIn(0f, 1f) * (n - 1)
            val k = min(at.toInt(), n - 2)
            val t = at - k
            val t2 = t * t
            val t3 = t2 * t
            return (2f * t3 - 3f * t2 + 1f) * p[k] + (t3 - 2f * t2 + t) * m[k] +
                (-2f * t3 + 3f * t2) * p[k + 1] + (t3 - t2) * m[k + 1]
        }
    }
}
