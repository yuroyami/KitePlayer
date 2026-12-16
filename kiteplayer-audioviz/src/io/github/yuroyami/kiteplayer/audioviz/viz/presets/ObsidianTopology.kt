package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The fixed geometry of Fracture's pane: one zigzag crack and the facets on its two sides.
 *
 * The crack runs through seven control points, and each of its segments is split twice with a
 * seeded sideways jitter. Its points keep rising along the station axis (x in a wide view, upward
 * in a tall one), so each side of the crack is a strip of rows that a simple zip can triangulate.
 *
 * Each side has four rows, counted from the crack: its own copy of the crack points, a row of
 * narrow bevels, a scattered middle row and an outer row past the edge of the view. The two copies
 * of every crack point hold the same coordinates, so the pane is closed until [FaultMotion] moves
 * them apart. Every triangle turns the same way on screen, so two triangles that share an edge
 * walk it in opposite directions.
 *
 * Coordinates are pixels for the size of the last [build]; nothing is allocated after construction.
 */
internal class ObsidianTopology(seed: Long = SEED) {
    private val random = Rng(seed)

    /** The size the geometry was built for, and whether that view is taller than wide. */
    var width = 0f
        private set
    var height = 0f
        private set
    var tall = false
        private set

    /** The shorter side, D in the plan. */
    val shortest: Float get() = min(width, height)

    // The station axis a and the side axis o, both axis aligned. Side 0 lies along +o, side 1 along -o.
    var ax = 1f
        private set
    var ay = 0f
        private set
    var ox = 0f
        private set
    var oy = -1f
        private set

    /** Rest positions of every vertex, side by side and row by row; see [index]. */
    val x = FloatArray(VERTICES)
    val y = FloatArray(VERTICES)

    /** Each vertex's distance from the crack at rest, in shares of D, and its station along the crack, 0 to 1. */
    val seamDistance = FloatArray(VERTICES)
    val along = FloatArray(VERTICES)

    /** The crack point nearest each vertex by arc length. */
    val station = IntArray(VERTICES)

    /** Normalised arc length of each crack point, 0 at the first and 1 at the last. */
    val arc = FloatArray(STATIONS)

    /** The rest width of each bevel, in shares of D, before the bands widen it. */
    val bevelRest = FloatArray(STATIONS)

    /** The triangles: three vertex indices each, a kind, and the facet the triangle belongs to. */
    val triangleA = IntArray(TRIANGLES)
    val triangleB = IntArray(TRIANGLES)
    val triangleC = IntArray(TRIANGLES)
    val kind = IntArray(TRIANGLES)
    val facet = IntArray(TRIANGLES)
    var triangleCount = 0
        private set

    /** Each facet's seeded normal as a sideways lean on screen, and the group a body hit turns. */
    val normalX = FloatArray(FACETS)
    val normalY = FloatArray(FACETS)
    val shade = FloatArray(FACETS)
    val group = IntArray(FACETS)
    var facetCount = 0
        private set

    /** The facets a birth can reveal as a branch of the crack, in the order they appear. */
    val branches = IntArray(BRANCHES)

    /** The secondary bevels that carry the spectral fringe: two vertex indices each. */
    val fringeFrom = IntArray(FRINGES)
    val fringeTo = IntArray(FRINGES)

    /** Facet boundaries that carry a specular edge: two vertices and the facet on each side, -1 for a bevel. */
    val edgeA = IntArray(EDGES)
    val edgeB = IntArray(EDGES)
    val edgeLeft = IntArray(EDGES)
    val edgeRight = IntArray(EDGES)
    var edgeCount = 0
        private set

    /** The fine jag of the crack's light: sideways offsets of [JAG_STEPS] points between each pair of crack points, in shares of D. */
    val jag = FloatArray((STATIONS - 1) * JAG_STEPS)

    /** Forked side branches of the crack's light: the crack point each starts at, its side, turn and the jag of its points. */
    val forkStation = IntArray(FORKS)
    val forkSide = IntArray(FORKS)
    val forkTurn = FloatArray(FORKS)
    val forkLength = FloatArray(FORKS)
    val forkJag = FloatArray(FORKS * FORK_POINTS)

