package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.AudioEventKind
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the two ring sources of [ThinIce] sit, in D units: shares of the view's shorter side, from
 * the top left.
 *
 * Source A sits upper left and source B lower right, at their own places for a landscape and a
 * portrait view. A seed moves each by at most 0.025 D. Everything that the fronts and
 * contacts keep is in the frame of the sources, in units of their separation L: u runs from A to B
 * and v across, so a resize moves nothing that was drawn relative to the sources.
 */
internal class IceLayout(seed: Long) {
    /** The view in D units: the shorter side is 1. */
    var width: Float = 16f / 9f
        private set
    var height: Float = 1f
        private set

    /** The sources in D units. */
    var ax: Float = 0f
        private set
    var ay: Float = 0f
        private set
    var bx: Float = 0f
        private set
    var by: Float = 0f
        private set

    /** The separation of the sources in D units, and the unit vector from A to B. */
    var length: Float = 1f
        private set
    var ex: Float = 1f
        private set
    var ey: Float = 0f
        private set

    private val offset = FloatArray(4)

    init {
        // A small seeded move of each source, never more than 0.025 D.
        for (source in 0 until 2) {
            val turn = hash(seed, source * 2 + 1) * 6.2831855f
            val reach = MOST_OFFSET * (0.4f + 0.6f * hash(seed, source * 2 + 2))
            offset[source * 2] = cos(turn) * reach
            offset[source * 2 + 1] = sin(turn) * reach
        }
        update(16f / 9f, 1f)
    }

    /** True when the sources are too close for their rings to have crossings. */
    val coincident: Boolean get() = length < 1e-3f

    /** Sets the view's shape from its size in any unit. Pure: the same size gives the same layout. */
    fun update(viewWidth: Float, viewHeight: Float) {
        val shorter = min(viewWidth, viewHeight).coerceAtLeast(1e-6f)
        width = viewWidth / shorter
        height = viewHeight / shorter
        val landscape = width >= height
        val a = if (landscape) LANDSCAPE_A else PORTRAIT_A
        val b = if (landscape) LANDSCAPE_B else PORTRAIT_B
        ax = a[0] * width + offset[0]
        ay = a[1] * height + offset[1]
        bx = b[0] * width + offset[2]
        by = b[1] * height + offset[3]
        val dx = bx - ax
        val dy = by - ay
        val d = sqrt(dx * dx + dy * dy)
        length = d
        if (d > 1e-6f) {
            ex = dx / d
            ey = dy / d
        } else {
            ex = 1f
            ey = 0f
        }
        // The fault is the bisector of the sources in shares of the screen, so it keeps the same
        // diagonal on any shape of screen. In the frame of the sources it leans by this slope.
        val px = -(dy / height) * width
        val py = (dx / width) * height
        val alongV = -px * ey + py * ex
        faultSlope = if (abs(alongV) > 1e-6f) (px * ex + py * ey) / alongV else 0f
    }

    /** How far the fault moves along the line between the sources for each unit across it, in units of L. */
    var faultSlope: Float = 0f
        private set

    /** The x in D units of the point [u], [v] in the frame of the sources. */
    fun xOf(u: Float, v: Float): Float = ax + (u * ex - v * ey) * length

    /** The y in D units of the point [u], [v] in the frame of the sources. */
    fun yOf(u: Float, v: Float): Float = ay + (u * ey + v * ex) * length

    /** The source [source] in D units, 0 for A and 1 for B. */
    fun sourceX(source: Int): Float = if (source == 0) ax else bx

    fun sourceY(source: Int): Float = if (source == 0) ay else by

    internal companion object {
        /** The sources as shares of the width and the height, landscape and portrait. */
        val LANDSCAPE_A = floatArrayOf(0.215f, 0.32f)
        val LANDSCAPE_B = floatArrayOf(0.77f, 0.70f)
        val PORTRAIT_A = floatArrayOf(0.31f, 0.22f)
        val PORTRAIT_B = floatArrayOf(0.68f, 0.78f)
        const val MOST_OFFSET = 0.025f

        /** A number from 0 to 1 that depends only on [seed] and [index]. */
        fun hash(seed: Long, index: Int): Float {
            var x = seed * 6_364_136_223_846_793_005L + index * 1_442_695_040_888_963_407L
            x = x xor (x ushr 29)
            x *= -0x4b6d499041670d8dL
            x = x xor (x ushr 32)
            return ((x ushr 40).toInt() and 0xFFFFFF) / 16_777_216f
        }
    }
}

