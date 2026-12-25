package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.audioviz.viz.Oklch
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.chromaThatFits
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.lit
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mostChroma
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOrStops
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The canvas path of [Contour], for surfaces without runtime shaders: the same sheets as the
 * shader, cut from the same height map.
 *
 * The grid is first smoothed with the shader's own B-spline weights, so a vertex holds the height
 * the shader shows there. Each cell is split into two triangles. In a saddle cell the sign of
 * f00 · f11 - f10 · f01, with the level subtracted from the corners, picks the diagonal, so the
 * two paths join the same corners. Each sheet is filled from low to high as the part of each
 * triangle at or above its level. Three soft copies of it, shifted away from the light, come first
 * and are its shadow on the sheets below. A lit copy comes next, and the sheet itself, shifted a
 * little away from the light, leaves a lit band along the edges that face the light. Antialiased
 * lips then trace every sheet edge, and the red waterline of the upper bank is stroked once.
 */
internal class PaperMarch {

    private val mesh = TriangleMesh(maxVertices = MESH_VERTICES, maxIndices = MESH_VERTICES * 3)

    // The smoothed grid at the drawn stride, its positions and banks.
    private val values = FloatArray(PaperRelief.CELLS)
    private val banks = FloatArray(PaperRelief.CELLS)
    private val px = FloatArray(PaperRelief.CELLS)
    private val py = FloatArray(PaperRelief.CELLS)
    private val wideRows = FloatArray(PaperRelief.CELLS)
    private var across = 0
    private var down = 0

    // The cream lips by how much sound lights them, dimmest first, and the rings on the water.
    private val creamPaths = Array(CREAMS) { Path() }
    private val ringPaths = Array(Contour.RINGS) { Path() }
    private val sounds = FloatArray(PaperRelief.CELLS)
    private val redPath = Path()
    private val lipPaths = Array(2 * LEVELS) { Path() }

    // One clipped polygon, at most four corners.
    private val polyX = FloatArray(4)
    private val polyY = FloatArray(4)
    private val polySound = FloatArray(4)

    private var stroke = Stroke(1f)
    private var creamStroke = Stroke(1f)
    private var redStroke = Stroke(1f)

    /** Draws [relief] into the whole scope with [ink], at every [stride]th vertex. */
    fun draw(scope: DrawScope, relief: PaperRelief, ink: PaperInk, stride: Int, look: PaperLook) {
        val width = scope.size.width
        val height = scope.size.height
        scope.drawRect(Color(ink.sheetArgb(-2, true)))
        if (width < 1f || height < 1f) return
        sample(relief, stride, width, height)
        mesh.clear()
        val awayX = -look.lightX
        val awayY = -look.lightY
        // Each copy of a shadow darkens by the same share, so three of them reach the look's darkness.
        val copy = 1f - cbrt(1f - look.shadow.coerceIn(0f, 0.95f))
        ink.prepareLit(look.lit)
        for (level in -1 until LEVELS) {
            if (level >= 0) {
                // Soft copies of the sheet, shifted away from the light, before the sheet itself.
                for (step in 1..SHADOW_COPIES) {
                    val reach = look.litPx + look.shadowPx * step / SHADOW_COPIES
                    sheet(scope, level, ink.shadowArgb(copy), awayX * reach, awayY * reach, shadowOnly = true)
                }
                // The lit sheet, then the sheet itself shifted away from the light, which leaves a
                // lit band along the edges that face the light.
                sheet(scope, level, 0, 0f, 0f, shadowOnly = false, ink = ink, lit = true)
                sheet(scope, level, 0, awayX * look.litPx, awayY * look.litPx, shadowOnly = false, ink = ink)
            } else {
                sheet(scope, level, 0, 0f, 0f, shadowOnly = false, ink = ink)
            }
        }
        if (mesh.vertexCount > 0) scope.drawMesh(mesh)
        mesh.clear()
        lines(scope, ink, look)
    }

