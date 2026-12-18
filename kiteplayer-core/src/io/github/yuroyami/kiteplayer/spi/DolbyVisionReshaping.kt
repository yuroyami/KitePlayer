package io.github.yuroyami.kiteplayer.spi

import kotlin.math.max
import kotlin.math.pow

/**
 * How to compose one Dolby Vision frame whose base layer is not a picture of its own (profile 5),
 * taken from the frame's RPU, the per-frame metadata of the stream.
 *
 * A frame carries this on [VideoFrame.dolbyVision] when the decoder left it uncomposed for a
 * renderer that composes in its shader ([VideoRenderer.composesDolbyVision]). The composition:
 *
 * 1. Reshape each of the three base layer components (I, P and T, each 0 to 1) with its [curves].
 * 2. Subtract [offset] and multiply by [nonlinear], which gives L'M'S'.
 * 3. Decode each with the PQ curve and multiply by [linear], which gives linear BT.2020 RGB.
 * 4. Encode the result with the PQ curve again, which is an HDR10 signal.
 *
 * [compose] does all four on the CPU, as the reference for the shaders. [packed] lays the numbers
 * out for a shader. The class compares by content, so a renderer uploads new uniforms only when the
 * RPU changed.
 */
public class DolbyVisionReshaping(
    /** The reshaping curves of I, P and T, in that order. */
    public val curves: List<Curve>,
    /** Subtracted from the reshaped I, P and T before [nonlinear]. */
    public val offset: FloatArray,
    /** Reshaped I P T to L'M'S', row by row. */
    public val nonlinear: FloatArray,
    /** Linear LMS to linear BT.2020 RGB, row by row. */
    public val linear: FloatArray,
) {
    init {
        require(curves.size == 3) { "a reshaping has three curves, not ${curves.size}" }
        require(offset.size == 3 && nonlinear.size == 9 && linear.size == 9) { "the matrices are 3 and 9 numbers long" }
    }

    /** One component's curve: pivots in the base layer's 0 to 1, and one piece between each pair. */
    public class Curve(public val pivots: FloatArray, public val pieces: List<Piece>) {
        init {
            require(pivots.size in 2..MAX_PIECES + 1) { "a curve has 2 to ${MAX_PIECES + 1} pivots, not ${pivots.size}" }
            require(pieces.size == pivots.size - 1) { "a curve has one piece between each pair of pivots" }
        }

        override fun equals(other: Any?): Boolean =
            other is Curve && pivots.contentEquals(other.pivots) && pieces == other.pieces

        override fun hashCode(): Int = 31 * pivots.contentHashCode() + pieces.hashCode()
    }

    /** The mapping of one span of a [Curve]. */
    public sealed class Piece {
        /** `c0 + c1 * x + c2 * x * x` of the component's own value x. */
        public class Polynomial(public val c0: Float, public val c1: Float, public val c2: Float) : Piece() {
            override fun equals(other: Any?): Boolean =
                other is Polynomial && c0 == other.c0 && c1 == other.c1 && c2 == other.c2

            override fun hashCode(): Int = (c0.hashCode() * 31 + c1.hashCode()) * 31 + c2.hashCode()
        }

        /**
         * A regression of all three components: [constant] plus, for each order from 1 to [order],
         * seven coefficients times the seven terms (I, P, T, IP, IT, PT, IPT) raised to that order.
         * [coefficients] holds `order * 7` numbers, order by order.
         */
        public class Mmr(public val order: Int, public val constant: Float, public val coefficients: FloatArray) : Piece() {
            init {
                require(order in 1..3 && coefficients.size == order * 7) { "an MMR piece has order 1 to 3 and 7 coefficients for each" }
            }

            override fun equals(other: Any?): Boolean =
                other is Mmr && order == other.order && constant == other.constant && coefficients.contentEquals(other.coefficients)

            override fun hashCode(): Int = (order * 31 + constant.hashCode()) * 31 + coefficients.contentHashCode()
        }
    }

    /** Reshapes [component] of [s], the three base layer components in 0 to 1. */
    public fun reshape(component: Int, s: FloatArray): Float {
        val curve = curves[component]
        val x = s[component]
        var i = 0
        while (i < curve.pivots.size - 2 && x >= curve.pivots[i + 1]) i++
        val r = when (val piece = curve.pieces[i]) {
            is Piece.Polynomial -> (piece.c2 * x + piece.c1) * x + piece.c0
            is Piece.Mmr -> {
                val t = floatArrayOf(s[0], s[1], s[2], s[0] * s[1], s[0] * s[2], s[1] * s[2], s[0] * s[1] * s[2])
                val p = t.copyOf()
                var sum = piece.constant
                for (o in 0 until piece.order) {
                    for (k in 0 until 7) sum += piece.coefficients[o * 7 + k] * p[k]
                    for (k in 0 until 7) p[k] *= t[k]
                }
                sum
            }
        }
        return r.coerceIn(curve.pivots.first(), curve.pivots.last())
    }

    /** The HDR10 signal of one base layer sample, as PQ encoded BT.2020 R, G and B in 0 to 1. */
    public fun compose(i: Float, p: Float, t: Float): FloatArray {
        val s = floatArrayOf(i.coerceIn(0f, 1f), p.coerceIn(0f, 1f), t.coerceIn(0f, 1f))
        val ipt = FloatArray(3) { reshape(it, s) - offset[it] }
        val lms = FloatArray(3) { r -> pqDecode(nonlinear[r * 3] * ipt[0] + nonlinear[r * 3 + 1] * ipt[1] + nonlinear[r * 3 + 2] * ipt[2]) }
        return FloatArray(3) { r -> pqEncode(linear[r * 3] * lms[0] + linear[r * 3 + 1] * lms[1] + linear[r * 3 + 2] * lms[2]) }
    }

    /**
     * The numbers as [PACKED_VEC4S] groups of four floats, the layout every shader reads:
     *
     * - 0: the pivot count of I, P and T, then 0
     * - 1: [offset], then 0
     * - 2 to 4: [nonlinear], one row each, then 0
     * - 5 to 7: [linear], one row each, then 0
     * - from 8, each component in turn, [COMPONENT_VEC4S] groups: three of pivots (nine, then 0s),
     *   then [MAX_PIECES] pieces of [PIECE_VEC4S] groups each. A piece is its kind (0 polynomial,
     *   1 MMR), its MMR order and its MMR constant, then 0; then c0, c1 and c2, then 0; then six
     *   groups of the MMR coefficients, order by order, seven to an order, padded with 0s.
     */
    public fun packed(): FloatArray {
        val out = FloatArray(PACKED_VEC4S * 4)
        for (c in 0 until 3) out[c] = curves[c].pivots.size.toFloat()
        for (c in 0 until 3) out[4 + c] = offset[c]
        for (r in 0 until 3) for (k in 0 until 3) {
            out[(2 + r) * 4 + k] = nonlinear[r * 3 + k]
            out[(5 + r) * 4 + k] = linear[r * 3 + k]
        }
        for (c in 0 until 3) {
            val base = (HEADER_VEC4S + c * COMPONENT_VEC4S) * 4
            val curve = curves[c]
            curve.pivots.forEachIndexed { i, pivot -> out[base + i] = pivot }
            curve.pieces.forEachIndexed { i, piece ->
                val at = base + (3 + i * PIECE_VEC4S) * 4
                when (piece) {
                    is Piece.Polynomial -> {
                        out[at + 4] = piece.c0
                        out[at + 5] = piece.c1
                        out[at + 6] = piece.c2
                    }
                    is Piece.Mmr -> {
                        out[at] = 1f
                        out[at + 1] = piece.order.toFloat()
                        out[at + 2] = piece.constant
                        piece.coefficients.forEachIndexed { k, value -> out[at + 8 + k] = value }
                    }
                }
            }
        }
        return out
    }

    override fun equals(other: Any?): Boolean =
        other is DolbyVisionReshaping && curves == other.curves && offset.contentEquals(other.offset) &&
            nonlinear.contentEquals(other.nonlinear) && linear.contentEquals(other.linear)

    override fun hashCode(): Int =
        ((curves.hashCode() * 31 + offset.contentHashCode()) * 31 + nonlinear.contentHashCode()) * 31 + linear.contentHashCode()

    public companion object {
        /** The most pieces a curve has. */
        public const val MAX_PIECES: Int = 8

        /** Groups of four floats in one piece of [packed]. */
        public const val PIECE_VEC4S: Int = 8

        /** Groups of four floats before the first component of [packed]. */
        public const val HEADER_VEC4S: Int = 8

        /** Groups of four floats in one component of [packed]. */
        public const val COMPONENT_VEC4S: Int = 3 + MAX_PIECES * PIECE_VEC4S

        /** Groups of four floats in all of [packed]. */
        public const val PACKED_VEC4S: Int = HEADER_VEC4S + 3 * COMPONENT_VEC4S

        /**
         * The linear LMS to BT.2020 RGB matrix of the Hunt-Pointer-Estevez transform without
         * crosstalk, which the RPU's RGB to LMS matrix feeds, row by row. The same numbers as
         * KiteFFmpeg's CPU composer.
         */
        public val HPE_LMS_TO_RGB: DoubleArray = doubleArrayOf(
            3.06441879, -2.16597676, 0.10155818,
            -0.65612108, 1.78554118, -0.12943749,
            0.01736321, -0.04725154, 1.03004253,
        )

        /** Linear light, 1 at 10000 nits, of a PQ signal [e], held to 0 to 1 as the CPU composer does. */
        public fun pqDecode(e: Float): Float {
            if (e <= 0f) return 0f
            val p = e.coerceAtMost(1f).toDouble().pow(1.0 / 78.84375)
            return (max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p)).pow(1.0 / 0.1593017578125).toFloat()
        }

        /** The PQ signal of linear light [y], 1 at 10000 nits, held to 0 to 1 as the CPU composer does. */
        public fun pqEncode(y: Float): Float {
            val p = y.toDouble().coerceIn(0.0, 1.0).pow(0.1593017578125)
            return ((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p)).pow(78.84375).toFloat()
        }
    }
}
