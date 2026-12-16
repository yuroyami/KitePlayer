package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The material of Twin Bloom's two poppies: thin petals lit from behind and to the upper left.
 *
 * Each petal reads darker near its root and where it turns away from the viewer, because the light
 * then crosses more dye. A narrow band at the rim is thinner and lighter. The left flower has a
 * dark wine inside, a red body and a coral edge. The right flower has mauve recesses, a pale salmon
 * body and a peach edge. Both hearts are gold.
 *
 * All colours are worked out in linear light once per palette and light, so a steady run converts
 * nothing. No colour passes [RED_SHARE_LIMIT] of red in linear light, so a petal that moves over the
 * black ground can never flash saturated red.
 */
internal class BloomLight {

    /** One flower's dye in linear light: root, body, rim, a long path, the veins. */
    class Dye {
        val inside = FloatArray(3)
        val body = FloatArray(3)
        val edge = FloatArray(3)
        val deep = FloatArray(3)
        val vein = FloatArray(3)
    }

    val left = Dye()
    val right = Dye()

    /** The ground as packed ARGB, after the light. */
    var ground: Int = 0
        private set

    // The hearts, packed ARGB without alpha, after the light.
    var seed: Int = 0
        private set
    var seedRay: Int = 0
        private set
    var filament: Int = 0
        private set
    var anther: Int = 0
        private set

    private var preparedFor: VizPalette? = null
    private var preparedLight = Float.NaN

    /** Works out the colours for [palette] at [light], the share of full light allowed. */
    fun prepare(palette: VizPalette, light: Float) {
        val bright = light.coerceIn(0f, 1f)
        if (palette === preparedFor && bright == preparedLight) return
        preparedFor = palette
        preparedLight = bright
        val own = palette === LOOK.palette
        val l = if (own) LEFT_STOPS else stopsOf(palette, left = true)
        val r = if (own) RIGHT_STOPS else stopsOf(palette, left = false)
        fill(left, l)
        fill(right, r)
        ground = packed(GROUND, bright)
        seed = packed(SEED, bright)
        seedRay = packed(SEED_RAY, bright)
        filament = packed(FILAMENT, bright)
        anther = packed(ANTHER, bright)
    }

    /** Forgets the colours, so the next [prepare] works them out again. */
    fun reset() {
        preparedFor = null
        preparedLight = Float.NaN
    }

    private fun fill(dye: Dye, stops: Array<Color>) {
        linear(stops[0], dye.inside)
        linear(stops[1], dye.body)
        linear(stops[2], dye.edge)
        linear(stops[3], dye.deep)
        linear(stops[4], dye.vein)
    }

    /**
     * The colour of one petal corner as packed RGB, before alpha.
     *
     * [s] runs from the root to the lip, [rim] is how near the corner is to the edge (0 to 1),
     * [facing] is the absolute cosine between the petal and the view, [lit] the cosine toward the
     * light on the side the viewer sees, and [stripe] a fine change along the veins near 1.
     */
    fun shade(dye: Dye, s: Float, rim: Float, facing: Float, lit: Float, stripe: Float, light: Float): Int {
        val base = smooth(0.05f, 0.62f, s)
        // A grazing petal is a longer path through the dye, so it reads deeper.
        val thick = smooth(0.25f, 0.9f, 1f - facing) * DEEP_MOST
        val edge = rim * EDGE_MOST
        val half = 0.5f + 0.5f * lit
        val diffuse = AMBIENT + (1f - AMBIENT) * half * half * half * 1.25f
        // Light passing through a thin grazing rim adds a little of the edge colour.
        val glow = TRANSLUCENCY * (1f - facing) * rim
        // A surface turned to the light passes the most of it, toward the edge colour.
        val toLight = max(0f, lit)
        val sheen = SHEEN * toLight * toLight * toLight * toLight * base
        val k = diffuse * stripe * light
        var packed = 0
        for (c in 0..2) {
            var v = dye.inside[c] + (dye.body[c] - dye.inside[c]) * base
            v += (dye.deep[c] - v) * thick
            v += (dye.edge[c] - v) * edge
            v += (dye.edge[c] - v) * sheen
            v = v * k + dye.edge[c] * glow * light
            packed = (packed shl 8) or encode(v)
        }
        return packed
    }

