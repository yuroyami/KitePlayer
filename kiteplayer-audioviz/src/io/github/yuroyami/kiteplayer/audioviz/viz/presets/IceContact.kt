package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Where two circles cross, for [IceContacts].
 *
 * With E = (B - A) / L, a = (rA² - rB² + L²) / (2 L) and h² = rA² - a², the crossings are at
 * A + a E ± sqrt(max(0, h²)) perp(E).
 */
internal object IceCrossing {
    const val NONE = 0
    const val TANGENT = 1
    const val TWO = 2

    /** How close to a tangency two circles count as touching once, in the units of the radii. */
    const val TANGENT_SLACK = 1e-4f

    /**
     * Writes a and h of the crossings of a circle of [ra] round A with one of [rb] round B, [l]
     * apart, into [out], and answers [NONE], [TANGENT] or [TWO]. Coincident centres, disjoint
     * circles and nested circles have no crossing.
     */
    fun of(l: Float, ra: Float, rb: Float, out: FloatArray): Int {
        if (l < 1e-6f || ra <= 0f || rb <= 0f) return NONE
        if (l > ra + rb + TANGENT_SLACK || l < abs(ra - rb) - TANGENT_SLACK) return NONE
        val a = (ra * ra - rb * rb + l * l) / (2f * l)
        val h2 = ra * ra - a * a
        out[0] = a
        val h = sqrt(max(0f, h2))
        out[1] = h
        return if (h <= TANGENT_SLACK) TANGENT else TWO
    }

    /**
     * The crossings of two circles anywhere in the plane, for tests: x and y pairs, none, one for
     * a tangency, or two.
     */
    fun points(ax: Float, ay: Float, ra: Float, bx: Float, by: Float, rb: Float): List<Pair<Float, Float>> {
        val dx = bx - ax
        val dy = by - ay
        val l = sqrt(dx * dx + dy * dy)
        val out = FloatArray(2)
        val kind = of(l, ra, rb, out)
        if (kind == NONE) return emptyList()
        val ex = dx / l
        val ey = dy / l
        val mx = ax + out[0] * ex
        val my = ay + out[0] * ey
        if (kind == TANGENT) return listOf(mx to my)
        val h = out[1]
        return listOf((mx - h * ey) to (my + h * ex), (mx + h * ey) to (my - h * ex))
    }
}

/**
 * The contacts of [ThinIce]: where a front of source A crosses a front of source B.
 *
 * Each pair of fronts and each side of the line between the sources keeps one trail. A trail starts
 * at the first tangency inside a step, is resampled every 0.012 D of travel, and is never joined
 * across more than 0.08 D. Its marks live 2 s in one ring of 256, so the crossings leave fine
 * frost behind them. Positions are in the frame of the sources, in units of L, as [IceLayout] says.
 */
internal class IceContacts {
    // The marks: u, v, heard age, strength, trail, the mark before in the same trail, and a serial
    // that tells a mark from the one that overwrote it.
    val markU = FloatArray(MARKS)
    val markV = FloatArray(MARKS)
    val markAge = FloatArray(MARKS)
    val markStrength = FloatArray(MARKS)
    val markPrev = IntArray(MARKS)
    val markPrevSerial = IntArray(MARKS)
    val markSerial = IntArray(MARKS)
    private var head = 0
    private var marksMade = 0

    // One tracker per pair of fronts that crosses now: the two serials, and per side the last point
    // seen, the travel since the last mark, and the last mark.
    val trackerA = IntArray(TRACKERS)
    val trackerB = IntArray(TRACKERS)
    val trackerSlotA = IntArray(TRACKERS)
    val trackerSlotB = IntArray(TRACKERS)
    val trackerLive = BooleanArray(TRACKERS)
    private val trackerSeen = BooleanArray(TRACKERS)
    val lastU = FloatArray(TRACKERS * 2)
    val lastV = FloatArray(TRACKERS * 2)
    private val travel = FloatArray(TRACKERS * 2)
    private val lastMark = IntArray(TRACKERS * 2)
    private val lastMarkSerial = IntArray(TRACKERS * 2)
    /** The strength of each live contact head now, for the highlights. */
    val headStrength = FloatArray(TRACKERS)

