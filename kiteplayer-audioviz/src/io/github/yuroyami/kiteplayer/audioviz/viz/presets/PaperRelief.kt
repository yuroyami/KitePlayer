package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.hashBits
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * The height map of [Contour]: sheets of paper stacked on two banks around one winding channel.
 *
 * A fixed curve crosses the view from the upper left to the lower right: it is the red shore, and
 * the channel's spine, the guide, runs one upper half-width below it. Every grid vertex
 * knows its arc position s along the guide and its signed distance d across it, positive toward the
 * upper right, both in units of D, the shorter side of the view. Noise of three octaves displaces
 * d, so the shores wind. The music moves that noise and the noise of the land through [flow], and
 * bends run along the coast through [snake]. At zero for both, this is the authored map.
 *
 * The upper shore sits at d = w(s) and the lower one at d = -l(s). Inside a bank the height starts
 * as the distance from its shore over a saturating range of [RANGE], and the music adds long hills
 * that taper to zero at the shore, so the shores never change their topology. Between the shores
 * lies the water, two sheets deep. Heights are kept in sheets: one sheet is [SHEET] of D, so
 * a whole number is the edge of a sheet and 0 is the waterline.
 *
 * A wide view uses the grid as it is. A tall view uses the same map transposed.
 */
internal class PaperRelief {

    /** Grid vertices across and down the view. */
    var columns: Int = LONG
        private set
    var rows: Int = SHORT
        private set

    /** True when the view is at least as wide as it is tall. */
    var wide: Boolean = true
        private set

    /** The long side over the short side of the view the layout was made for. */
    var longOverShort: Float = 16f / 9f
        private set

    private var laidOutFor = Float.NaN

    // What each vertex knows about the guide, fixed for a layout.
    private val arc = FloatArray(CELLS)
    private val across = FloatArray(CELLS)
    private val terrain = FloatArray(CELLS)
    private val ripple = FloatArray(CELLS)
    private val knoll = FloatArray(CELLS)
    private val share = FloatArray(CELLS)

    // The guide's own distance, how much of a bend each vertex follows, and the wobble of the shores now.
    private val acrossGuide = FloatArray(CELLS)
    private val bendShare = FloatArray(CELLS)
    private val wobble = FloatArray(CELLS)
    private val bendNow = FloatArray(BENDS + 1)

    /**
     * How far the land has moved, in radians, for its big shapes, its middle ones and its fine ones. Every
     * lattice point of the noise swings on its own, so shapes grow, join and part and never repeat.
     * A Double, because a Float this long after the start would move in visible steps.
     */
    val flow: DoubleArray = DoubleArray(3)

    /** How far the bends have run along the coast, in radians, and how deep they are against the authored ones. */
    var snake: Double = 0.0
    var bendDepth: Float = 1f

    /** One octave of the noise: which of [flow] moves it, and where each vertex sits in its lattice. */
    private class Octave(
        val field: Int, val amount: Float, val pace: Int,
        val scale: Float, val dx: Float, val dy: Float, val seed: Int,
    ) {
        val cell = IntArray(CELLS)
        val fx = FloatArray(CELLS)
        val fy = FloatArray(CELLS)
        var wide = 0
        var start = FloatArray(0)
        var speed = FloatArray(0)
        var value = FloatArray(0)
    }

    private val octaves = arrayOf(
        Octave(0, WOBBLE_LOW, 0, 2.3f, 0f, 0f, 11), Octave(0, WOBBLE_MID, 0, 4.6f, 0f, 0f, 17),
        Octave(0, WOBBLE_HIGH, 2, 9.2f, 0f, 0f, 23), Octave(1, 1f, 1, 3.2f, 5f, -2f, 37),
        Octave(2, 1f, 1, 6.5f, -3f, 1f, 41), Octave(2, 0.45f, 2, 13f, 0f, 0f, 43),
        Octave(3, 1f, 0, 2.1f, 9f, -4f, 53), Octave(3, 0.5f, 1, 4.3f, -7f, 2f, 59),
    )
    private val fields = arrayOf(wobble, terrain, ripple, knoll)

    // Sparse hill weights: at most two hills and one saddle reach a vertex.
    private val hillA = IntArray(CELLS)
    private val weightA = FloatArray(CELLS)
    private val hillB = IntArray(CELLS)
    private val weightB = FloatArray(CELLS)
    private val saddleOf = IntArray(CELLS)
    private val saddleWeight = FloatArray(CELLS)

