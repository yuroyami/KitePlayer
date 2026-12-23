package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.cuspLightness
import io.github.yuroyami.kiteplayer.audioviz.viz.mostChroma
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

/**
 * The colour of the light in [Honeycomb]'s glass: acid hues that travel through the hive.
 *
 * A scheme is a cycle of three hues, baked into a table of [STEPS] colours. Each cell reads the
 * table at its own [phase], so a phase that moves carries the hues through the walls. A change of
 * scheme spreads from one cell as a front: [turn] holds how far the front has passed each cell,
 * from the old scheme at 0 to the new one at 1. A cell under the front dims for a moment between
 * the two, so the front reads as a line and no blend of two hues lands on red.
 *
 * Between two hues the table walks the hue circle on the side that misses red, and every colour is
 * held under [RED_SAFE], the red share of the flash rule less a margin.
 */
internal class HiveInk {

    /** The old and the new scheme, as red, green and blue display values in a cycle of [STEPS]. */
    private val from = FloatArray(STEPS * 3)
    private val to = FloatArray(STEPS * 3)

    /** The scheme each table holds, and the palette both were baked for. */
    var fromScheme = OPENING
        private set
    var toScheme = OPENING
        private set
    private var bakedFor: VizPalette? = null

    /** Each cell's place on the cycle, in cycles, and how far the front of the last change has passed it. */
    var phase = FloatArray(0)
        private set
    var turn = FloatArray(0)
        private set

    /** The colour of the last [read]. */
    var r = 0f
        private set
    var g = 0f
        private set
    var b = 0f
        private set

    /** Sizes the cell arrays for [cells] cells. A new size starts every cell on the new scheme. */
    fun resize(cells: Int) {
        if (phase.size == cells) return
        phase = FloatArray(cells)
        turn = FloatArray(cells) { 1f }
    }

    /** Back to the opening scheme with no cells, as a restart does. */
    fun reset() {
        fromScheme = OPENING
        toScheme = OPENING
        bakedFor = null
        phase = FloatArray(0)
        turn = FloatArray(0)
    }

    /** Bakes both schemes again for [palette] when it is not the one they were baked for. */
    fun prepare(palette: VizPalette) {
        if (palette === bakedFor) return
        bakedFor = palette
        bake(from, fromScheme, palette)
        bake(to, toScheme, palette)
    }

    /** Starts a change to [scheme]: what each cell shows now becomes the old scheme. */
    fun change(scheme: Int) {
        to.copyInto(from)
        fromScheme = toScheme
        toScheme = scheme
        turn.fill(0f)
        bakedFor?.let { bake(to, scheme, it) }
    }

    /** Ends a change once its front has passed every cell. */
    fun settle() {
        if (fromScheme == toScheme) return
        to.copyInto(from)
        fromScheme = toScheme
    }

    /** Reads cell [cell]'s light at [shift] cycles past its phase into [r], [g] and [b]. */
    fun read(cell: Int, shift: Float) {
        val p = phase[cell] + shift
        val m = turn[cell]
        if (m >= 1f || fromScheme == toScheme) {
            lookup(to, p, 1f, false)
            return
        }
        val old = ((FRONT_KEEP - m) / FRONT_KEEP).coerceIn(0f, 1f)
        val new = ((m - (1f - FRONT_KEEP)) / FRONT_KEEP).coerceIn(0f, 1f)
        lookup(from, p, old, false)
        lookup(to, p, new, true)
        // Two safe hues can still sum to a red, so a colour under the front is held as well.
        safe(r, g, b)
        r = sr; g = sg; b = sb
    }

    private fun lookup(table: FloatArray, p: Float, weight: Float, add: Boolean) {
        val at = (p - floor(p)) * STEPS
        val i = at.toInt().coerceIn(0, STEPS - 1)
        val j = (i + 1) % STEPS
        val t = at - i
        val cr = (table[i * 3] + (table[j * 3] - table[i * 3]) * t) * weight
        val cg = (table[i * 3 + 1] + (table[j * 3 + 1] - table[i * 3 + 1]) * t) * weight
        val cb = (table[i * 3 + 2] + (table[j * 3 + 2] - table[i * 3 + 2]) * t) * weight
        if (add) {
            r += cr; g += cg; b += cb
        } else {
            r = cr; g = cg; b = cb
        }
    }

