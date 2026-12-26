package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.lit
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import androidx.compose.ui.graphics.toArgb
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Hidden-line removal for a stack of ridges that share one set of x positions.
 *
 * The rows are offered from the nearest to the farthest. The ink keeps the silhouette: the highest
 * point on screen (the smallest y) that any nearer row reached at each shared x, below the view at
 * first. A row is visible where it stands above that silhouette by at least half a stroke. Inside a
 * column the gap is linear, so a change of sign is cut at t = g0 / (g0 - g1), and a hidden stretch
 * starts a new contour. The silhouette takes the row only after the whole row is tested.
 *
 * Inside a column the silhouette is the lower envelope of straight segments, so it bends only where
 * the nearer winner changes. Each column keeps one such bend, the one farthest from its chord.
 * Dropping any other bend only ever hides a little more, never shows a line that should be hidden.
 */
internal class RidgeOcclusion(private val most: Int = MOST_VERTICES) {
    private val silhouette = FloatArray(most)
    private val bendT = FloatArray(most)
    private val bendY = FloatArray(most)
    private var count = 0

    /** How many visible pieces the last [emit] started. */
    var pieces: Int = 0
        private set

    /** Starts a new frame of [vertices] shared x positions, with nothing in front yet. */
    fun begin(vertices: Int) {
        count = min(vertices, most)
        silhouette.fill(Float.POSITIVE_INFINITY, 0, count)
        bendT.fill(-1f, 0, count)
    }

    /**
     * Adds the visible part of one row to [path] and then lays the row into the silhouette.
     * [xs] and [ys] hold its screen points; [half] is half the stroke.
     */
    fun emit(xs: FloatArray, ys: FloatArray, half: Float, path: Path) {
        pieces = 0
        var down = false
        for (k in 0 until count - 1) {
            val bt = bendT[k]
            if (bt > 0f && bt < 1f) {
                down = piece(xs, ys, k, 0f, bt, silhouette[k], bendY[k], half, down, path)
                down = piece(xs, ys, k, bt, 1f, bendY[k], silhouette[k + 1], half, down, path)
            } else {
                down = piece(xs, ys, k, 0f, 1f, silhouette[k], silhouette[k + 1], half, down, path)
            }
        }
        lay(ys)
    }

    /** One straight piece of column [k] from t0 to t1, against a silhouette from s0 to s1. */
    private fun piece(
        xs: FloatArray, ys: FloatArray, k: Int, t0: Float, t1: Float, s0: Float, s1: Float,
        half: Float, wasDown: Boolean, path: Path,
    ): Boolean {
        val y0 = ys[k] + (ys[k + 1] - ys[k]) * t0
        val y1 = ys[k] + (ys[k + 1] - ys[k]) * t1
        val g0 = gap(s0, y0, half)
        val g1 = gap(s1, y1, half)
        var down = wasDown
        if (g0 > 0f && g1 > 0f) {
            if (!down) start(xs, ys, k, t0, path)
            lineAt(xs, ys, k, t1, path)
            return true
        }
        if (g0 <= 0f && g1 <= 0f) return false
        val cut = t0 + (t1 - t0) * (g0 / (g0 - g1))
        if (g0 > 0f) {
            if (!down) start(xs, ys, k, t0, path)
            lineAt(xs, ys, k, cut, path)
            down = false
        } else {
            start(xs, ys, k, cut, path)
            lineAt(xs, ys, k, t1, path)
            down = true
        }
        return down
    }

    private fun start(xs: FloatArray, ys: FloatArray, k: Int, t: Float, path: Path) {
        path.moveTo(xs[k] + (xs[k + 1] - xs[k]) * t, ys[k] + (ys[k + 1] - ys[k]) * t)
        pieces++
    }

    private fun lineAt(xs: FloatArray, ys: FloatArray, k: Int, t: Float, path: Path) {
        path.lineTo(xs[k] + (xs[k + 1] - xs[k]) * t, ys[k] + (ys[k + 1] - ys[k]) * t)
    }

    // The best bend found so far for the column being laid.
    private var bestT = -1f
    private var bestY = 0f
    private var bestLift = 0f

