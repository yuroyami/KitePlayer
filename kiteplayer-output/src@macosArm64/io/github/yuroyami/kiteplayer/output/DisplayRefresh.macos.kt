@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

// The main display's mode, as the AppKit renderer reads it. A rate of 0, as on some virtual
// displays, is no answer.
internal actual fun displayRefreshNanos(): Long? {
    val mode = platform.CoreGraphics.CGDisplayCopyDisplayMode(platform.CoreGraphics.CGMainDisplayID()) ?: return null
    return try {
        val rate = platform.CoreGraphics.CGDisplayModeGetRefreshRate(mode)
        if (rate > 0.0) (1_000_000_000.0 / rate).toLong() else null
    } finally {
        platform.CoreGraphics.CGDisplayModeRelease(mode)
    }
}
