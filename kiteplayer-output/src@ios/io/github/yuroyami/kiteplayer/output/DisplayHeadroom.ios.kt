@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSSelectorFromString
import platform.QuartzCore.CALayer
import platform.QuartzCore.CAMetalLayer
import platform.UIKit.UIScreen
import platform.UIKit.UIView

// The headroom calls exist from iOS 16, so an older system answers standard range.
internal actual fun readScreenHeadroom(layer: CAMetalLayer): Pair<Float, Float> {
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

/**
 * The screen [layer] shows on, through the first layer up its tree that a view owns. A video layer
 * is a sublayer of its view's own layer, so it has no view of its own, and an external display's
 * picture follows that display's headroom, not the phone's (#698).
 */
internal fun screenOf(layer: CALayer): UIScreen? =
    generateSequence(layer) { it.superlayer }.firstNotNullOfOrNull { it.delegate as? UIView }?.window?.screen
