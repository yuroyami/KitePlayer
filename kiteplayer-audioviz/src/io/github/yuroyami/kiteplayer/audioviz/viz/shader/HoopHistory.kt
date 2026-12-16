package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import io.github.yuroyami.kiteplayer.audioviz.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.AudioEventKind
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.PixelImage
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * The hoops of light in Pipe's tunnel: one timestamped record for each low or body hit, aged on a
 * clock of heard time, and the lookup picture that hands them to [CeramicShader].
 *
 * A record keeps its kind, strength, birth, a colour from the spectrum's centroid and a roughness
 * from its flatness. The ribs of the tunnel are not records: their light sits in a row of its own.
 *
 * The shader cannot loop over 64 records for each pixel, so [pack] samples the ages from 0 to
 * [BendProjection.LONGEST] at [SAMPLES] points. Each sample holds the signed time from it to the
 * nearest hoop within [WINDOW], in 16 bits, with that hoop's peak, kind and colour. The shader reads
 * the two samples round a pixel's age and takes the nearer hoop, so a boundary between two owners
 * never invents a hoop between them.
 */
internal class HoopHistory {

    /** Seconds of heard time since the drawing started, rebased now and then so a Double never coarsens. */
    var clock = 0.0
        private set

    private val kind = IntArray(CAPACITY)
    private val strength = FloatArray(CAPACITY)
    private val birth = DoubleArray(CAPACITY)
    private val colour = FloatArray(CAPACITY)
    private val roughness = FloatArray(CAPACITY)

    /** The records in birth order: the oldest at [start], [count] of them round the ring. */
    private var start = 0
    var count = 0
        private set

    /** The light of each rib, from an accent or the reduced motion sequence. */
    val ribLight = FloatArray(BendProjection.RIBS)

    /** The lookup picture: [SAMPLES] wide, three rows. */
    val lut = PixelImage(SAMPLES, 3)
    private var dirty = true

    /** Moves the clock on by [step] seconds of heard time and drops the hoops that have left. */
    fun advance(step: Float, longest: Float) {
        if (step > 0f) {
            clock += step
            dirty = true
        }
        if (clock > REBASE) {
            for (i in 0 until CAPACITY) birth[i] -= REBASE
            clock -= REBASE
        }
        while (count > 0 && ageOf(0) > longest) {
            start = (start + 1) % CAPACITY
            count--
            dirty = true
        }
    }

    /** Adds a hoop of [kindOf] born [lateSeconds] of heard time ago. The oldest goes when all 64 are in use. */
    fun add(kindOf: Int, hit: Float, lateSeconds: Float, centroid: Float, flatness: Float) {
        if (count == CAPACITY) {
            start = (start + 1) % CAPACITY
            count--
        }
        val at = (start + count) % CAPACITY
        kind[at] = kindOf
        strength[at] = hit.coerceIn(0f, 1f)
        birth[at] = clock - lateSeconds.coerceAtLeast(0f)
        colour[at] = centroid.coerceIn(0f, 1f)
        roughness[at] = flatness.coerceIn(0f, 1f)
        count++
        dirty = true
    }

    /** The age in seconds of the [i]th oldest hoop. */
    fun ageOf(i: Int): Float = (clock - birth[(start + i) % CAPACITY]).toFloat()

    fun kindOf(i: Int): Int = kind[(start + i) % CAPACITY]
    fun strengthOf(i: Int): Float = strength[(start + i) % CAPACITY]
    fun colourOf(i: Int): Float = colour[(start + i) % CAPACITY]
    fun roughnessOf(i: Int): Float = roughness[(start + i) % CAPACITY]

    /** The age of the newest hoop, or -1 with none. */
    val newestAge: Float get() = if (count == 0) -1f else ageOf(count - 1)

    /** Decays the rib lights by [step] seconds with a time constant of [tau]. */
    fun fadeRibs(step: Float, tau: Float) {
        if (step <= 0f) return
        val keep = exp(-step / tau)
        for (k in ribLight.indices) {
            if (ribLight[k] == 0f) continue
            ribLight[k] = if (ribLight[k] * keep < 0.002f) 0f else ribLight[k] * keep
            dirty = true
        }
    }

    /** Lights rib [k] at once with [light], keeping a brighter light it already has. */
    fun lightRib(k: Int, light: Float) {
        if (k !in ribLight.indices) return
        if (light > ribLight[k]) {
            ribLight[k] = light.coerceAtMost(1f)
            dirty = true
        }
    }

