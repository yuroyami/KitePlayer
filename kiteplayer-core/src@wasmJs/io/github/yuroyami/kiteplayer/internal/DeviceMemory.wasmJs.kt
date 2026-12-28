package io.github.yuroyami.kiteplayer.internal

/** Chromium tells about how much memory the device has. No browser warns a page before it runs out (#1696). */
private object BrowserMemory : DeviceMemory {
    override val isSmall: Boolean by lazy { deviceGibibytes() in 0.1..2.0 }
    override fun watch(onLow: () -> Unit): AutoCloseable? = null
}

@JsFun("() => (globalThis.navigator && globalThis.navigator.deviceMemory) || 0")
private external fun deviceGibibytes(): Double

internal actual fun platformDeviceMemory(): DeviceMemory = BrowserMemory