    /** The relief's heights smoothed with the B-spline, at every [stride]th vertex, and their positions. */
    private fun sample(relief: PaperRelief, stride: Int, width: Float, height: Float) {
        val columns = relief.columns
        val rows = relief.rows
        val source = relief.height
        // Rows first: the B-spline at each vertex is (1, 4, 1) / 6 of its neighbours.
        for (row in 0 until rows) {
            val base = row * columns
            for (column in 0 until columns) {
                val left = source[base + max(column - 1, 0)]
                val right = source[base + min(column + 1, columns - 1)]
                wideRows[base + column] = (left + 4f * source[base + column] + right) / 6f
            }
        }
        across = (columns - 1 + stride - 1) / stride + 1
        down = (rows - 1 + stride - 1) / stride + 1
        for (j in 0 until down) {
            val row = min(j * stride, rows - 1)
            for (i in 0 until across) {
                val column = min(i * stride, columns - 1)
                val above = wideRows[max(row - 1, 0) * columns + column]
                val below = wideRows[min(row + 1, rows - 1) * columns + column]
                val k = j * across + i
                values[k] = (above + 4f * wideRows[row * columns + column] + below) / 6f
                banks[k] = relief.bank[row * columns + column]
                sounds[k] = relief.glow[row * columns + column]
                px[k] = column / (columns - 1f) * width
                py[k] = row / (rows - 1f) * height
            }
        }
    }

    /** One sheet: the part of every triangle at or above [level], shifted by [dx], [dy]. */
    private fun sheet(
        scope: DrawScope, level: Int, shadow: Int, dx: Float, dy: Float, shadowOnly: Boolean, ink: PaperInk? = null,
        lit: Boolean = false,
    ) {
        val l = level.toFloat()
        // How much passing sound lightens this copy. A shadow, a lit edge and the water keep their own light.
        val heard = if (shadowOnly || lit || level < 0) 0f else PaperLook.SOUND_LIFT
        val upperColour = ink?.let { if (lit) it.litArgb(level, true) else it.sheetArgb(level, true) } ?: shadow
        val lowerColour = ink?.let { if (lit) it.litArgb(level, false) else it.sheetArgb(level, false) } ?: shadow
        for (j in 0 until down - 1) {
            for (i in 0 until across - 1) {
                val a = j * across + i
                val b = a + 1
                val d = a + across
                val c = d + 1
                val fa = values[a] - l
                val fb = values[b] - l
                val fc = values[c] - l
                val fd = values[d] - l
                val low = min(min(fa, fb), min(fc, fd))
                val high = max(max(fa, fb), max(fc, fd))
                // Nothing of this sheet here, or the next sheet covers all of it.
                if (high < 0f || low >= 1f) continue
                // A shadow only matters near the sheet's edge.
                if (shadowOnly && low >= SHADOW_BAND) continue
                // The diagonal that keeps the right corners joined in a saddle; a to c otherwise.
                val saddle = (fa >= 0f) == (fc >= 0f) && (fb >= 0f) == (fd >= 0f) && (fa >= 0f) != (fb >= 0f)
                val acrossAc = !saddle || joinsAc(fa, fb, fc, fd)
                val upper = banks[a] + banks[b] + banks[c] + banks[d] >= 2f
                val colour = if (upper) upperColour else lowerColour
                if (acrossAc) {
                    clip(scope, a, b, c, fa, fb, fc, colour, dx, dy, heard)
                    clip(scope, a, c, d, fa, fc, fd, colour, dx, dy, heard)
                } else {
                    clip(scope, a, b, d, fa, fb, fd, colour, dx, dy, heard)
                    clip(scope, b, c, d, fb, fc, fd, colour, dx, dy, heard)
                }
            }
        }
    }

    private fun soundOf(a: Int, b: Int, c: Int, d: Int): Float = (sounds[a] + sounds[b] + sounds[c] + sounds[d]) * 0.25f

