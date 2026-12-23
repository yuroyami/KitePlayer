package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.output.adjustRgba

/** Android's filters are a matrix and two blends, and none of them is a power curve. */
internal actual val gammaFilterDrawable: Boolean get() = false

/** The matrix alone. */
internal actual fun pictureColorFilter(adjustments: VideoAdjustments, dim: Float): ColorFilter =
    ColorFilter.colorMatrix(ColorMatrix(dimmedColorMatrix(adjustments, dim)))

/** In place: the converter fills its array again for the next frame. */
internal actual fun adjustPixels(rgba: ByteArray, adjustments: VideoAdjustments): ByteArray =
    adjustRgba(rgba, adjustments, into = rgba)