    /** The height of each vertex in sheets, row by row. 0 is the waterline. */
    val height: FloatArray = FloatArray(CELLS)

    /** 1 for a vertex on the upper bank or its side of the channel, 0 for the lower. */
    val bank: FloatArray = FloatArray(CELLS)

    // The guide as a fine polyline in D units, with its arc length at each point.
    private val guideX = FloatArray(GUIDE_SAMPLES)
    private val guideY = FloatArray(GUIDE_SAMPLES)
    private val guideS = FloatArray(GUIDE_SAMPLES)

    /** The arc range the view shows, where the hills are spread. */
    var firstArc: Float = 0f
        private set
    var lastArc: Float = 1f
        private set
    private val spacing: Float get() = (lastArc - firstArc) / HILLS_PER_BANK

    /** The arc position of hill [group]'s centre, groups 0 to 11 on the upper bank and 12 to 23 on the lower. */
    fun hillArc(group: Int): Float = firstArc + (group % HILLS_PER_BANK + 0.5f) * spacing

    // The shape the music sets each step.
    /** The half-width of the channel's upper side as a share of its base, and of its lower side, from the Channel width control. */
    var channelScale: Float = 1f

    /** The bay in the lower shore: its centre as a share of the visible arc, its depth and its width in D. */
    var bayAt: Float = 0.62f
    var bayDepth: Float = 0.11f
    var bayWidth: Float = 0.22f

    /** How far a low hit has pushed the red bank into the water, in D, the arc it is centred on, and its reach. */
    var push: Float = 0f
    var pushArc: Float = 0f

    /** The lean of the terraces, a share of [TERRAIN]. */
    var lean: Float = 1f

    /** Each hill's height in D, and each saddle's between hill k and k + 1 of the same bank. */
    val hills: FloatArray = FloatArray(GROUPS)
    val saddles: FloatArray = FloatArray(GROUPS)

    /** The light of the sound on each vertex, 0 to 1: it lands on the shores and climbs inland. */
    val glow: FloatArray = FloatArray(CELLS)

    // The sound of the last seconds, one row of groups and one kick a tick, newest at [newest].
    private val soundPast = FloatArray(PAST * GROUPS)
    private val kickPast = FloatArray(PAST)
    private var newest = 0
    private var sinceTick = 0f
    private val soundHeld = FloatArray(GROUPS)
    private var kickHeld = 0f
    private val blurred = FloatArray(CELLS)

    /** Remembers the sound of this step: each group's fresh sound in [fresh], and the kick, both 0 to 1. */
    fun remember(fresh: FloatArray, kick: Float, step: Float) {
        for (group in 0 until GROUPS) soundHeld[group] = max(soundHeld[group], fresh[group])
        kickHeld = max(kickHeld, kick)
        sinceTick += step
        while (sinceTick >= TICK) {
            sinceTick -= TICK
            newest = (newest + 1) % PAST
            for (group in 0 until GROUPS) soundPast[newest * GROUPS + group] = soundHeld[group]
            kickPast[newest] = kickHeld
            if (sinceTick < TICK) {
                fresh.copyInto(soundHeld)
                kickHeld = kick
            }
        }
    }

    /** The kick that reaches [inside] D from a shore now. */
    private fun kickAt(inside: Float): Float {
        val age = inside / CLIMB / TICK
        val i = age.toInt()
        if (i >= PAST - 2) return 0f
        val f = age - i
        return kickPast[(newest - i + PAST) % PAST] * (1f - f) + kickPast[(newest - i - 1 + PAST) % PAST] * f
    }

    /** The light at vertex [k], [inside] D from its shore: the sound of its stretch of coast, a moment ago. */
    private fun glowAt(k: Int, inside: Float, upper: Boolean): Float {
        val age = inside / CLIMB / TICK
        val i = age.toInt()
        if (i >= PAST - 2) return 0f
        val f = age - i
        val place = ((arc[k] - firstArc) / spacing - 0.5f).coerceIn(0f, HILLS_PER_BANK - 1.001f)
        val left = place.toInt()
        val t = place - left
        val group = left + if (upper) 0 else HILLS_PER_BANK
        val now = (newest - i + PAST) % PAST * GROUPS + group
        val then = (newest - i - 1 + PAST) % PAST * GROUPS + group
        val sound = (soundPast[now] * (1f - t) + soundPast[now + 1] * t) * (1f - f) +
            (soundPast[then] * (1f - t) + soundPast[then + 1] * t) * f
        // It spreads and tires on the way up.
        return (sound * exp(-inside / TIRES)).coerceIn(0f, 1f)
    }