    /** The part of triangle [p], [q], [r] where its value is at least 0, as one or two triangles. */
    private fun clip(scope: DrawScope, p: Int, q: Int, r: Int, fp: Float, fq: Float, fr: Float, colour: Int, dx: Float, dy: Float, heard: Float) {
        if (fp < 0f && fq < 0f && fr < 0f) return
        var n = 0
        n = corner(p, q, fp, fq, n)
        n = corner(q, r, fq, fr, n)
        n = corner(r, p, fr, fp, n)
        if (n < 3) return
        if (mesh.vertexCount + 4 > MESH_VERTICES) {
            scope.drawMesh(mesh)
            mesh.clear()
        }
        val first = mesh.vertex(polyX[0] + dx, polyY[0] + dy, brighter(colour, 1f + heard * polySound[0]))
        val second = mesh.vertex(polyX[1] + dx, polyY[1] + dy, brighter(colour, 1f + heard * polySound[1]))
        val third = mesh.vertex(polyX[2] + dx, polyY[2] + dy, brighter(colour, 1f + heard * polySound[2]))
        mesh.triangle(first, second, third)
        if (n == 4) {
            val fourth = mesh.vertex(polyX[3] + dx, polyY[3] + dy, brighter(colour, 1f + heard * polySound[3]))
            mesh.triangle(first, third, fourth)
        }
    }

    /** Adds the edge from [from] to [to]: its start when inside, and its crossing when it leaves or enters. */
    private fun corner(from: Int, to: Int, fFrom: Float, fTo: Float, n: Int): Int {
        var at = n
        if (fFrom >= 0f && at < 4) {
            polyX[at] = px[from]
            polyY[at] = py[from]
            polySound[at] = sounds[from]
            at++
        }
        if ((fFrom >= 0f) != (fTo >= 0f) && at < 4) {
            val t = fFrom / (fFrom - fTo)
            polyX[at] = px[from] + (px[to] - px[from]) * t
            polyY[at] = py[from] + (py[to] - py[from]) * t
            polySound[at] = sounds[from] + (sounds[to] - sounds[from]) * t
            at++
        }
        return at
    }

    /** The antialiased lips of every sheet edge, the cream ones, and the red waterline. */
    private fun lines(scope: DrawScope, ink: PaperInk, look: PaperLook) {
        for (path in creamPaths) path.reset()
        for (path in ringPaths) path.reset()
        redPath.reset()
        for (path in lipPaths) path.reset()
        for (j in 0 until down - 1) {
            for (i in 0 until across - 1) {
                val a = j * across + i
                val b = a + 1
                val d = a + across
                val c = d + 1
                val low = min(min(values[a], values[b]), min(values[c], values[d]))
                val high = max(max(values[a], values[b]), max(values[c], values[d]))
                if (low < 0f) for (ring in ringPaths.indices) {
                    if (look.ringLight[ring] > 0.02f) cross(ringPaths[ring], -look.ringAt[ring], a, b, c, d)
                }
                val first = max(0, floor(low).toInt() + 1)
                val last = min(LEVELS - 1, floor(high).toInt())
                if (first > last) continue
                val upper = banks[a] + banks[b] + banks[c] + banks[d] >= 2f
                for (level in first..last) {
                    val path = when {
                        level == 0 && upper -> redPath
                        level >= 1 && level % (if (upper) look.creamUpper else look.creamLower) == 0 ->
                            creamPaths[(soundOf(a, b, c, d) * CREAMS).toInt().coerceIn(0, CREAMS - 1)]
                        else -> lipPaths[level * 2 + if (upper) 1 else 0]
                    }
                    cross(path, level.toFloat(), a, b, c, d)
                }
            }
        }
        if (look.lipPx != stroke.width) stroke = Stroke(look.lipPx, cap = StrokeCap.Round)
        if (look.creamPx != creamStroke.width) creamStroke = Stroke(look.creamPx, cap = StrokeCap.Round)
        if (look.redPx != redStroke.width) redStroke = Stroke(look.redPx, cap = StrokeCap.Round)
        for (level in 0 until LEVELS) {
            for (side in 0..1) {
                val path = lipPaths[level * 2 + side]
                if (!path.isEmpty) scope.drawPath(path, Color(ink.lipArgb(level, side == 1)), style = stroke)
            }
        }
        for (i in 0 until CREAMS) {
            val share = PaperLook.LIP_REST + (1f - PaperLook.LIP_REST) * i / (CREAMS - 1f)
            if (!creamPaths[i].isEmpty) scope.drawPath(creamPaths[i], Color(brighter(ink.creamArgb, share)), style = creamStroke)
        }
        for (ring in ringPaths.indices) if (!ringPaths[ring].isEmpty) {
            scope.drawPath(ringPaths[ring], Color(ink.sheetArgb(LEVELS - 1, true)), alpha = look.ringLight[ring].coerceIn(0f, 1f), style = stroke)
        }
        scope.drawPath(redPath, Color(ink.redArgb), style = redStroke)
    }

