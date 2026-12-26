package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.encodedLight
import io.github.yuroyami.kiteplayer.audioviz.viz.linearLight
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOrStops
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * The material of Silk's scarf: a dye that the warm paper shows through.
 *
 * Light from the paper passes through the cloth. A longer path through the dye takes out more light,
 * so thin cloth reads pale, a fold full, and only a deep path or two layers dark. The path grows as the cloth turns away from the viewer ([opticalDepth]).
 *
 * The portable mesh has no multiply, so every layer is laid down in two washes with plain alpha.
 * The first wash runs from the thin to the fold dye with the depth, and the deep wash adds the dark
 * dye only on long paths. Within one wash all layers share one colour family, so the order of overlapping
 * layers barely shows, and nothing has to be sorted.
 *
 * Every colour stays under the saturated red share of the flash rule, so a fold that moves can never
 * flash red. A palette other than Artist changes the dye's hues; the paper stays warm ivory.
 */
internal class SilkWeave {
    /** The paper as packed ARGB, after the light. */
    var paper: Int = 0
        private set

    /** The paper colour of the last [prepare]. */
    var paperColour: Color = PAPER
        private set

    // The dye stops in linear light, and the washes as packed RGB, worked out once per palette and light.
    private val thin = FloatArray(3)
    private val fold = FloatArray(3)
    private val deep = FloatArray(3)
    private val glint = FloatArray(3)
    private val washTable = IntArray(TABLE * TONES)
    private var deepRgb = 0
    private var threadRgb = 0
    private var glintRgb = 0

    private var preparedFor: VizPalette? = null
    private var preparedLight = Float.NaN
    private var preparedDyes = -1

    /** Works out the colours for [palette] at [light], the share of full light the guard allows. */
    fun prepare(palette: VizPalette, light: Float, from: Int = 0, to: Int = 0, mix: Float = 1f) {
        val bright = light.coerceIn(0f, 1f)
        // The dyes change in steps too small to see, so the tables are not built again on every frame of a change.
        val step = (mix.coerceIn(0f, 1f) * MIX_STEPS + 0.5f).toInt()
        val dyes = if (step == MIX_STEPS || from == to) to * MIX_STEPS else (from * DYES + to + DYES) * 1_000 + step
        if (palette === preparedFor && bright == preparedLight && dyes == preparedDyes) return
        preparedDyes = dyes
        preparedFor = palette
        preparedLight = bright
        val next = stopsOf(palette, to)
        val stops = if (step == MIX_STEPS || from == to) next else {
            val old = stopsOf(palette, from)
            Array(next.size) { redSafe(roundTheWheel(old[it], next[it], step / MIX_STEPS.toFloat())) }
        }
        linear(stops[0], thin, bright)
        linear(stops[1], fold, bright)
        linear(stops[2], deep, bright)
        linear(stops[3], glint, bright)
        val paperLinear = FloatArray(3)
        linear(PAPER, paperLinear, bright)
        paper = (0xFF shl 24) or packed(paperLinear)
        paperColour = Color(paper)
        val mixed = FloatArray(3)
        val thinHere = FloatArray(3)
        val foldHere = FloatArray(3)
        for (tone in 0 until TONES) {
            // Eased at the core and at the hems, so no dye starts with a line across the cloth.
            val along = 2f * tone / (TONES - 1f) - 1f
            val turn = along * abs(along) * (3f - 2f * abs(along))
            val second = if (turn < 0f) stops[4] else stops[5]
            linear(redSafe(roundTheWheel(stops[0], second, abs(turn))), thinHere, bright)
            linear(redSafe(roundTheWheel(stops[1], second, abs(turn))), foldHere, bright)
            for (step in 0 until TABLE) {
                val share = step / (TABLE - 1f)
                val shade = 1f + abs(turn) * (0.12f - 0.3f * share)
                for (c in 0..2) mixed[c] = (thinHere[c] + (foldHere[c] - thinHere[c]) * share) * shade
                washTable[tone * TABLE + step] = packed(mixed)
            }
        }
        deepRgb = packed(deep)
        // A thread is the dye a little deeper than the fold, so it reads on thin and folded cloth alike.
        for (c in 0..2) mixed[c] = fold[c] + (deep[c] - fold[c]) * 0.35f
        threadRgb = packed(mixed)
        glintRgb = packed(glint)
    }

    /** The first wash of a corner at optical [depth], [alpha] its coverage. [tone] turns the dye, -1 and 1 to the second dyes. */
    fun wash(depth: Float, alpha: Float, tone: Float = 0f): Int {
        val share = smooth(FOLD_FROM, FOLD_TO, depth)
        val row = ((tone.coerceIn(-1f, 1f) * 0.5f + 0.5f) * (TONES - 1) + 0.5f).toInt()
        return argb(alpha, washTable[row * TABLE + (share * (TABLE - 1) + 0.5f).toInt()])
    }

    /** The deep wash of a corner at an optical depth, [alpha] its coverage. */
    fun deep(alpha: Float): Int = argb(alpha, deepRgb)

    /** A dark thread of the weave. */
    fun thread(alpha: Float): Int = argb(alpha, threadRgb)