    /** How high a kick lifts the terraces as it passes under them, in D. */
    var swell: Float = 0f

    // Low folds a birth grows: bank (1 upper, 0 lower), arc, and height in D.
    val foldBank: IntArray = IntArray(FOLDS) { -1 }
    val foldArc: FloatArray = FloatArray(FOLDS)
    val foldHeight: FloatArray = FloatArray(FOLDS)

    /** Lays out the guide for a view [aspect] wide over tall. Does nothing when the aspect is the same. */
    fun layout(aspect: Float) {
        val safe = if (aspect.isFinite() && aspect > 0f) aspect else 16f / 9f
        if (safe == laidOutFor) return
        laidOutFor = safe
        wide = safe >= 1f
        columns = if (wide) LONG else SHORT
        rows = if (wide) SHORT else LONG
        longOverShort = if (wide) safe else 1f / safe
        buildGuide()
        var low = Float.MAX_VALUE
        var high = -Float.MAX_VALUE
        for (row in 0 until rows) for (column in 0 until columns) {
            val k = row * columns + column
            val (mapX, mapY) = mapPoint(column, row)
            nearest(mapX, mapY, k)
            // The bends of the coast, strongest at the shores and fading inland, so the terraces follow
            // them without creasing where two parts of the guide are equally near.
            acrossGuide[k] = across[k]
            bendShare[k] = 1f - smoothStep(MEANDER_HOLD, MEANDER_FADE, abs(across[k])) * (1f - MEANDER_INLAND)
        }
        for (octave in octaves) place(octave)
        move()
        for (row in 0 until rows) for (column in 0 until columns) {
            val k = row * columns + column
            val (mapX, mapY) = mapPoint(column, row)
            if (abs(across[k]) < 0.3f && mapX in 0f..longOverShort && mapY in 0f..1f) {
                low = min(low, arc[k])
                high = max(high, arc[k])
            }
        }
        firstArc = if (low < high) low else 0f
        lastArc = if (low < high) high else 1f
        weighHills()
    }

    /** Finds every vertex's place in the lattice of [octave], once per layout. */
    private fun place(octave: Octave) {
        val firstX = floor(min(0f, longOverShort) * octave.scale + octave.dx).toInt()
        val firstY = floor(octave.dy).toInt()
        octave.wide = floor(longOverShort * octave.scale + octave.dx).toInt() - firstX + 2
        val tall = floor(octave.scale + octave.dy).toInt() - firstY + 2
        val size = octave.wide * tall
        octave.value = FloatArray(size)
        octave.start = FloatArray(size) {
            asin((2f * hash(firstX + it % octave.wide, firstY + it / octave.wide, octave.seed) - 1f).coerceIn(-1f, 1f))
        }
        octave.speed = FloatArray(size) {
            val h = 2f * hash(firstX + it % octave.wide, firstY + it / octave.wide, octave.seed + 101) - 1f
            if (h < 0f) h * 0.7f - 0.6f else h * 0.7f + 0.6f
        }
        for (row in 0 until rows) for (column in 0 until columns) {
            val k = row * columns + column
            val (mapX, mapY) = mapPoint(column, row)
            val x = mapX * octave.scale + octave.dx
            val y = mapY * octave.scale + octave.dy
            val ix = floor(x).toInt()
            val iy = floor(y).toInt()
            octave.cell[k] = (iy - firstY) * octave.wide + ix - firstX
            octave.fx[k] = smooth(x - ix)
            octave.fy[k] = smooth(y - iy)
        }
    }

