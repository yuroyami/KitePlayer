package io.github.yuroyami.kiteplayer.internal

/** Nothing here warns an app before the memory runs out (#1696). */
internal actual fun platformDeviceMemory(): DeviceMemory = DeviceMemory.Unknown
