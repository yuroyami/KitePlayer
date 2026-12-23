@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import platform.QuartzCore.CALayer
import platform.UIKit.UIScreen
import platform.UIKit.UIView

// The ceiling of the display that shows the layer (#1431), as the UIKit renderer reads it: 120 on
// ProMotion phones, 60 elsewhere.
internal actual fun displayRefreshNanos(layer: CALayer?): Long? =
    ((layer?.let(::screenOf)) ?: UIScreen.mainScreen).maximumFramesPerSecond.takeIf { it > 0 }?.let { 1_000_000_000L / it }

/**
 * The screen [layer] shows on, through the first layer up its tree that a view owns. A video layer
 * is a sublayer of its view's own layer, so it has no view of its own, and an external display's
 * picture follows that display's headroom, not the phone's (#698).
 */
internal fun screenOf(layer: CALayer): UIScreen? =
    generateSequence(layer) { it.superlayer }.firstNotNullOfOrNull { it.delegate as? UIView }?.window?.screen
