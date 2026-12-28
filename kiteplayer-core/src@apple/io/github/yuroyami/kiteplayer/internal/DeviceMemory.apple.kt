package io.github.yuroyami.kiteplayer.internal

import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSProcessInfo

/** The warning of UIKit, by its name because this module links no UIKit. macOS and watchOS post none. */
private object AppleMemory : DeviceMemory {
    override val isSmall: Boolean get() = NSProcessInfo.processInfo.physicalMemory.toLong() in 1..SMALL_DEVICE_BYTES

    override fun watch(onLow: () -> Unit): AutoCloseable {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName("UIApplicationDidReceiveMemoryWarningNotification", `object` = null, queue = null) { onLow() }
        return AutoCloseable { center.removeObserver(observer) }
    }
}

private const val SMALL_DEVICE_BYTES = 2_200_000_000L

internal actual fun platformDeviceMemory(): DeviceMemory = AppleMemory
