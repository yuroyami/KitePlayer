package io.github.yuroyami.kiteplayer.output

import platform.AppKit.NSWorkspace
import platform.AppKit.accessibilityDisplayShouldReduceMotion

internal actual fun appleReducesMotion(): Boolean = NSWorkspace.sharedWorkspace.accessibilityDisplayShouldReduceMotion
