package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The cells of [Honeycomb] that a view of [width] × [height] pixels shows, and how a point of the
 * hive lands on the screen.
 *
 * The hive is a lattice of pointy-top hexagons in axial coordinates (q, s). A cell's centre sits at
 * x = √3 · r · (q + s / 2), y = 1.5 · r · s, and its six corners at π/6 + iπ/3. The lattice turns
 * by [TURN] in its own plane, then a fixed oblique view projects it: X = cx + x′ and
 * Y = cy + [TILT] · y′ − [RISE] · z, where z is the height above the plate. The view always shows
 * cells cut by every edge, two rings past each corner. Everything here is pure geometry, built
 * once for a size.
 */
internal class HiveLayout(val width: Float, val height: Float) {

    /** Cells across the view: about 4.4 in a wide view, fewer in a tall one, more in a very wide one. */
    val columns: Float = columnsFor(if (height > 0f) width / height else 1f)

    /** The cell radius, centre to corner, in pixels. */
    val radius: Float = if (width > 0f) width / (SQRT3 * columns) else 1f

    private val cx = width / 2f
    private val cy = height / 2f
    private val cosTurn = cos(TURN)
    private val sinTurn = sin(TURN)

    /** How many cells the view holds. */
    val count: Int

    /** Each cell's axial coordinates. They name the cell across sizes. */
    val q: IntArray
    val s: IntArray

    /** Each cell's centre after the turn, in pixels from the middle of the view, before the oblique view. */
    val x: FloatArray
    val y: FloatArray

    /** The six neighbours of each cell, at 6 · cell + direction, or -1 off the view. Direction k faces `DIRECTIONS[k]`. */
    val neighbour: IntArray

    /** The cells from far to near: the order that paints each cell over the ones behind it. */
    val order: IntArray

    private val index = HashMap<Long, Int>()

    init {
        val margin = 2f * SQRT3 * radius
        // Inverse-project the corners of the view, two rings out, onto the plate.
        var qMin = Float.MAX_VALUE
        var qMax = -Float.MAX_VALUE
        var sMin = Float.MAX_VALUE
        var sMax = -Float.MAX_VALUE
        for (corner in 0 until 4) {
            val px = if (corner % 2 == 0) -margin else width + margin
            val py = if (corner < 2) -margin else height + margin
            val aq = axialQ(px, py)
            val asv = axialS(px, py)
            qMin = min(qMin, aq); qMax = max(qMax, aq)
            sMin = min(sMin, asv); sMax = max(sMax, asv)
        }
        val qs = ArrayList<Int>()
        val ss = ArrayList<Int>()
        for (row in floor(sMin).toInt() - 1..ceil(sMax).toInt() + 1) {
            for (col in floor(qMin).toInt() - 1..ceil(qMax).toInt() + 1) {
                val lx = latticeX(col, row)
                val ly = latticeY(row)
                val sx = cx + lx * cosTurn - ly * sinTurn
                val sy = cy + TILT * (lx * sinTurn + ly * cosTurn)
                if (sx < -margin || sx > width + margin || sy < -margin || sy > height + margin) continue
                qs += col
                ss += row
            }
        }
        count = qs.size
        q = IntArray(count) { qs[it] }
        s = IntArray(count) { ss[it] }
        x = FloatArray(count)
        y = FloatArray(count)
        for (cell in 0 until count) {
            val lx = latticeX(q[cell], s[cell])
            val ly = latticeY(s[cell])
            x[cell] = lx * cosTurn - ly * sinTurn
            y[cell] = lx * sinTurn + ly * cosTurn
            index[key(q[cell], s[cell])] = cell
        }
        neighbour = IntArray(count * 6)
        for (cell in 0 until count) for (k in 0 until 6) {
            neighbour[cell * 6 + k] = find(q[cell] + DQ[k], s[cell] + DS[k])
        }
        order = (0 until count).sortedWith(compareBy({ y[it] }, { x[it] })).toIntArray()
    }

    /** The cell at axial ([q], [s]), or -1 when the view does not hold it. */
    fun find(q: Int, s: Int): Int = index[key(q, s)] ?: -1

    /** The screen x of a point [px], `py` of the turned lattice, `z` above the plate. */
    fun screenX(px: Float): Float = cx + px

    /** The screen y of a point [py] of the turned lattice, [z] pixels above the plate. */
    fun screenY(py: Float, z: Float): Float = cy + TILT * py - RISE * z

    /** The x offset of corner [corner] of a cell of radius [r] after the turn. */
    fun cornerX(corner: Int, r: Float): Float = CORNER_COS[corner] * r

