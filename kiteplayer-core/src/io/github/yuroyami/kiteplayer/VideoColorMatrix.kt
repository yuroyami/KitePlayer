package io.github.yuroyami.kiteplayer

/**
 * What each pixel of the picture is multiplied by, for [VideoAdjustments.colors] (#1655). It makes a picture grey, sepia
 * or inverted, or moves the colours that a colour blind viewer cannot tell apart ([forColorBlindness]).
 *
 * Twelve numbers, in three rows for the new red, green and blue. Each row has the share of the old red, green and blue
 * and a number that is added, where 1 is full brightness:
 *
 * ```
 * red' = v[0] * red + v[1] * green + v[2] * blue + v[3]
 * ```
 *
 * It works on the values as the picture stores them, as every picture control does. The result is cut to what a screen
 * can show.
 *
 * @throws IllegalArgumentException unless there are twelve finite numbers
 */
public class VideoColorMatrix @Throws(IllegalArgumentException::class) constructor(values: List<Float>) {
    /** The twelve numbers, row by row. */
    public val values: List<Float> = values.toList()

    init {
        require(this.values.size == SIZE) { "a colour matrix has $SIZE numbers, was given ${this.values.size}" }
        require(this.values.all { it.isFinite() }) { "each number of a colour matrix must be finite, was ${this.values}" }
    }

    /** True for the matrix that changes nothing. */
    public val isIdentity: Boolean get() = values.indices.all { values[it] == if (it % (ROW + 1) == 0) 1f else 0f }

    /** This matrix and then [next], as one. Nothing is cut in between. */
    public fun then(next: VideoColorMatrix): VideoColorMatrix = VideoColorMatrix(
        List(SIZE) { at ->
            val column = at % ROW
            val row = at - column
            var sum = if (column == ROW - 1) next.values[row + ROW - 1] else 0f
            for (k in 0 until ROW - 1) sum += next.values[row + k] * values[k * ROW + column]
            sum
        },
    )

    override fun equals(other: Any?): Boolean = this === other || other is VideoColorMatrix && values == other.values

    override fun hashCode(): Int = values.hashCode()

    override fun toString(): String = "VideoColorMatrix(values=$values)"

    /** Returns a copy of this value with the given property replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(values: List<Float> = this.values): VideoColorMatrix = VideoColorMatrix(values)

    public companion object {
        private const val ROW = 4
        private const val SIZE = 12

        /** Changes nothing. */
        public val Identity: VideoColorMatrix = of(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

        /** A black and white picture, by the BT.709 weights. */
        public val Grey: VideoColorMatrix = of(0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722, 0.2126, 0.7152, 0.0722)

        /** The brown of an old photograph, by the numbers of the `sepia` filter of CSS. */
        public val Sepia: VideoColorMatrix = of(0.393, 0.769, 0.189, 0.349, 0.686, 0.168, 0.272, 0.534, 0.131)

        /** A negative. */
        public val Inverted: VideoColorMatrix = VideoColorMatrix(listOf(-1f, 0f, 0f, 1f, 0f, -1f, 0f, 1f, 0f, 0f, -1f, 1f))

        /**
         * Moves the difference that a viewer with [kind] cannot see into colours that the viewer can see. Grey stays grey.
         *
         * The part that is lost comes from the full matrices of Machado, Oliveira and Fernandes, "A Physiologically-based
         * Model for Simulation of Color Vision Deficiency" (2009). For the two kinds that mix red and green, it moves to
         * green and blue as Fidaner, Lin and Ozguven do it. For [ColorBlindness.Tritan] it moves to red and green.
         *
         * @param strength from 0, which changes nothing, to 1
         * @throws IllegalArgumentException when [strength] is outside 0..1
         */
        @Throws(IllegalArgumentException::class)
        public fun forColorBlindness(kind: ColorBlindness, strength: Float = 1f): VideoColorMatrix {
            require(strength in 0f..1f) { "the strength must be within 0..1, was $strength" }
            val seen = kind.seen
            // What each colour loses: the colour itself less what the viewer sees of it.
            val lost = DoubleArray(9) { (if (it % 4 == 0) 1.0 else 0.0) - seen[it] }
            return of(
                *DoubleArray(9) { at ->
                    val row = at / 3
                    val moved = (0 until 3).sumOf { kind.moves[row * 3 + it] * lost[it * 3 + at % 3] }
                    (if (at % 4 == 0) 1.0 else 0.0) + strength * moved
                },
            )
        }

        /** A matrix of nine shares, with nothing added. */
        private fun of(vararg shares: Double): VideoColorMatrix =
            VideoColorMatrix(List(SIZE) { if (it % ROW == ROW - 1) 0f else shares[it / ROW * 3 + it % ROW].toFloat() })
    }
}

/** The three kinds of colour blindness that [VideoColorMatrix.forColorBlindness] corrects. */
public enum class ColorBlindness(
    /** What the viewer sees of each colour, row by row. */
    internal val seen: DoubleArray,
    /** Where the lost part goes, row by row. */
    internal val moves: DoubleArray,
) {
    /** The eye has no working cones for red. Red looks dark, and red and green look alike. */
    Protan(
        doubleArrayOf(0.152286, 1.052583, -0.204868, 0.114503, 0.786281, 0.099216, -0.003882, -0.048116, 1.051998),
        doubleArrayOf(0.0, 0.0, 0.0, 0.7, 1.0, 0.0, 0.7, 0.0, 1.0),
    ),

    /** The eye has no working cones for green, the most common kind. Red and green look alike. */
    Deutan(
        doubleArrayOf(0.367322, 0.860646, -0.227968, 0.280085, 0.672501, 0.047413, -0.011820, 0.042940, 0.968881),
        doubleArrayOf(0.0, 0.0, 0.0, 0.7, 1.0, 0.0, 0.7, 0.0, 1.0),
    ),

    /** The eye has no working cones for blue, which is rare. Blue and green look alike, and yellow and pink. */
    Tritan(
        doubleArrayOf(1.255528, -0.076749, -0.178779, -0.078411, 0.930809, 0.147602, 0.004733, 0.691367, 0.303900),
        doubleArrayOf(1.0, 0.0, 0.7, 0.0, 1.0, 0.7, 0.0, 0.0, 1.0),
    ),
}
