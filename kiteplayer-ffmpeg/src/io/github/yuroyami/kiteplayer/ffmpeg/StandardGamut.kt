package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import kotlin.math.pow

/** What a decoded colour goes through on its way to the sRGB every image type here is read as. */
internal interface DisplayLaw {
    /**
     * Turns the first [count] codes of [row] into opaque packed pixels in [into], as [writePixels]
     * takes them. A code runs from 0 to [STEPS], which is finer than 8 or 10 bits, so nothing is cut
     * before the law (#731).
     */
    fun mapRow(row: LawRow, into: IntArray, count: Int)

    companion object {
        /** The bits a code has below one step of the 0 to 255 scale. */
        const val FINE_BITS: Int = 6

        /** The largest code. */
        const val STEPS: Int = 255 shl FINE_BITS
    }
}

/** A row a law works on, for the bytes of [mapInPlace]. */
private const val BLOCK = 1024

/** Runs the law over tightly packed [rgba]. Alpha bytes are untouched. */
internal fun DisplayLaw.mapInPlace(rgba: ByteArray) {
    val count = rgba.size / 4
    parallelRowSlices(BLOCK, (count + BLOCK - 1) / BLOCK) { from, to ->
        val row = LawRow(BLOCK)
        val pixels = IntArray(BLOCK)
        for (block in from until to) {
            val start = block * BLOCK * 4
            val size = minOf(BLOCK, count - block * BLOCK)
            for (index in 0 until size) {
                val at = start + index * 4
                row.red[index] = (rgba[at].toInt() and 0xFF) shl DisplayLaw.FINE_BITS
                row.green[index] = (rgba[at + 1].toInt() and 0xFF) shl DisplayLaw.FINE_BITS
                row.blue[index] = (rgba[at + 2].toInt() and 0xFF) shl DisplayLaw.FINE_BITS
            }
            mapRow(row, pixels, size)
            for (index in 0 until size) {
                pixels[index] = (pixels[index] and 0xFFFFFF) or (rgba[start + index * 4 + 3].toInt() shl 24)
            }
            writePixels(pixels, size, rgba, start)
        }
    }
}

/**
 * [curve] at every code of a [DisplayLaw], from a quarter of the points and lines between them. A
 * curve of this kind is so nearly straight over four codes that no byte can tell.
 */
internal fun lightOfCodes(curve: (Double) -> Double): FloatArray {
    val table = FloatArray(DisplayLaw.STEPS + 1)
    var from = curve(0.0)
    for (code in 0 until DisplayLaw.STEPS step 4) {
        val to = curve((code + 4) / DisplayLaw.STEPS.toDouble())
        for (part in 0 until 4) table[code + part] = (from + (to - from) * part / 4).toFloat()
        from = to
    }
    table[DisplayLaw.STEPS] = from.toFloat()
    return table
}

/** The law for [colorSpace], or null when the bytes are right as they are, which keeps them bit-exact. */
internal fun displayLawOrNull(colorSpace: ColorSpaceInfo, hdrPeakNits: Float? = null): DisplayLaw? =
    HdrToneMap.forColorSpaceOrNull(colorSpace, hdrPeakNits)
        ?: StandardGamut.takeIf { colorSpace.isWideStandardRange }

/** BT.2020 primaries with no HDR curve, as a UHD broadcast in standard range has. */
internal val ColorSpaceInfo.isWideStandardRange: Boolean
    get() = !isHdr && primaries == ColorPrimaries.Bt2020

/**
 * Standard range BT.2020 as BT.709 (#1404), which the HDR law does for HDR alone. BT.2020 numbers
 * shown as BT.709 ones look washed out: a pure red came out as 202, 59, 19.
 *
 * It is the Metal shader's `kp_to_light`, matrix and `kp_from_light`: decode the curve, change the
 * primaries in light, encode the same curve. A colour outside BT.709 is cut at its edge.
 */
internal object StandardGamut : DisplayLaw {
    private val decode = lightOfCodes(::toLight)
    private val bytes = LightBytes(::toLight)

    override fun mapRow(row: LawRow, into: IntArray, count: Int) {
        row.decode(decode, count)
        row.toBt709(count)
        row.encode(bytes, into, count)
    }

    private fun toLight(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
}
