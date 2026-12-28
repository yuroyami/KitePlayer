package io.github.yuroyami.kiteplayer.output

import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

internal actual fun appleReducesMotion(): Boolean = UIAccessibilityIsReduceMotionEnabled()
