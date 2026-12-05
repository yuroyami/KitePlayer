package io.github.yuroyami.kiteplayer.output

// The device's ceiling, as the UIKit renderer reads it: 120 on ProMotion phones, 60 elsewhere.
internal actual fun displayRefreshNanos(): Long? =
    platform.UIKit.UIScreen.mainScreen.maximumFramesPerSecond.takeIf { it > 0 }?.let { 1_000_000_000L / it }
