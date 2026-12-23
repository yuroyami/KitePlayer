@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AppKit.NSScreen
import platform.AppKit.NSView
import platform.AppKit.maximumExtendedDynamicRangeColorComponentValue
import platform.AppKit.maximumPotentialExtendedDynamicRangeColorComponentValue
import platform.QuartzCore.CALayer
import platform.QuartzCore.CAMetalLayer

// The screen of the window that hosts the layer, or the main screen for a layer with no view.
internal actual fun readScreenHeadroom(layer: CALayer): Pair<Float, Float> {
    val screen = screenOf(layer) ?: NSScreen.mainScreen ?: return 1f to 1f
    return screen.maximumPotentialExtendedDynamicRangeColorComponentValue.toFloat() to
        screen.maximumExtendedDynamicRangeColorComponentValue.toFloat()
}

/**
 * The screen [layer] shows on, through the first layer up its tree that a view owns: a layer that is
 * a sublayer of its view's own has no view itself, and read the main screen's range (#1432).
 */
internal fun screenOf(layer: CALayer): NSScreen? =
    generateSequence(layer) { it.superlayer }.firstNotNullOfOrNull { it.delegate as? NSView }?.window?.screen

internal actual val tagsStandardRangeLayer: Boolean = true

internal actual fun setExtendedRangeContent(layer: CAMetalLayer, extended: Boolean) {
    layer.wantsExtendedDynamicRangeContent = extended
}
