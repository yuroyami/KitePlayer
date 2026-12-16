package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * One poppy petal as a curved sheet, with the seeded traits that make it its own.
 *
 * A point of the sheet has material coordinates s, from 0 at the root to 1 at the lip, and t, from
 * -1 to 1 across. [local] turns them into a point of the flower's own space, where x and y lie in
 * the face of the flower and z points out of it, all in units of the flower's outer radius.
 *
 * With E, T and Z the petal's radial, transverse and normal axes, the radial distance is
 * (0.08 + 0.92 s)(0.58 + 0.42 open) and the transverse fan is w t (0.08 + 0.92 sin(1.86 s)).
 * The lip is scalloped at a low frequency and rounded at its corners. The cup in Z is
 * (0.18 + 0.40 (1 - open)) s² + 0.13 t² s. A small ridged fold alternates across the petal, a
 * fine crimp lives near the edge only, and the lip tips back over its last 12 percent.
 */
internal class PoppyPetal(
    /** Where the petal points in the face of the flower, in radians. */
    val angle: Float,
    /** The fan width w, 0.55 to 0.88. */
    val fan: Float,
    /** The petal's length against the flower's outer radius. */
    val length: Float,
    /** 1 or -1: which way the ridged fold leans. */
    val hand: Float,
    /** True for the inner whorl, which turns inward as the opening falls. */
    val inner: Boolean,
    /** The depth of the ridged fold, 0.01 to 0.035 of the radius. */
    val fold: Float,
    private val foldPhase: Float,
    private val scallopA: Float,
    private val scallopPhaseA: Float,
    private val scallopB: Float,
    private val scallopPhaseB: Float,
    private val crimpPhase: Float,
    /** The first band group this petal answers to, and how many. */
    val group: Int,
    val groups: Int,
) {
    private val ex = cos(angle)
    private val ey = sin(angle)

    /** The vein roots: where each vein starts and ends across the petal, and where it forks. */
    val veinFrom = FloatArray(MOST_VEINS)
    val veinTo = FloatArray(MOST_VEINS)
    val veinFork = FloatArray(MOST_VEINS)
    val veinForkTo = FloatArray(MOST_VEINS)
    var veins: Int = 0
        internal set

    /** A seeded value per column across the petal, for the fine lengthwise striation. */
    val stripes = FloatArray(STRIPES)

    /** The lip's length across the petal, a low scallop with rounded corners. */
    fun lipOf(t: Float): Float =
        (1f + scallopA * sin(2.1f * PI.toFloat() * t + scallopPhaseA) + scallopB * sin(4.7f * PI.toFloat() * t + scallopPhaseB)) *
            (1f - CORNER * t * t)

    /**
     * Writes the point at ([s], [t]) of the sheet in [pose] into [out] at [at]: x, y and z in the
     * flower's space, in units of its outer radius.
     */
    fun local(s: Float, t: Float, pose: PetalPose, out: FloatArray, at: Int) {
        val open = pose.open
        val lip = lipOf(t)
        val edge = smooth(0.78f, 1f, s) * (0.4f + 0.6f * abs(t))
        val ragged = pose.crimp * RAGGED * sin(31f * t + crimpPhase + pose.ruffle) * smooth(0.8f, 1f, s)
        val reach = length * pose.reach * (0.58f + 0.42f * open)
        val radial = (0.08f + 0.92f * s * (1f + (lip - 1f) * s * s) + ragged) * reach
        val across = fan * pose.width * t * (0.08f + 0.92f * sin(1.86f * s)) * reach
        val inward = if (inner) INWARD * (1f - open) * s * s else 0f
        var z = pose.cup * ((0.18f + 0.40f * (1f - open)) * s * s + 0.13f * t * t * s) + inward
        z += fold * hand * (sin(2.5f * PI.toFloat() * t + foldPhase) + 0.45f * sin(6.1f * PI.toFloat() * t + 2.3f * foldPhase)) * s * (1f - 0.3f * s)
        // A slow crumple along the length, so the light breaks into bands as on a real petal.
        z += CRUMPLE * sin(8.5f * s + 2.7f * t + foldPhase * 1.7f) * s * (0.5f + 0.5f * abs(t))
        z += pose.crimp * CRIMP * sin(23f * t + 9f * s + crimpPhase + pose.ruffle) * edge
        val back = smooth(0.88f, 1f, s)
        z -= pose.curl * CURL * back * back
        out[at] = ex * radial - ey * across
        out[at + 1] = ey * radial + ex * across
        out[at + 2] = z * reach
    }

    internal companion object {
        const val MOST_VEINS = 18
        const val STRIPES = 33
        const val CORNER = 0.30f
        const val RAGGED = 0.009f
        const val CRIMP = 0.012f
        const val CURL = 0.14f
        const val INWARD = 0.35f
        const val CRUMPLE = 0.035f

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}

/** How one petal stands this frame. Every value is set by [BloomHead] before the petal is built. */
internal class PetalPose {
    /** How far the petal is open, 0 closed to 1. */
    var open = 1f
    /** How deep the cup is, about 1. */
    var cup = 1f
    /** The fine crimp of the edge, 0 to about 1.5. */
    var crimp = 0.7f
    /** How far the lip tips back, about 1. */
    var curl = 1f
    /** The phase the crimp travels along the lip. */
    var ruffle = 0f
    /** A share of the petal's length and width, below 1 while it is furled or gathered. */
    var reach = 1f
    var width = 1f
}