    /** Lays row [ys] into the silhouette, keeping one bend per column. */
    private fun lay(ys: FloatArray) {
        for (k in 0 until count - 1) {
            val s0 = silhouette[k]
            val s1 = silhouette[k + 1]
            val y0 = ys[k]
            val y1 = ys[k + 1]
            val n0 = min(s0, y0)
            val n1 = min(s1, y1)
            val bt = bendT[k]
            val by = bendY[k]
            bestT = -1f
            bestY = 0f
            bestLift = EPSILON
            if (s0.isFinite() && s1.isFinite()) {
                // A candidate bend is the old one, or where the row crosses a piece of the old silhouette.
                if (bt > 0f && bt < 1f) {
                    consider(bt, s0, s1, bt, by, y0, y1, n0, n1)
                    consider(crossing(0f, bt, s0, by, y0, y1), s0, s1, bt, by, y0, y1, n0, n1)
                    consider(crossing(bt, 1f, by, s1, y0, y1), s0, s1, bt, by, y0, y1, n0, n1)
                } else {
                    consider(crossing(0f, 1f, s0, s1, y0, y1), s0, s1, -1f, 0f, y0, y1, n0, n1)
                }
            }
            bendT[k] = bestT
            bendY[k] = bestY
        }
        for (k in 0 until count) silhouette[k] = min(silhouette[k], ys[k])
    }

    /** The t in (a, b) where the old silhouette from sa to sb crosses the row, or -1. */
    private fun crossing(a: Float, b: Float, sa: Float, sb: Float, y0: Float, y1: Float): Float {
        val da = sa - (y0 + (y1 - y0) * a)
        val db = sb - (y0 + (y1 - y0) * b)
        if ((da > 0f) == (db > 0f) || da == db) return -1f
        return a + (b - a) * (da / (da - db))
    }

    /** Keeps the envelope point at [t] as the bend when it stands farther above the new chord. */
    private fun consider(t: Float, s0: Float, s1: Float, bt: Float, by: Float, y0: Float, y1: Float, n0: Float, n1: Float) {
        if (t <= 0f || t >= 1f) return
        val old = when {
            bt <= 0f || bt >= 1f -> s0 + (s1 - s0) * t
            t <= bt -> s0 + (by - s0) * (t / bt)
            else -> by + (s1 - by) * ((t - bt) / (1f - bt))
        }
        // The envelope is a lower envelope of straight lines, so it only ever sags below its chord.
        val y = min(old, y0 + (y1 - y0) * t)
        val lift = y - (n0 + (n1 - n0) * t)
        if (lift > bestLift) {
            bestT = t
            bestY = y
            bestLift = lift
        }
    }

    internal companion object {
        /** The most shared x positions in a row. */
        const val MOST_VERTICES = 512

        /** A bend that lifts the envelope less than this, in pixels, is not kept. */
        const val EPSILON = 0.05f

        /** The signed gap: positive where the row stands above the silhouette by more than [half]. */
        fun gap(silhouette: Float, y: Float, half: Float): Float =
            if (silhouette.isInfinite()) BIG else silhouette - y - half

        private const val BIG = 1e6f
    }
}

/**
 * The colours of the ridges: ivory lines on black under the Artist look.
 *
 * Another palette tints the lines with its high colour and the ground with its background, kept dark
 * so the lines always read. No line colour holds more red than [LINE_RED_SHARE] in linear light,
 * so a ridge that moves cannot flash saturated red. Older rows are a little dimmer. The light the
 * flash guard allows scales the lines and the ground in linear light.
 */
internal class RidgeInk {
    /** The ground of the last [prepare], after the light. */
    var ground: Color = BLACK
        private set

    // The row colours as packed values, so a new light allocates nothing.
    private val rows = LongArray(MOST_ROWS) { IVORY.value.toLong() }
    private val peaks = LongArray(MOST_ROWS) { IVORY.value.toLong() }
    private val slopes = IntArray(SLOPES)
    private var preparedFor: VizPalette? = null

    /** How strongly the lines are drawn, for the glow of the last [prepare]. */
    var lineAlpha = 1f
        private set

    /** Goes up each time the colours of the lines change. */
    var version = 0
        private set
    private var preparedLight = Float.NaN
    private var preparedGlow = Float.NaN
    private var preparedRows = -1

    /** The colour of row [j], 0 the nearest. */
    fun row(j: Int): Color = Color(rows[j.coerceIn(0, MOST_ROWS - 1)].toULong())

    /** The colour of row [j] at the top of its ridges. */
    fun peak(j: Int): Color = Color(peaks[j.coerceIn(0, MOST_ROWS - 1)].toULong())