    /** One cell of marching squares for [level], with the saddle rule of the fills. */
    private fun cross(path: Path, level: Float, a: Int, b: Int, c: Int, d: Int) {
        val fa = values[a] - level
        val fb = values[b] - level
        val fc = values[c] - level
        val fd = values[d] - level
        val pattern = (if (fa >= 0f) 1 else 0) or (if (fb >= 0f) 2 else 0) or (if (fc >= 0f) 4 else 0) or (if (fd >= 0f) 8 else 0)
        if (pattern == 0 || pattern == 15) return
        val topX = px[a] + (px[b] - px[a]) * crossing(fa, fb)
        val top = py[a]
        val rightY = py[b] + (py[c] - py[b]) * crossing(fb, fc)
        val right = px[b]
        val bottomX = px[d] + (px[c] - px[d]) * crossing(fd, fc)
        val bottom = py[d]
        val leftY = py[a] + (py[d] - py[a]) * crossing(fa, fd)
        val left = px[a]
        when (pattern) {
            1, 14 -> segment(path, topX, top, left, leftY)
            2, 13 -> segment(path, topX, top, right, rightY)
            3, 12 -> segment(path, left, leftY, right, rightY)
            4, 11 -> segment(path, right, rightY, bottomX, bottom)
            6, 9 -> segment(path, topX, top, bottomX, bottom)
            7, 8 -> segment(path, left, leftY, bottomX, bottom)
            5, 10 -> {
                // Cut round b and d when the fills join a to c, and round a and c when they join b to
                // d, whichever pair is above the level (#1240).
                if (joinsAc(fa, fb, fc, fd)) {
                    segment(path, topX, top, right, rightY)
                    segment(path, left, leftY, bottomX, bottom)
                } else {
                    segment(path, topX, top, left, leftY)
                    segment(path, right, rightY, bottomX, bottom)
                }
            }
        }
    }

    /** Whether the middle of a saddle cell joins the corners a and c, for the fills and the edges alike. */
    private fun joinsAc(fa: Float, fb: Float, fc: Float, fd: Float): Boolean = fa * fc - fb * fd >= 0f

    private fun crossing(from: Float, to: Float): Float {
        val span = from - to
        return if (span == 0f) 0.5f else (from / span).coerceIn(0f, 1f)
    }

    private fun segment(path: Path, x1: Float, y1: Float, x2: Float, y2: Float) {
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
    }

