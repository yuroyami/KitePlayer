@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSSelectorFromString
import platform.QuartzCore.CALayer
import platform.QuartzCore.CAMetalLayer
import platform.UIKit.UIScreen

// The headroom calls exist from iOS 16, so an older system answers standard range.
internal actual fun readScreenHeadroom(layer: CALayer): Pair<Float, Float> {
    val screen = screenOf(layer) ?: UIScreen.mainScreen
    if (!screen.respondsToSelector(NSSelectorFromString("potentialEDRHeadroom"))) return 1f to 1f
    return screen.potentialEDRHeadroom.toFloat() to screen.currentEDRHeadroom.toFloat()
}

internal actual val tagsStandardRangeLayer: Boolean = false

internal actual fun setExtendedRangeContent(layer: CAMetalLayer, extended: Boolean) {
    if (layer.respondsToSelector(NSSelectorFromString("setWantsExtendedDynamicRangeContent:"))) {
        layer.wantsExtendedDynamicRangeContent = extended
    }
}
