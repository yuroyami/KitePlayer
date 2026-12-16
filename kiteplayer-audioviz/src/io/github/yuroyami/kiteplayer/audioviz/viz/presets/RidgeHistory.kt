package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow

/**
 * Turns the analyser bands into one ridge profile across the view, sampled at [SITES] fixed sites.
 *
 * Band i sits at the centre (i + 0.5) / N of band space. A continuous piecewise linear map puts the
 * lowest bands between x = 0.17 and 0.34, the mids up to 0.65 and the highs up to 0.87 (knots near
 * 0.26 and 0.68 of band space). Each site reads its neighbouring bands through a narrow Gaussian of
 * [CORE_WIDTH] plus a broad shoulder, normalised by the weight it sees. Outside the band range a
 * site reads the nearest bands, and [window] lays both ends flat. Nothing is mirrored, and troughs
 * between separate bands stay.
 *
 * The weights are worked out once per band count. A steady run allocates nothing.
 */
internal class RidgeShaper {
    private var bands = -1
    private var core = FloatArray(0)
    private var narrow = FloatArray(0)
    private var broad = FloatArray(0)
    private var coreSum = FloatArray(0)
    private var narrowSum = FloatArray(0)
    private var broadSum = FloatArray(0)
    private var heights = FloatArray(0)

    /**
     * Writes the profile of [from] at every site into [into], [SITES] values from about 0 to 1.
     *
     * [shoulder] is the shoulder's weight, [broadShare] moves its width from the narrow form to the
     * broad one, and [harmonics] adds a share of the band an octave below, as a birth does.
     */
    fun shape(from: FloatArray, into: FloatArray, shoulder: Float, broadShare: Float, harmonics: Float, relief: Float) {
        val n = from.size
        if (n == 0) {
            into.fill(0f)
            return
        }
        if (n != bands) plan(n)
        for (i in 0 until n) {
            val below = if (i >= OCTAVE) from[i - OCTAVE] else 0f
            heights[i] = f(from[i] + harmonics * HARMONIC_SHARE * below - FLOOR, K - FLOOR) * relief
        }
        val b = broadShare.coerceIn(0f, 1f)
        for (s in 0 until SITES) {
            val base = s * n
            var sum = 0f
            var shoulderSum = 0f
            for (i in 0 until n) {
                val h = heights[i]
                sum += core[base + i] * h
                shoulderSum += (narrow[base + i] + (broad[base + i] - narrow[base + i]) * b) * h
            }
            val weight = coreSum[s] + shoulder * (narrowSum[s] + (broadSum[s] - narrowSum[s]) * b)
            into[s] = GAIN * (sum + shoulder * shoulderSum) / weight
        }
    }

    private fun plan(n: Int) {
        bands = n
        core = FloatArray(SITES * n)
        narrow = FloatArray(SITES * n)
        broad = FloatArray(SITES * n)
        coreSum = FloatArray(SITES)
        narrowSum = FloatArray(SITES)
        broadSum = FloatArray(SITES)
        heights = FloatArray(n)
        for (s in 0 until SITES) {
            val x = siteX(s)
            for (i in 0 until n) {
                val d = x - centreX((i + 0.5f) / n)
                core[s * n + i] = g(d, CORE_WIDTH)
                narrow[s * n + i] = g(d, SHOULDER_NARROW)
                broad[s * n + i] = g(d, SHOULDER_BROAD)
            }
        }
        // Each site is normalised by the weight it sees, so the window alone lays the ends flat.
        for (s in 0 until SITES) {
            coreSum[s] = sum(core, s, n)
            narrowSum[s] = sum(narrow, s, n)
            broadSum[s] = sum(broad, s, n)
        }
    }

    private fun sum(table: FloatArray, s: Int, n: Int): Float {
        var total = 0f
        for (i in 0 until n) total += table[s * n + i]
        return total
    }