    /** The y offset of corner [corner] of a cell of radius [r] after the turn. */
    fun cornerY(corner: Int, r: Float): Float = CORNER_SIN[corner] * r

    /** The fractional axial q of the screen point ([px], [py]) on the plate. */
    fun axialQ(px: Float, py: Float): Float {
        val (lx, ly) = unturned(px, py)
        val sv = ly / (1.5f * radius)
        return lx / (SQRT3 * radius) - sv / 2f
    }

    /** The fractional axial s of the screen point ([px], [py]) on the plate. */
    fun axialS(px: Float, py: Float): Float = unturned(px, py).second / (1.5f * radius)

    /** The cell under the screen point ([px], [py]) on the plate, by cube rounding, or -1. */
    fun cellAt(px: Float, py: Float): Int {
        val fq = axialQ(px, py)
        val fs = axialS(px, py)
        return find(roundQ(fq, fs), roundS(fq, fs))
    }

    private fun unturned(px: Float, py: Float): Pair<Float, Float> {
        val tx = px - cx
        val ty = (py - cy) / TILT
        return Pair(tx * cosTurn + ty * sinTurn, -tx * sinTurn + ty * cosTurn)
    }

    private fun latticeX(q: Int, s: Int): Float = SQRT3 * radius * (q + s / 2f)

    private fun latticeY(s: Int): Float = 1.5f * radius * s

    internal companion object {
        val SQRT3: Float = sqrt(3f)

        /** The lattice's turn in its own plane, in radians. */
        const val TURN = -0.12f

        /** How much the oblique view shortens the depth of the plate. */
        const val TILT = 0.62f

        /** How far up the screen one pixel of height moves a point. */
        const val RISE = 0.85f

        /** Axial steps to the six neighbours, at 0, 60, 120, 180, 240 and 300 degrees before the turn. */
        val DQ = intArrayOf(1, 0, -1, -1, 0, 1)
        val DS = intArrayOf(0, 1, 1, 0, -1, -1)

        /** Corner k of a cell after the turn, at π/6 + kπ/3 + [TURN]. Edge k joins corners k and k + 1 and faces neighbour k + 1. */
        val CORNER_COS = FloatArray(6) { cos(PI_F / 6f + it * PI_F / 3f + TURN) }
        val CORNER_SIN = FloatArray(6) { sin(PI_F / 6f + it * PI_F / 3f + TURN) }

        /** The outward normal of edge k after the turn, which faces neighbour (k + 1) mod 6. */
        val EDGE_COS = FloatArray(6) { cos(PI_F / 3f + it * PI_F / 3f + TURN) }
        val EDGE_SIN = FloatArray(6) { sin(PI_F / 3f + it * PI_F / 3f + TURN) }

        private const val PI_F = 3.1415927f

        /** Cells across for a view of [aspect], width over height: about 4.4 at 16:9 and 3.6 at 9:16. A close macro view. */
        fun columnsFor(aspect: Float): Float = (2.6f + aspect).coerceIn(3.6f, 6f)

        private fun key(q: Int, s: Int): Long = (q.toLong() shl 32) or (s.toLong() and 0xFFFFFFFFL)

        /** Cube rounding of a fractional axial point: its q. */
        fun roundQ(fq: Float, fs: Float): Int {
            val fy = -fq - fs
            var rq = fq.roundToInt()
            var rs = fs.roundToInt()
            val ry = fy.roundToInt()
            val dq = abs(rq - fq)
            val ds = abs(rs - fs)
            val dy = abs(ry - fy)
            if (dq > ds && dq > dy) rq = -ry - rs else if (ds > dy) rs = -rq - ry
            return rq
        }

        /** Cube rounding of a fractional axial point: its s. */
        fun roundS(fq: Float, fs: Float): Int {
            val fy = -fq - fs
            var rq = fq.roundToInt()
            var rs = fs.roundToInt()
            val ry = fy.roundToInt()
            val dq = abs(rq - fq)
            val ds = abs(rs - fs)
            val dy = abs(ry - fy)
            if (dq > ds && dq > dy) rq = -ry - rs else if (ds > dy) rs = -rq - ry
            return rs
        }

        /** Hex steps between two cells. */
        fun distance(q1: Int, s1: Int, q2: Int, s2: Int): Int {
            val dq = q1 - q2
            val ds = s1 - s2
            return (abs(dq) + abs(ds) + abs(dq + ds)) / 2
        }
    }
}