    // Scratch for the build: the crack while it is split, and the rows of one side.
    private val crackX = FloatArray(STATIONS)
    private val crackY = FloatArray(STATIONS)
    private val nextX = FloatArray(STATIONS)
    private val nextY = FloatArray(STATIONS)

    /** Builds the pane for a view of [w] by [h] pixels, unless it is already built for that size. */
    fun build(w: Float, h: Float) {
        if (w == width && h == height) return
        width = w
        height = h
        tall = h > w
        random.reset()
        if (tall) {
            ax = 0f; ay = -1f; ox = -1f; oy = 0f
        } else {
            ax = 1f; ay = 0f; ox = 0f; oy = -1f
        }
        val d = shortest
        val points = if (tall) TALL else WIDE
        // The control points, then two rounds of splitting with a smaller jitter each time.
        var count = CONTROLS
        for (k in 0 until CONTROLS) {
            crackX[k] = points[2 * k] * w
            crackY[k] = points[2 * k + 1] * h
        }
        for (jitter in JITTERS) {
            var n = 0
            for (k in 0 until count - 1) {
                nextX[n] = crackX[k]
                nextY[n] = crackY[k]
                n++
                val dx = crackX[k + 1] - crackX[k]
                val dy = crackY[k + 1] - crackY[k]
                val length = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
                val push = random.signed() * jitter * d
                nextX[n] = (crackX[k] + crackX[k + 1]) / 2f - dy / length * push
                nextY[n] = (crackY[k] + crackY[k + 1]) / 2f + dx / length * push
                n++
            }
            nextX[n] = crackX[count - 1]
            nextY[n] = crackY[count - 1]
            n++
            count = n
            nextX.copyInto(crackX, endIndex = count)
            nextY.copyInto(crackY, endIndex = count)
        }
        // Each point stays between the midpoints to its neighbours along the station axis.
        for (k in 1 until STATIONS - 1) {
            val before = (stationOf(crackX[k - 1], crackY[k - 1]) + stationOf(crackX[k], crackY[k])) / 2f
            val after = (stationOf(crackX[k], crackY[k]) + stationOf(crackX[k + 1], crackY[k + 1])) / 2f
            val u = stationOf(crackX[k], crackY[k])
            val low = min(before, after)
            val high = max(before, after)
            val clamped = if (high - low > 1f) u.coerceIn(low + 0.5f, high - 0.5f) else (low + high) / 2f
            moveStation(k, clamped - u)
        }
        var total = 0f
        arc[0] = 0f
        for (k in 1 until STATIONS) {
            total += hypot(crackX[k] - crackX[k - 1], crackY[k] - crackY[k - 1])
            arc[k] = total
        }
        for (k in 0 until STATIONS) arc[k] /= total
        for (k in 0 until STATIONS) bevelRest[k] = BEVEL_REST * (0.7f + 0.6f * random.next())

        for (side in 0..1) buildSide(side, d)
        triangulate()
        chooseFacetsAndFringes()
        findEdges()
        chooseJag()
    }

    /** Collects every edge where two different facets meet, so a lit facet can show a thin specular rim. */
    private fun findEdges() {
        edgeCount = 0
        for (i in 0 until triangleCount) {
            for (e in 0..2) {
                val a = when (e) { 0 -> triangleA[i]; 1 -> triangleB[i]; else -> triangleC[i] }
                val b = when (e) { 0 -> triangleB[i]; 1 -> triangleC[i]; else -> triangleA[i] }
                // The edge is walked a to b here and b to a by its neighbour; take it once, from the neighbour.
                for (j in 0 until triangleCount) {
                    if (j == i) continue
                    val walks = (triangleA[j] == b && triangleB[j] == a) || (triangleB[j] == b && triangleC[j] == a) ||
                        (triangleC[j] == b && triangleA[j] == a)
                    if (!walks) continue
                    if (j < i || facet[j] == facet[i]) break
                    if (kind[i] == KIND_BEVEL && kind[j] == KIND_BEVEL) break
                    if (edgeCount < EDGES) {
                        edgeA[edgeCount] = a
                        edgeB[edgeCount] = b
                        edgeLeft[edgeCount] = if (kind[i] == KIND_BEVEL) -1 else facet[i]
                        edgeRight[edgeCount] = if (kind[j] == KIND_BEVEL) -1 else facet[j]
                        edgeCount++
                    }
                    break
                }
            }
        }
    }

