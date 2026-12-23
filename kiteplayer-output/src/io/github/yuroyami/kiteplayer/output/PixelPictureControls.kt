@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.VideoAdjustments
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.math.pow
import kotlin.native.HiddenFromObjC

/**
 * Applies [VideoAdjustments.toColorMatrix], then the gamma curve, to tightly packed RGBA bytes.
 *
 * Returns [rgba] itself for the neutral value, so an untouched picture copies nothing. Alpha is
 * carried through: the matrix's alpha row is identity and these buffers are opaque anyway.
 *
 * [flashFactor] is the flash guard's (#500): below 1 it multiplies the matrix, offsets included,
 * before the gamma curve. At 1, the usual case, it changes nothing. The result goes into [into] when
 * it has the size of [rgba], which it may be itself.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun adjustRgba(
    rgba: ByteArray,
    adjustments: VideoAdjustments,
    flashFactor: Float = 1f,
    into: ByteArray? = null,
): ByteArray {
    if (adjustments.isIdentity && flashFactor >= 1f) return rgba
    val m = byteColorMatrix(adjustments, flashFactor)
    val offsetR = m[4]
    val offsetG = m[9]
    val offsetB = m[14]
    val curve = if (adjustments.gamma != 1f) gammaCurve(adjustments.gamma) else null
    val out = into?.takeIf { it.size == rgba.size } ?: ByteArray(rgba.size)
    var at = 0
    while (at + 3 < rgba.size) {
        val r = (rgba[at].toInt() and 0xFF).toFloat()
        val g = (rgba[at + 1].toInt() and 0xFF).toFloat()
        val b = (rgba[at + 2].toInt() and 0xFF).toFloat()
        out[at] = toByte(m[0] * r + m[1] * g + m[2] * b + offsetR, curve)
        out[at + 1] = toByte(m[5] * r + m[6] * g + m[7] * b + offsetG, curve)
        out[at + 2] = toByte(m[10] * r + m[11] * g + m[12] * b + offsetB, curve)
        out[at + 3] = rgba[at + 3]
        at += 4
    }
    return out
}

/** The colour matrix with [flashFactor] in it, its offsets in 0..255 instead of 0..1. */
private fun byteColorMatrix(adjustments: VideoAdjustments, flashFactor: Float): FloatArray {
    val m = adjustments.toColorMatrix()
    if (flashFactor < 1f) for (row in 0 until 3) for (column in 0 until 5) m[row * 5 + column] *= flashFactor
    for (row in 0 until 3) m[row * 5 + 4] *= 255f
    return m
}

/** Gamma lookup steps: sixteen per input level, so a whole level lands exactly on a step. */
private const val GAMMA_STEPS = 4080

/**
 * The gamma curve as a lookup over 0..255, built once per picture. A power per channel per pixel
 * would cost more than the rest of this pass together, and the table is a few thousand of them.
 */
private fun gammaCurve(gamma: Float): FloatArray {
    val exponent = 1.0 / gamma
    return FloatArray(GAMMA_STEPS + 1) { step ->
        (255.0 * (step.toDouble() / GAMMA_STEPS).pow(exponent)).toFloat()
    }
}

/** The matrix's result as a byte, through the gamma curve when there is one. */
private fun toByte(value: Float, curve: FloatArray?): Byte {
    if (curve == null) return clampToByte(value)
    val clamped = value.coerceIn(0f, 255f)
    return clampToByte(curve[(clamped * (GAMMA_STEPS / 255f) + 0.5f).toInt()])
}

private fun clampToByte(value: Float): Byte {
    val rounded = value + 0.5f
    return when {
        rounded <= 0f -> 0
        rounded >= 255f -> -1 // 0xFF
        else -> rounded.toInt().toByte()
    }
}
