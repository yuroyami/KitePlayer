package io.github.yuroyami.kiteplayer.internal

import platform.Foundation.NSProcessInfo

internal actual fun nativeSystemVersion(): String = NSProcessInfo.processInfo.operatingSystemVersionString
