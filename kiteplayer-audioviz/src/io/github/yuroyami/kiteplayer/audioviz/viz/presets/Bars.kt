package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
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
import io.github.yuroyami.kiteplayer.audioviz.viz.linearScale
import io.github.yuroyami.kiteplayer.audioviz.viz.lit
import io.github.yuroyami.kiteplayer.audioviz.viz.mostChroma
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * The spectrum as flat columns that fill the screen from edge to edge, each with two darker,
 * slower copies of itself behind it.
 *
 * The analyser bands go through the fixed height map of [BarBank] and are grouped onto 24 columns
 * in a wide view, 18 in a square one and 12 in a tall one by [BandProjector]. A column rises on a
 * stiff spring and falls with a time constant of 0.15 s. Its two memories fall with a constant
 * acceleration, 1.9 and 0.55 of the height a second squared, and never sink below the column.
 * A column that has risen three times in a second waits near its top, so no sound makes it flash.
 *
 * A rising column widens and pushes its neighbours aside, and a flat light strip marks its top.
 * There is no perspective, glow, trail or camera move.
 *
 * The two forms are Even, with columns of one width, and Deep, with wide bass columns. A morph
 * moves between them over several cycles, and a birth sends one wave of width through the row.
 *
 * Under the Artist palette the row runs from amber through pink and violet to blue on a near-black
 * ground. Another palette colours the row with its own ramp. A warm column leaves a plum memory,
 * because a dark orange is a brown. No colour holds saturated red.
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

    // The row is fixed: the kit's camera stays still and the front is not moved.
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f

    /** How far a hit widens its column. */
    private val elbow = genes.choice("Elbow", 3, start = 1)

    /** How thick the light strip on a rising column is. */
    private val edge = genes.choice("Edge", 3, start = 1)

    private val sensitivity = VizParam("Sensitivity (dB)", -12f, 12f, 0f).apply { step = 0.5f }
    private val balance = VizParam("Frequency balance", 0f, 1f, 1f)
    private val curve = VizParam("Height curve", 0.5f, 1.5f, 0.9f)
    override val params: List<VizParam> = listOf(sensitivity, balance, curve)

    private val bank = BarBank()
    private val projector = BandProjector()

    /** Each column's projected target, its level, and the level's speed while it rises. */
    private var target = FloatArray(0)
    private var level = FloatArray(0)
    private var speed = FloatArray(0)

    /** The two memories of each column and how fast each one falls. */
    private var recent = FloatArray(0)
    private var recentFall = FloatArray(0)
    private var older = FloatArray(0)
    private var olderFall = FloatArray(0)

    /** How hard each column was hit, and the smoothed hit that widens it. */
    private var punch = FloatArray(0)
    private var swell = FloatArray(0)

    /** Heard seconds, when each column last rose [RISES] times, the turn it stands at and whether that turn is a top. */
    private var heard = 0f
    private var risenAt = FloatArray(0)
    private var rises = IntArray(0)
    private var turn = FloatArray(0)
    private var rising = BooleanArray(0)

    /** Each column's share of the row before it is divided by the sum. */
    private var share = FloatArray(0)

    private var formFrom = EVEN
    private var formTo = EVEN
    private var morph = 1f
    private var morphSeconds = 1f

    /** How far the wave of the last birth has travelled, 1 when it is gone, and whether it runs to the bass. */
    private var wave = 1f
    private var waveSeconds = 1f
    private var waveBack = false

    /** Four colours a column for the last palette, so a steady run converts nothing. */
    private var colours: Array<Color> = emptyArray()
    private var coloursFor: VizPalette? = null

    override val forms: FormReadout
        get() = FormReadout(FORMS[if (morph < 0.5f) formFrom else formTo], evolution.morphs, evolution.births)

    /** How many columns the last step held. */
    internal val columns: Int get() = level.size

    /** The level of column [index] after the last step, 0 to 1. */
    internal fun levelOf(index: Int): Float = level[index]

    /** The nearer memory of column [index], never below its level. */
    internal fun recentOf(index: Int): Float = recent[index]

    /** The farther memory of column [index], never below the nearer one. */
    internal fun olderOf(index: Int): Float = older[index]

    /** The share of the row's width that column [index] takes now. */
    internal fun widthOf(index: Int): Float = share[index] / share.sum()

    /** Starts a morph to [form], as the music's own morph does. */
    internal fun morphTo(form: Int) {
        formFrom = formTo
        formTo = form
        morph = 0f
        morphSeconds = gestures.cycleSeconds * (2f + 2f * random.next())
    }

    /** Sends one wave of width through the row, as the music's own birth does. */
    internal fun birth() {
        wave = 0f
        waveSeconds = gestures.cycleSeconds
        waveBack = random.next() < 0.5f
    }

    override fun advance(state: VizRenderState) {
        val count = columnCount(kit.aspect)
        if (count != level.size) resize(count)
        // A pause holds every column, memory and width. A silence lets them fall.
        if (!state.frame.held) {
            bank.update(state.frame, sensitivity.value, balance.value, curve.value)
            projector.project(bank.heights, target)
            // Reduced motion keeps the reading, with a slower fall.
            val calm = 1f - state.motionScale.coerceIn(0f, 1f)
            // Short steps, so the spring is the same at 30 and at 144 frames a second.
            var left = state.deltaSeconds
            while (left > 1e-6f) {
                val dt = min(left, SPRING_STEP)
                left -= dt
                heard += dt
                for (index in 0 until count) step(index, dt, calm)
            }
        }

        if (evolution.morph && !evolution.bloom && !evolution.collapse) morphTo(if (formTo == EVEN) DEEP else EVEN)
        if (evolution.birth) birth()
        morph = (morph + state.stepSeconds / morphSeconds).coerceAtMost(1f)
        wave = (wave + state.stepSeconds / waveSeconds).coerceAtMost(1f)
        spread(state.motionScale.coerceIn(0f, 1f))

        for (slot in ANCHOR_SHARES.indices) {
            val index = (ANCHOR_SHARES[slot] * count).toInt().coerceIn(0, count - 1)
            kit.place(slot, ANCHOR_SHARES[slot], 1f - heightOf(level[index]))
        }
    }

    private fun step(index: Int, dt: Float, calm: Float) {
        val before = level[index]
        val wanted = target[index]
        if (wanted > before) {
            speed[index] += ((wanted - before) * STIFFNESS - speed[index] * DAMPING) * dt
            level[index] = (before + speed[index] * dt).coerceIn(0f, 1f)
        } else {
            speed[index] = 0f
            val fallen = wanted + (before - wanted) * exp(-dt / (FALL_SECONDS * (1f + 2f * calm)))
            level[index] = if (mayFall(index)) fallen else max(fallen, min(before, turn[index] - SAG))
        }
        val now = level[index]
        follow(index, now)
        punch[index] = (punch[index] * exp(-dt / PUNCH_SECONDS) + max(0f, now - before) * PUNCH_GAIN).coerceAtMost(1f)
        swell[index] += (punch[index] - swell[index]) * (1f - exp(-dt / SWELL_SECONDS))

        // A memory that rests on what is in front of it has no speed, so it starts its fall from rest.
        recentFall[index] += RECENT_PULL * dt
        recent[index] -= recentFall[index] * dt
        if (recent[index] <= now) {
            recent[index] = now
            recentFall[index] = 0f
        }
        olderFall[index] += OLDER_PULL * dt
        older[index] -= olderFall[index] * dt
        if (older[index] <= recent[index]) {
            older[index] = recent[index]
            olderFall[index] = 0f
        }
    }

    /**
     * Whether column [index] may drop far enough to jump again. A column that rose [RISES] times in the
     * last second waits near its top, so no sound makes it flash more often than that.
     */
    private fun mayFall(index: Int): Boolean =
        !rising[index] || rises[index] < RISES || heard - risenAt[index * RISES + rises[index] % RISES] >= RISE_SPAN

    /** Counts a rise when the column has climbed [TURN] from its last low, and a fall when it has dropped as far. */
    private fun follow(index: Int, now: Float) {
        if (rising[index]) {
            turn[index] = max(turn[index], now)
            if (now < turn[index] - TURN) {
                rising[index] = false
                turn[index] = now
            }
        } else {
            turn[index] = min(turn[index], now)
            if (now > turn[index] + TURN) {
                rising[index] = true
                turn[index] = now
                risenAt[index * RISES + rises[index] % RISES] = heard
                rises[index]++
            }
        }
    }

    /** Works out each column's share of the row from the form, the hits and the wave of a birth. */
    private fun spread(motion: Float) {
        val count = share.size
        val eased = morph * morph * (3f - 2f * morph)
        val deep = (if (formFrom == DEEP) 1f - eased else 0f) + (if (formTo == DEEP) eased else 0f)
        val push = ELBOW[elbow.value] * motion
        val front = -WAVE_REACH + (1f + 2f * WAVE_REACH) * (if (waveBack) 1f - wave else wave)
        for (index in 0 until count) {
            val at = (index + 0.5f) / count
            val near = if (wave < 1f) max(0f, 1f - abs(at - front) / WAVE_REACH) else 0f
            share[index] = 1f + deep * DEPTH * (1f - 2f * at) + push * swell[index] + WAVE_WIDTH * motion * near * near
        }
    }

    private fun resize(count: Int) {
        target = FloatArray(count)
        level = resampled(level, count)
        speed = FloatArray(count)
        recent = resampled(recent, count)
        recentFall = resampled(recentFall, count)
        older = resampled(older, count)
        olderFall = resampled(olderFall, count)
        punch = resampled(punch, count)
        swell = resampled(swell, count)
        risenAt = FloatArray(count * RISES)
        rises = IntArray(count)
        turn = level.copyOf()
        rising = BooleanArray(count)
        share = FloatArray(count) { 1f }
        coloursFor = null
    }

    /** [from] stretched onto [count] columns by nearest column, so a rotation keeps the fall in flight. */
    private fun resampled(from: FloatArray, count: Int): FloatArray {
        val out = FloatArray(count)
        if (from.isEmpty()) return out
        for (index in 0 until count) out[index] = from[((index + 0.5f) * from.size / count).toInt().coerceIn(0, from.lastIndex)]
        return out
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        val light = state.linearScale
        drawRect(lit(state.palette.background, light))
        val count = level.size
        if (count == 0) return
        if (state.palette !== coloursFor) prepareColours(state.palette, count)
        val motion = state.motionScale.coerceIn(0f, 1f)
        var total = 0f
        for (index in 0 until count) total += share[index]
        var sum = 0f
        var left = 0f
        for (index in 0 until count) {
            sum += share[index]
            // Every edge is a whole pixel that two columns share, so no line shows between them.
            val right = if (index == count - 1) size.width else round(size.width * sum / total)
            val wide = right - left
            val at = index * COLOURS_EACH
            column(colours[at], light, left, wide, older[index])
            column(colours[at + 1], light, left, wide, recent[index])
            val top = column(colours[at + 2], light, left, wide, level[index])
            val thick = min(round(size.height * EDGE[edge.value] * swell[index] * motion), size.height - top)
            if (thick >= 1f) drawRect(lit(colours[at + 3], light), Offset(left, top), Size(wide, thick))
            left = right
        }
    }

    /** Draws one flat column of [value] from the bottom edge and returns its top. */
    private fun DrawScope.column(colour: Color, light: Float, left: Float, wide: Float, value: Float): Float {
        val top = round(size.height * (1f - heightOf(value)))
        drawRect(lit(colour, light), Offset(left, top), Size(wide, size.height - top))
        return top
    }

    private fun prepareColours(palette: VizPalette, count: Int) {
        coloursFor = palette
        colours = Array(count * COLOURS_EACH) { slot ->
            val colour = columnColour(palette, slot / COLOURS_EACH / (count - 1f))
            when (slot % COLOURS_EACH) {
                0 -> olderColour(colour)
                1 -> recentColour(colour)
                2 -> colour
                else -> edgeOf(colour)
            }
        }
    }

    override fun onReset() {
        bank.clear()
        resize(0)
        heard = 0f
        formFrom = EVEN
        formTo = EVEN
        morph = 1f
        morphSeconds = 1f
        wave = 1f
        waveSeconds = 1f
        waveBack = false
    }

    internal companion object {
        val FORMS = listOf("Even", "Deep")
        const val EVEN = 0
        const val DEEP = 1

        /** How much wider the first column and narrower the last one is in the Deep form. */
        private const val DEPTH = 0.45f

        private val ELBOW = floatArrayOf(0.6f, 0.75f, 0.9f)
        private val EDGE = floatArrayOf(0.045f, 0.055f, 0.065f)

        /** How far to each side the wave of a birth reaches, as a share of the row, and how much it widens a column. */
        private const val WAVE_REACH = 0.14f
        private const val WAVE_WIDTH = 0.5f

        private const val SPRING_STEP = 1f / 120f
        private const val STIFFNESS = 2600f
        private const val DAMPING = 62f
        const val FALL_SECONDS = 0.15f

        /** The most rises a column makes in [RISE_SPAN] seconds, the travel that counts as one, and how far a waiting column sinks. */
        const val RISES = 3
        const val RISE_SPAN = 1.1f
        const val TURN = 0.08f
        private const val SAG = 0.01f
        private const val PUNCH_SECONDS = 0.14f
        private const val PUNCH_GAIN = 2.6f
        private const val SWELL_SECONDS = 0.035f

        /** The fall of the two memories, in heights a second squared. */
        private const val RECENT_PULL = 1.9f
        private const val OLDER_PULL = 0.55f

        /** The height a silent column keeps, and the travel of a full one above it. */
        const val REST = 0.018f
        const val TRAVEL = 0.94f

        private const val COLOURS_EACH = 4
        private val ANCHOR_SHARES = floatArrayOf(0.25f, 0.7f)

        /**
         * The share of a column's lightness and chroma each memory keeps, the least lightness that still
         * shows on the ground, and how far a warm one turns to plum.
         */
        private const val OLDER_LIGHT = 0.34f
        private const val OLDER_LEAST = 0.27f
        private const val OLDER_TURN = 1f
        private const val OLDER_CHROMA = 0.62f
        private const val RECENT_LIGHT = 0.56f
        private const val RECENT_LEAST = 0.40f
        private const val RECENT_TURN = 0.82f
        private const val RECENT_CHROMA = 0.86f
        private const val PLUM = 315f

        /** The most red a colour of the row holds, a little below the limit so rounding cannot pass it. */
        private const val RED_HELD = 0.755f

        /** Below this chroma a palette counts as grey and stays grey. */
        private const val GREY = 0.04f

        /** The row under the Artist palette, from the lowest column to the highest. */
        private val ROW = listOf(Color(0xFFFFB238), Color(0xFFFF9540), Color(0xFFFF4596), Color(0xFF9A46E8), Color(0xFF3F7BFF))
        private val LOOK = ArtistLook(background = Color(0xFF120E22), low = ROW.first(), mid = ROW[2], high = ROW.last(), cap = Color(0xFFFFF3E0))

        fun columnCount(aspect: Float): Int = if (aspect > 1.45f) 24 else if (aspect > 0.8f) 18 else 12

        fun heightOf(level: Float): Float = REST + TRAVEL * level.coerceIn(0f, 1f)

        /** The colour of the column at [position] of the row: the own row under Artist, else the ramp of [palette]. */
        fun columnColour(palette: VizPalette, position: Float): Color {
            val along = position.coerceIn(0f, 1f) * (ROW.size - 1)
            val stop = along.toInt().coerceAtMost(ROW.size - 2)
            return redSafe(ownOr(palette.ownShare, { lerp(ROW[stop], ROW[stop + 1], along - stop) }, { brightened(palette, position) }), RED_HELD)
        }

        /** The ramp of [palette], lifted where it is dark, so a column is always lighter than its memories. */
        private fun brightened(palette: VizPalette, position: Float): Color {
            val grey = palette.mid.toOklab().toOklch().chroma < GREY
            val lab = (if (grey) palette.ramp(position) else palette.vividRamp(position)).toOklab().toOklch()
            val lightness = max(lab.lightness, 0.58f + 0.12f * lab.lightness)
            val chroma = if (lab.chroma < GREY) lab.chroma else lab.chroma + 0.05f
            return colourOf(lightness, min(chroma, mostChroma(lightness, lab.hue) - 0.01f).coerceAtLeast(0f), lab.hue)
        }

        /** The nearer memory of a column of [colour]. */
        fun recentColour(colour: Color): Color = memoryOf(colour, RECENT_LIGHT, RECENT_LEAST, RECENT_TURN, RECENT_CHROMA)

        /** The farther memory of a column of [colour]. */
        fun olderColour(colour: Color): Color = memoryOf(colour, OLDER_LIGHT, OLDER_LEAST, OLDER_TURN, OLDER_CHROMA)

        /** What a column leaves behind. Only a warm hue turns to plum: a dark blue or green stays itself. */
        private fun memoryOf(colour: Color, light: Float, least: Float, turn: Float, rich: Float): Color {
            val lab = colour.toOklab().toOklch()
            val lightness = max(lab.lightness * light, least)
            val warm = lab.hue <= 115f || lab.hue > PLUM
            val way = if (lab.hue > PLUM) PLUM - lab.hue else PLUM - 360f - lab.hue
            val hue = if (warm) lab.hue + way * turn else lab.hue
            return redSafe(lightness, min(lab.chroma, mostChroma(lightness, hue)) * rich, hue, RED_HELD)
        }

        /** The light strip on a rising column of [colour]. */
        private fun edgeOf(colour: Color): Color {
            val lab = colour.toOklab().toOklch()
            val lightness = lab.lightness + (0.97f - lab.lightness) * 0.6f
            return redSafe(lightness, min(lab.chroma * 0.6f, mostChroma(lightness, lab.hue)), lab.hue, RED_HELD)
        }
    }
}