    internal companion object {
        /** Sheets 0 to 15 can be drawn: the land reaches about 15 sheets with every hill up. */
        const val LEVELS = 16
        private const val MESH_VERTICES = 30_000

        /** Sheet values under this much above a level carry its shadow. */
        private const val SHADOW_BAND = 0.9f
        private const val SHADOW_COPIES = 3

        /** How many steps of light the cream lips are drawn in. */
        private const val CREAMS = 4

        /** The packed colour [argb] with its light scaled by [by]. */
        private fun brighter(argb: Int, by: Float): Int {
            if (by == 1f) return argb
            val red = min(255, ((argb shr 16 and 0xFF) * by).toInt())
            val green = min(255, ((argb shr 8 and 0xFF) * by).toInt())
            val blue = min(255, ((argb and 0xFF) * by).toInt())
            return (argb and -0x1000000) or (red shl 16) or (green shl 8) or blue
        }
    }
}

/** How [PaperMarch] and the shader draw the paper this frame, in pixels where it says so. */
internal class PaperLook {
    /** Unit step toward the light. */
    var lightX: Float = -0.6f
    var lightY: Float = -0.8f
    var shadowPx: Float = 2f
    /** How dark a shadow is at its darkest, 0 to 1. */
    var shadow: Float = 0.5f
    var lipPx: Float = 1f
    /** The width of the lit band along each sheet's own edge, and how much it lightens. */
    var litPx: Float = 1f
    var lit: Float = 0.4f
    var creamPx: Float = 1.2f
    var redPx: Float = 2f
    var creamUpper: Int = 2
    var creamLower: Int = 1

    /** The rings on the water: how deep each one is, in sheets under the shore, and its light. */
    val ringAt: FloatArray = FloatArray(Contour.RINGS)
    val ringLight: FloatArray = FloatArray(Contour.RINGS)

    companion object {
        /** The share of its light a cream lip keeps where no sound passes. */
        const val LIP_REST = 0.42f

        /** How much passing sound lightens a sheet. */
        const val SOUND_LIFT = 0.45f
    }
}

/**
 * The colours of Contour's paper for one palette and one light: two water sheets, a ramp per bank,
 * the cream lips and the one red accent. Every colour is lit in linear light, so its hue and its
 * red share stay, and every colour is kept under the red share of the flash rule.
 */
internal class PaperInk {
    // sRGB, after the light, for the shader.
    val deep = FloatArray(3)
    val water = FloatArray(3)
    val upLow = FloatArray(3)
    val upMid = FloatArray(3)
    val upHigh = FloatArray(3)
    val loLow = FloatArray(3)
    val loHigh = FloatArray(3)
    val cream = FloatArray(3)
    val red = FloatArray(3)

    private val upperSheets = IntArray(PaperMarch.LEVELS + 2)
    private val lowerSheets = IntArray(PaperMarch.LEVELS + 2)
    private val upperLit = IntArray(PaperMarch.LEVELS)
    private val lowerLit = IntArray(PaperMarch.LEVELS)
    private var preparedLit = Float.NaN
    private val upperLips = IntArray(PaperMarch.LEVELS)
    private val lowerLips = IntArray(PaperMarch.LEVELS)
    var creamArgb: Int = 0
        private set
    var redArgb: Int = 0
        private set

    private var preparedFor: VizPalette? = null
    private var preparedLight = Float.NaN

    /** Works out the colours for [palette] at [light]. The palette of Contour's own look shows [ARTIST_STOPS]. */
    fun prepare(palette: VizPalette, light: Float) {
        val bright = light.coerceIn(0f, 1f)
        if (palette === preparedFor && bright == preparedLight) return
        preparedFor = palette
        preparedLight = bright
        val stops = ownOrStops(palette.ownShare, ARTIST_STOPS) { stopsOf(palette) }
        put(deep, stops[0], bright)
        put(water, stops[1], bright)
        put(upLow, stops[2], bright)
        put(upMid, stops[3], bright)
        put(upHigh, stops[4], bright)
        put(loLow, stops[5], bright)
        put(loHigh, stops[6], bright)
        put(cream, stops[7], bright)
        put(red, stops[8], bright)
        for (level in -2 until PaperMarch.LEVELS) {
            upperSheets[level + 2] = argb(sheet(level, true))
            lowerSheets[level + 2] = argb(sheet(level, false))
        }
        for (level in 0 until PaperMarch.LEVELS) {
            upperLips[level] = argb(lifted(sheet(level, true)))
            lowerLips[level] = argb(lifted(sheet(level, false)))
        }
        creamArgb = argb(cream)
        redArgb = argb(red)
        preparedLit = Float.NaN
    }