    /** Works out the land's shape for [flow], [snake] and [bendDepth]. At zero flow it is the authored map. */
    private fun move() {
        val count = columns * rows
        for (field in fields) field.fill(0f, 0, count)
        for (octave in octaves) {
            val at = flow[octave.pace]
            val value = octave.value
            for (i in value.indices) value[i] = octave.amount * sin(octave.start[i] + octave.speed[i] * at).toFloat()
            val into = fields[octave.field]
            val wide = octave.wide
            val cell = octave.cell
            val fx = octave.fx
            val fy = octave.fy
            for (k in 0 until count) {
                val i = cell[k]
                val top = value[i] + (value[i + 1] - value[i]) * fx[k]
                val low = value[i + wide] + (value[i + wide + 1] - value[i + wide]) * fx[k]
                into[k] += top + (low - top) * fy[k]
            }
        }
        val lent = smoothStep(0f, 2f, snake.toFloat())
        for (i in 0..BENDS) {
            val s = i / BENDS.toFloat()
            // The authored coast lends part of its bends to ones that run along it.
            val running = 0.65 * sin(9f * s - snake) + 0.35 * sin(17f * s - 1.7 * snake + 2.0)
            bendNow[i] = bendDepth * (meander(s) * (1f - LENT * lent) + SNAKE * lent * running.toFloat())
        }
        for (k in 0 until count) {
            val s = share[k].coerceIn(0f, 0.9999f) * BENDS
            val i = s.toInt()
            across[k] = acrossGuide[k] + wobble[k] - (bendNow[i] + (bendNow[i + 1] - bendNow[i]) * (s - i)) * bendShare[k]
            bank[k] = if (across[k] >= 0f) 1f else 0f
        }
    }

    /** The vertex at [column], [row] in the landscape map's D units, transposed for a tall view. */
    private fun mapPoint(column: Int, row: Int): Pair<Float, Float> {
        val x = column / (columns - 1f)
        val y = row / (rows - 1f)
        return if (wide) Pair(x * longOverShort, y) else Pair(y * longOverShort, x)
    }