/**
 * The ring fronts of [ThinIce]: three active primary fronts for each source.
 *
 * A low hit starts a front at source A and a body hit one at source B. A front of age t has the
 * radius L (0.009 + 0.60 t) and the amplitude of its hit times exp(-1.15 t), tapered out from
 * 1.48 s to 1.9 s. Hits within 45 ms at one source merge into one front. When a source already has
 * three fronts, its weakest one fades out in a short crossfade. Each front keeps the bands it was
 * born with, as small differences of light round its circle.
 *
 * Ages are heard seconds, so a pause holds every front where it is.
 */
internal class IceFronts {
    val alive = BooleanArray(SLOTS)
    val age = FloatArray(SLOTS)
    val strength = FloatArray(SLOTS)
    /** 1 for a front at full strength, falling to 0 while it fades out. */
    val fade = FloatArray(SLOTS)
    val fading = BooleanArray(SLOTS)
    /** A number unique to each front, so a pair of fronts keeps one identity while both live. */
    val serial = IntArray(SLOTS)
    private val hitMicros = LongArray(SLOTS)
    /** The bands at each front's birth, [SHADES] values round its circle, near 1. */
    val shade = FloatArray(SLOTS * SHADES)
    private var serials = 0

    /** Scales the taper times: a larger reach lets each front live and spread further. */
    var reach: Float = 1f

    /** The source of [slot]: 0 for A, 1 for B. */
    fun sourceOf(slot: Int): Int = slot / PER_SOURCE

    /** The radius of [slot] in units of L, [lag] heard seconds ago. */
    fun radius(slot: Int, lag: Float = 0f): Float = radiusAt(age[slot] - lag)

    /** The amplitude of [slot], 0 to 1, [lag] heard seconds ago. */
    fun amplitude(slot: Int, lag: Float = 0f): Float {
        val t = age[slot] - lag
        if (!alive[slot] || t < 0f) return 0f
        return strength[slot] * exp(-DECAY * t) * taper(t) * fade[slot]
    }

    /** The share of a front that survives its taper at age [t]. */
    fun taper(t: Float): Float = 1f - smooth(TAPER_FROM * reach, TAPER_TO * reach, t)

    /** The fronts of [source] that are alive and not fading out. */
    fun activeCount(source: Int): Int {
        var count = 0
        for (slot in source * PER_SOURCE until (source + 1) * PER_SOURCE) if (alive[slot] && !fading[slot]) count++
        return count
    }

    /** Fronts alive and not fading, both sources together. */
    val active: Int get() = activeCount(0) + activeCount(1)

    /** The radii of the live fronts of [source] in units of L, smallest first. For tests. */
    fun radiiOf(source: Int): List<Float> =
        (source * PER_SOURCE until (source + 1) * PER_SOURCE).filter { alive[it] && !fading[it] }.map { radius(it) }.sorted()

    /**
     * Starts a front at [source] for a hit of [hit] strength, heard [late] seconds ago at [micros].
     * Returns the slot. A hit within 45 ms of the newest front of the source merges into it.
     */
    fun add(source: Int, hit: Float, late: Float, micros: Long, bands: FloatArray): Int {
        val first = source * PER_SOURCE
        val last = first + PER_SOURCE
        var newest = -1
        for (slot in first until last) {
            if (!alive[slot] || fading[slot]) continue
            if (newest < 0 || age[slot] < age[newest]) newest = slot
        }
        val force = hit.coerceIn(0f, 1f)
        if (newest >= 0 && micros != NO_TIME && hitMicros[newest] != NO_TIME &&
            kotlin.math.abs(micros - hitMicros[newest]) <= MERGE_MICROS
        ) {
            strength[newest] = max(strength[newest], force)
            return newest
        }
        if (newest >= 0 && micros == NO_TIME && age[newest] <= MERGE_MICROS / 1e6f) {
            strength[newest] = max(strength[newest], force)
            return newest
        }
        // A full source lets its weakest front go with a short crossfade.
        if (activeCount(source) >= ACTIVE) {
            var weakest = -1
            for (slot in first until last) {
                if (!alive[slot] || fading[slot]) continue
                if (weakest < 0 || amplitude(slot) < amplitude(weakest)) weakest = slot
            }
            if (weakest >= 0) fading[weakest] = true
        }
        var slot = -1
        for (candidate in first until last) if (!alive[candidate]) { slot = candidate; break }
        if (slot < 0) {
            for (candidate in first until last) {
                if (fading[candidate] && (slot < 0 || fade[candidate] < fade[slot])) slot = candidate
            }
        }
        if (slot < 0) slot = first
        alive[slot] = true
        fading[slot] = false
        fade[slot] = 1f
        age[slot] = late.coerceIn(0f, MOST_LATE)
        strength[slot] = force
        hitMicros[slot] = micros
        serial[slot] = ++serials
        fillShade(bands, slot)
        return slot
    }