    private val scratch = FloatArray(2)

    /** How long a mark lives, in heard seconds. */
    var lifetime: Float = LIFETIME

    /** Tangencies found, for tests. */
    var tangencies: Int = 0
        private set

    /** The heard lag before now of the last tangency found, for tests. */
    var lastTangencyLag: Float = -1f
        private set

    /** Marks laid since the start, for tests. */
    val laid: Int get() = marksMade

    /** Live marks now. */
    fun liveMarks(): Int {
        var count = 0
        for (index in 0 until min(marksMade, MARKS)) if (markAge[index] < lifetime) count++
        return count
    }

    /** The share of a mark's light left at [age], (1 - S(0.25, 2, age))², scaled with the lifetime. */
    fun fadeAt(age: Float): Float {
        val k = lifetime / LIFETIME
        val s = 1f - IceFronts.smooth(FADE_FROM * k, lifetime, age)
        return s * s
    }

    /**
     * Ages the marks by [step] heard seconds, then follows every pair of live fronts through the
     * step and lays marks along the paths of their crossings. [lengthD] is L in D units. Each mark
     * near the seam also exposes it.
     */
    fun advance(fronts: IceFronts, step: Float, lengthD: Float, seam: IceSeam?) {
        if (step > 0f) for (index in 0 until min(marksMade, MARKS)) markAge[index] += step
        trackerSeen.fill(false)
        if (lengthD < 1e-3f) {
            trackerLive.fill(false)
            return
        }
        val spacing = SPACING_D / lengthD
        var pairs = 0
        for (a in 0 until IceFronts.PER_SOURCE) {
            if (!fronts.alive[a] || fronts.fading[a]) continue
            for (b in IceFronts.PER_SOURCE until IceFronts.SLOTS) {
                if (!fronts.alive[b] || fronts.fading[b]) continue
                if (pairs >= MOST_PAIRS) break
                pairs++
                follow(fronts, a, b, step, spacing, seam)
            }
        }
        for (tracker in 0 until TRACKERS) if (trackerLive[tracker] && !trackerSeen[tracker]) trackerLive[tracker] = false
    }

    private fun follow(fronts: IceFronts, a: Int, b: Int, step: Float, spacing: Float, seam: IceSeam?) {
        val ageA = fronts.age[a]
        val ageB = fronts.age[b]
        val kindNow = IceCrossing.of(1f, IceFronts.radiusAt(ageA), IceFronts.radiusAt(ageB), scratch)
        var tracker = trackerOf(fronts.serial[a], fronts.serial[b])
        if (kindNow == IceCrossing.NONE) {
            if (tracker >= 0) trackerLive[tracker] = false
            return
        }
        // How far back in heard time this step and both fronts reach.
        val reachBack = min(step, min(ageA, ageB)).coerceAtLeast(0f)
        var startLag: Float
        var fresh = false
        if (tracker >= 0) {
            startLag = reachBack
        } else {
            tracker = newTracker(fronts.serial[a], fronts.serial[b])
            fresh = true
            val before = IceCrossing.of(1f, IceFronts.radiusAt(ageA - reachBack), IceFronts.radiusAt(ageB - reachBack), scratch)
            startLag = if (before == IceCrossing.NONE || reachBack <= 0f) {
                // The first tangency inside the step: rA + rB = L.
                val lag = (2f * IceFronts.RADIUS_START + IceFronts.RATE * (ageA + ageB) - 1f) / (2f * IceFronts.RATE)
                tangencies++
                lastTangencyLag = lag.coerceIn(0f, reachBack)
                lag.coerceIn(0f, reachBack)
            } else {
                reachBack
            }
        }
        trackerSeen[tracker] = true
        trackerSlotA[tracker] = a
        trackerSlotB[tracker] = b
        // Sub-steps through the step, closer together just after a tangency, where crossings move fastest.
        val rough = if (fresh) scratch[1] else {
            val du = scratch[0] - lastU[tracker * 2]
            val dv = scratch[1] - lastV[tracker * 2]
            sqrt(du * du + dv * dv)
        }
        val n = (rough * 1.5f / spacing).toInt().coerceIn(1, MOST_SUBSTEPS)
        for (k in 0..n) {
            // A trail that goes on starts from its last point; a new one lays its first marks at k = 0.
            if (k == 0 && !fresh) continue
            val share = k / n.toFloat()
            val lag = if (fresh) startLag * (1f - share * share) else startLag * (1f - share)
            val kind = IceCrossing.of(1f, IceFronts.radiusAt(ageA - lag), IceFronts.radiusAt(ageB - lag), scratch)
            if (kind == IceCrossing.NONE) continue
            val u = scratch[0]
            val h = scratch[1]
            val strength = min(fronts.amplitude(a, lag), fronts.amplitude(b, lag))
            for (side in 0 until 2) {
                val v = if (side == 0) h else -h
                val at = tracker * 2 + side
                if (k == 0) {
                    lastU[at] = u
                    lastV[at] = v
                    travel[at] = 0f
                    lastMark[at] = lay(u, v, lag, strength, -1, 0, seam)
                    lastMarkSerial[at] = markSerial[lastMark[at]]
                    continue
                }
                val du = u - lastU[at]
                val dv = v - lastV[at]
                travel[at] += sqrt(du * du + dv * dv)
                lastU[at] = u
                lastV[at] = v
                if (travel[at] >= spacing || lastMark[at] < 0) {
                    travel[at] = 0f
                    val prev = lastMark[at]
                    val prevOk = prev >= 0 && markSerial[prev] == lastMarkSerial[at] && near(prev, u, v, spacing)
                    val mark = lay(u, v, lag, strength, if (prevOk) prev else -1, if (prevOk) lastMarkSerial[at] else 0, seam)
                    lastMark[at] = mark
                    lastMarkSerial[at] = markSerial[mark]
                }
            }
        }
        headStrength[tracker] = min(fronts.amplitude(a), fronts.amplitude(b))
    }

