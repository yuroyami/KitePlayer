package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
import io.github.yuroyami.kiteplayer.audioviz.viz.Oklch
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The spectrum as a print: flat, matte ink columns on paper, each with a small pale mark that
 * holds its peak.
 *
 * The analyser bands go through the fixed height map of [BarBank] and are grouped onto 32 columns
 * in a wide view and 22 in a tall one by [BandProjector]. A column rises at once and falls with a
 * time constant of 0.18 s. Its mark holds for 0.115 s after a new high, then falls at 0.62 of the
 * full height a second, never below the column. There is no perspective, trail, glow or camera
 * move: the composition stays fixed and the music moves only the ink.
 *
 * The two forms are Tight and Open. A morph moves the gutter between 0.28 and 0.39 of the column
 * pitch over several cycles, and a birth brings a group of marks into focus.
 *
 * Under the Artist palette each section of a song is printed as its own plate: a paper tint, three
 * coloured inks and a mark colour. Warm papers take cool inks and cool papers take warm ones. The
 * first plate is a red that stays clear of the saturated red the flash policy forbids. A turn of
 * the music moves to the next plate over several seconds. The bass, the mids and the highs take
 * the three inks by column position, and a taller column prints deeper and richer than a short
 * one. The slow loudness moves the ink's chroma and the paper's chroma and lightness together, so
 * a quiet passage reads faded. A low hit presses the ink of the bass columns deeper for a quarter
 * of a second. No colour on a plate, in a blend or in a fade holds saturated red.
 *
 * A manual palette prints its middle colour as the paper, a contrasting neutral as the ink and its
 * cap colour as the marks. The paper follows the light the flash guard allows in every palette.
 */
