package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.math.abs

/**
 * The arrays that a [DisplayLaw] works a row in, and the steps it is made of.
 *
 * Every step is one loop that does one thing, because those are the loops that the JVM's compiler
 * turns into vector instructions. The whole law as one loop over the pixels took more than three
 * times as long.
 *
 * Tables are indexed by the bits of a float, its exponent and the top of its mantissa. An entry then
 * covers the same share of a value wherever it lies, and a pixel finds its place with a shift. The
 * tables that these replaced were spread over the square root of a value, so each lookup took a
 * division and a square root (#1739).
 */
internal class LawRow(width: Int) {
    /** What the law reads: codes from 0 to [DisplayLaw.STEPS]. It then keeps its own indexes here. */
    val red = IntArray(width)
    val green = IntArray(width)
    val blue = IntArray(width)

    private val lightRed = FloatArray(width)
    private val lightGreen = FloatArray(width)
    private val lightBlue = FloatArray(width)
    private val luma = FloatArray(width)
    private val factor = FloatArray(width)
    private val index = IntArray(width)

    /** The codes as light. */
    fun decode(curve: FloatArray, count: Int) {
        look(curve, red, lightRed, count)
        look(curve, green, lightGreen, count)
        look(curve, blue, lightBlue, count)
    }

    /** BT.2020 primaries to BT.709. A colour outside BT.709 comes out negative. */
    fun toBt709(count: Int) = matrix(lightRed, lightGreen, lightBlue, count)

    /** Cuts what [toBt709] left below zero. */
    fun cutBelowZero(count: Int) {
        cut(lightRed, count)
        cut(lightGreen, count)
        cut(lightBlue, count)
    }

    /** Multiplies each pixel by the entry of [table] for its luminance, which the three weights give. */
    fun scaleByLuma(red: Float, green: Float, blue: Float, table: FloatTable, count: Int) {
        weigh(lightRed, lightGreen, lightBlue, red, green, blue, luma, count)
        bits(luma, index, count)
        clamp(index, FloatTable.SHIFT, table.base, table.values.size - 1, count)
        look(table.values, index, factor, count)
        scale(lightRed, factor, count)
        scale(lightGreen, factor, count)
        scale(lightBlue, factor, count)
    }

    /** The light as bytes, in opaque pixels. */
    fun encode(curve: LightBytes, into: IntArray, count: Int) {
        toIndex(lightRed, red, count)
        toIndex(lightGreen, green, count)
        toIndex(lightBlue, blue, count)
        pack(curve.table, red, green, blue, into, count)
    }

    private fun toIndex(light: FloatArray, into: IntArray, count: Int) {
        bits(light, into, count)
        clamp(into, LightBytes.SHIFT, LightBytes.BASE, LightBytes.SIZE - 1, count)
    }

    private fun look(table: FloatArray, at: IntArray, into: FloatArray, count: Int) {
        for (column in 0 until count) into[column] = table[at[column]]
    }

    private fun matrix(red: FloatArray, green: FloatArray, blue: FloatArray, count: Int) {
        for (column in 0 until count) {
            val r = red[column]
            val g = green[column]
            val b = blue[column]
            red[column] = 1.6605f * r - 0.5876f * g - 0.0728f * b
            green[column] = -0.1246f * r + 1.1329f * g - 0.0083f * b
            blue[column] = -0.0182f * r - 0.1006f * g + 1.1187f * b
        }
    }

    // Exactly the larger of the value and zero. The JVM vectorises this and not a float maxOf.
    private fun cut(values: FloatArray, count: Int) {
        for (column in 0 until count) values[column] = (values[column] + abs(values[column])) * 0.5f
    }

    private fun weigh(
        red: FloatArray, green: FloatArray, blue: FloatArray,
        weightRed: Float, weightGreen: Float, weightBlue: Float, into: FloatArray, count: Int,
    ) {
        for (column in 0 until count) {
            into[column] = weightRed * red[column] + weightGreen * green[column] + weightBlue * blue[column]
        }
    }

    // Apart from the clamp, because the JVM vectorises neither when they share a loop.
    private fun bits(values: FloatArray, into: IntArray, count: Int) {
        for (column in 0 until count) into[column] = values[column].toRawBits()
    }

    /** Bits to indexes. A value below the first entry, a negative one included, or past the last takes that entry. */
    private fun clamp(bits: IntArray, shift: Int, base: Int, last: Int, count: Int) {
        for (column in 0 until count) bits[column] = minOf(maxOf((bits[column] shr shift) - base, 0), last)
    }

    private fun scale(values: FloatArray, by: FloatArray, count: Int) {
        for (column in 0 until count) values[column] = values[column] * by[column]
    }

    private fun pack(table: ByteArray, red: IntArray, green: IntArray, blue: IntArray, into: IntArray, count: Int) {
        for (column in 0 until count) {
            into[column] = (table[red[column]].toInt() and 0xFF) or
                ((table[green[column]].toInt() and 0xFF) shl 8) or
                ((table[blue[column]].toInt() and 0xFF) shl 16) or
                (0xFF shl 24)
        }
    }
}

/** [value] over the numbers from 2^[from] to 2^[to]. An entry is at most 0.4 percent wide. */
internal class FloatTable(from: Int, to: Int, value: (Double) -> Double) {
    val base: Int = (127 + from) shl BITS
    val values = FloatArray((to - from) shl BITS) { value(middleOf(it + base, BITS)).toFloat() }

    companion object {
        private const val BITS = 8
        const val SHIFT: Int = 23 - BITS
    }
}

/** Light from 0 to 1 as the byte of a display curve. [lightOf] is the light of an electrical value. */
internal class LightBytes(lightOf: (Double) -> Double) {
    val table = ByteArray(SIZE)

    init {
        // From the curve's inverse, once for each byte, and not from the curve once for each entry.
        var entry = 0
        for (byte in 1..255) {
            val from = lightOf((byte - 0.5) / 255.0)
            while (entry < SIZE && middleOf(entry + BASE, BITS) < from) table[entry++] = (byte - 1).toByte()
        }
        table.fill(-1, entry, SIZE)
    }

    companion object {
        /** One entry near white is a ninth of a byte step wide. */
        private const val BITS = 10
        const val SHIFT: Int = 23 - BITS

        /** 2^-20 is under the half step of every curve here, so it is black. */
        const val BASE: Int = (127 - 20) shl BITS
        const val SIZE: Int = 20 shl BITS
    }
}

/** The middle of the values whose exponent and first [bits] of mantissa are [top]. */
private fun middleOf(top: Int, bits: Int): Double =
    Float.fromBits((top shl (23 - bits)) or (1 shl (22 - bits))).toDouble()