    /** Seeds the fine jag along the crack and the forks that branch off it. */
    private fun chooseJag() {
        for (n in jag.indices) jag[n] = random.signed() * JAG
        for (f in 0 until FORKS) {
            forkStation[f] = (2 + (f + random.next()) * (STATIONS - 5) / FORKS).toInt().coerceIn(2, STATIONS - 3)
            forkSide[f] = f % 2
            forkTurn[f] = FORK_TURN_LOW + (FORK_TURN_HIGH - FORK_TURN_LOW) * random.next()
            forkLength[f] = FORK_LENGTH * (0.6f + 0.8f * random.next())
            for (p in 0 until FORK_POINTS) forkJag[f * FORK_POINTS + p] = random.signed() * FORK_JAG
        }
    }

    /** The vertex index of point [i] of [row] on [side]. */
    fun index(side: Int, row: Int, i: Int): Int = side * PER_SIDE + ROW_START[row] + i

    /** Which side a vertex is on, 0 or 1, and its row, 0 for the crack and 3 for the outer row. */
    fun sideOf(vertex: Int): Int = vertex / PER_SIDE

    fun rowOf(vertex: Int): Int {
        val local = vertex % PER_SIDE
        return when {
            local < ROW_START[1] -> SEAM
            local < ROW_START[2] -> BEVEL
            local < ROW_START[3] -> MIDDLE
            else -> OUTER
        }
    }

    /** Twice the signed area of a triangle with these corners, positive for the turn every triangle here takes. */
    fun signedArea(px: FloatArray, py: FloatArray, a: Int, b: Int, c: Int): Float =
        (px[b] - px[a]) * (py[c] - py[a]) - (py[b] - py[a]) * (px[c] - px[a])

    private fun stationOf(px: Float, py: Float): Float = px * ax + py * ay

    private fun offsetOf(px: Float, py: Float): Float = px * ox + py * oy

    private fun moveStation(k: Int, by: Float) {
        crackX[k] += ax * by
        crackY[k] += ay * by
    }

    /** The crack's offset at station [u], read along the crack polyline. */
    private fun crackOffsetAt(u: Float): Float {
        val first = stationOf(crackX[0], crackY[0])
        if (u <= first) return offsetOf(crackX[0], crackY[0])
        for (k in 1 until STATIONS) {
            val u1 = stationOf(crackX[k], crackY[k])
            if (u <= u1) {
                val u0 = stationOf(crackX[k - 1], crackY[k - 1])
                val t = if (u1 > u0) (u - u0) / (u1 - u0) else 0f
                val v0 = offsetOf(crackX[k - 1], crackY[k - 1])
                return v0 + (offsetOf(crackX[k], crackY[k]) - v0) * t
            }
        }
        return offsetOf(crackX[STATIONS - 1], crackY[STATIONS - 1])
    }

    /** Arc length share at station [u]. */
    private fun arcAt(u: Float): Float {
        for (k in 1 until STATIONS) {
            val u1 = stationOf(crackX[k], crackY[k])
            if (u <= u1) {
                val u0 = stationOf(crackX[k - 1], crackY[k - 1])
                val t = if (u1 > u0) ((u - u0) / (u1 - u0)).coerceIn(0f, 1f) else 0f
                return arc[k - 1] + (arc[k] - arc[k - 1]) * t
            }
        }
        return 1f
    }