internal class Bars : Layered(
    name = "Bars",
    bucket = VizEnergy.Mid,
    kit = Kit(seed = 201L, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 201)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Bands, VizProperty.Size),
        silence = VizSilence.Still,
    )
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true

    // The print is fixed: the kit's camera stays still and the front is not moved.
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f

    /** The gutter's offset from the form's own, as a share of the pitch. */
    private val spacing = genes.choice("Spacing", 3, start = 1)

    /** How much of a column's width its peak mark spans. */
    private val markLength = genes.choice("Mark length", 3, start = 1)

    private val width = VizParam("Bar width", 0.4f, 1f, 0.66f)
    private val sensitivity = VizParam("Sensitivity (dB)", -12f, 12f, 3f).apply { step = 0.5f }
    private val balance = VizParam("Frequency balance", 0f, 1f, 0.7f)
    private val curve = VizParam("Height curve", 0.5f, 1.5f, 0.8f)
    private val marks = VizParam("Peak marks", 0f, 1f, 1f).apply { step = 1f; toggle = true }
    private val inverted = VizParam("Dark paper", 0f, 1f, 0f).apply { step = 1f; toggle = true }
    override val params: List<VizParam> = listOf(width, sensitivity, balance, curve, marks, inverted)

    private val bank = BarBank()
    private val projector = BandProjector()

    /** Each column's projected target, body, mark, and the seconds its mark still holds. */
    private var target = FloatArray(0)
    private var body = FloatArray(0)
    private var mark = FloatArray(0)
    private var hold = FloatArray(0)
    /** The analyser's peaks on the same columns, a lower bound for the marks. */
    private var peakTarget = FloatArray(0)

    /** The view as last drawn, which sets the column count of the next step. */
    private var viewWidth = 0f
    private var viewHeight = 0f

    /** The light the paper and the marks are drawn at: the guard's allowance, eased. */
    private var light = Float.NaN

    private var formFrom = TIGHT
    private var formTo = TIGHT
    private var morph = 1f
    private var morphSeconds = 1f

    /** The first column of the group of marks a birth brings into focus, and how far it is in. */
    private var focusStart = -1
    private var focus = 0f

    /** The plate the colours move towards, and the colours as shown: five Oklab triples, eased. */
    private var plate = 0
    private val shown = FloatArray(PLATE_FLOATS)
    private var shownSet = false

    /** The slow loudness the colours follow, 0 faded to 1 rich, and the press a low hit left. */
    private var richness = Float.NaN
    private var press = 0f

    // The colours worked out for the last palette and light, so a steady run converts nothing.
    private var coloursFor: VizPalette? = null
    private var coloursLight = Float.NaN
    private var coloursInverted = false
    private var plainPaper = Color.Black
    private var plainInk = Color.Black
    private var plainMark = Color.White

    /** The paper colour of the last frame drawn, after the light. */
    internal var paper: Color = Color.Black
        private set

    override val forms: FormReadout
        get() = FormReadout(FORMS[if (morph < 0.5f) formFrom else formTo], evolution.morphs, evolution.births)

    /** How many columns the last step held. */
    internal val columns: Int get() = body.size

    /** The body of column [index] after the last step, 0 to 1. */
    internal fun bodyOf(index: Int): Float = body[index]

    /** The peak mark of column [index] after the last step, 0 to 1. */
    internal fun markOf(index: Int): Float = mark[index]

    /** The gutter as a share of the pitch, as drawn now. */
    internal val gutter: Float
        get() {
            val shown = 1f - (1f - morph) * (1f - morph)
            val from = GUTTER[formFrom]
            return from + (GUTTER[formTo] - from) * shown + SPACING[spacing.value]
        }

    /** The plate the colours are moving towards. */
    internal val plateIndex: Int get() = plate

    /** How rich the colours are now, 0 faded to 1 full. */
    internal val richnessNow: Float get() = if (richness.isNaN()) 0f else richness

    /** The ink of column [index] under the Artist look, as the next draw prints it. */
    internal fun inkOf(index: Int): Color = livingInk(index, body.size.coerceAtLeast(1))

    /** The peak mark colour under the Artist look before the light, as the next draw prints it. */
    internal val markInk: Color get() = labColour(shown, MARK)

    /** Moves the colours towards the next plate, as a turn of the music does. */
    internal fun nextPlate() {
        plate = (plate + 1) % PLATES.size
    }

    /** Presses the bass ink deeper, as a low hit of [strength] does. */
    internal fun lowHit(strength: Float) {
        press = max(press, strength.coerceIn(0f, 1f))
    }

    /** Starts a morph to [form], as the music's own morph does. */
    internal fun morphTo(form: Int) {
        formFrom = formTo
        formTo = form
        morph = 0f
        morphSeconds = gestures.cycleSeconds * (2f + 2f * random.next())
    }

    /** Brings a group of marks into focus, as the music's own birth does. */
    internal fun birth() {
        val count = body.size
        if (count == 0) return
        focusStart = (random.next() * count).toInt().coerceIn(0, count - 1)
        focus = 0f
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        // A pause holds every column, mark and timer. A silence lets them fall.
        val dt = if (frame.held) 0f else state.deltaSeconds
        bank.update(frame, sensitivity.value, balance.value, curve.value)
        val count = columnCount(viewWidth, viewHeight, kit.aspect)
        if (count != body.size) resize(count)
        projector.project(bank.heights, target)
        projector.project(bank.peaks, peakTarget)

        // Reduced motion keeps the reading, with a slower fall and a slower glide of the marks.
        val calm = 1f - state.motionScale.coerceIn(0f, 1f)
        val decay = exp(-dt / (FALL_SECONDS * (1f + 2f * calm)))
        val markFall = MARK_FALL * (1f - 0.55f * calm) * dt
        for (index in 0 until count) {
            val wanted = target[index]
            val next = max(wanted, body[index] * decay)
            body[index] = next
            // The mark is held on the body alone, so no second hold law is stacked on the analyser's.
            if (next >= mark[index]) {
                mark[index] = next
                hold[index] = HOLD_SECONDS
            } else if (hold[index] > 0f) {
                hold[index] = max(0f, hold[index] - dt)
            } else {
                mark[index] = max(next, mark[index] - markFall)
            }
            // The analyser's own peak is only a floor, so its hold never stacks on this one.
            mark[index] = max(mark[index], min(peakTarget[index], 1f))
        }

        if (evolution.morph && !evolution.bloom && !evolution.collapse) morphTo(if (formTo == TIGHT) OPEN else TIGHT)
        if (evolution.birth) birth()
        morph = (morph + state.stepSeconds / morphSeconds).coerceAtMost(1f)
        if (focusStart >= 0) focus = (focus + state.stepSeconds / (gestures.cycleSeconds * 2f)).coerceAtMost(1f)

        // The light eases towards what the guard allows, so the paper never flickers with it.
        val allowed = state.lightScale.coerceIn(0f, 1f)
        light = if (light.isNaN()) allowed else light + (allowed - light) * (1f - exp(-dt / LIGHT_SECONDS))
        advanceColours(frame, dt)

        if (count > 0 && viewWidth > 0f && viewHeight > 0f) {
            for ((slot, share) in ANCHOR_SHARES.withIndex()) {
                val index = (share * count).toInt().coerceIn(0, count - 1)
                val x = (left(index, count, viewWidth) + right(index, count, viewWidth)) / 2f / viewWidth
                kit.place(slot, x, topOf(body[index], viewHeight) / viewHeight)
            }
        }
    }

    /** Eases the shown plate, the richness and the press. A pause holds all three. */
    private fun advanceColours(frame: SpectrumFrame, dt: Float) {
        if (gestures.turn) nextPlate()
        if (gestures.kicks > 0) lowHit(gestures.kickAccent)
        val target = PLATES[plate]
        if (!shownSet) {
            target.copyInto(shown)
            shownSet = true
        } else if (dt > 0f) {
            val k = 1f - exp(-dt / PLATE_SECONDS)
            for (index in shown.indices) shown[index] += (target[index] - shown[index]) * k
        }
        val heard = ((frame.loudLong - LOUD_FROM) / (LOUD_TO - LOUD_FROM)).coerceIn(0f, 1f) * frame.audible
        richness = when {
            richness.isNaN() -> heard
            dt <= 0f -> richness
            else -> richness + (heard - richness) * (1f - exp(-dt / (if (heard > richness) RICH_RISE_SECONDS else RICH_FALL_SECONDS)))
        }
        if (dt > 0f) press *= exp(-dt / PRESS_SECONDS)
    }

    /** The ink of column [index] of [count], at the column's own height. */
    private fun livingInk(index: Int, count: Int): Color =
        printInk(shown, (index + 0.5f) / count, if (index < body.size) body[index] else 0f, richnessNow, press)

    /** The paper of the shown plate, faded by the loudness. */
    private fun livingPaper(): Color = printPaper(shown, richnessNow)

    private fun resize(count: Int) {
        val old = body.size
        target = FloatArray(count)
        body = resampled(body, count)
        mark = resampled(mark, count)
        hold = resampled(hold, count)
        peakTarget = FloatArray(count)
        if (old == 0) focusStart = -1 else if (focusStart >= count) focusStart = count - 1
    }

    /** [from] stretched onto [count] columns by nearest column, so a rotation keeps the decay in flight. */
    private fun resampled(from: FloatArray, count: Int): FloatArray {
        val out = FloatArray(count)
        if (from.isEmpty()) return out
        for (index in 0 until count) out[index] = from[((index + 0.5f) * from.size / count).toInt().coerceIn(0, from.lastIndex)]
        return out
    }

    // The column edges, from the float origin each time, each rounded on its own.
    private fun pitch(count: Int, wide: Float): Float = SPAN * wide / count

    private fun left(index: Int, count: Int, wide: Float): Float {
        val p = pitch(count, wide)
        val fill = fillShare()
        return (MARGIN * wide + index * p + (1f - fill) * p / 2f).roundToInt().toFloat()
    }

    private fun right(index: Int, count: Int, wide: Float): Float {
        val p = pitch(count, wide)
        val fill = fillShare()
        return (MARGIN * wide + index * p + (1f + fill) * p / 2f).roundToInt().toFloat()
    }

    private fun fillShare(): Float = (width.value - (gutter - BASE_GUTTER)).coerceIn(0.2f, 1f)

    private fun baseline(tall: Float): Float = (BASELINE * tall).roundToInt().toFloat()

    private fun topOf(level: Float, tall: Float): Float =
        max(GUARD * tall, baseline(tall) - level.coerceIn(0f, 1f) * TRAVEL * tall)

    // The whole print is drawn in one pass, on a full sheet of paper.
    override fun DrawScope.drawEcho(state: VizRenderState) {
        val wide = size.width
        val tall = size.height
        viewWidth = wide
        viewHeight = tall
        prepareColours(state.palette)
        // The living plates, by the share of the own look: a change of palette fades them (#1463).
        val own = state.palette.ownShare
        val dark = inverted.value >= 0.5f
        val living = own > 0f && !dark
        val bright = if (light.isNaN()) 1f else light
        val paperColour = if (dark) plainPaper else ownOr(own, { lit(livingPaper(), bright) }, { plainPaper })
        val inkColour = if (dark) ownOr(own, { lit(livingPaper(), bright) }, { plainInk }) else plainInk
        val markColour = ownOr(own, { lit(labColour(shown, MARK), bright) }, { plainMark })
        paper = paperColour
        drawRect(paperColour)
        val count = body.size
        if (count == 0 || wide <= 0f || tall <= 0f) return
        val bottom = baseline(tall)
        val shortest = size.minDimension
        // One clean baseline under all the columns.
        val line = max(1f, (BASELINE_THICKNESS * shortest).roundToInt().toFloat())
        val first = left(0, count, wide)
        val last = right(count - 1, count, wide)
        if (bottom < tall) drawRect(inkColour, Offset(first, bottom), Size(max(1f, last - first), min(line, tall - bottom)))

        var previousRight = Float.NEGATIVE_INFINITY
        val markThick = (shortest / MARK_THICKNESS_DIVISOR).roundToInt().coerceIn(1, 3).toFloat()
        val showMarks = marks.value >= 0.5f && tall > 1f
        for (index in 0 until count) {
            var l = max(left(index, count, wide), previousRight)
            var r = right(index, count, wide)
            if (r <= l) r = l + 1f
            if (l >= wide) break
            r = min(r, wide)
            previousRight = r
            val top = topOf(body[index], tall)
            if (bottom - top > 0.001f) drawRect(if (living) ownOr(own, { livingInk(index, count) }, { inkColour }) else inkColour, Offset(l, top), Size(r - l, bottom - top))
            if (!showMarks) continue
            // At low quality only the marks of small columns go.
            if (state.poolShare < 1f && r - l < SMALL_COLUMN) continue
            val level = mark[index]
            if (level < MARK_FLOOR) continue
            val markBottom = topOf(level, tall)
            val gap = top - markBottom
            if (gap < MARK_CLEARANCE) continue
            val shown = ((gap - MARK_CLEARANCE) / MARK_CLEARANCE).coerceIn(0f, 1f) * focusOf(index, count)
            if (shown <= 0.01f) continue
            val length = (r - l) * MARK_LENGTH[markLength.value]
            val centre = (l + r) / 2f
            drawRect(markColour, Offset(centre - length / 2f, markBottom - markThick), Size(length, markThick), alpha = shown)
        }
    }

    /** How sharp a mark is drawn: the group a birth focused comes up to full, the rest sit a little back. */
    private fun focusOf(index: Int, count: Int): Float {
        if (focusStart < 0) return 1f
        val inGroup = (index - focusStart + count) % count < max(1, count / 4)
        return if (inGroup) 1f else 1f - 0.2f * focus
    }

    private fun prepareColours(palette: VizPalette) {
        val dark = inverted.value >= 0.5f
        if (palette === coloursFor && light == coloursLight && dark == coloursInverted) return
        coloursFor = palette
        coloursLight = light
        coloursInverted = dark
        val strong = printSafe(palette.mid)
        val neutral = neutralFor(palette.low, strong)
        val bright = if (light.isNaN()) 1f else light
        val paper = if (dark) neutral else strong
        val ink = if (dark) strong else neutral
        plainPaper = lit(paper, bright)
        plainInk = if (dark) lit(ink, bright) else ink
        plainMark = lit(palette.cap, bright)
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    override fun onReset() {
        bank.clear()
        target.fill(0f)
        body.fill(0f)
        mark.fill(0f)
        hold.fill(0f)
        light = Float.NaN
        formFrom = TIGHT
        formTo = TIGHT
        morph = 1f
        morphSeconds = 1f
        focusStart = -1
        focus = 0f
        coloursFor = null
        plate = 0
        shownSet = false
        richness = Float.NaN
        press = 0f
    }

    internal companion object {
        val FORMS = listOf("Tight", "Open")
        const val TIGHT = 0
        const val OPEN = 1
        private val GUTTER = floatArrayOf(0.30f, 0.37f)
        private val SPACING = floatArrayOf(-0.02f, 0f, 0.02f)
        private const val BASE_GUTTER = 0.34f
        private val MARK_LENGTH = floatArrayOf(0.70f, 0.85f, 1f)

        /** The print's own colours. The paper is the nearest red to the reference vermilion that passes the red rule. */
        val PAPER = Color(0xFFD45E59)
        val INK = Color(0xFF151210)
        val IVORY = Color(0xFFFFF2D2)
        private val LOOK = ArtistLook(background = PAPER, low = INK, mid = PAPER, high = IVORY, cap = IVORY,
            materials = mapOf("paper" to PAPER, "ink" to INK, "mark" to IVORY))

        /** Where the shown colours sit in [shown]: paper, then the bass, mid and high inks, then the mark. */
        private const val PAPER_AT = 0
        private const val BASS = 3
        private const val MID = 6
        private const val HIGH = 9
        private const val MARK = 12
        private const val PLATE_FLOATS = 15

        /**
         * The plates in the order the turns of a song print them; warm and cool papers alternate.
         * No two neighbouring inks are amber and plum, whose blend would pass through a red.
         */
        internal val PLATES: List<FloatArray> = run {
            val paper = PAPER.toOklab().toOklch()
            val cobalt = Oklch(0.44f, 0.13f, 262f)
            val violet = Oklch(0.46f, 0.13f, 300f)
            val teal = Oklch(0.47f, 0.075f, 192f)
            val green = Oklch(0.50f, 0.11f, 152f)
            val amber = Oklch(0.58f, 0.10f, 82f)
            val gold = Oklch(0.60f, 0.11f, 100f)
            val plum = Oklch(0.46f, 0.11f, 322f)
            listOf(
                // Warm papers take cool inks and cool papers take warm ones.
                plateOf(paper, cobalt, teal, violet, Oklch(0.95f, 0.06f, 95f)),
                plateOf(Oklch(0.80f, 0.07f, 200f), amber, gold, plum, Oklch(0.96f, 0.05f, 60f)),
                plateOf(Oklch(0.84f, 0.11f, 88f), cobalt, green, violet, Oklch(0.96f, 0.03f, 250f)),
                plateOf(Oklch(0.82f, 0.08f, 255f), plum, gold, amber, Oklch(0.96f, 0.06f, 95f)),
                plateOf(Oklch(0.82f, 0.08f, 355f), green, Oklch(0.45f, 0.12f, 255f), Oklch(0.54f, 0.08f, 195f), Oklch(0.96f, 0.03f, 95f)),
            )
        }

        /**
         * Column positions where the bass ink gives way to the mid ink, and the mid ink to the high.
         * The families change at a column edge: a blend between two far hues would print grey.
         */
        private const val MID_FROM = 0.34f
        private const val HIGH_FROM = 0.67f

        /** Seconds the colours take to move most of the way to a new plate. */
        const val PLATE_SECONDS = 2.2f
        private const val RICH_RISE_SECONDS = 1.2f
        private const val RICH_FALL_SECONDS = 2.4f
        const val PRESS_SECONDS = 0.25f

        /** How much deeper a low hit at full strength presses the bass ink. */
        private const val PRESS_DEPTH = 0.06f

        /** The slow loudness that reads fully faded and fully rich. */
        private const val LOUD_FROM = 0.10f
        private const val LOUD_TO = 0.55f

        /** How much lighter and how much less chroma a quiet paper takes, and the ink's least chroma. */
        private const val PAPER_LIFT = 0.09f
        private const val PAPER_FADE = 0.5f
        private const val INK_FADE = 0.55f

        /** How much deeper a full column prints than a half one, in lightness, and its extra chroma. */
        private const val LEVEL_DEPTH = 0.10f
        private const val LEVEL_CHROMA = 0.4f
        private const val RADIANS = 0.017453292f

        const val FALL_SECONDS = 0.18f
        const val HOLD_SECONDS = 0.115f
        const val MARK_FALL = 0.62f
        private const val LIGHT_SECONDS = 0.4f

        const val MARGIN = 0.035f
        const val SPAN = 0.93f
        const val BASELINE = 0.86f
        const val TRAVEL = 0.68f
        const val GUARD = 0.09f
        private const val BASELINE_THICKNESS = 0.0015f
        private const val MARK_FLOOR = 0.04f
        private const val MARK_CLEARANCE = 2f
        private const val MARK_THICKNESS_DIVISOR = 360f
        private const val SMALL_COLUMN = 4f
        private val ANCHOR_SHARES = floatArrayOf(0.25f, 0.7f)

        /** The most red a paper may hold: red over R + G + B in linear light, under the 0.8 of the red rule. */
        const val RED_SHARE_LIMIT = 0.76f

        /** 32 columns wide, 22 tall, and no more than fit three pixels each across 0.93 of a tiny view. */
        fun columnCount(wide: Float, tall: Float, aspect: Float): Int {
            val base = if (if (wide > 0f && tall > 0f) wide >= tall else aspect >= 1f) 32 else 22
            if (wide <= 0f) return base
            return min(base, floor(SPAN * wide / 3f).toInt()).coerceAtLeast(1)
        }

        /** Red over R + G + B in linear light, 0 for black. */
        fun redShare(colour: Color): Float {
            val r = linear(colour.red)
            val sum = r + linear(colour.green) + linear(colour.blue)
            return if (sum > 0f) r / sum else 0f
        }

        /**
         * [colour] with its chroma lowered until neither it nor any mix of it with a dark ink holds
         * saturated red, so ink covering and uncovering it cannot flash red.
         */
        fun printSafe(colour: Color): Color {
            if (redShare(colour) <= RED_SHARE_LIMIT && redShare(mixed(colour, INK, 0.5f)) <= RED_SHARE_LIMIT) return colour
            val lab = colour.toOklab().toOklch()
            var chroma = lab.chroma
            val hue = lab.hue
            while (chroma > 0f) {
                chroma = max(0f, chroma - 0.005f)
                val tried = colourOf(lab.lightness, chroma, hue)
                if (redShare(tried) <= RED_SHARE_LIMIT && redShare(mixed(tried, INK, 0.5f)) <= RED_SHARE_LIMIT) return tried
            }
            return colourOf(lab.lightness, 0f, hue)
        }

        /** A neutral that contrasts with [paper], tinted faintly by [low]. */
        fun neutralFor(low: Color, paper: Color): Color {
            val lab = low.toOklab().toOklch()
            val chroma = min(lab.chroma, 0.012f)
            return if (paper.toOklab().toOklch().lightness >= 0.45f) colourOf(min(lab.lightness, 0.19f), chroma, lab.hue)
                else colourOf(0.93f, chroma, lab.hue)
        }

        /** [colour] at [amount] of its light, scaled in linear light so its hue and red share stay. */
        fun lit(colour: Color, amount: Float): Color {
            if (amount >= 0.999f) return colour
            val k = amount.coerceIn(0f, 1f)
            return Color(encoded(linear(colour.red) * k), encoded(linear(colour.green) * k), encoded(linear(colour.blue) * k), colour.alpha)
        }

        /**
         * The ink of [plate] at [position] across the spectrum, for a column at [level] of its
         * travel: its family by position, deeper and richer as the column stands taller, pressed
         * deeper on the bass by [press], and faded by [richness].
         */
        fun printInk(plate: FloatArray, position: Float, level: Float, richness: Float, press: Float): Color {
            val at = if (position >= HIGH_FROM) HIGH else if (position >= MID_FROM) MID else BASS
            val height = level.coerceIn(0f, 1f)
            val pressed = if (at == BASS) press.coerceIn(0f, 1f) * PRESS_DEPTH else 0f
            val chroma = (INK_FADE + (1f - INK_FADE) * richness.coerceIn(0f, 1f)) * (1f - LEVEL_CHROMA / 2f + LEVEL_CHROMA * height)
            return labColour(plate[at] + (0.5f - height) * LEVEL_DEPTH - pressed, plate[at + 1] * chroma, plate[at + 2] * chroma)
        }

        /** The paper of [plate] at [richness]: lighter and with less chroma when quiet. */
        fun printPaper(plate: FloatArray, richness: Float): Color {
            val rich = richness.coerceIn(0f, 1f)
            val fade = PAPER_FADE + (1f - PAPER_FADE) * rich
            return labColour(plate[PAPER_AT] + (1f - rich) * PAPER_LIFT, plate[PAPER_AT + 1] * fade, plate[PAPER_AT + 2] * fade)
        }

        private fun plateOf(vararg colours: Oklch): FloatArray {
            val out = FloatArray(PLATE_FLOATS)
            for ((at, colour) in colours.withIndex()) {
                out[at * 3] = colour.lightness
                out[at * 3 + 1] = colour.chroma * cos(colour.hue * RADIANS)
                out[at * 3 + 2] = colour.chroma * sin(colour.hue * RADIANS)
            }
            return out
        }

        /** An Oklab colour as a screen colour, with nothing allocated. */
        fun labColour(lightness: Float, a: Float, b: Float): Color {
            val chroma = sqrt(a * a + b * b)
            val hue = if (chroma > 0f) atan2(b, a) / RADIANS else 0f
            return colourOf(lightness.coerceIn(0f, 1f), chroma, hue)
        }

        private fun labColour(from: FloatArray, at: Int): Color = labColour(from[at], from[at + 1], from[at + 2])

        private fun mixed(a: Color, b: Color, t: Float): Color =
            Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

        private fun linear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

        private fun encoded(value: Float): Float =
            if (value <= 0.0031308f) value * 12.92f else 1.055f * value.pow(1f / 2.4f) - 0.055f
    }
}