    internal companion object {
        val GROUND = Color(0xFF080506)

        // The reference colours of the plan, before the red rule: #9B2117, #EA4F37 and #FFC7B4.
        val WINE_REFERENCE = Color(0xFF9B2117)
        val VERMILION_REFERENCE = Color(0xFFEA4F37)
        val SHELL = Color(0xFFFFC7B4)

        /** The most red any petal colour may hold: red over R + G + B in linear light, under the rule's 0.8. */
        const val RED_SHARE_LIMIT = 0.76f

        /** The red flower's stops, each lowered in chroma until the red rule passes it. */
        val WINE = redSafe(Color(0xFF5E2622))
        val VERMILION = redSafe(Color(0xFFB4483C))
        val CORAL = redSafe(Color(0xFFE8705A))
        val WINE_DEEP = redSafe(Color(0xFF341412))
        val WINE_VEIN = redSafe(Color(0xFF4A1E1C))

        val MAUVE = Color(0xFF5E3A40)
        val SALMON = Color(0xFFEAB09A)
        val PEACH = Color(0xFFFFD6C2)
        val ROSE = Color(0xFF8A5A5A)
        val ROSE_VEIN = Color(0xFF9E6B5A)

        val SEED = Color(0xFFB4A450)
        val SEED_RAY = Color(0xFF4E4220)
        val FILAMENT = Color(0xFF2A1C16)
        val ANTHER = Color(0xFFF0C64A)

        private val LEFT_STOPS = arrayOf(WINE_DEEP, VERMILION, CORAL, WINE, WINE_VEIN)
        private val RIGHT_STOPS = arrayOf(MAUVE, SALMON, PEACH, ROSE, ROSE_VEIN)

        /** Twin Bloom's look under the Artist palette: the red flower low and middle, the pale one high. */
        val LOOK = ArtistLook(background = GROUND, low = WINE, mid = VERMILION, high = SHELL, cap = ANTHER,
            materials = mapOf("ground" to GROUND, "wine" to WINE, "vermilion" to VERMILION, "coral" to CORAL,
                "mauve" to MAUVE, "salmon" to SALMON, "peach" to PEACH, "seed" to SEED, "anther" to ANTHER))

        const val AMBIENT = 0.07f
        const val DEEP_MOST = 0.85f
        const val EDGE_MOST = 0.5f
        const val TRANSLUCENCY = 0.25f
        const val SHEEN = 0.75f

        /**
         * The five dye stops of one flower for a palette other than Artist: the left flower from the
         * palette's middle colour, the right one from its high colour, a clear step lighter.
         */
        fun stopsOf(palette: VizPalette, left: Boolean): Array<Color> {
            val from = (if (left) palette.mid else palette.high).toOklab().toOklch()
            val c = min(from.chroma, if (left) 0.15f else 0.09f)
            val lift = if (left) 0f else 0.24f
            return arrayOf(
                redSafe(colourOf(0.28f + lift, c * 0.6f, from.hue)),
                redSafe(colourOf(0.56f + lift, c, from.hue)),
                redSafe(colourOf(min(0.95f, 0.76f + lift * 0.6f), c * 0.7f, from.hue)),
                redSafe(colourOf(0.36f + lift, c * 0.8f, from.hue)),
                redSafe(colourOf(0.30f + lift, c * 0.7f, from.hue)),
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

        private fun linear(colour: Color, into: FloatArray) {
            into[0] = toLinear(colour.red)
            into[1] = toLinear(colour.green)
            into[2] = toLinear(colour.blue)
        }

        private fun packed(colour: Color, light: Float): Int =
            (0xFF shl 24) or (encode(toLinear(colour.red) * light) shl 16) or
                (encode(toLinear(colour.green) * light) shl 8) or encode(toLinear(colour.blue) * light)

        private fun toLinear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

        // Linear light to an sRGB byte through a table, so a frame of corners costs no power calls.
        private const val TABLE = 4096
        private val ENCODED = IntArray(TABLE + 1) { index ->
            val v = index / TABLE.toFloat()
            val e = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
            (e * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        fun encode(value: Float): Int = ENCODED[(value.coerceIn(0f, 1f) * TABLE + 0.5f).toInt()]
    }
}