    private fun put(vertex: Int, u: Float, v: Float, distance: Float, s: Float) {
        // Station and side axes are axis aligned and orthogonal, so the point is u a + v o.
        x[vertex] = u * ax + v * ox
        y[vertex] = u * ay + v * oy
        seamDistance[vertex] = distance
        along[vertex] = s
        var nearest = 0
        for (k in 1 until STATIONS) if (abs(arc[k] - s) < abs(arc[nearest] - s)) nearest = k
        station[vertex] = nearest
    }

    private fun buildSide(side: Int, d: Float) {
        val sign = if (side == 0) 1f else -1f
        for (k in 0 until STATIONS) {
            val u = stationOf(crackX[k], crackY[k])
            val v = offsetOf(crackX[k], crackY[k])
            put(index(side, SEAM, k), u, v, 0f, arc[k])
            put(index(side, BEVEL, k), u, v + sign * bevelRest[k] * d, bevelRest[k], arc[k])
        }
        // The middle row: every other station, at a seeded distance, held clear of every crack point
        // near it so the broad facets never fold over the bevels.
        val uFirst = stationOf(crackX[0], crackY[0])
        val uLast = stationOf(crackX[STATIONS - 1], crackY[STATIONS - 1])
        val pitch = 2f * (uLast - uFirst) / (MIDDLE_POINTS - 1)
        val middleU = nextX
        val middleV = nextY
        for (j in 0 until MIDDLE_POINTS) {
            val u = stationOf(crackX[j * MIDDLE_STRIDE], crackY[j * MIDDLE_STRIDE])
            val reach = (MIDDLE_NEAR + (MIDDLE_FAR - MIDDLE_NEAR) * random.next()) * d
            var furthest = sign * crackOffsetAt(u)
            for (k in 0 until STATIONS) {
                val uk = stationOf(crackX[k], crackY[k])
                if (abs(uk - u) <= pitch) furthest = max(furthest, sign * offsetOf(crackX[k], crackY[k]))
            }
            middleU[j] = u
            middleV[j] = sign * (furthest + reach)
            val distance = (sign * (middleV[j] - crackOffsetAt(u))) / d
            put(index(side, MIDDLE, j), u, middleV[j], distance, arcAt(u))
        }
        // The outer row: one point for several middle intervals, always past the view's edge.
        val edge = if (sign > 0f) max(offsetOf(0f, 0f), offsetOf(width, height)) else min(offsetOf(0f, 0f), offsetOf(width, height))
        for (j in 0 until OUTER_POINTS) {
            val u = stationOf(crackX[j * OUTER_STRIDE], crackY[j * OUTER_STRIDE])
            val outerPitch = maxOf(
                u - stationOf(crackX[maxOf(0, j - 1) * OUTER_STRIDE], crackY[maxOf(0, j - 1) * OUTER_STRIDE]),
                stationOf(crackX[minOf(OUTER_POINTS - 1, j + 1) * OUTER_STRIDE], crackY[minOf(OUTER_POINTS - 1, j + 1) * OUTER_STRIDE]) - u,
            )
            var furthest = sign * edge + OUTER_MARGIN * d
            for (m in 0 until MIDDLE_POINTS) {
                if (abs(middleU[m] - u) <= outerPitch + 0.5f) furthest = max(furthest, sign * middleV[m] + OUTER_CLEAR * d)
            }
            val v = sign * furthest
            put(index(side, OUTER, j), u, v, (sign * (v - crackOffsetAt(u))) / d, arcAt(u))
        }
    }

    private fun triangulate() {
        triangleCount = 0
        facetCount = 0
        for (side in 0..1) {
            zip(side, SEAM, STATIONS, BEVEL, STATIONS, KIND_BEVEL, pairs = 1)
            zip(side, BEVEL, STATIONS, MIDDLE, MIDDLE_POINTS, KIND_INNER, pairs = 2)
            zip(side, MIDDLE, MIDDLE_POINTS, OUTER, OUTER_POINTS, KIND_OUTER, pairs = 2)
        }
    }

