package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The colours of [ThinIce] for one palette, as red, green and blue from 0 to 1.
 *
 * The drawing's own look, which Prism also shows, is cold ice: a blue-black [deep], a blue [body]
 * for buried texture, an ice blue [ring], a pale [frost] and a near white [contact]. Any other
 * palette gives its own dark ground and ring colour, and every palette keeps a distinct bright
 * contact.
 */
internal class IcePaint {
    val deep = FloatArray(3)
    val body = FloatArray(3)
    val ring = FloatArray(3)
    val frost = FloatArray(3)
    val contact = FloatArray(3)
    private var madeFor: VizPalette? = null

    /** Sets the colours for [palette], once for each new palette object. */
    fun prepare(palette: VizPalette) {
        if (palette === madeFor) return
        madeFor = palette
        if (palette === LOOK.palette || palette.name == VizPalette.Prism.name) {
            DEEP.into(deep)
            BODY.into(body)
            RING.into(ring)
            FROST.into(frost)
            CONTACT.into(contact)
            return
        }
        val low = palette.low.toOklab().toOklch()
        val mid = palette.mid.toOklab().toOklch()
        val high = palette.high.toOklab().toOklch()
        colourOf(0.17f, min(low.chroma, 0.035f), low.hue).into(deep)
        colourOf(0.34f, min(low.chroma, 0.06f), low.hue).into(body)
        colourOf(0.80f, min(mid.chroma, 0.10f), mid.hue).into(ring)
        colourOf(0.92f, min(high.chroma, 0.05f), high.hue).into(frost)
        colourOf(0.98f, min(high.chroma, 0.025f), high.hue).into(contact)
    }

    fun reset() {
        madeFor = null
    }

