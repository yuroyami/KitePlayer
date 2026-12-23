package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ColorFilter
import io.github.yuroyami.kiteplayer.VideoAdjustments

/** Whether [pictureColorFilter] draws a gamma other than 1. Where it cannot, the pixels take it (#1424). */
internal expect val gammaFilterDrawable: Boolean

/** The picture controls as one colour filter, with the flash guard's [dim] in it. */
internal expect fun pictureColorFilter(adjustments: VideoAdjustments, dim: Float): ColorFilter

/** Writes the picture controls into tightly packed [rgba] and answers the result, which may be [rgba] itself. */
internal expect fun adjustPixels(rgba: ByteArray, adjustments: VideoAdjustments): ByteArray