    /** Forgets every hoop and rib light, for a seek or a new song. The clock runs on. */
    fun clear() {
        start = 0
        count = 0
        ribLight.fill(0f)
        dirty = true
    }

    /** Writes the lookup picture when anything changed since the last write. */
    fun pack() {
        if (!dirty) return
        dirty = false
        val pixels = lut.pixels
        for (s in 0 until SAMPLES) {
            val age = s * STEP
            var best = -1
            var bestDistance = WINDOW
            for (i in 0 until count) {
                val d = age - ageOf(i)
                if (abs(d) <= WINDOW && (best < 0 || abs(d) < abs(bestDistance))) {
                    best = i
                    bestDistance = d
                }
            }
            if (best < 0) {
                pixels[s] = OPAQUE
                pixels[SAMPLES + s] = OPAQUE
                continue
            }
            val encoded = (((bestDistance / WINDOW) * 0.5f + 0.5f) * 65535f + 0.5f).toInt().coerceIn(0, 65535)
            val peak = (strengthOf(best) * 254f + 1.5f).toInt().coerceIn(1, 255)
            pixels[s] = OPAQUE or ((encoded shr 8) shl 16) or ((encoded and 0xFF) shl 8) or peak
            // The light of the other hoops close by, for a pair too close to resolve far away.
            val own = ageOf(best)
            var near = 0f
            for (i in 0 until count) {
                if (i == best) continue
                val gap = abs(ageOf(i) - own)
                if (gap < NEIGHBOUR) near += strengthOf(i) * (1f - gap / NEIGHBOUR)
            }
            val kindByte = if (kindOf(best) == BODY) 255 else 0
            val colourByte = (colourOf(best) * 255f + 0.5f).toInt()
            val nearByte = (min(near, 1f) * 255f + 0.5f).toInt()
            pixels[SAMPLES + s] = OPAQUE or (kindByte shl 16) or (colourByte shl 8) or nearByte
        }
        for (s in 0 until SAMPLES) {
            val light = if (s < ribLight.size) (ribLight[s] * 255f + 0.5f).toInt().coerceIn(0, 255) else 0
            pixels[2 * SAMPLES + s] = OPAQUE or (light shl 16)
        }
        lut.upload()
    }

    internal companion object {
        const val CAPACITY = 64
        const val LOW = 0
        const val BODY = 1

        /** Samples of the age lookup, from age 0 to [BendProjection.LONGEST]. */
        const val SAMPLES = 512
        const val STEP = BendProjection.LONGEST / (SAMPLES - 1)

        /** The farthest a sample looks for its nearest hoop, in seconds either way. */
        const val WINDOW = 0.5f

        /** Hoops closer than this in time count as neighbours that may not resolve. */
        const val NEIGHBOUR = 0.12f

        private const val REBASE = 4_096.0
        private const val OPAQUE = 0xFF shl 24

        /** No timestamp: the hit landed on this frame. */
        const val NO_TIME = Long.MIN_VALUE

        /** The hoop kind that a detection of [kindOf] makes, or -1 for one that makes none. */
        fun hoopKind(kindOf: AudioEventKind): Int = when (kindOf) {
            AudioEventKind.LowTransient -> LOW
            AudioEventKind.BodyTransient -> BODY
            else -> -1
        }

        /**
         * Calls [each] with the kind, strength and heard lateness of every low and body hit this
         * frame delivers. A delivery wins over detections, and detections over the scalars of a
         * frame built by hand. An empty delivery delivers nothing.
         */
        inline fun forEachHit(frame: SpectrumFrame, each: (Int, Float, Float) -> Unit) {
            val delivery = frame.events
            val detections = frame.detections
            when {
                delivery != null -> for (index in 0 until delivery.size) emit(delivery[index].event.detection, frame, each)
                detections != null -> for (index in 0 until detections.size) emit(detections[index], frame, each)
                else -> {
                    if (frame.kick > 0f) each(LOW, frame.kick, 0f)
                    if (frame.snare > 0f) each(BODY, frame.snare, 0f)
                }
            }
        }

        inline fun emit(d: AudioDetection, frame: SpectrumFrame, each: (Int, Float, Float) -> Unit) {
            if (!d.isHit) return
            val k = hoopKind(d.kind)
            if (k < 0) return
            val late = (frame.ptsMicros - d.ptsMicros).coerceAtLeast(0L) / 1_000_000f
            each(k, d.strength.coerceIn(0f, 1f), max(0f, late))
        }
    }
}
