package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.ui.graphics.Color
import kotlin.math.pow

/**
 * The most red a drawing's colour holds, as red over R + G + B in linear light. Saturated red starts
 * at 0.8, and nothing watches the finished picture for it, so each drawing holds its own colours under
 * this. A drawing that needs a lower limit says why beside it (#1314).
 */
internal const val RED_SHARE_LIMIT = 0.76f

/** One encoded sRGB channel in linear light. */
internal fun linearLight(channel: Float): Float =
    if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

/** One channel of linear light as the encoded sRGB value a screen takes. */
internal fun encodedLight(value: Float): Float =
    if (value <= 0.0031308f) value * 12.92f else 1.055f * value.pow(1f / 2.4f) - 0.055f

/** Red over R + G + B in linear light, 0 for black: the measure of the red flash rule. */
internal fun redShare(red: Float, green: Float, blue: Float): Float {
    val r = linearLight(red.coerceAtLeast(0f))
    val sum = r + linearLight(green.coerceAtLeast(0f)) + linearLight(blue.coerceAtLeast(0f))
    return if (sum > 0f) r / sum else 0f
}

internal fun redShare(colour: Color): Float = redShare(colour.red, colour.green, colour.blue)

/**
 * [chroma], or the most chroma below it that [fits]. The red share falls as the chroma falls, so a
 * short search finds it. A grey is taken to fit always.
 */
internal inline fun chromaThatFits(chroma: Float, fits: (Float) -> Boolean): Float {
    if (fits(chroma)) return chroma
    var good = 0f
    var bad = chroma
    repeat(10) {
        val tried = (good + bad) / 2f
        if (fits(tried)) good = tried else bad = tried
    }
    return good
}

/** The colour at [lightness], [chroma] and [hue], with its chroma lowered until red holds at most [most] of its light. */
internal fun redSafe(lightness: Float, chroma: Float, hue: Float, most: Float = RED_SHARE_LIMIT): Color =
    colourOf(lightness, chromaThatFits(chroma) { redShare(colourOf(lightness, it, hue)) <= most }, hue)

/** [colour] with its chroma lowered until red holds at most [most] of its light. A colour that fits comes back as it is. */
internal fun redSafe(colour: Color, most: Float = RED_SHARE_LIMIT): Color {
    if (redShare(colour) <= most) return colour
    val lch = colour.toOklab().toOklch()
    return redSafe(lch.lightness, lch.chroma, lch.hue, most)
}

/**
 * [colour] with green and blue raised until red holds at most [most] of its light. The shader header's
 * `holdRed` is the same function.
 */
internal fun redHeld(colour: Color, most: Float, toGreen: Float = 0.5f): Color {
    // A plain power, as in the shader: the straight foot of the sRGB curve would let a dark red through.
    val green = colour.green.pow(2.2f)
    val blue = colour.blue.pow(2.2f)
    val need = colour.red.pow(2.2f) * (1f - most) / most - green - blue
    if (need <= 0f) return colour
    return Color(colour.red, (green + need * toGreen).pow(1f / 2.2f).coerceIn(0f, 1f),
        (blue + need * (1f - toGreen)).pow(1f / 2.2f).coerceIn(0f, 1f), colour.alpha)
}

/** [colour] at [amount] of its light, scaled in linear light so its hue and red share stay. */
internal fun lit(colour: Color, amount: Float): Color {
    if (amount >= 0.999f) return colour
    val k = amount.coerceIn(0f, 1f)
    return Color(encodedLight(linearLight(colour.red) * k), encodedLight(linearLight(colour.green) * k),
        encodedLight(linearLight(colour.blue) * k), colour.alpha)
}

/** `sat(x / knee)^0.8`: the fixed curve from a reading to a height or a speed, never scaled by the song (#1054). */
internal fun responseOf(x: Float, knee: Float): Float = (x / knee).coerceIn(0f, 1f).pow(0.8f)

/** 24 mixed bits of a place on a grid, the same on every platform. [salt] gives another set of them. */
internal fun hashBits(a: Int, b: Int, salt: Int = 0): Int {
    var h = a * 374_761_393 + b * 668_265_263 + salt
    h = (h xor (h ushr 13)) * 1_274_126_177
    return (h xor (h ushr 16)) and 0xFFFFFF
}
