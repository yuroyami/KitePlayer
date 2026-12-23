package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import kotlin.math.pow
import kotlin.math.sqrt

/** What a decoded colour goes through on its way to the sRGB every image type here is read as. */
internal interface DisplayLaw {
    /** Changes tightly packed [rgba] in place. Alpha bytes are untouched. */
    fun mapInPlace(rgba: ByteArray)

    /**
     * Writes one pixel, with opaque alpha, at [index] of [out] from its red, green and blue on the 0
     * to 255 scale, not cut to whole steps. Returns the index after the pixel.
     */
    fun mapElectrical(red: Double, green: Double, blue: Double, out: ByteArray, index: Int): Int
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

    /** An electrical byte as light. */
    private val decode = DoubleArray(256) { toLight(it / 255.0) }

    /** The square root of light, in steps, as an electrical byte. */
    private val encode = ByteArray(STEPS + 1) { step ->
        val light = (step / STEPS.toDouble()).let { it * it }
        (fromLight(light) * 255.0 + 0.5).toInt().coerceIn(0, 255).toByte()
    }

    override fun mapInPlace(rgba: ByteArray) {
        var at = 0
        while (at + 3 < rgba.size) {
            val r = rgba[at]
            val g = rgba[at + 1]
            val b = rgba[at + 2]
            // Grey is the same in both, and most of many pictures.
            if (r != g || g != b) {
                write(decode[r.toInt() and 0xFF], decode[g.toInt() and 0xFF], decode[b.toInt() and 0xFF], rgba, at)
            }
            at += 4
        }
    }

    override fun mapElectrical(red: Double, green: Double, blue: Double, out: ByteArray, index: Int): Int {
        write(lightAt(red), lightAt(green), lightAt(blue), out, index)
        out[index + 3] = -1
        return index + 4
    }

    /** [decode] between two steps. The curve is nearly straight over one, so a line reads it well. */
    private fun lightAt(code: Double): Double {
        val at = code.coerceIn(0.0, 255.0)
        val below = at.toInt().coerceAtMost(254)
        return decode[below] + (decode[below + 1] - decode[below]) * (at - below)
    }

    private fun write(r: Double, g: Double, b: Double, out: ByteArray, at: Int) {
        out[at] = encoded(1.6605 * r - 0.5876 * g - 0.0728 * b)
        out[at + 1] = encoded(-0.1246 * r + 1.1329 * g - 0.0083 * b)
        out[at + 2] = encoded(-0.0182 * r - 0.1006 * g + 1.1187 * b)
    }

    private fun encoded(light: Double): Byte = when {
        light <= 0.0 -> 0
        light >= 1.0 -> -1
        else -> encode[(sqrt(light) * STEPS + 0.5).toInt()]
    }

    private fun toLight(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun fromLight(light: Double): Double =
        if (light <= 0.0031308) light * 12.92 else 1.055 * light.pow(1.0 / 2.4) - 0.055

    private const val STEPS = 4096
}