    /** Whether the mark [index] is close enough to [u], [v] to join it without a jump. */
    private fun near(index: Int, u: Float, v: Float, spacing: Float): Boolean {
        val du = u - markU[index]
        val dv = v - markV[index]
        val bridge = spacing * (BRIDGE_D / SPACING_D)
        return du * du + dv * dv <= bridge * bridge
    }

    private fun lay(u: Float, v: Float, age: Float, strength: Float, prev: Int, prevSerial: Int, seam: IceSeam?): Int {
        val index = head
        head = (head + 1) % MARKS
        marksMade++
        markU[index] = u
        markV[index] = v
        markAge[index] = age
        markStrength[index] = strength
        markPrev[index] = prev
        markPrevSerial[index] = prevSerial
        markSerial[index] = marksMade
        seam?.deposit(u, v, strength)
        return index
    }

    private fun trackerOf(serialA: Int, serialB: Int): Int {
        for (tracker in 0 until TRACKERS) {
            if (trackerLive[tracker] && trackerA[tracker] == serialA && trackerB[tracker] == serialB) return tracker
        }
        return -1
    }

    private fun newTracker(serialA: Int, serialB: Int): Int {
        var tracker = 0
        for (candidate in 0 until TRACKERS) if (!trackerLive[candidate]) { tracker = candidate; break }
        trackerLive[tracker] = true
        trackerA[tracker] = serialA
        trackerB[tracker] = serialB
        for (side in 0 until 2) {
            lastMark[tracker * 2 + side] = -1
            lastMarkSerial[tracker * 2 + side] = 0
            travel[tracker * 2 + side] = 0f
        }
        return tracker
    }

    /** Whether mark [index] joins the mark before it in its trail. */
    fun joined(index: Int): Boolean {
        val prev = markPrev[index]
        return prev >= 0 && markSerial[prev] == markPrevSerial[index] && markAge[prev] < lifetime
    }

    /** How many marks have been laid into the ring, at most its size. */
    val filled: Int get() = min(marksMade, MARKS)

    fun clear() {
        markAge.fill(LIFETIME * 10f)
        markPrev.fill(-1)
        markSerial.fill(0)
        head = 0
        marksMade = 0
        trackerLive.fill(false)
        headStrength.fill(0f)
        tangencies = 0
        lastTangencyLag = -1f
    }

    init {
        clear()
    }

