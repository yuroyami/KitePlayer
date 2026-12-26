package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.HeardRows
import io.github.yuroyami.kiteplayer.audioviz.viz.responseOf
import kotlin.math.exp
import kotlin.math.floor

/**
 * The two scan field histories of [Glitch]: the spectrum grouped onto [GROUPS] columns, written at
 * [ROWS_PER_SECOND] rows a heard second.
 *
 * Both histories come from the same groups. The lower history leans toward the low groups and fills
 * the field under the trace. The upper history leans toward the high groups and fills the field above
 * it. Each group follows its band with a quick rise and a slow fall, so a run of drum hits reads as a
 * held level and not as a train of pulses. The stored value is F(x, k) = sat(x / k)^0.8, never
 * normalised by the song or the frame.
 *
 * Nothing here draws. [GlitchGeometry] reads the rows and turns them into scan segments.
 */
internal class GlitchFields {

    private val projector = BandProjector()
    private val grouped = FloatArray(GROUPS)
    private val envelope = FloatArray(GROUPS)
    private val usual = FloatArray(GROUPS)

    /** The live sample: the lower history in channels 0 to 63, the upper one in 64 to 127. */
    val live = FloatArray(CHANNELS)

    private val rows = HeardRows(CHANNELS, ROWS_PER_SECOND, CAPACITY)
    private val buffer = FloatArray(CHANNELS)

    /** Heard seconds since the history started, the clock that anchors every row id. */
    var heard: Double = 0.0
        private set

    /** Follows [bands] for [dt] seconds and writes [heardSeconds] of heard time into the history. */
    fun advance(bands: FloatArray, dt: Float, heardSeconds: Float) {
        projector.project(bands, grouped)
        for (group in 0 until GROUPS) {
            val target = grouped[group].let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
            val tau = if (target > envelope[group]) RISE_SECONDS else FALL_SECONDS
            if (dt > 0f) envelope[group] += (target - envelope[group]) * (1f - exp(-dt / tau))
            val share = group / (GROUPS - 1f)
            // A group shows how far it stands over its own last seconds, so a loud song keeps its pattern.
            if (heardSeconds > 0f) usual[group] += (envelope[group] - usual[group]) * (1f - exp(-heardSeconds / USUAL_SECONDS))
            val stands = envelope[group] / (usual[group] + 0.04f)
            val shaped = response(envelope[group], share) * (RELIEF_REST + RELIEF * (stands - 1f)).coerceIn(RELIEF_LEAST, 1f)
            live[group] = shaped * (LEAN_FLOOR + (1f - LEAN_FLOOR) * (1f - share))
            live[GROUPS + group] = shaped * (LEAN_FLOOR + (1f - LEAN_FLOOR) * share)
        }
        val step = heardSeconds.coerceAtLeast(0f)
        rows.push(live, step.toDouble())
        heard += step
    }

    /** The row id at [ageSeconds] back: a continuous count of rows that travels with the content. */
    fun rowAt(ageSeconds: Double): Double = (heard - ageSeconds) * ROWS_PER_SECOND

    /** The [GROUPS] values of the [upper] or lower history at [ageSeconds] back, into [into]. */
    fun read(ageSeconds: Double, upper: Boolean, into: FloatArray) {
        rows.readRow(ageSeconds, live, buffer)
        buffer.copyInto(into, 0, if (upper) GROUPS else 0, if (upper) CHANNELS else GROUPS)
    }

    /** Forgets every row, for a seek, a new song or a new analysis. */
    fun clear() {
        rows.clear()
        envelope.fill(0f)
        usual.fill(0f)
        live.fill(0f)
        heard = 0.0
    }

    internal companion object {
        const val GROUPS = 64
        const val CHANNELS = GROUPS * 2
        const val ROWS_PER_SECOND = 32f

        /** One ring of 96 rows: three heard seconds, more than the longest span a view shows. */
        const val CAPACITY = 96

        /** A group rises this fast and falls this slowly, in seconds. */
        const val RISE_SECONDS = 0.03f
        const val FALL_SECONDS = 0.32f

        /** The time over which a group learns its usual level, in heard seconds. */
        const val USUAL_SECONDS = 2.5f

        /** The share a group shows at its usual level, how fast that grows above it, and the least share. */
        const val RELIEF_REST = 0.86f
        const val RELIEF = 0.9f
        const val RELIEF_LEAST = 0.2f

        /** The weight a history keeps at the far end of the spectrum from its own side. */
        const val LEAN_FLOOR = 0.7f

        /** The fixed scale k of F(x, k) for the lowest group, and how much lower it sits for the highest. */
        const val SCALE = 0.7f
        const val TILT = 0.55f

        /**
         * F(x, k) = sat(x / k)^0.8, with k fixed per group: 0.7 at the low end, falling linearly to
         * 0.45 of that at the high end, because the highs of most music sit lower in the display heights.
         */
        fun response(value: Float, share: Float = 0f): Float =
            responseOf(value, SCALE * (1f - TILT * share.coerceIn(0f, 1f)))

        /** A smooth seeded value in [-1, 1] along [at], with a lattice point at every whole number. */
        fun smoothNoise(at: Double, seed: Int): Float {
            val cell = floor(at)
            val t = (at - cell).toFloat()
            val a = hash(cell.toLong(), seed)
            val b = hash(cell.toLong() + 1, seed)
            val s = t * t * (3f - 2f * t)
            return a + (b - a) * s
        }

        /** A seeded value in [-1, 1] for the whole number [at]. */
        fun hash(at: Long, seed: Int): Float {
            var x = at * 0x9E3779B97F4A7C15uL.toLong() + seed * 0x632BE59BD9B4E019L
            x = (x xor (x ushr 31)) * 0x7FB5D329728EA185L
            x = (x xor (x ushr 27)) * -0x7B4A8D8B1F5CC9DL
            x = x xor (x ushr 33)
            return ((x ushr 40).toFloat() / (1L shl 24).toFloat()) * 2f - 1f
        }
    }
}