    /**
     * Triangulates the band between two rows that both rise along the station axis, taking the
     * shorter diagonal at each step. Every [pairs] triangles in a row share one facet.
     */
    private fun zip(side: Int, near: Int, nearCount: Int, far: Int, farCount: Int, triangleKind: Int, pairs: Int) {
        var i = 0
        var j = 0
        var inFacet = 0
        var currentFacet = -1
        // The turn of near, next near, far: in station and side coordinates it is positive on side 0, and
        // both axis pairs used here flip it on screen, so side 0 turns negative and side 1 positive.
        val turn = (ax * oy - ox * ay) * (if (side == 0) 1f else -1f)
        while (i < nearCount - 1 || j < farCount - 1) {
            val a = index(side, near, i)
            val b = index(side, far, j)
            val takeNear = when {
                i == nearCount - 1 -> false
                j == farCount - 1 -> true
                else -> {
                    val nextNear = index(side, near, i + 1)
                    val nextFar = index(side, far, j + 1)
                    // Neither row runs ahead of the other's next point, and the shorter diagonal wins
                    // unless its triangle would turn the wrong way.
                    val uNear = stationOf(x[nextNear], y[nextNear])
                    val uFar = stationOf(x[nextFar], y[nextFar])
                    val nearAllowed = uNear <= uFar + 1e-3f
                    val farAllowed = uFar <= uNear + 1e-3f
                    val nearValid = nearAllowed && signedArea(x, y, a, nextNear, b) * turn > 0f
                    val farValid = farAllowed && signedArea(x, y, a, nextFar, b) * turn > 0f
                    val nearShorter = hypot(x[nextNear] - x[b], y[nextNear] - y[b]) <= hypot(x[nextFar] - x[a], y[nextFar] - y[a])
                    when {
                        nearValid && !farValid -> true
                        farValid && !nearValid -> false
                        nearValid -> nearShorter
                        else -> nearAllowed
                    }
                }
            }
            val c = if (takeNear) index(side, near, ++i) else index(side, far, ++j)
            if (currentFacet < 0 || inFacet >= pairs) {
                currentFacet = facetCount++
                inFacet = 0
            }
            inFacet++
            add(a, b, c, triangleKind, currentFacet)
        }
    }

    private fun add(a: Int, b: Int, c: Int, triangleKind: Int, facetIndex: Int) {
        val t = triangleCount++
        // Every triangle turns the same way on screen.
        if (signedArea(x, y, a, b, c) >= 0f) {
            triangleA[t] = a; triangleB[t] = b; triangleC[t] = c
        } else {
            triangleA[t] = a; triangleB[t] = c; triangleC[t] = b
        }
        kind[t] = triangleKind
        facet[t] = facetIndex
    }

    private fun chooseFacetsAndFringes() {
        for (f in 0 until facetCount) {
            // A lean of 0.25 to 0.95 in a seeded direction; the studio strip catches a few of them.
            val angle = random.next() * TWO_PI
            val lean = 0.25f + 0.7f * random.next()
            normalX[f] = kotlin.math.cos(angle) * lean
            normalY[f] = kotlin.math.sin(angle) * lean
            shade[f] = random.next()
            group[f] = (random.next() * GROUPS).toInt().coerceAtMost(GROUPS - 1)
        }
        // Branch facets: broad facets that touch the bevels, spread along the crack.
        var inner = 0
        for (k in 0 until triangleCount) if (kind[k] == KIND_INNER) inner++
        for (b in 0 until BRANCHES) {
            var wanted = ((b + 0.25f + 0.5f * random.next()) / BRANCHES * inner).toInt().coerceIn(0, inner - 1)
            for (k in 0 until triangleCount) {
                if (kind[k] != KIND_INNER) continue
                if (wanted-- == 0) {
                    branches[b] = facet[k]
                    break
                }
            }
        }
        // Fringes ride diagonals between the middle and the outer rows, one on each side and one more.
        var fringe = 0
        var pick = (random.next() * 5f).toInt() + 3
        for (k in 0 until triangleCount) {
            if (fringe >= FRINGES) break
            if (kind[k] != KIND_OUTER) continue
            if (pick-- > 0) continue
            val a = triangleA[k]
            val b = triangleB[k]
            val c = triangleC[k]
            // The edge between the middle row and the outer row.
            val (from, to) = when {
                rowOf(a) != rowOf(b) -> a to b
                rowOf(b) != rowOf(c) -> b to c
                else -> c to a
            }
            fringeFrom[fringe] = from
            fringeTo[fringe] = to
            fringe++
            pick = 9 + (random.next() * 6f).toInt()
        }
        while (fringe < FRINGES) {
            fringeFrom[fringe] = fringeFrom[0]
            fringeTo[fringe] = fringeTo[0]
            fringe++
        }
    }

