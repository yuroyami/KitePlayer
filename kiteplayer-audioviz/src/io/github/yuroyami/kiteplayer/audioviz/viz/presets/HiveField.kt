package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Where the lit channel of [Honeycomb] runs over a [HiveLayout], and how far each cell is from it.
 *
 * A cubic curve passes through the three anchors of the target still, in shares of the view. It is
 * sampled at [SAMPLES] points of equal arc length, each point is snapped to its cell by cube
 * rounding, gaps are bridged with connected neighbours and repeats are dropped. One short branch
 * leaves near the middle, and each birth adds a short offshoot without moving the rest.
 *
 * Each form of the hive lights its own set of source cells: [VEIN] the whole channel, [BRANCHES]
 * the channel with its branch and offshoots, and [LINKS] short pieces of it. For every form the
 * field keeps each cell's graph distance to the nearest source and that source's progress along
 * the channel, which is the band address the cell reads. All of it is built at setup and at a
 * birth, never per frame.
 */
internal class HiveField(private val layout: HiveLayout, seed: Long) {

    private val random = Random(seed)

    /** The channel's cells from its low end to its high end. */
    val path: IntArray

    /** The branch's cells from the channel outward. */
    val branch: IntArray

    private val branchProgress: Float
    private val offshoots = ArrayList<IntArray>()
    private val offshootProgress = ArrayList<Float>()
    private var nextSide = if (random.nextBoolean()) 1 else -1

    /** The graph distance of each cell to the nearest lit source of each form, at FORMS · cell + form. */
    val distance = FloatArray(layout.count * FORM_COUNT)

    /** The progress along the channel, 0 to 1, of that nearest source, at FORMS · cell + form. */
    val progress = FloatArray(layout.count * FORM_COUNT)

    /** Each cell's graph distance to the channel's low end, where a low hit starts its wave. */
    val fromOrigin = FloatArray(layout.count)

    /** How many offshoots the births have grown. */
    val offshootCount: Int get() = offshoots.size

    private val queue = IntArray(layout.count)
    private val hops = IntArray(layout.count)

    init {
        path = trace()
        val attach = (path.size * BRANCH_AT).toInt().coerceIn(1, (path.size - 2).coerceAtLeast(1))
        branch = if (path.size >= 3) grow(attach, BRANCH_LENGTH, if (random.nextBoolean()) 1 else -1) else IntArray(0)
        branchProgress = if (path.size > 1) attach / (path.size - 1f) else 0f
        rebuild()
        if (path.isNotEmpty()) {
            breadthFirst(intArrayOf(path[0]), floatArrayOf(0f), 1, fromOrigin, null)
        } else {
            fromOrigin.fill(FAR)
        }
    }

    /** Grows one more offshoot at a seeded place on the channel. Past [MOST_OFFSHOOTS], the oldest goes. */
    fun addOffshoot() {
        if (path.size < 3) return
        val attach = (path.size * (0.15f + 0.7f * random.nextFloat())).toInt().coerceIn(1, path.size - 2)
        val cells = grow(attach, OFFSHOOT_LENGTH, nextSide)
        nextSide = -nextSide
        if (cells.isEmpty()) return
        if (offshoots.size >= MOST_OFFSHOOTS) {
            offshoots.removeAt(0)
            offshootProgress.removeAt(0)
        }
        offshoots += cells
        offshootProgress += attach / (path.size - 1f)
        rebuild()
    }

    /** The cells of form [form], with the progress of each, written into the given arrays. Answers the count. */
    private fun sources(form: Int, cells: IntArray, along: FloatArray): Int {
        var n = 0
        fun add(cell: Int, at: Float) {
            if (cell < 0 || n >= cells.size) return
            cells[n] = cell
            along[n] = at
            n++
        }
        val last = (path.size - 1).coerceAtLeast(1).toFloat()
        for (i in path.indices) {
            if (form == LINKS && (i / LINK_CELLS) % 2 == 1) continue
            add(path[i], i / last)
        }
        if (form != VEIN) {
            for (j in branch.indices) add(branch[j], min(1f, branchProgress + (j + 1) * BRANCH_STEP / last))
        }
        for (o in offshoots.indices) {
            val cellsOf = offshoots[o]
            for (j in cellsOf.indices) add(cellsOf[j], min(1f, offshootProgress[o] + (j + 1) / last))
        }
        return n
    }