    internal companion object {
        /** The fixed sites across the view where the profile is worked out. */
        const val SITES = 128

        /** Where the lowest band centre, the low to mid knot, the mid to high knot and the highest sit. */
        const val LOW_FROM = 0.17f
        const val LOW_TO = 0.34f
        const val MID_TO = 0.65f
        const val HIGH_TO = 0.87f
        const val LOW_KNOT = 0.26f
        const val HIGH_KNOT = 0.68f

        /** The Gaussian widths, as shares of the width. */
        const val CORE_WIDTH = 0.021f
        const val SHOULDER_NARROW = 0.057f
        const val SHOULDER_BROAD = 0.085f

        /** The shoulder's weight at rest. */
        const val SHOULDER = 0.32f

        /** The fixed knee of the height map: a band at 0.45 is a full ridge. */
        const val K = 0.45f

        /** The quiet bed under a band that draws nothing, so a quiet stack lies flat. */
        const val FLOOR = 0.03f

        /** Makes up for the height the smoothing takes from a narrow peak, before the clamp. */
        const val GAIN = 1.18f

        /** About an octave of the 48 analyser bands, and how much of it a full birth adds. */
        const val OCTAVE = 5
        const val HARMONIC_SHARE = 0.5f

        /** The x of site [s], 0 to 1 across the view. */
        fun siteX(s: Int): Float = s / (SITES - 1f)

        /** The x of a band whose centre sits at [u] of band space. */
        fun centreX(u: Float): Float = when {
            u <= LOW_KNOT -> LOW_FROM + (LOW_TO - LOW_FROM) * (u / LOW_KNOT)
            u <= HIGH_KNOT -> LOW_TO + (MID_TO - LOW_TO) * ((u - LOW_KNOT) / (HIGH_KNOT - LOW_KNOT))
            else -> MID_TO + (HIGH_TO - MID_TO) * ((u - HIGH_KNOT) / (1f - HIGH_KNOT))
        }

        /** sat(x / k)^0.8, the plan's fixed height map. */
        fun f(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        /** G(d, s) = exp(-0.5 (d / s)^2). */
        fun g(d: Float, s: Float): Float {
            val t = d / s
            return exp(-0.5f * t * t)
        }

        /** The cubic smoothstep S(a, b, x). */
        fun smooth(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** The window that lays both ends of every ridge flat. */
        fun window(x: Float): Float = smooth(0.04f, 0.21f, x) * (1f - smooth(0.81f, 0.97f, x))
    }
}

/**
 * The ridge profiles of the last 1.2 heard seconds: [capacity] rows written at [rate] rows a second,
 * plus the live profile.
 *
 * The live profile rises with a time constant of [ATTACK] seconds and falls with one of [RELEASE].
 * A ridge that snapped up and down with each drum hit would flash the fine lines. A hit's own bump
 * is added after that smoothing, so it lands at once and falls with the hit's own envelope. Rows follow
 * heard time: each row is the live profile at its own instant, mixed between the last input and the
 * new one, so a 30 Hz and a 120 Hz screen store the same rows. A pause writes nothing. Rows not yet
 * written read as silence, and a long gap starts the past again.
 */
internal class RidgeHistory(
    val sites: Int = RidgeShaper.SITES,
    private val capacity: Int = CAPACITY,
    private val rate: Float = RATE,
) {
    private val data = FloatArray(sites * capacity)
    private val previous = FloatArray(sites)
    private val smooth = FloatArray(sites)
    private val live = FloatArray(sites)
    private var head = -1
    private var count = 0
    private var started = false

    /** Seconds since the newest stored row, 0 to one row period. */
    var carry: Double = 0.0
        private set

    /** How many rows are stored. */
    val stored: Int get() = count

    /** The oldest age, in seconds, that rows can answer. */
    val span: Float get() = (capacity - 1) / rate

    /**
     * Takes [input] as the profile after [seconds] of heard time, through the rise and the fall, and
     * adds [accent], the bumps of the hits, as they are.
     */
    fun push(input: FloatArray, seconds: Float, accent: FloatArray? = null) {
        if (!started) {
            input.copyInto(smooth, 0, 0, sites)
            for (s in 0 until sites) live[s] = smooth[s] + (accent?.get(s) ?: 0f)
            live.copyInto(previous, 0, 0, sites)
            write(live, live, 1f)
            started = true
            carry = 0.0
            return
        }
        if (seconds > LONG_GAP) {
            // A long gap is a discontinuity: the past starts again from this input.
            clear()
            push(input, 0f, accent)
            return
        }
        val up = if (seconds > 0f) 1f - exp(-seconds / ATTACK) else 0f
        val down = if (seconds > 0f) 1f - exp(-seconds / RELEASE) else 0f
        for (s in 0 until sites) {
            val d = input[s] - smooth[s]
            smooth[s] += d * (if (d > 0f) up else down)
            live[s] = smooth[s] + (accent?.get(s) ?: 0f)
        }
        if (seconds > 0f) {
            val period = 1.0 / rate
            var at = period - carry
            var written = 0
            while (at <= seconds + 1e-6) {
                write(previous, live, (at / seconds).toFloat())
                written++
                at += period
            }
            carry = (carry + seconds - written * period).coerceIn(0.0, period - 1e-9)
        }
        live.copyInto(previous)
    }

    private fun write(from: FloatArray, to: FloatArray, share: Float) {
        head = (head + 1) % capacity
        val base = head * sites
        for (s in 0 until sites) data[base + s] = from[s] + (to[s] - from[s]) * share
        if (count < capacity) count++
    }

    /** Writes the profile [age] heard seconds ago into [out], interpolated between the nearest rows. */
    fun profileAt(age: Float, out: FloatArray) {
        if (count == 0 || age <= 0f) {
            live.copyInto(out, 0, 0, sites)
            return
        }
        if (age < carry) {
            val share = (age / carry).toFloat()
            val base = head * sites
            for (s in 0 until sites) out[s] = live[s] + (data[base + s] - live[s]) * share
            return
        }
        val q = ((age - carry) * rate).toFloat()
        val r0 = floor(q).toInt()
        val share = q - r0
        // Past the stored rows the stack reads silence, so a fresh start rises from the front.
        if (r0 >= capacity - 1) {
            out.fill(0f, 0, sites)
            return
        }
        val a = rowBase(r0)
        if (r0 + 1 >= count) {
            for (s in 0 until sites) out[s] = if (r0 < count) data[a + s] * (1f - share) else 0f
            return
        }
        val b = rowBase(r0 + 1)
        for (s in 0 until sites) out[s] = data[a + s] + (data[b + s] - data[a + s]) * share
    }

    private fun rowBase(ago: Int): Int = ((head - ago + capacity) % capacity) * sites

    /** Forgets every row and the live profile, as a seek does. */
    fun clear() {
        head = -1
        count = 0
        carry = 0.0
        started = false
        data.fill(0f)
        smooth.fill(0f)
        live.fill(0f)
        previous.fill(0f)
    }

    internal companion object {
        /** Rows a second. */
        const val RATE = 40f

        /** 49 rows cover 1.2 s at 40 Hz; one more is the neighbour the oldest age interpolates with. */
        const val CAPACITY = 50

        /** The rise and the fall of the live profile, in seconds. */
        const val ATTACK = 0.14f
        const val RELEASE = 0.12f

        /** A heard step longer than this is a jump, not music. */
        const val LONG_GAP = 0.5f
    }
}