    /** Sheet [level]'s colour, as the shader's sheet function gives it, packed. */
    fun sheetArgb(level: Int, upper: Boolean): Int {
        val at = (level.coerceIn(-2, PaperMarch.LEVELS - 1)) + 2
        return if (upper) upperSheets[at] else lowerSheets[at]
    }

    /** Works out the lit sheets, each lightened by [lift], once per palette, light and lift. */
    fun prepareLit(lift: Float) {
        if (lift == preparedLit) return
        preparedLit = lift
        for (level in 0 until PaperMarch.LEVELS) {
            upperLit[level] = argb(scaled(sheet(level, true), 1f + lift))
            lowerLit[level] = argb(scaled(sheet(level, false), 1f + lift))
        }
    }

    /** Sheet [level]'s colour in its lit band, packed. */
    fun litArgb(level: Int, upper: Boolean): Int {
        val at = level.coerceIn(0, PaperMarch.LEVELS - 1)
        return if (upper) upperLit[at] else lowerLit[at]
    }

    fun lipArgb(level: Int, upper: Boolean): Int = if (upper) upperLips[level] else lowerLips[level]

    /** Black at [alpha], for a shadow laid over the sheets below. */
    fun shadowArgb(alpha: Float): Int = ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or SHADOW_RGB

    private val scratch = FloatArray(3)

    private fun sheet(level: Int, upper: Boolean): FloatArray {
        val out = scratch
        when {
            level <= -2 -> deep.copyInto(out)
            level == -1 -> water.copyInto(out)
            else -> {
                val t = (level / TOP_SHEET).coerceIn(0f, 1f)
                for (c in 0..2) {
                    out[c] = if (upper) {
                        if (t < 0.5f) upLow[c] + (upMid[c] - upLow[c]) * t * 2f else upMid[c] + (upHigh[c] - upMid[c]) * (t * 2f - 1f)
                    } else {
                        loLow[c] + (loHigh[c] - loLow[c]) * t
                    }
                }
            }
        }
        return out
    }

    private fun scaled(colour: FloatArray, by: Float): FloatArray {
        for (c in 0..2) colour[c] = (colour[c] * by).coerceAtMost(1f)
        return colour
    }

    private fun lifted(colour: FloatArray): FloatArray {
        for (c in 0..2) colour[c] = (colour[c] * (1f + LIP_LIFT)).coerceAtMost(1f)
        return colour
    }

    private fun put(into: FloatArray, colour: Color, light: Float) {
        val lit = lit(colour, light)
        into[0] = lit.red
        into[1] = lit.green
        into[2] = lit.blue
    }

    fun reset() {
        preparedLit = Float.NaN
        preparedFor = null
        preparedLight = Float.NaN
    }