    internal companion object {
        const val MARKS = 256
        const val TRACKERS = 16
        const val MOST_PAIRS = 9
        const val MOST_SUBSTEPS = 24
        const val SPACING_D = 0.012f
        const val BRIDGE_D = 0.08f
        const val LIFETIME = 2f
        const val FADE_FROM = 0.25f
        /** Treble lights a mark only in its first moments. */
        const val TREBLE_SECONDS = 0.16f
    }
}

/**
 * The main seam of [ThinIce]: a fault along the bisector of the sources that remembers where
 * contacts landed.
 *
 * Its shape comes once from recursive midpoint displacement, with bounded offsets at smaller and
 * smaller scales. A contact near it adds exposure to the nearest of 96 bins, which spreads to the
 * neighbours and leaks away over about 6 s. A drop sends one reveal along the whole fault in
 * 0.38 s, holds it 0.15 s and erases it from both ends toward the middle in 1.3 s. A breakdown
 * heals it. Positions are in the frame of the sources, in units of L.
 */
internal class IceSeam(seed: Long) {
    /** The seam's offset across the fault, at [POINTS] places from b = -[SPAN] to [SPAN]. */
    val offset = FloatArray(POINTS)
    val exposure = FloatArray(BINS)
    private val spread = FloatArray(BINS)

    /** Heard seconds since the last drop's reveal began, or a negative value for none. */
    var revealAge: Float = -1f
        private set

    /** Heard seconds left of a breakdown's healing. */
    var healing: Float = 0f
        private set

    /** Scales how long the exposure lasts. */
    var retention: Float = 1f

    /**
     * The lean of the fault in the frame of the sources, from [IceLayout.faultSlope]. The seam has
     * its own frame: b runs along the fault from the middle of the sources and a runs across it,
     * both in units of L.
     */
    var slope: Float = 0f
        set(value) {
            field = value
            val lean = sqrt(1f + value * value)
            alongU = value / lean
            alongV = 1f / lean
        }
    private var alongU = 0f
    private var alongV = 1f

    /** The u of the point [a] across and [b] along the fault. */
    fun uFrom(a: Float, b: Float): Float = 0.5f + b * alongU + a * alongV

    /** The v of the point [a] across and [b] along the fault. */
    fun vFrom(a: Float, b: Float): Float = b * alongV - a * alongU

    init {
        // Midpoint displacement: each level halves the spacing and shrinks the offsets.
        offset[0] = 0f
        offset[POINTS - 1] = 0f
        var span = POINTS - 1
        var amplitude = FIRST_AMPLITUDE
        var index = 0
        while (span > 1) {
            val half = span / 2
            var at = half
            while (at < POINTS) {
                val mid = (offset[at - half] + offset[(at + half).coerceAtMost(POINTS - 1)]) * 0.5f
                offset[at] = (mid + (IceLayout.hash(seed, 100 + index++) * 2f - 1f) * amplitude).coerceIn(-MOST_OFFSET, MOST_OFFSET)
                at += span
            }
            span = half
            amplitude *= ROUGHNESS
        }
    }

    /** How far along the fault seam point [point] lies, in units of L. */
    fun bOf(point: Int): Float = -SPAN + 2f * SPAN * point / (POINTS - 1)

    /** The seam's offset across the fault at [b]. */
    fun offsetAt(b: Float): Float {
        val at = ((b + SPAN) / (2f * SPAN) * (POINTS - 1)).coerceIn(0f, POINTS - 1f)
        val low = at.toInt().coerceAtMost(POINTS - 2)
        val t = at - low
        return offset[low] + (offset[low + 1] - offset[low]) * t
    }

    /** The u of seam point [point]. */
    fun uOf(point: Int): Float = uFrom(offset[point], bOf(point))

    /** The v of seam point [point]. */
    fun vOf(point: Int): Float = vFrom(offset[point], bOf(point))

    /** The bin nearest [b]. */
    fun binOf(b: Float): Int = ((b + SPAN) / (2f * SPAN) * BINS).toInt().coerceIn(0, BINS - 1)