    /** The guide through [GUIDE] with a shape-preserving cubic per coordinate, sampled finely. */
    private fun buildGuide() {
        val n = GUIDE.size / 2
        val t = FloatArray(n)
        val xs = FloatArray(n) { GUIDE[2 * it] * longOverShort }
        val ys = FloatArray(n) { GUIDE[2 * it + 1] }
        for (i in 1 until n) t[i] = t[i - 1] + sqrt((xs[i] - xs[i - 1]).let { it * it } + (ys[i] - ys[i - 1]).let { it * it })
        val slopeX = pchipSlopes(t, xs)
        val slopeY = pchipSlopes(t, ys)
        var segment = 0
        for (i in 0 until GUIDE_SAMPLES) {
            val at = t[n - 1] * i / (GUIDE_SAMPLES - 1f)
            while (segment < n - 2 && at > t[segment + 1]) segment++
            guideX[i] = hermite(t, xs, slopeX, segment, at)
            guideY[i] = hermite(t, ys, slopeY, segment, at)
        }
        // The authored curve is the red shore, so the guide, the channel's spine, runs one upper
        // half-width below it, toward the lower left.
        val shiftX = FloatArray(GUIDE_SAMPLES)
        val shiftY = FloatArray(GUIDE_SAMPLES)
        for (i in 0 until GUIDE_SAMPLES) {
            val a = max(i - 1, 0)
            val b = min(i + 1, GUIDE_SAMPLES - 1)
            val dx = guideX[b] - guideX[a]
            val dy = guideY[b] - guideY[a]
            val length = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-6f)
            shiftX[i] = guideX[i] - dy / length * BASE_UPPER
            shiftY[i] = guideY[i] + dx / length * BASE_UPPER
        }
        for (i in 0 until GUIDE_SAMPLES) {
            guideX[i] = shiftX[i]
            guideY[i] = shiftY[i]
            guideS[i] = if (i == 0) 0f else guideS[i - 1] + sqrt(
                (guideX[i] - guideX[i - 1]).let { it * it } + (guideY[i] - guideY[i - 1]).let { it * it })
        }
    }

    /** Arc position and signed distance of the nearest point of the guide, written for vertex [k]. */
    private fun nearest(x: Float, y: Float, k: Int) {
        var best = Float.MAX_VALUE
        var bestArc = 0f
        var bestSide = 0f
        var bestX = 0f
        for (i in 0 until GUIDE_SAMPLES - 1) {
            val ax = guideX[i]
            val ay = guideY[i]
            val dx = guideX[i + 1] - ax
            val dy = guideY[i + 1] - ay
            val length2 = dx * dx + dy * dy
            if (length2 <= 0f) continue
            val along = (((x - ax) * dx + (y - ay) * dy) / length2).coerceIn(0f, 1f)
            val qx = ax + dx * along
            val qy = ay + dy * along
            val distance2 = (x - qx) * (x - qx) + (y - qy) * (y - qy)
            if (distance2 < best) {
                best = distance2
                bestArc = guideS[i] + along * (guideS[i + 1] - guideS[i])
                bestX = qx
                // The normal (dy, -dx) points to the upper right of a guide that runs right and down.
                bestSide = dy * (x - qx) - dx * (y - qy)
            }
        }
        arc[k] = bestArc
        share[k] = bestX / longOverShort
        across[k] = if (bestSide >= 0f) sqrt(best) else -sqrt(best)
    }

    /** Works out which hills and saddle reach each vertex, and how much, once per layout. */
    private fun weighHills() {
        val gap = spacing
        val reach = HILL_REACH * gap
        val saddleReach = SADDLE_REACH * gap
        for (k in 0 until columns * rows) {
            hillA[k] = -1
            hillB[k] = -1
            saddleOf[k] = -1
            weightA[k] = 0f
            weightB[k] = 0f
            saddleWeight[k] = 0f
            val place = (arc[k] - firstArc) / gap - 0.5f
            val left = floor(place).toInt()
            for (hill in left..left + 1) {
                if (hill < 0 || hill >= HILLS_PER_BANK) continue
                val weight = bump((arc[k] - hillArc(hill)) / reach)
                if (weight <= 0f) continue
                if (hillA[k] < 0) {
                    hillA[k] = hill
                    weightA[k] = weight
                } else {
                    hillB[k] = hill
                    weightB[k] = weight
                }
            }
            if (left in 0 until HILLS_PER_BANK - 1) {
                val middle = (hillArc(left) + hillArc(left + 1)) / 2f
                val weight = bump((arc[k] - middle) / saddleReach)
                if (weight > 0f) {
                    saddleOf[k] = left
                    saddleWeight[k] = weight
                }
            }
        }
    }

    /** The upper shore's distance from the guide at arc [s], never under [MIN_UPPER] of D. */
    fun upperShore(s: Float): Float =
        max(MIN_UPPER * channelScale, (BASE_UPPER + SHORE_SWAY * noise(s * 2.6f, 0.5f, 51)) * channelScale)

    /** The lower shore's distance from the guide at arc [s], with the bay of the current form. */
    fun lowerShore(s: Float): Float {
        val centre = firstArc + bayAt * (lastArc - firstArc)
        return BASE_LOWER * channelScale + SHORE_SWAY * 0.6f * noise(s * 2.2f, 3.5f, 63) +
            bayDepth * smoothBump((s - centre) / bayWidth)
    }

    /** How far a low hit moves the red bank at arc [s], in D. */
    fun pushAt(s: Float): Float {
        if (push <= 0f) return 0f
        val x = (s - pushArc) / PUSH_REACH
        return push * exp(-0.5f * x * x)
    }

    /** Works out every vertex's height in sheets from the shape set above. */
    fun build() {
        move()
        val count = columns * rows
        var lastArcSeen = Float.NaN
        var upper = 0f
        var lower = 0f
        var pushed = 0f
        for (k in 0 until count) {
            val s = arc[k]
            // Rows share arcs often enough that the shores are worth keeping between neighbours.
            if (s != lastArcSeen) {
                lastArcSeen = s
                upper = upperShore(s)
                lower = lowerShore(s)
                pushed = pushAt(s)
            }
            val d = across[k]
            val fromUpper = d - upper + pushed
            val fromLower = -d - lower
            height[k] = if (fromUpper < 0f && fromLower < 0f) {
                // The water: deeper with the distance to the nearer shore, so its depth has no seam
                // along the guide. One navy sheet along each shore, the black-blue deep beyond it.
                glow[k] = 0f
                max(max(fromUpper, fromLower) / WATER_SHEET, WATER_FLOOR)
            } else {
                val upperSide = fromUpper >= fromLower
                val inside = if (upperSide) fromUpper else fromLower
                glow[k] = glowAt(k, inside, upperSide)
                val lifted = swell * kickAt(inside) * smoothStep(0f, 0.08f, inside) * exp(-inside / TIRES)
                softTop((landHeight(k, inside, upperSide) + lifted) / SHEET)
            }
        }
        soften()
    }

    /**
     * Rounds the ground inland, where two parts of the coast are equally near and the heights meet in
     * a crease. A shore keeps its own shape.
     */
    private fun soften() {
        val count = columns * rows
        height.copyInto(blurred, 0, 0, count)
        for (pass in 0 until 2) {
            box(blurred, rows, columns, 1, columns)
            box(blurred, columns, rows, columns, 1)
        }
        for (k in 0 until count) {
            val h = height[k]
            if (h > 0f) height[k] = h + (blurred[k] - h) * SOFT_SHARE * smoothStep(SOFT_FROM, SOFT_FULL, h)
        }
    }

    private val line = FloatArray(LONG)

    /** A running mean of [values] over [SOFT] vertices each way, along [lines] lines of [length] vertices. */
    private fun box(values: FloatArray, lines: Int, length: Int, step: Int, stride: Int) {
        for (row in 0 until lines) {
            val base = row * stride
            for (i in 0 until length) line[i] = values[base + i * step]
            var sum = 0f
            for (i in -SOFT..SOFT) sum += line[i.coerceIn(0, length - 1)]
            for (i in 0 until length) {
                values[base + i * step] = sum / (2 * SOFT + 1)
                sum += line[min(i + SOFT + 1, length - 1)] - line[max(i - SOFT, 0)]
            }
        }
    }

    /** Eases the land into a ceiling above [KNEE], so the map keeps 16 land sheets and still rises. */
    private fun softTop(sheets: Float): Float =
        if (sheets <= KNEE) sheets else KNEE + (CEILING - KNEE) * tanh((sheets - KNEE) / (CEILING - KNEE))

    /** The land's height in D at vertex [k], [inside] D from its shore. */
    private fun landHeight(k: Int, inside: Float, upper: Boolean): Float {
        // Steep at the shore, easing over the range, and still climbing slowly beyond it. The lower
        // bank packs its sheets closer, as the reference does.
        val range = if (upper) RANGE else RANGE_LOWER
        val x = (inside / range).coerceIn(0f, 1f)
        var h = range * (1f - (1f - x) * (1f - x)) + (if (upper) BEYOND else BEYOND_LOWER) * max(0f, inside - range)
        val taper = smoothStep(0f, TAPER, inside)
        if (taper <= 0f) return h
        h += lean * TERRAIN * terrain[k] * smoothStep(0.02f, 0.3f, inside)
        h += RIPPLE * ripple[k] * smoothStep(0.01f, 0.12f, inside)
        h += KNOLL * knoll[k] * smoothStep(KNOLL_FROM, KNOLL_FULL, inside)
        var lift = 0f
        val reached = bump((inside - HILL_INSIDE) / HILL_ACROSS)
        if (reached > 0f) {
            val bankFirst = if (upper) 0 else HILLS_PER_BANK
            val a = hillA[k]
            if (a >= 0) lift += hills[bankFirst + a] * weightA[k] * reached
            val b = hillB[k]
            if (b >= 0) lift += hills[bankFirst + b] * weightB[k] * reached
            val saddle = saddleOf[k]
            if (saddle >= 0) lift += saddles[bankFirst + saddle] * saddleWeight[k] * reached
        }
        for (fold in 0 until FOLDS) {
            val onBank = foldBank[fold]
            if (onBank < 0 || foldHeight[fold] <= 0f) continue
            if ((across[k] >= 0f) != (onBank == 1)) continue
            val along = bump((arc[k] - foldArc[fold]) / FOLD_ALONG)
            if (along <= 0f) continue
            lift += foldHeight[fold] * along * bump((inside - FOLD_INSIDE) / FOLD_ACROSS)
        }
        return h + lift * taper
    }

    /** The height in sheets of vertex [column], [row]. */
    fun heightAt(column: Int, row: Int): Float = height[row * columns + column]

    /** The signed distance across the guide of vertex [column], [row], in D. */
    fun acrossAt(column: Int, row: Int): Float = across[row * columns + column]

    /** The arc position of vertex [column], [row], in D. */
    fun arcAt(column: Int, row: Int): Float = arc[row * columns + column]

    /**
     * The point at arc [s], [offset] D across the guide, as shares of the view's width and height.
     * Used for anchors and tests.
     */
    fun viewPoint(s: Float, offset: Float, into: FloatArray) {
        var i = 0
        while (i < GUIDE_SAMPLES - 2 && guideS[i + 1] < s) i++
        val span = (guideS[i + 1] - guideS[i]).coerceAtLeast(1e-6f)
        val t = ((s - guideS[i]) / span).coerceIn(0f, 1f)
        val dx = guideX[i + 1] - guideX[i]
        val dy = guideY[i + 1] - guideY[i]
        val length = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-6f)
        val x = guideX[i] + dx * t + dy / length * offset
        val y = guideY[i] + dy * t - dx / length * offset
        val shareX = x / longOverShort
        if (wide) {
            into[0] = shareX
            into[1] = y
        } else {
            into[0] = y
            into[1] = shareX
        }
    }

    /** Forgets the music's shape; the layout stays. */
    fun clearMusic() {
        hills.fill(0f)
        saddles.fill(0f)
        push = 0f
        flow.fill(0.0)
        snake = 0.0
        bendDepth = 1f
        soundPast.fill(0f)
        kickPast.fill(0f)
        soundHeld.fill(0f)
        kickHeld = 0f
        sinceTick = 0f
        newest = 0
        swell = 0f
        foldBank.fill(-1)
        foldHeight.fill(0f)
    }

    internal companion object {
        const val LONG = 192
        const val SHORT = 108
        const val CELLS = LONG * SHORT

        /** The bends of the coast are worked out at this many places, and a running bend is this deep, in D. */
        private const val BENDS = 128
        const val SNAKE = 0.09f
        private const val LENT = 0.6f

        /** The memory of the sound: its length in ticks, and a tick in seconds. */
        const val PAST = 180
        const val TICK = 1f / 60f

        /** How fast sound climbs the land, in D a second, and the distance over which it tires. */
        const val CLIMB = 0.62f
        const val TIRES = 0.8f

        /** The ground is rounded over this many vertices each way, from the first height in sheets to the second. */
        const val SOFT = 3
        const val SOFT_SHARE = 0.85f
        const val SOFT_FROM = 1.5f
        const val SOFT_FULL = 6f

        /** The guide's control points in shares of a wide view, from the upper left to the lower right. */
        private val GUIDE = floatArrayOf(-0.08f, 0.08f, 0.18f, 0.25f, 0.38f, 0.46f, 0.49f, 0.69f, 0.71f, 0.80f, 0.86f, 0.73f, 1.09f, 0.88f)
        private const val GUIDE_SAMPLES = 240

        /** How far the noise displaces the shores, three octaves, in D. */
        const val WOBBLE_LOW = 0.02f
        const val WOBBLE_MID = 0.035f
        const val WOBBLE_HIGH = 0.012f

        /** The shores' base distances from the guide, and the least the upper one may come to. */
        const val BASE_UPPER = 0.095f
        const val MIN_UPPER = 0.045f
        const val BASE_LOWER = 0.08f
        const val SHORE_SWAY = 0.025f

        /** The saturating range of the height inside a bank, and one sheet's height, in D. */
        const val RANGE = 0.36f
        const val SHEET = 0.033f

        /** Where the land starts to ease into its ceiling, and the ceiling, in sheets. */
        const val KNEE = 13f
        const val CEILING = 15.8f

        /** How fast the land still climbs beyond the range, in D of height per D inside. */
        const val BEYOND = 0.1f

        /** The lower bank's range and climb: its sheets lie closer together. */
        const val RANGE_LOWER = 0.28f
        const val BEYOND_LOWER = 0.55f

        /** Water deeper than this many D below the waterline is the second, darker sheet. */
        const val WATER_SHEET = 0.05f
        const val WATER_FLOOR = -2f

        /** The most the terraces lean, in D, and the shore band over which the hills taper in. */
        const val TERRAIN = 0.09f

        /** The height of the fine ripple, in D. Inland, where the slope is gentle, it bends contours most. */
        const val RIPPLE = 0.05f

        /** The height of the inland knolls in D, and where they start and reach full height inside a bank. */
        const val KNOLL = 0.11f
        const val KNOLL_FROM = 0.22f
        const val KNOLL_FULL = 0.5f

        /**
         * The authored bends of the red shore along the guide, in D toward the upper right, at every
         * 0.05 of the view's long side from -0.05 to 1.05. Measured from the reference picture.
         */
        private val MEANDER = floatArrayOf(
            0.040f, 0.040f, 0.033f, 0.023f, 0.032f, 0.112f, 0.098f, 0.045f, 0.000f, -0.006f, -0.031f, 0.073f,
            0.106f, 0.065f, -0.038f, -0.089f, -0.102f, -0.060f, 0.003f, 0.007f, -0.009f, 0.037f, 0.037f,
        )

        /** The bends hold fully within this distance of the guide, fade by the next, and keep this share inland. */
        const val MEANDER_HOLD = 0.25f
        const val MEANDER_FADE = 0.7f
        const val MEANDER_INLAND = 0.35f

        /** The authored bend at [share] of the view's long side, in D. */
        fun meander(share: Float): Float {
            val at = ((share + 0.05f) / 0.05f).coerceIn(0f, MEANDER.size - 1f)
            val i = min(at.toInt(), MEANDER.size - 2)
            val f = at - i
            val t = f * f * (3f - 2f * f)
            return MEANDER[i] + (MEANDER[i + 1] - MEANDER[i]) * t
        }
        const val TAPER = 0.06f

        /** Hills: 12 per bank, each reaching 0.7 spacings either way, so neighbours overlap at 1.4. */
        const val HILLS_PER_BANK = 12
        const val GROUPS = 2 * HILLS_PER_BANK
        const val HILL_REACH = 0.7f
        const val SADDLE_REACH = 0.45f
        const val HILL_INSIDE = 0.18f
        const val HILL_ACROSS = 0.2f

        /** A low hit's push reaches this far along the bank, in D. */
        const val PUSH_REACH = 0.3f

        /** Low folds that births grow near the shore. */
        const val FOLDS = 3
        const val FOLD_ALONG = 0.16f
        const val FOLD_INSIDE = 0.075f
        const val FOLD_ACROSS = 0.06f

        /** A smooth bump, 1 at 0 and 0 from 1 out, with flat ends. */
        fun bump(x: Float): Float {
            val q = 1f - x * x
            return if (q <= 0f) 0f else q * q * q
        }

        /** A wider bump for the bay, whose shoulders join the shore smoothly. */
        fun smoothBump(x: Float): Float = 1f - smoothStep(0f, 1f, abs(x))

        fun smoothStep(from: Float, to: Float, value: Float): Float {
            val t = ((value - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** Fritsch-Carlson slopes, so the cubic never overshoots between control points. */
        private fun pchipSlopes(t: FloatArray, v: FloatArray): FloatArray {
            val n = t.size
            val delta = FloatArray(n - 1) { (v[it + 1] - v[it]) / (t[it + 1] - t[it]) }
            val m = FloatArray(n)
            m[0] = delta[0]
            m[n - 1] = delta[n - 2]
            for (i in 1 until n - 1) {
                m[i] = if (delta[i - 1] * delta[i] <= 0f) 0f else {
                    val h0 = t[i] - t[i - 1]
                    val h1 = t[i + 1] - t[i]
                    val w1 = 2f * h1 + h0
                    val w2 = h1 + 2f * h0
                    (w1 + w2) / (w1 / delta[i - 1] + w2 / delta[i])
                }
            }
            return m
        }

        private fun hermite(t: FloatArray, v: FloatArray, m: FloatArray, i: Int, at: Float): Float {
            val h = t[i + 1] - t[i]
            val u = ((at - t[i]) / h).coerceIn(0f, 1f)
            val u2 = u * u
            val u3 = u2 * u
            return (2f * u3 - 3f * u2 + 1f) * v[i] + (u3 - 2f * u2 + u) * h * m[i] +
                (-2f * u3 + 3f * u2) * v[i + 1] + (u3 - u2) * h * m[i + 1]
        }

        /** Smooth value noise, -1 to 1, the same for every run. */
        fun noise(x: Float, y: Float, seed: Int): Float = 2f * lattice(x, y, seed) - 1f

        private fun lattice(x: Float, y: Float, seed: Int): Float {
            val ix = floor(x).toInt()
            val iy = floor(y).toInt()
            val fx = smooth(x - ix)
            val fy = smooth(y - iy)
            val a = hash(ix, iy, seed)
            val b = hash(ix + 1, iy, seed)
            val c = hash(ix, iy + 1, seed)
            val d = hash(ix + 1, iy + 1, seed)
            return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fy
        }

        private fun hash(x: Int, y: Int, seed: Int): Float = hashBits(x, y, seed * 1_442_695_041) / 16_777_215f

        private fun smooth(t: Float): Float = t * t * (3f - 2f * t)
    }
}