    internal companion object {
        /** The sheet at which each bank's ramp reaches its highest colour. */
        const val TOP_SHEET = 14f

        /** How much a plain lip lightens the sheet it sits on. */
        const val LIP_LIFT = 0.28f

        private const val SHADOW_RGB = 0x02060C

        // The look's own colours, from the reference: navy water, cobalt and marine terraces, cream and vermilion.
        val DEEP = Color(0xFF071830)
        val NAVY = Color(0xFF081D3A)
        val UP_LOW = Color(0xFF0C2D4B)
        val MARINE = Color(0xFF1A456C)

        /** The top of the upper bank, a lighter cobalt. Its lit bands reach the palest blues of the reference. */
        val UP_HIGH = Color(0xFF4285B8)
        val LO_LOW = Color(0xFF0C2747)
        val LO_HIGH = Color(0xFF1E4A70)
        val CREAM = Color(0xFFEFDFC0)

        /**
         * The most red a paper holds. Lower than the shared limit, because a shadow darkens the encoded
         * colour, and a dark red keeps a larger share of red than the paper it falls on (#1314).
         */
        const val PAPER_RED_SHARE = 0.72f

        /** The dark that a shadow mixes into a paper. */
        private val SHADE = Color(0xFF151210)

        /** The reference vermilion #F45131, with its chroma lowered until it passes the red rule. */
        val VERMILION: Color = paperSafe(Color(0xFFF45131))

        private val ARTIST_STOPS = arrayOf(DEEP, NAVY, UP_LOW, MARINE, UP_HIGH, LO_LOW, LO_HIGH, CREAM, VERMILION)

        /** The look's lightness for each stop, so any palette keeps the same order of light. */
        private val LIGHTNESS = FloatArray(ARTIST_STOPS.size) { ARTIST_STOPS[it].toOklab().toOklch().lightness }

        /**
         * A palette's colours on the look's lightness: the water from its ground, the upper bank from
         * its ramp, the lower bank from its low end, cream from its cap, and the accent from the hue
         * farthest from its middle.
         */
        fun stopsOf(palette: VizPalette): Array<Color> {
            val ground = palette.background.toOklab().toOklch()
            val low = palette.low.toOklab().toOklch()
            val mid = palette.mid.toOklab().toOklch()
            val high = palette.high.toOklab().toOklch()
            val cap = palette.cap.toOklab().toOklch()
            var accentHue = cap.hue
            var farthest = -1f
            for (stop in listOf(low, high, cap)) {
                val gap = hueGap(stop.hue, mid.hue)
                if (stop.chroma > 0.03f && gap > farthest) {
                    farthest = gap
                    accentHue = stop.hue
                }
            }
            return arrayOf(
                at(0, ground, 0.03f),
                at(1, low, 0.05f),
                at(2, low, 0.10f),
                at(3, mid, 0.13f),
                at(4, high, 0.11f),
                at(5, low, 0.08f),
                at(6, mid, 0.10f),
                at(7, cap, 0.035f),
                paperSafe(colourOf(0.66f, min(0.17f, mostChroma(0.66f, accentHue) - 0.01f), accentHue)),
            )
        }

        private fun at(stop: Int, from: Oklch, most: Float): Color {
            val lightness = LIGHTNESS[stop]
            val chroma = min(min(from.chroma, most), max(0f, mostChroma(lightness, from.hue) - 0.005f))
            return paperSafe(colourOf(lightness, chroma, from.hue))
        }

        /** [colour] with its chroma lowered until neither it nor a mix of it with [SHADE] passes [PAPER_RED_SHARE]. */
        private fun paperSafe(colour: Color): Color {
            if (safeInShade(colour)) return colour
            val lab = colour.toOklab().toOklch()
            return colourOf(lab.lightness, chromaThatFits(lab.chroma) { safeInShade(colourOf(lab.lightness, it, lab.hue)) }, lab.hue)
        }

        private fun safeInShade(colour: Color): Boolean =
            redShare(colour) <= PAPER_RED_SHARE && redShare(halfway(colour, SHADE)) <= PAPER_RED_SHARE

        private fun halfway(a: Color, b: Color): Color =
            Color(a.red + (b.red - a.red) * 0.5f, a.green + (b.green - a.green) * 0.5f, a.blue + (b.blue - a.blue) * 0.5f)

        private fun hueGap(a: Float, b: Float): Float {
            val gap = abs(a - b) % 360f
            return if (gap > 180f) 360f - gap else gap
        }

        private fun argb(rgb: FloatArray): Int =
            (0xFF shl 24) or (channel(rgb[0]) shl 16) or (channel(rgb[1]) shl 8) or channel(rgb[2])

        private fun channel(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    }
}