    /** The light on the slope just under a line that stands [high], 0 to 1, over the ground. */
    fun slope(high: Float): Int = slopes[(high.coerceIn(0f, 1f) * (SLOPES - 1) + 0.5f).toInt()]

    /** Works out the colours of [count] rows for [palette] at [light], with the lines at [glow] of full. */
    fun prepare(palette: VizPalette, light: Float, glow: Float, count: Int) {
        val bright = light.coerceIn(0f, 1f)
        // A glow in steps of 1/128 keeps a slow level from working the colours out every frame.
        val lines = (glow.coerceIn(0f, 1f) * GLOW_STEPS).roundToInt() / GLOW_STEPS
        val n = count.coerceIn(1, MOST_ROWS)
        if (palette === preparedFor && bright == preparedLight && lines == preparedGlow && n == preparedRows) return
        // The glow dims the lines through [lineAlpha], so only the other three change their colours.
        if (palette !== preparedFor || bright != preparedLight || n != preparedRows) version++
        lineAlpha = lines.pow(1f / 2.2f)
        preparedFor = palette
        preparedLight = bright
        preparedGlow = lines
        preparedRows = n
        val own = if (palette === VizPalette.Artist) 1f else palette.ownShare
        val line = ownOr(own, { IVORY }, { lineFor(palette) })
        val base = ownOr(own, { BLACK }, { groundFor(palette) })
        ground = lit(base, bright)
        for (j in 0 until n) {
            val age = if (n > 1) j / (n - 1f) else 0f
            val own = bright * (1f - FAR_DIM * age)
            rows[j] = lit(line, own * LINE_LIGHT * FOOT_LIGHT).value.toLong()
            peaks[j] = lit(line, own * PEAK_LIGHT).value.toLong()
        }
        val from = ground.toArgb()
        val to = lit(line, bright * lines * SLOPE_LIGHT).toArgb()
        for (s in 0 until SLOPES) {
            val t = s / (SLOPES - 1f)
            var packed = 0xFF
            for (byte in 2 downTo 0) {
                val shift = byte * 8
                val a = (from shr shift) and 0xFF
                val b = (to shr shift) and 0xFF
                packed = (packed shl 8) or (a + (b - a) * t + 0.5f).toInt()
            }
            slopes[s] = packed
        }
    }

    /** Forgets the colours, so the next [prepare] works them out again. */
    fun reset() {
        preparedFor = null
        preparedLight = Float.NaN
        preparedGlow = Float.NaN
        preparedRows = -1
    }

    internal companion object {
        /** The look's swatches: near black, two greys and ivory. */
        val BLACK = Color(0xFF030303)
        val SHADOW = Color(0xFF404040)
        val GREY = Color(0xFFA2A2A2)
        val IVORY = Color(0xFFF4F3ED)

        /** Lines under the Artist palette: neutral ivory on black. */
        val LOOK = ArtistLook(background = BLACK, low = SHADOW, mid = GREY, high = IVORY, cap = IVORY,
            materials = mapOf("ground" to BLACK, "line" to IVORY))

        /** The most rows a stack draws. */
        const val MOST_ROWS = 32

        /** How much dimmer the farthest row is than the nearest. */
        const val FAR_DIM = 0.26f

        /** The light of the nearest line at full level, in linear light. Brighter fine lines read as flashes when they move. */
        const val LINE_LIGHT = 0.8f

        /** A line at its foot and at its peak, as shares of that light, and the light on the slope under a full ridge. */
        const val FOOT_LIGHT = 0.65f
        const val PEAK_LIGHT = 0.85f
        const val SLOPE_LIGHT = 0.045f
        private const val SLOPES = 64

        private const val GLOW_STEPS = 128f

        /** The most red a line may hold. The pale lines were tuned under the shared limit, and keep their look. */
        const val LINE_RED_SHARE = 0.7f

        /** A light line in the hue of [palette]'s high colour, held under the red rule. */
        fun lineFor(palette: VizPalette): Color {
            val high = palette.high.toOklab().toOklch()
            return redSafe(0.92f, min(high.chroma, 0.09f), high.hue, LINE_RED_SHARE)
        }

        /** A dark ground in the hue of [palette]'s background. */
        fun groundFor(palette: VizPalette): Color {
            val back = palette.background.toOklab().toOklch()
            return colourOf(min(back.lightness, 0.16f), min(back.chroma, 0.035f), back.hue)
        }
    }
}