    /** Adds the exposure of a contact of [strength] at [u], [v] to the nearest bin, if the contact is near the seam. */
    fun deposit(u: Float, v: Float, strength: Float) {
        if (healing > 0f) return
        val du = u - 0.5f
        val b = du * alongU + v * alongV
        if (b < -SPAN || b > SPAN) return
        val distance = abs(du * alongV - v * alongU - offsetAt(b))
        if (distance >= NEAR) return
        val weight = 1f - IceFronts.smooth(0f, NEAR, distance)
        val bin = binOf(b)
        exposure[bin] = (exposure[bin] + DEPOSIT * strength * weight).coerceAtMost(MOST_EXPOSURE)
    }

    /** Spreads and leaks the exposure, and runs the reveal and the healing, over [step] heard seconds. */
    fun advance(step: Float) {
        if (step <= 0f) return
        val leakSeconds = if (healing > 0f) HEAL_LEAK else LEAK_SECONDS * retention
        val leak = exp(-step / leakSeconds)
        val k = (SPREAD_RATE * step).coerceAtMost(0.45f)
        for (bin in 0 until BINS) {
            val left = exposure[(bin - 1).coerceAtLeast(0)]
            val right = exposure[(bin + 1).coerceAtMost(BINS - 1)]
            spread[bin] = (exposure[bin] + k * (left + right - 2f * exposure[bin])) * leak
        }
        spread.copyInto(exposure)
        if (revealAge >= 0f) {
            revealAge += step
            if (revealAge > REVEAL_END) revealAge = -1f
        }
        healing = (healing - step).coerceAtLeast(0f)
    }

    /** A drop: one reveal along the whole fault. */
    fun reveal() {
        if (healing > 0f) return
        revealAge = 0f
    }

    /** A breakdown: the seam heals, its exposure and any reveal go. */
    fun heal() {
        healing = HEAL_SECONDS
        revealAge = -1f
    }

    /**
     * The reveal's light at [s], 0 at one end of the seam and 1 at the other. It runs out from the
     * middle to both ends in 0.38 s, holds 0.15 s, then is erased from both ends toward the middle.
     */
    fun revealAt(s: Float): Float {
        val t = revealAge
        if (t < 0f) return 0f
        val fromMiddle = abs(s - 0.5f) * 2f
        return when {
            t < REVEAL_RUN -> if (fromMiddle <= t / REVEAL_RUN) 1f else 0f
            t < REVEAL_RUN + REVEAL_HOLD -> 1f
            else -> if (fromMiddle <= 1f - (t - REVEAL_RUN - REVEAL_HOLD) / REVEAL_ERASE) 1f else 0f
        }
    }

    /** The reveal's light under reduced motion: the whole seam at once, fading slowly where it lies. */
    fun revealCalm(): Float {
        val t = revealAge
        if (t < 0f) return 0f
        return 1f - IceFronts.smooth(0f, REVEAL_END, t)
    }

    /** The bin that has gathered the most exposure, or -1 when none has any. */
    fun brightestBin(): Int {
        var best = -1
        for (bin in 0 until BINS) if (exposure[bin] > 0.02f && (best < 0 || exposure[bin] > exposure[best])) best = bin
        return best
    }

    fun clear() {
        exposure.fill(0f)
        revealAge = -1f
        healing = 0f
    }

    internal companion object {
        const val POINTS = 129
        const val BINS = 96
        /** The seam's reach either side of the middle of the sources, in units of L. */
        const val SPAN = 1.0f
        const val FIRST_AMPLITUDE = 0.05f
        const val ROUGHNESS = 0.58f
        const val MOST_OFFSET = 0.09f
        /** How near the seam, in units of L, a contact exposes it. */
        const val NEAR = 0.07f
        const val DEPOSIT = 0.09f
        const val MOST_EXPOSURE = 1.5f
        /** The exposure leaks away over about 6 s: a time constant of 2 s. */
        const val LEAK_SECONDS = 2f
        const val SPREAD_RATE = 3f
        const val HEAL_SECONDS = 1.5f
        const val HEAL_LEAK = 0.25f
        const val REVEAL_RUN = 0.38f
        const val REVEAL_HOLD = 0.15f
        const val REVEAL_ERASE = 1.3f
        const val REVEAL_END = REVEAL_RUN + REVEAL_HOLD + REVEAL_ERASE
    }
}
