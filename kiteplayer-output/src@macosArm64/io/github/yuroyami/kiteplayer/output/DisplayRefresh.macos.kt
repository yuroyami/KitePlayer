@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import platform.AppKit.NSScreen
import platform.CoreGraphics.CGDisplayCopyDisplayMode
import platform.CoreGraphics.CGDisplayModeGetRefreshRate
import platform.CoreGraphics.CGDisplayModeRelease
import platform.CoreGraphics.CGMainDisplayID
import platform.Foundation.NSNumber
import platform.QuartzCore.CALayer

// The mode of the display that has the layer's window (#1431), or of the main one. A rate of 0, as on
// some virtual displays, is no answer.
internal actual fun displayRefreshNanos(layer: CALayer?): Long? {
    val display = layer?.let(::screenOf)?.displayId() ?: CGMainDisplayID()
    val mode = CGDisplayCopyDisplayMode(display) ?: return null
    return try {
        val rate = CGDisplayModeGetRefreshRate(mode)
        if (rate > 0.0) (1_000_000_000.0 / rate).toLong() else null
    } finally {
        CGDisplayModeRelease(mode)
    }
}

/** The number Core Graphics knows this screen by. */
private fun NSScreen.displayId(): UInt? = (deviceDescription["NSScreenNumber"] as? NSNumber)?.unsignedIntValue