    internal companion object {
        val DEEP = Color(0xFF061320)
        val BODY = Color(0xFF204462)
        val RING = Color(0xFF83C8EC)
        val FROST = Color(0xFFE1F5FF)
        val CONTACT = Color(0xFFF4FBFF)

        /** Thin Ice under the Artist palette: cold shadows, ice blue rings and a white contact. */
        val LOOK = ArtistLook(
            background = DEEP, low = BODY, mid = RING, high = FROST, cap = CONTACT,
            materials = mapOf("deep" to DEEP, "body" to BODY, "ring" to RING, "frost" to FROST, "contact" to CONTACT),
        )

        fun Color.into(target: FloatArray) {
            target[0] = red
            target[1] = green
            target[2] = blue
        }

        fun argb(red: Float, green: Float, blue: Float, alpha: Float = 1f): Int {
            val r = (red.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val g = (green.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val b = (blue.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            return (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

/**
 * The buried ice of [ThinIce]: faint broken branch lines and bubbles at different depths, frost
 * feathering out from the seam, and a few thin specular slivers.
 *
 * The lines and bubbles are made once from a seed and drawn once into a picture for each view size,
 * frost in its red channel and buried texture in its green one. Each frame draws that picture with a
 * colour matrix that sets the palette and the light, so a frame costs one image. The slivers and the
 * branches a birth reveals are drawn live, because the light direction and the reveal change them.
 */
internal class IceGround(seed: Long, private val seam: IceSeam) {
    // Lines: start and end, in units of L across and along the fault for the frost, or in D units
    // from a root placed in shares of the view for the buried cracks, an intensity, a width class
    // and a channel.
    private var lines = 0
    private val lineRoot = IntArray(MOST_LINES)
    private val rootX = FloatArray(BURIED_CRACKS)
    private val rootY = FloatArray(BURIED_CRACKS)
    private val x0 = FloatArray(MOST_LINES)
    private val y0 = FloatArray(MOST_LINES)
    private val x1 = FloatArray(MOST_LINES)
    private val y1 = FloatArray(MOST_LINES)
    private val strength = FloatArray(MOST_LINES)
    private val frostChannel = BooleanArray(MOST_LINES)
    private val fine = BooleanArray(MOST_LINES)

    private val bubbleX = FloatArray(BUBBLES)
    private val bubbleY = FloatArray(BUBBLES)
    private val bubbleR = FloatArray(BUBBLES)
    private val bubbleLight = FloatArray(BUBBLES)
    private val bubbleSeam = BooleanArray(BUBBLES)

    // The branches a birth can reveal, each hanging from one seam bin: their lines in the frame of the sources.
    val branchBin = IntArray(EMBEDDED)
    val branchFrom = IntArray(EMBEDDED)
    val branchTo = IntArray(EMBEDDED)
    private var embeddedLines = 0
    private val ex0 = FloatArray(MOST_EMBEDDED_LINES)
    private val ey0 = FloatArray(MOST_EMBEDDED_LINES)
    private val ex1 = FloatArray(MOST_EMBEDDED_LINES)
    private val ey1 = FloatArray(MOST_EMBEDDED_LINES)
    private val eLight = FloatArray(MOST_EMBEDDED_LINES)

    // The slivers: a place in shares of the view, a turn and a length in D units.
    val sliverX = FloatArray(SLIVERS)
    val sliverY = FloatArray(SLIVERS)
    val sliverTurn = FloatArray(SLIVERS)
    val sliverLength = FloatArray(SLIVERS)

    private var picture: ImageBitmap? = null
    private var pictureLow = false
    private var pictureLength = Float.NaN
    private var pictureAx = Float.NaN
    private var pictureSlope = Float.NaN
    private val pictureScope = CanvasDrawScope()
    private val matrix = FloatArray(20)
    private val lastMatrix = FloatArray(20)
    private var filter: ColorFilter? = null

    private var index = 0
    private val seed = seed

    private fun rnd(): Float = IceLayout.hash(seed, 10_000 + index++)

    init {
        // Fine crack networks buried across the whole ice.
        for (crack in 0 until BURIED_CRACKS) {
            rootX[crack] = rnd()
            rootY[crack] = rnd()
            val length = 0.04f + 0.16f * rnd() * rnd()
            grow(0f, 0f, rnd() * 2f * PI, length, 0.3f + 0.4f * rnd(), depth = 1, root = crack, frostLine = false)
        }
        // Frost feathering out from the seam, densest along it.
        for (branch in 0 until SEAM_BRANCHES) {
            val v = (rnd() * 2f - 1f) * IceSeam.SPAN
            val side = if (rnd() < 0.5f) 1f else -1f
            // Mostly across the seam, some along it.
            val heading = if (rnd() < 0.2f) (if (rnd() < 0.5f) 0.5f else -0.5f) * PI + (rnd() - 0.5f) * 0.6f
                else (if (side > 0f) 0f else PI) + (rnd() - 0.5f) * 1.7f
            val length = 0.02f + 0.3f * rnd().let { it * it * it } + 0.05f * rnd()
            grow(seam.offsetAt(v), v, heading, length, 0.4f + 0.55f * rnd(), depth = 0, root = -1, frostLine = true)
        }
        // Bubbles at different depths, half of them near the seam.
        for (bubble in 0 until BUBBLES) {
            val nearSeam = bubble % 2 == 0
            bubbleSeam[bubble] = nearSeam
            if (nearSeam) {
                val v = (rnd() * 2f - 1f) * IceSeam.SPAN
                bubbleX[bubble] = seam.offsetAt(v) + (rnd() - 0.5f) * 0.3f
                bubbleY[bubble] = v
            } else {
                bubbleX[bubble] = rnd()
                bubbleY[bubble] = rnd()
            }
            bubbleR[bubble] = 0.0015f + 0.005f * rnd() * rnd()
            bubbleLight[bubble] = 0.2f + 0.5f * rnd()
        }
        // The branches a birth reveals, spread along the seam.
        for (branch in 0 until EMBEDDED) {
            val bin = ((branch + 0.5f) / EMBEDDED * IceSeam.BINS).toInt()
            branchBin[branch] = bin
            branchFrom[branch] = embeddedLines
            val v = -IceSeam.SPAN + (bin + 0.5f) / IceSeam.BINS * 2f * IceSeam.SPAN
            val heading = (if (branch % 2 == 0) 0f else PI) + (rnd() - 0.5f) * 1.2f
            embed(seam.offsetAt(v), v, heading, 0.14f + 0.1f * rnd(), 1f, 0)
            branchTo[branch] = embeddedLines
        }
        for (sliver in 0 until SLIVERS) {
            sliverX[sliver] = 0.08f + 0.84f * rnd()
            sliverY[sliver] = 0.08f + 0.84f * rnd()
            sliverTurn[sliver] = rnd() * PI
            sliverLength[sliver] = 0.035f + 0.06f * rnd()
        }
    }

    /** A jagged crack from [x], [y] in short strides, with side branches, into the line list. */
    private fun grow(x: Float, y: Float, heading: Float, length: Float, light: Float, depth: Int, root: Int, frostLine: Boolean) {
        val joints = (length / STRIDE).toInt().coerceIn(2, 16)
        var px = x
        var py = y
        var toward = heading
        for (joint in 0 until joints) {
            if (lines >= MOST_LINES) return
            toward += (rnd() - 0.5f) * 0.9f
            val stride = length / joints * (0.6f + 0.8f * rnd())
            val nx = px + cos(toward) * stride
            val ny = py + sin(toward) * stride
            val fade = 1f - 0.6f * joint / joints
            x0[lines] = px
            y0[lines] = py
            x1[lines] = nx
            y1[lines] = ny
            strength[lines] = light * fade
            lineRoot[lines] = root
            frostChannel[lines] = frostLine
            fine[lines] = depth > 0 || joint > joints / 2
            lines++
            if (depth < 3 && rnd() < 0.3f) {
                val turn = (if (rnd() < 0.5f) 1f else -1f) * (0.4f + 0.7f * rnd())
                grow(nx, ny, toward + turn, length * (0.25f + 0.35f * rnd()), light * 0.65f, depth + 1, root, frostLine)
            }
            px = nx
            py = ny
        }
    }

    private fun embed(x: Float, y: Float, heading: Float, length: Float, light: Float, depth: Int) {
        val joints = 5
        var px = x
        var py = y
        var toward = heading
        for (joint in 0 until joints) {
            if (embeddedLines >= MOST_EMBEDDED_LINES) return
            toward += (rnd() - 0.5f) * 0.7f
            val stride = length / joints * (0.75f + 0.5f * rnd())
            val nx = px + cos(toward) * stride
            val ny = py + sin(toward) * stride
            ex0[embeddedLines] = px
            ey0[embeddedLines] = py
            ex1[embeddedLines] = nx
            ey1[embeddedLines] = ny
            eLight[embeddedLines] = light * (1f - 0.5f * joint / joints)
            embeddedLines++
            if (depth < 1 && joint % 2 == 1) embed(nx, ny, toward + (if (joint % 4 == 1) 0.8f else -0.8f), length * 0.4f, light * 0.6f, depth + 1)
            px = nx
            py = ny
        }
    }

    /**
     * Draws the buried ice picture, made again only when the view or the layout changes. [frostGain]
     * and [buriedGain] scale the frost and the buried texture, already in the light of the frame.
     */
    fun DrawScope.drawPicture(layout: IceLayout, paint: IcePaint, frostGain: Float, buriedGain: Float, low: Boolean) {
        val width = size.width.roundToInt()
        val height = size.height.roundToInt()
        if (width <= 0 || height <= 0) return
        val unit = min(size.width, size.height)
        var image = picture
        if (image == null || image.width != width || image.height != height || pictureLow != low ||
            pictureLength != layout.length || pictureAx != layout.ax || pictureSlope != seam.slope
        ) {
            if (image == null || image.width != width || image.height != height) {
                image = ImageBitmap(width, height)
                picture = image
            }
            pictureLow = low
            pictureLength = layout.length
            pictureAx = layout.ax
            pictureSlope = seam.slope
            pictureScope.draw(this, layoutDirection, Canvas(image), Size(width.toFloat(), height.toFloat())) {
                paintPicture(layout, unit, low)
            }
        }
        // Red is frost, green is buried texture: the matrix gives each its colour and light.
        for (k in 0 until 20) matrix[k] = 0f
        for (c in 0 until 3) {
            matrix[c * 5] = paint.frost[c] * frostGain
            matrix[c * 5 + 1] = paint.ring[c] * buriedGain
        }
        matrix[18] = 1f
        var same = filter != null
        for (k in 0 until 20) if (abs(matrix[k] - lastMatrix[k]) > 1f / 512f) { same = false; break }
        if (!same) {
            matrix.copyInto(lastMatrix)
            filter = ColorFilter.colorMatrix(ColorMatrix(matrix.copyOf()))
        }
        drawImage(image, colorFilter = filter, blendMode = BlendMode.Plus)
    }

    private fun DrawScope.paintPicture(layout: IceLayout, unit: Float, low: Boolean) {
        drawRect(Color.Black, blendMode = BlendMode.Src)
        val thick = max(1f, unit * 0.0019f)
        val thin = max(0.8f, unit * 0.0011f)
        val w = layout.width
        val h = layout.height
        for (line in 0 until lines) {
            // On a tile, every other fine line goes first.
            if (low && fine[line] && line % 2 == 1) continue
            val sx: Float
            val sy: Float
            val tx: Float
            val ty: Float
            val root = lineRoot[line]
            if (root < 0) {
                sx = xAcross(layout, x0[line], y0[line]) * unit
                sy = yAcross(layout, x0[line], y0[line]) * unit
                tx = xAcross(layout, x1[line], y1[line]) * unit
                ty = yAcross(layout, x1[line], y1[line]) * unit
            } else {
                val ox = rootX[root] * w
                val oy = rootY[root] * h
                sx = (ox + x0[line]) * unit
                sy = (oy + y0[line]) * unit
                tx = (ox + x1[line]) * unit
                ty = (oy + y1[line]) * unit
            }
            val k = strength[line]
            val colour = if (frostChannel[line]) Color(k, 0f, 0f) else Color(0f, k, 0f)
            drawLine(colour, Offset(sx, sy), Offset(tx, ty), if (fine[line]) thin else thick, blendMode = BlendMode.Plus)
        }
        // The seam itself, milky, as wide soft light and a fine core.
        for (pass in 0 until 3) {
            val strokeWidth = when (pass) { 0 -> unit * 0.12f; 1 -> unit * 0.035f; else -> max(1f, unit * 0.0026f) }
            val k = when (pass) { 0 -> 0.07f; 1 -> 0.13f; else -> 0.42f }
            val colour = Color(k, k * 0.6f, 0f)
            var px = 0f
            var py = 0f
            for (point in 0 until IceSeam.POINTS) {
                val u = seam.uOf(point)
                val v = seam.vOf(point)
                val x = layout.xOf(u, v) * unit
                val y = layout.yOf(u, v) * unit
                if (point > 0) drawLine(colour, Offset(px, py), Offset(x, y), strokeWidth, blendMode = BlendMode.Plus)
                px = x
                py = y
            }
        }
        for (bubble in 0 until BUBBLES) {
            if (low && bubble % 2 == 1) continue
            val x: Float
            val y: Float
            if (bubbleSeam[bubble]) {
                x = xAcross(layout, bubbleX[bubble], bubbleY[bubble]) * unit
                y = yAcross(layout, bubbleX[bubble], bubbleY[bubble]) * unit
            } else {
                x = bubbleX[bubble] * w * unit
                y = bubbleY[bubble] * h * unit
            }
            val r = max(0.7f, bubbleR[bubble] * unit)
            val k = bubbleLight[bubble]
            drawCircle(Color(0f, k, 0f), r, Offset(x, y), style = Stroke(max(0.7f, r * 0.45f)), blendMode = BlendMode.Plus)
            drawCircle(Color(k * 0.5f, 0f, 0f), max(0.5f, r * 0.3f), Offset(x - r * 0.3f, y - r * 0.3f), blendMode = BlendMode.Plus)
        }
    }

    // The frost lives in the seam's frame, a across and b along the fault.
    private fun xAcross(layout: IceLayout, a: Float, b: Float): Float = layout.xOf(seam.uFrom(a, b), seam.vFrom(a, b))

    private fun yAcross(layout: IceLayout, a: Float, b: Float): Float = layout.yOf(seam.uFrom(a, b), seam.vFrom(a, b))

    /** Draws the branch [branch] in [colour] scaled by [light], as far as it has been revealed. */
    fun DrawScope.drawBranch(branch: Int, layout: IceLayout, colour: FloatArray, light: Float) {
        if (light <= 0.004f) return
        val unit = min(size.width, size.height)
        val stroke = max(1f, unit * 0.0016f)
        for (line in branchFrom[branch] until branchTo[branch]) {
            val k = light * eLight[line]
            val sx = xAcross(layout, ex0[line], ey0[line]) * unit
            val sy = yAcross(layout, ex0[line], ey0[line]) * unit
            val tx = xAcross(layout, ex1[line], ey1[line]) * unit
            val ty = yAcross(layout, ex1[line], ey1[line]) * unit
            drawLine(Color(colour[0] * k, colour[1] * k, colour[2] * k), Offset(sx, sy), Offset(tx, ty), stroke, blendMode = BlendMode.Plus)
        }
    }

    fun forget() {
        picture = null
        filter = null
        lastMatrix.fill(-1f)
    }

    internal companion object {
        const val PI = 3.1415927f
        const val SEAM_BRANCHES = 170
        const val BURIED_CRACKS = 110
        /** The stride of a crack, in its own units. */
        const val STRIDE = 0.012f
        const val MOST_LINES = 9_000
        const val BUBBLES = 180
        const val EMBEDDED = 10
        const val MOST_EMBEDDED_LINES = 200
        const val SLIVERS = 12
    }
}

/**
 * The ice surface of [ThinIce] under raking light, as one coarse mesh with a colour at each corner.
 *
 * The light comes from [lightTurn] and rakes across the ice, the milky band along the seam catches
 * it, and the sound under each source lights the ice round it from below.
 */
internal class IceSurface {
    private val mesh = TriangleMesh(maxVertices = (COLUMNS + 1) * (COLUMNS + 1), maxIndices = COLUMNS * COLUMNS * 6)
    private val colour = FloatArray(3)

    /**
     * Draws the surface. [ambient] is the light in the dark ice, [lift] the light of the music,
     * [glowA] and [glowB] the sound under each source, and [halo] the light in the milky band.
     */
    fun DrawScope.drawSurface(
        layout: IceLayout, paint: IcePaint, lightTurn: Float,
        ambient: Float, lift: Float, glowA: Float, glowB: Float, halo: Float,
    ) {
        val unit = min(size.width, size.height)
        if (unit <= 0f) return
        val landscape = layout.width >= layout.height
        val columns = if (landscape) COLUMNS else ROWS
        val rows = if (landscape) ROWS else COLUMNS
        val lx = cos(lightTurn)
        val ly = sin(lightTurn)
        val cx = layout.width * 0.5f
        val cy = layout.height * 0.5f
        val extent = sqrt(cx * cx + cy * cy)
        // The bisector of the sources, for the milky band.
        val mx = (layout.ax + layout.bx) * 0.5f
        val my = (layout.ay + layout.by) * 0.5f
        val slope = layout.faultSlope
        val lean = sqrt(1f + slope * slope)
        mesh.clear()
        for (row in 0..rows) {
            for (column in 0..columns) {
                val x = layout.width * column / columns
                val y = layout.height * row / rows
                val rake = (0.5f + 0.5f * ((x - cx) * lx + (y - cy) * ly) / extent).coerceIn(0f, 1f)
                val u = ((x - mx) * layout.ex + (y - my) * layout.ey)
                val v = (-(x - mx) * layout.ey + (y - my) * layout.ex)
                val toBand = abs(u - slope * v) / lean
                val band = halo * exp(-0.5f * (toBand / BAND_WIDTH) * (toBand / BAND_WIDTH))
                val dA = hypot2(x - layout.ax, y - layout.ay)
                val dB = hypot2(x - layout.bx, y - layout.by)
                val under = glowA * exp(-0.5f * dA / (GLOW_WIDTH * GLOW_WIDTH)) + glowB * exp(-0.5f * dB / (GLOW_WIDTH * GLOW_WIDTH))
                for (c in 0 until 3) {
                    val lit = paint.deep[c] * DEEP_SHARE + (paint.body[c] - paint.deep[c]) * (RAKE_LOW + RAKE * rake + band) +
                        paint.ring[c] * UNDER * under
                    colour[c] = paint.deep[c] * ambient + lit * lift
                }
                mesh.vertex(x * unit, y * unit, IcePaint.argb(colour[0], colour[1], colour[2]))
            }
        }
        for (row in 0 until rows) for (column in 0 until columns) {
            val a = row * (columns + 1) + column
            mesh.quad(a, a + 1, a + columns + 2, a + columns + 1)
        }
        drawMesh(mesh, BlendMode.Src)
    }

    private fun hypot2(dx: Float, dy: Float): Float = dx * dx + dy * dy

    internal companion object {
        const val COLUMNS = 24
        const val ROWS = 14
        /** How much of the dark ice colour the light lifts, and how far the raking light lifts it toward the body colour. */
        const val DEEP_SHARE = 0.75f
        const val RAKE_LOW = 0f
        const val RAKE = 0.2f
        const val BAND_WIDTH = 0.16f
        const val GLOW_WIDTH = 0.22f
        const val UNDER = 0.22f
    }
}