    /** Ages every front by [step] heard seconds and lets the ones past their taper go. */
    fun advance(step: Float) {
        if (step <= 0f) return
        for (slot in 0 until SLOTS) {
            if (!alive[slot]) continue
            age[slot] += step
            if (fading[slot]) fade[slot] -= step / CROSSFADE
            if (fade[slot] <= 0f || age[slot] >= TAPER_TO * reach) {
                alive[slot] = false
                fading[slot] = false
            }
        }
    }

    fun clear() {
        alive.fill(false)
        fading.fill(false)
        fade.fill(0f)
        age.fill(0f)
        strength.fill(0f)
        hitMicros.fill(NO_TIME)
        shade.fill(1f)
    }

    /** Neighbouring bands as small differences of light round the circle, sampled at birth. */
    private fun fillShade(bands: FloatArray, slot: Int) {
        for (k in 0 until SHADES) {
            val level = if (bands.isEmpty()) 0f else {
                val from = k * bands.size / SHADES
                val to = max(from + 1, (k + 1) * bands.size / SHADES)
                var sum = 0f
                for (band in from until min(to, bands.size)) sum += bands[band]
                sum / (min(to, bands.size) - from)
            }
            shade[slot * SHADES + k] = SHADE_LOW + SHADE_SPAN * (level / BAND_FULL).coerceIn(0f, 1f)
        }
    }

    init {
        clear()
    }

    internal companion object {
        const val SOURCES = 2
        /** Active primary fronts per source, and slots per source with room for one that fades out. */
        const val ACTIVE = 3
        const val PER_SOURCE = 4
        const val SLOTS = SOURCES * PER_SOURCE
        const val SHADES = 12

        /** r / L = RADIUS_START + RATE t. */
        const val RADIUS_START = 0.009f
        const val RATE = 0.60f
        const val DECAY = 1.15f
        const val TAPER_FROM = 1.48f
        const val TAPER_TO = 1.9f
        const val CROSSFADE = 0.12f
        const val MERGE_MICROS = 45_000L
        /** A hit heard longer ago than this starts at this age. */
        const val MOST_LATE = 0.25f
        const val NO_TIME = Long.MIN_VALUE

        const val SHADE_LOW = 0.85f
        const val SHADE_SPAN = 0.3f
        const val BAND_FULL = 0.6f

        fun radiusAt(t: Float): Float = RADIUS_START + RATE * t.coerceAtLeast(0f)

        fun smooth(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** The source that a hit of [kind] rings, or -1 for a kind that rings none. */
        fun sourceFor(kind: AudioEventKind): Int = when (kind) {
            AudioEventKind.LowTransient -> 0
            AudioEventKind.BodyTransient -> 1
            else -> -1
        }

        /**
         * Calls [each] with the source, strength, heard lateness and timestamp of every low and body
         * hit this frame delivers. A delivery wins over detections, and detections over the scalars
         * of a frame built by hand. An empty delivery delivers nothing.
         */
        inline fun forEachHit(frame: SpectrumFrame, each: (Int, Float, Float, Long) -> Unit) {
            val delivery = frame.events
            val detections = frame.detections
            when {
                delivery != null -> for (index in 0 until delivery.size) {
                    val d = delivery[index].event.detection
                    emit(d, frame, each)
                }
                detections != null -> for (index in 0 until detections.size) emit(detections[index], frame, each)
                else -> {
                    if (frame.kick > 0f) each(0, frame.kick, 0f, NO_TIME)
                    if (frame.snare > 0f) each(1, frame.snare, 0f, NO_TIME)
                }
            }
        }

        inline fun emit(d: AudioDetection, frame: SpectrumFrame, each: (Int, Float, Float, Long) -> Unit) {
            if (!d.isHit) return
            val source = sourceFor(d.kind)
            if (source < 0) return
            val late = (frame.ptsMicros - d.ptsMicros).coerceAtLeast(0L) / 1_000_000f
            each(source, d.strength.coerceIn(0f, 1f), late, d.ptsMicros)
        }
    }
}