    /** A thread catching the light, which the treble raises. */
    fun glint(alpha: Float): Int = argb(alpha, glintRgb)

    /** Forgets the colours, so the next [prepare] works them out again. */
    fun reset() {
        preparedFor = null
        preparedLight = Float.NaN
    }

    internal companion object {
        /** The paper: a warm ivory in every palette. */
        val PAPER = Color(0xFFFFF0D6)

        /** The dye sets of the own look: thin, fold, deep, glint, and the two second dyes. */
        private val OWN = arrayOf(
            dyes(0xFF5CCBC6, 0xFF1593AE, 0xFF1B3B7C, 0xFFF0FFF0, 0xFF7048D8, 0xFFF2B632),
            dyes(0xFFF49FD0, 0xFFC4429F, 0xFF552178, 0xFFFFEDF6, 0xFF3F62DE, 0xFFFFA04A),
            dyes(0xFF93DE8C, 0xFF24A877, 0xFF0D4F62, 0xFFFBFFE4, 0xFF1E72CC, 0xFFF6D23E),
            dyes(0xFFFFBC62, 0xFFE87E58, 0xFF5E2A66, 0xFFFFF3D2, 0xFFA544C4, 0xFFFFD04C),
        )

        /** How many dye sets there are. */
        const val DYES = 4
        private const val MIX_STEPS = 48

        private fun dyes(vararg argb: Long): Array<Color> = Array(argb.size) { redSafe(Color(argb[it])) }

        /** Silk's look under the Artist palette. */
        val LOOK = ArtistLook(background = PAPER, low = OWN[0][2], mid = OWN[0][1], high = OWN[0][0], cap = OWN[0][3],
            materials = mapOf("paper" to PAPER, "thin" to OWN[0][0], "fold" to OWN[0][1], "deep" to OWN[0][2], "glint" to OWN[0][3]))

        // How the optical depth turns into the washes. *Judgement*, tuned against the target still.
        const val FOLD_FROM = 0.3f
        const val FOLD_TO = 1.5f
        const val WASH_MOST = 0.97f
        const val WASH_RATE = 2.4f
        const val DEEP_FROM = 2.6f
        const val DEEP_TO = 5.5f
        const val DEEP_MOST = 0.8f

        /** The steepest the cloth may face away before its path stops growing, the plan's 0.22. */
        const val GRAZING = 0.22f
        private const val TABLE = 64
        private const val TONES = 65

        /**
         * The optical depth of cloth that is [thickness] thick, in dye of [density], seen at
         * [facing], the absolute cosine between its normal and the view. It grows toward grazing.
         */
        fun opticalDepth(thickness: Float, density: Float, facing: Float): Float =
            thickness * density / max(GRAZING, facing)

        /** The first wash's coverage at optical [depth]. */
        fun washAlpha(depth: Float): Float = WASH_MOST * (1f - exp(-WASH_RATE * depth))

        /** The deep wash's coverage at optical [depth]. */
        fun deepAlpha(depth: Float): Float = DEEP_MOST * smooth(DEEP_FROM, DEEP_TO, depth)

        /**
         * Dye set [set] of [palette]: thin, fold, deep, glint and the two second dyes, each held under the red
         * rule. A palette gives its strongest colours, and each set starts at another place in it.
         */
        fun stopsOf(palette: VizPalette, set: Int = 0): Array<Color> = ownOrStops(palette.ownShare, OWN[set]) {
            val core = SET_AT[set]
            arrayOf(
                redSafe(palette.vividAt(core, 0.8f)),
                redSafe(palette.vividAt(core, 0.62f)),
                redSafe(palette.vividAt(core, 0.36f)),
                redSafe(palette.vividAt(core, 0.95f)),
                redSafe(palette.vividAt(core - 0.42f, 0.55f)),
                redSafe(palette.vividAt(core + 0.42f, 0.78f)),
            )
        }

        private val SET_AT = floatArrayOf(0.5f, 0.75f, 0.3f, 1f)

        /** [a] to [b] by the short way round the hues, so two far dyes pass through a third and not through grey. */
        private fun roundTheWheel(a: Color, b: Color, share: Float): Color {
            if (share <= 0f) return a
            if (share >= 1f) return b
            val p = a.toOklab().toOklch()
            val q = b.toOklab().toOklch()
            var turn = (q.hue - p.hue) % 360f
            if (turn > 180f) turn -= 360f
            if (turn < -180f) turn += 360f
            return colourOf(p.lightness + (q.lightness - p.lightness) * share, p.chroma + (q.chroma - p.chroma) * share, p.hue + turn * share)
        }

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun linear(colour: Color, into: FloatArray, light: Float) {
            into[0] = linearLight(colour.red) * light
            into[1] = linearLight(colour.green) * light
            into[2] = linearLight(colour.blue) * light
        }

        private fun packed(rgb: FloatArray): Int =
            (encode(rgb[0]) shl 16) or (encode(rgb[1]) shl 8) or encode(rgb[2])

        private fun argb(alpha: Float, rgb: Int): Int = ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or rgb

        private fun encode(value: Float): Int {
            return (encodedLight(value.coerceIn(0f, 1f)) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
    }
}