    internal companion object {
        const val SEED = 2_131L

        /** The crack's control points in a wide view and in a tall one, as shares of the width and height. */
        val WIDE = floatArrayOf(-0.06f, 1.08f, 0.23f, 0.70f, 0.34f, 0.72f, 0.53f, 0.43f, 0.66f, 0.40f, 0.83f, 0.12f, 1.06f, -0.06f)
        val TALL = floatArrayOf(0.09f, 1.08f, 0.27f, 0.80f, 0.38f, 0.76f, 0.53f, 0.42f, 0.66f, 0.30f, 0.74f, 0.20f, 0.90f, -0.10f)
        const val CONTROLS = 7

        /** The sideways jitter of each round of splitting, in shares of D. */
        val JITTERS = floatArrayOf(0.045f, 0.028f)

        /** Crack points after two rounds of splitting six segments: 25. */
        const val STATIONS = (CONTROLS - 1) * 4 + 1
        const val MIDDLE_STRIDE = 2
        const val OUTER_STRIDE = 4
        const val MIDDLE_POINTS = (STATIONS - 1) / MIDDLE_STRIDE + 1
        const val OUTER_POINTS = (STATIONS - 1) / OUTER_STRIDE + 1

        const val SEAM = 0
        const val BEVEL = 1
        const val MIDDLE = 2
        const val OUTER = 3
        val ROW_START = intArrayOf(0, STATIONS, 2 * STATIONS, 2 * STATIONS + MIDDLE_POINTS)
        const val PER_SIDE = 2 * STATIONS + MIDDLE_POINTS + OUTER_POINTS
        const val VERTICES = 2 * PER_SIDE

        /** Kinds of triangle: the narrow bevels at the cut, the broad facets near it and the far facets. */
        const val KIND_BEVEL = 0
        const val KIND_INNER = 1
        const val KIND_OUTER = 2

        // Each zip of rows of n and m points makes n + m - 2 triangles.
        const val TRIANGLES = 2 * ((2 * STATIONS - 2) + (STATIONS + MIDDLE_POINTS - 2) + (MIDDLE_POINTS + OUTER_POINTS - 2))
        const val FACETS = TRIANGLES

        /** The bevel's rest width, the middle row's distance range and the outer row's clearance, in shares of D. */
        const val BEVEL_REST = 0.008f
        const val MIDDLE_NEAR = 0.10f
        const val MIDDLE_FAR = 0.32f
        const val OUTER_MARGIN = 0.08f
        const val OUTER_CLEAR = 0.12f

        const val GROUPS = 3

        /** Room for facet boundaries; a pane has about one and a half per triangle. */
        const val EDGES = TRIANGLES * 2

        /** Points between two crack points, and their sideways jag, in shares of D. */
        const val JAG_STEPS = 4
        const val JAG = 0.006f

        /** Forked side branches of the light, their points, turn from the crack in radians, length and jag in shares of D. */
        const val FORKS = 7
        const val FORK_POINTS = 4
        const val FORK_TURN_LOW = 0.45f
        const val FORK_TURN_HIGH = 1.0f
        const val FORK_LENGTH = 0.09f
        const val FORK_JAG = 0.25f
        const val BRANCHES = 4
        const val FRINGES = 3

        private const val TWO_PI = 6.2831855f

        fun hypot(dx: Float, dy: Float): Float = sqrt(dx * dx + dy * dy)
    }
}
