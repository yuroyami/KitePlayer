package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asComposeColorFilter
import io.github.yuroyami.kiteplayer.VideoAdjustments
import kotlin.math.pow
import org.jetbrains.skia.ColorFilter as SkiaColorFilter
import org.jetbrains.skia.ColorMatrix as SkiaColorMatrix

internal actual val gammaFilterDrawable: Boolean get() = true

/**
 * Skia's own filters: the matrix, whose offsets are in the unit domain, and after it the gamma curve
 * as a table over the 256 levels.
 */
internal actual fun pictureColorFilter(adjustments: VideoAdjustments, dim: Float): ColorFilter {
    val values = adjustments.toColorMatrix()
    for (row in 0 until 3) for (column in 0 until 5) values[row * 5 + column] *= dim
    val matrix = SkiaColorFilter.makeMatrix(SkiaColorMatrix(values))
    if (adjustments.gamma == 1f) return matrix.asComposeColorFilter()
    val exponent = 1.0 / adjustments.gamma
    val curve = ByteArray(256) { level -> (255.0 * (level / 255.0).pow(exponent) + 0.5).toInt().toByte() }
    val same = ByteArray(256) { it.toByte() }
    return SkiaColorFilter.makeComposed(SkiaColorFilter.makeTableARGB(same, curve, curve, curve), matrix).asComposeColorFilter()
}

/** Never asked for here, because the filter draws every control. */
internal actual fun adjustPixels(rgba: ByteArray, adjustments: VideoAdjustments): ByteArray = rgba
