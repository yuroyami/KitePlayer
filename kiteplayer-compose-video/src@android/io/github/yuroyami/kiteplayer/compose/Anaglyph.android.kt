package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope

/**
 * Android draws no anaglyph yet (#697): its runtime shader needs version 13 and a device to test it
 * on, so the player shows one eye there and says so.
 */
internal actual val anaglyphsDrawable: Boolean = false

internal actual fun DrawScope.drawAnaglyphRect(
    image: ImageBitmap,
    eyes: AnaglyphEyes,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    filterQuality: FilterQuality,
    colorFilter: ColorFilter?,
): Boolean = false