    private fun rebuild() {
        val cells = IntArray(layout.count + 64)
        val along = FloatArray(layout.count + 64)
        val column = FloatArray(layout.count)
        val columnProgress = FloatArray(layout.count)
        for (form in 0 until FORM_COUNT) {
            val n = sources(form, cells, along)
            breadthFirst(cells, along, n, column, columnProgress)
            for (cell in 0 until layout.count) {
                distance[cell * FORM_COUNT + form] = column[cell]
                progress[cell * FORM_COUNT + form] = columnProgress[cell]
            }
        }
    }

    /** A multi-source breadth-first walk over the neighbours, writing hops and the source's progress. */
    private fun breadthFirst(sources: IntArray, along: FloatArray, n: Int, into: FloatArray, progressInto: FloatArray?) {
        hops.fill(-1)
        var head = 0
        var tail = 0
        for (i in 0 until n) {
            val cell = sources[i]
            if (hops[cell] >= 0) continue
            hops[cell] = 0
            progressInto?.set(cell, along[i])
            queue[tail++] = cell
        }
        while (head < tail) {
            val cell = queue[head++]
            for (k in 0 until 6) {
                val next = layout.neighbour[cell * 6 + k]
                if (next < 0 || hops[next] >= 0) continue
                hops[next] = hops[cell] + 1
                progressInto?.set(next, progressInto[cell])
                queue[tail++] = next
            }
        }
        for (cell in 0 until layout.count) into[cell] = if (hops[cell] < 0) FAR else hops[cell].toFloat()
    }

    /** The channel: a cubic through the anchors, sampled at equal arc length and snapped to connected cells. */
    private fun trace(): IntArray {
        val w = layout.width
        val h = layout.height
        // The anchors in fractional axial coordinates of the plate.
        val aq = FloatArray(3) { layout.axialQ(ANCHOR_X[it] * w, ANCHOR_Y[it] * h) }
        val asv = FloatArray(3) { layout.axialS(ANCHOR_X[it] * w, ANCHOR_Y[it] * h) }
        // Catmull-Rom through the three anchors, with mirrored end points, sampled densely.
        val dense = 256
        val pq = FloatArray(dense * 2 + 1)
        val ps = FloatArray(dense * 2 + 1)
        var at = 0
        for (segment in 0 until 2) {
            val p0q = if (segment == 0) 2f * aq[0] - aq[1] else aq[0]
            val p0s = if (segment == 0) 2f * asv[0] - asv[1] else asv[0]
            val p1q = aq[segment]; val p1s = asv[segment]
            val p2q = aq[segment + 1]; val p2s = asv[segment + 1]
            val p3q = if (segment == 1) 2f * aq[2] - aq[1] else aq[2]
            val p3s = if (segment == 1) 2f * asv[2] - asv[1] else asv[2]
            for (i in 0 until dense + if (segment == 1) 1 else 0) {
                val t = i / dense.toFloat()
                pq[at] = catmull(p0q, p1q, p2q, p3q, t)
                ps[at] = catmull(p0s, p1s, p2s, p3s, t)
                at++
            }
        }
        // Arc length in lattice units, where one axial step is one cell.
        val length = FloatArray(at)
        for (i in 1 until at) {
            val dq = pq[i] - pq[i - 1]
            val ds = ps[i] - ps[i - 1]
            length[i] = length[i - 1] + sqrt(dq * dq + ds * ds + dq * ds)
        }
        val total = length[at - 1]
        val cells = ArrayList<Int>()
        var lastQ = Int.MIN_VALUE
        var lastS = Int.MIN_VALUE
        var cursor = 0
        for (sample in 0 until SAMPLES) {
            val target = total * sample / (SAMPLES - 1)
            while (cursor < at - 2 && length[cursor + 1] < target) cursor++
            val span = (length[cursor + 1] - length[cursor]).coerceAtLeast(1e-6f)
            val f = ((target - length[cursor]) / span).coerceIn(0f, 1f)
            val fq = pq[cursor] + (pq[cursor + 1] - pq[cursor]) * f
            val fs = ps[cursor] + (ps[cursor + 1] - ps[cursor]) * f
            val q = HiveLayout.roundQ(fq, fs)
            val s = HiveLayout.roundS(fq, fs)
            if (q == lastQ && s == lastS) continue
            if (lastQ != Int.MIN_VALUE) {
                // Bridge a gap with a hex line, so every step is to a neighbour.
                val steps = HiveLayout.distance(lastQ, lastS, q, s)
                for (step in 1 until steps) {
                    val t = step / steps.toFloat()
                    val mq = lastQ + (q - lastQ) * t + 1e-4f
                    val ms = lastS + (s - lastS) * t + 1e-4f
                    addCell(cells, HiveLayout.roundQ(mq, ms), HiveLayout.roundS(mq, ms))
                }
            }
            addCell(cells, q, s)
            lastQ = q
            lastS = s
        }
        return cells.toIntArray()
    }