    /** Writes [scheme] for [palette] into [table], with the acid hues for the share of the own look in it (#1463). */
    private fun bake(table: FloatArray, scheme: Int, palette: VizPalette) {
        val own = palette.ownShare
        if (own <= 0f || own >= 1f) {
            bake(table, scheme, palette, own = own >= 1f)
            return
        }
        bake(table, scheme, palette, own = false)
        bake(mixing, scheme, palette, own = true)
        for (i in table.indices) table[i] += (mixing[i] - table[i]) * own
    }

    private val mixing = FloatArray(STEPS * 3)

    private fun bake(table: FloatArray, scheme: Int, palette: VizPalette, own: Boolean) {
        val anchors = FloatArray(9)
        if (own) {
            ACID_SCHEMES[scheme].copyInto(anchors)
        } else {
            // The palette's own span, at the strongest colour it shows, less the palette's own greyness.
            val grey = (palette.mid.toOklab().toOklch().chroma / FULL_CHROMA).coerceIn(0f, 1f)
            for (k in 0 until 3) {
                val hue = palette.baseHue + wrap(PLACES[scheme][k]) * palette.hueSpan
                val l = (cuspLightness(hue) + LIFTS[scheme]).coerceIn(0.32f, 0.92f)
                anchors[k * 3] = l
                anchors[k * 3 + 1] = (mostChroma(l, hue) - HEADROOM).coerceAtLeast(0f) * grey * CHROMA_SHARE[scheme]
                anchors[k * 3 + 2] = hue
            }
        }
        val per = STEPS / 3
        for (k in 0 until 3) {
            val n = (k + 1) % 3
            val l0 = anchors[k * 3]; val h0 = anchors[k * 3 + 2]
            val l1 = anchors[n * 3]; val h1 = anchors[n * 3 + 2]
            // Each hue's chroma as a share of the most its lightness and hue allow.
            val s0 = (anchors[k * 3 + 1] / (mostChroma(l0, h0) - HEADROOM).coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
            val s1 = (anchors[n * 3 + 1] / (mostChroma(l1, h1) - HEADROOM).coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
            val turn = arc(h0, h1)
            for (s in 0 until per) {
                // Each hue holds for a stretch and then turns quickly into the next, so a scheme reads as its own hues.
                val t = smooth(((s / per.toFloat()) - HOLD) / (1f - 2f * HOLD))
                val h = h0 + turn * t
                // On the way between two hues the lightness leans to where the hue on the way is most
                // colourful, so a walk from cyan to magenta passes a deep violet rather than a pale lilac.
                val straight = l0 + (l1 - l0) * t
                val l = (straight + (cuspLightness(h) - straight) * CUSP_PULL * 4f * t * (1f - t)).coerceIn(0.4f, 0.95f)
                val c = (mostChroma(l, h) - HEADROOM).coerceAtLeast(0f) * (s0 + (s1 - s0) * t)
                val colour = colourOf(l, c, h)
                val at = (k * per + s) * 3
                safe(colour.red, colour.green, colour.blue)
                table[at] = sr; table[at + 1] = sg; table[at + 2] = sb
            }
        }
    }

    // The colour the last call of [safe] gave.
    private var sr = 0f
    private var sg = 0f
    private var sb = 0f

    /** The colour (r, g, b) held under [RED_SAFE], leaning toward yellow or magenta, into [sr], [sg] and [sb]. */
    private fun safe(r: Float, g: Float, b: Float) {
        var cg = g
        var cb = b
        var guard = 0
        while (redShare(r, cg, cb) > RED_SAFE && guard < 40) {
            if (cg >= cb) cg += (r - cg) * 0.08f else cb += (r - cb) * 0.08f
            guard++
        }
        sr = r; sg = cg; sb = cb
    }

    internal companion object {
        /** Colours per cycle of three hues. */
        const val STEPS = 48

        /** Under a front each scheme keeps this much of its light, so a cell half way shows both at about a third. */
        const val FRONT_KEEP = 0.7f

        /** The schemes. The plain ones take turns at each section. */
        const val OPENING = 0
        const val TOXIC = 1
        const val SOLAR = 2
        const val RAVE = 3
        const val COOL = 4
        const val FRENZY = 5
        const val SCHEMES = 6
        val PLAIN = intArrayOf(OPENING, TOXIC, SOLAR)
        val NAMES = listOf("Opening", "Toxic", "Solar", "Rave", "Cool", "Frenzy")

        /** The highest red share a baked colour keeps, and the most any read may show, both under the red rule's 0.8. */
        const val RED_SAFE = 0.68f
        const val RED_LIMIT = 0.72f

        /** How far a walk between two hues leans to the lightness where the hue on the way is most colourful. */
        private const val CUSP_PULL = 0.7f
        private const val GAMMA = 2.2f

        /** Red sits near this hue in degrees. A walk between two hues goes round the other way. */
        const val RED_HUE = 29f
        private const val HEADROOM = 0.02f
        private const val FULL_CHROMA = 0.12f

        /** Under a palette other than Artist: each scheme's three places in the palette's span, its lift and its chroma. */
        private val PLACES = arrayOf(
            floatArrayOf(0f, 0.33f, 0.67f),
            floatArrayOf(0.15f, 0.5f, 0.85f),
            floatArrayOf(0.3f, 0.62f, 0.95f),
            floatArrayOf(0.08f, 0.42f, 0.75f),
            floatArrayOf(0.55f, 0.75f, 0.95f),
            floatArrayOf(0.6f, 0.9f, 0.25f),
        )
        private val LIFTS = floatArrayOf(0f, 0.02f, 0.04f, 0.06f, -0.14f, 0.06f)
        private val CHROMA_SHARE = floatArrayOf(1f, 1f, 1f, 1f, 0.7f, 1f)

        /** The acid hues of the Artist look. */
        val LIME = androidx.compose.ui.graphics.Color(0xFFB4FF1E)
        val CYAN = androidx.compose.ui.graphics.Color(0xFF00F0FF)
        val ULTRAVIOLET = androidx.compose.ui.graphics.Color(0xFF9A4BFF)
        val MAGENTA = androidx.compose.ui.graphics.Color(0xFFFF1ED8)
        val HOT_YELLOW = androidx.compose.ui.graphics.Color(0xFFFFEA1A)
        val DEEP_TEAL = androidx.compose.ui.graphics.Color(0xFF00A8BC)
        val INDIGO = androidx.compose.ui.graphics.Color(0xFF5042F0)
        val ICE = androidx.compose.ui.graphics.Color(0xFF5FB8FF)

        /** Each Artist scheme as three hues of (lightness, chroma, hue), pushed to the screen's edge. */
        private val ACID_SCHEMES: Array<FloatArray> = arrayOf(
            anchorsOf(CYAN, ULTRAVIOLET, LIME, vivid = true),
            anchorsOf(LIME, MAGENTA, CYAN, vivid = true),
            anchorsOf(HOT_YELLOW, ULTRAVIOLET, CYAN, vivid = true),
            anchorsOf(MAGENTA, HOT_YELLOW, CYAN, vivid = true),
            anchorsOf(ICE, INDIGO, DEEP_TEAL, vivid = false),
            anchorsOf(HOT_YELLOW, MAGENTA, ULTRAVIOLET, vivid = true),
        )

        private fun anchorsOf(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color, c: androidx.compose.ui.graphics.Color, vivid: Boolean): FloatArray {
            val out = FloatArray(9)
            listOf(a, b, c).forEachIndexed { k, colour ->
                val lch = colour.toOklab().toOklch()
                out[k * 3] = lch.lightness
                out[k * 3 + 1] = if (vivid) max(lch.chroma, mostChroma(lch.lightness, lch.hue) - HEADROOM) else lch.chroma
                out[k * 3 + 2] = lch.hue
            }
            return out
        }

        /** The turn in degrees from [from] to [to] that misses red: the shorter one unless red lies on it. */
        fun arc(from: Float, to: Float): Float {
            var short = (to - from) % 360f
            if (short > 180f) short -= 360f
            if (short < -180f) short += 360f
            val long = if (short >= 0f) short - 360f else short + 360f
            return if (crosses(from, short)) long else short
        }

        /** Whether a turn of [turn] degrees from [from] passes the red hue, ends included. */
        private fun crosses(from: Float, turn: Float): Boolean {
            var off = (RED_HUE - from) % 360f
            if (off < 0f) off += 360f
            return if (turn >= 0f) off <= turn else off == 0f || off >= 360f + turn
        }

        /** Red's share of R + G + B in linear light, the measure of the red flash rule. */
        fun redShare(r: Float, g: Float, b: Float): Float {
            val lr = r.coerceAtLeast(0f).pow(GAMMA)
            val sum = lr + g.coerceAtLeast(0f).pow(GAMMA) + b.coerceAtLeast(0f).pow(GAMMA)
            return if (sum > 0f) lr / sum else 0f
        }

        private fun wrap(x: Float): Float = x - floor(x)

        private fun smooth(x: Float): Float {
            val t = x.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** The share of the way from one hue to the next that each end holds its hue. */
        private const val HOLD = 0.28f
    }
}
