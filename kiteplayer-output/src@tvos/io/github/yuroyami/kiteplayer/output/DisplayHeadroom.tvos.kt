package io.github.yuroyami.kiteplayer.output

import platform.QuartzCore.CALayer
import platform.QuartzCore.CAMetalLayer

// The tvOS SDK has no extended range switch on CAMetalLayer, so tvOS answers standard range.
internal actual fun readScreenHeadroom(layer: CALayer): Pair<Float, Float> = 1f to 1f

internal actual val tagsStandardRangeLayer: Boolean = false

internal actual fun setExtendedRangeContent(layer: CAMetalLayer, extended: Boolean) = Unit
