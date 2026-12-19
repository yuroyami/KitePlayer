package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The material of Silk's scarf: a dye that the warm paper shows through.
 *
 * Light from the paper passes through the cloth. A longer path through the dye takes out more blue
 * and green, so thin cloth reads peach, a fold vermilion, and only a deep path or two layers a dark
 * claret. The path grows as the cloth turns away from the viewer ([opticalDepth]).
 *
 * The portable mesh has no multiply, so every layer is laid down in two washes with plain alpha.
 * The warm wash runs from peach to vermilion with the depth, and the deep wash adds claret only on
 * long paths. Within one wash all layers share one colour family, so the order of overlapping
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
    private val washTable = IntArray(TABLE)
    private var deepRgb = 0
    private var threadRgb = 0
    private var glintRgb = 0

    private var preparedFor: VizPalette? = null
    private var preparedLight = Float.NaN

    /** Works out the colours for [palette] at [light], the share of full light the guard allows. */
    fun prepare(palette: VizPalette, light: Float) {
        val bright = light.coerceIn(0f, 1f)
        if (palette === preparedFor && bright == preparedLight) return
        preparedFor = palette
        preparedLight = bright
        val stops = if (palette === LOOK.palette) ARTIST_STOPS else stopsOf(palette)
        linear(stops[0], thin, bright)
        linear(stops[1], fold, bright)
        linear(stops[2], deep, bright)
        linear(stops[3], glint, bright)
        val paperLinear = FloatArray(3)
        linear(PAPER, paperLinear, bright)
        paper = (0xFF shl 24) or packed(paperLinear)
        paperColour = Color(paper)
        val mixed = FloatArray(3)
        for (step in 0 until TABLE) {
            val share = step / (TABLE - 1f)
            for (c in 0..2) mixed[c] = thin[c] + (fold[c] - thin[c]) * share
            washTable[step] = packed(mixed)
        }
        deepRgb = packed(deep)
        // A thread is the dye a little deeper than the fold, so it reads on thin and folded cloth alike.
        for (c in 0..2) mixed[c] = fold[c] + (deep[c] - fold[c]) * 0.35f
        threadRgb = packed(mixed)
        glintRgb = packed(glint)
    }

    /** The warm wash of a corner at optical [depth], [alpha] its coverage. */
    fun wash(depth: Float, alpha: Float): Int {
        val share = smooth(FOLD_FROM, FOLD_TO, depth)
        return argb(alpha, washTable[(share * (TABLE - 1) + 0.5f).toInt()])
    }

    /** The claret wash of a corner at an optical depth, [alpha] its coverage. */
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
        /** The look's own colours: ivory paper, a peach, a vermilion and a claret dye, a pale glint. */
        val PAPER = Color(0xFFFFF0D6)
        val PEACH = Color(0xFFFFB060)

        /** The reference vermilion #E44620 turned toward orange and lowered in chroma to the red rule's share. */
        val VERMILION = Color(0xFFE4813E)

        /** The reference claret #94190E, the same way. */
        val CLARET = Color(0xFF703229)
        val GLINT = Color(0xFFFFE6BC)

        /** Silk's look under the Artist palette. */
        val LOOK = ArtistLook(background = PAPER, low = CLARET, mid = VERMILION, high = PEACH, cap = GLINT,
            materials = mapOf("paper" to PAPER, "thin" to PEACH, "fold" to VERMILION, "deep" to CLARET, "glint" to GLINT))

        private val ARTIST_STOPS = arrayOf(PEACH, VERMILION, CLARET, GLINT)

        /** The most red any dye colour may hold: red over R + G + B in linear light, under the rule's 0.8. */
        const val RED_SHARE_LIMIT = 0.75f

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

        /**
         * The optical depth of cloth that is [thickness] thick, in dye of [density], seen at
         * [facing], the absolute cosine between its normal and the view. It grows toward grazing.
         */
        fun opticalDepth(thickness: Float, density: Float, facing: Float): Float =
            thickness * density / max(GRAZING, facing)

        /** The warm wash's coverage at optical [depth]. */
        fun washAlpha(depth: Float): Float = WASH_MOST * (1f - exp(-WASH_RATE * depth))

        /** The claret wash's coverage at optical [depth]. */
        fun deepAlpha(depth: Float): Float = DEEP_MOST * smooth(DEEP_FROM, DEEP_TO, depth)

        /** The four dye colours of [palette]: thin, fold, deep and glint, each held under the red rule. */
        fun stopsOf(palette: VizPalette): Array<Color> {
            if (palette === LOOK.palette) return ARTIST_STOPS
            val high = palette.high.toOklab().toOklch()
            val mid = palette.mid.toOklab().toOklch()
            val low = palette.low.toOklab().toOklch()
            return arrayOf(
                redSafe(colourOf(0.84f, min(high.chroma, 0.11f), high.hue)),
                redSafe(colourOf(0.63f, min(mid.chroma, 0.15f), mid.hue)),
                redSafe(colourOf(0.40f, min(low.chroma, 0.09f), low.hue)),
                redSafe(colourOf(0.93f, min(high.chroma, 0.05f), high.hue)),
            )
        }

        /** Red over R + G + B in linear light, 0 for black. */
        fun redShare(colour: Color): Float {
            val r = toLinear(colour.red)
            val sum = r + toLinear(colour.green) + toLinear(colour.blue)
            return if (sum > 0f) r / sum else 0f
        }

        /** [colour] with its chroma lowered until it holds no more red than [RED_SHARE_LIMIT]. */
        fun redSafe(colour: Color): Color {
            if (redShare(colour) <= RED_SHARE_LIMIT) return colour
            val lch = colour.toOklab().toOklch()
            var chroma = lch.chroma
            while (chroma > 0f) {
                chroma = max(0f, chroma - 0.004f)
                val tried = colourOf(lch.lightness, chroma, lch.hue)
                if (redShare(tried) <= RED_SHARE_LIMIT) return tried
            }
            return colourOf(lch.lightness, 0f, lch.hue)
        }

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun linear(colour: Color, into: FloatArray, light: Float) {
            into[0] = toLinear(colour.red) * light
            into[1] = toLinear(colour.green) * light
            into[2] = toLinear(colour.blue) * light
        }

        private fun packed(rgb: FloatArray): Int =
            (encode(rgb[0]) shl 16) or (encode(rgb[1]) shl 8) or encode(rgb[2])

        private fun argb(alpha: Float, rgb: Int): Int = ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or rgb

        private fun toLinear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

        private fun encode(value: Float): Int {
            val v = value.coerceIn(0f, 1f)
            val e = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
            return (e * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
    }
}