    private fun addCell(cells: MutableList<Int>, q: Int, s: Int) {
        val cell = layout.find(q, s)
        if (cell >= 0 && cell !in cells) cells += cell
    }

    /** [length] cells leaving the channel at [attach] on [side], across the channel's local direction. */
    private fun grow(attach: Int, length: Int, side: Int): IntArray {
        val before = path[(attach - 1).coerceAtLeast(0)]
        val after = path[(attach + 1).coerceAtMost(path.size - 1)]
        val tx = layout.x[after] - layout.x[before]
        val ty = layout.y[after] - layout.y[before]
        // The normal on the chosen side, and the neighbour direction closest to it.
        val nx = -ty * side
        val ny = tx * side
        var best = 0
        var bestDot = -Float.MAX_VALUE
        for (k in 0 until 6) {
            val dx = HiveLayout.EDGE_COS[(k + 5) % 6]
            val dy = HiveLayout.EDGE_SIN[(k + 5) % 6]
            val dot = dx * nx + dy * ny
            if (dot > bestDot) { bestDot = dot; best = k }
        }
        // The bend: the neighbouring direction that leans along the channel.
        val left = (best + 5) % 6
        val right = (best + 1) % 6
        fun along(k: Int) = HiveLayout.EDGE_COS[(k + 5) % 6] * tx + HiveLayout.EDGE_SIN[(k + 5) % 6] * ty
        val bend = if (along(left) > along(right)) left else right
        val out = ArrayList<Int>()
        var cell = path[attach]
        for (j in 0 until length) {
            val k = if (j == length - 2) bend else best
            val next = layout.neighbour[cell * 6 + k]
            if (next < 0) break
            cell = next
            if (cell in path || cell in out) continue
            out += cell
        }
        return out.toIntArray()
    }

    internal companion object {
        const val VEIN = 0
        const val BRANCHES = 1
        const val LINKS = 2
        const val FORM_COUNT = 3

        /** The channel's anchors in shares of the view: low end, bend, high end. */
        val ANCHOR_X = floatArrayOf(0.05f, 0.51f, 0.89f)
        val ANCHOR_Y = floatArrayOf(0.86f, 0.54f, 0.15f)

        /** Points of equal arc length the curve is sampled at. */
        const val SAMPLES = 64

        /** Where the branch leaves the channel, as a share of its length. */
        const val BRANCH_AT = 0.5f
        const val BRANCH_LENGTH = 4
        const val OFFSHOOT_LENGTH = 3
        const val MOST_OFFSHOOTS = 3

        /** How far the branch's band address moves per cell, in channel cells. */
        const val BRANCH_STEP = 1.5f

        /** The Links form lights runs of this many channel cells and skips as many. */
        const val LINK_CELLS = 3

        /** A cell no source reaches. */
        const val FAR = 99f

        /** The side falloff of a cell [d] hops from its form's channel: exp(-0.35 d²), wide for large cells. */
        fun falloff(d: Float): Float = exp(-0.35f * d * d)

        private fun catmull(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
            val t2 = t * t
            val t3 = t2 * t
            return 0.5f * (2f * p1 + (-p0 + p2) * t + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 + (-p0 + 3f * p1 - 3f * p2 + p3) * t3)
        }
    }
}
