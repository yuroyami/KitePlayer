package io.github.yuroyami.kiteplayer.internal

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi

/** Android's memory class and its trim calls, for as long as somebody gave the application context. */
@OptIn(KitePlayerInternalApi::class)
private object AndroidMemory : DeviceMemory {
    override val isSmall: Boolean
        get() {
            val manager = AndroidApplicationContext.current?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (manager.isLowRamDevice) return true
            val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            return info.totalMem in 1..SMALL_DEVICE_BYTES
        }

    override fun watch(onLow: () -> Unit): AutoCloseable? {
        val context = AndroidApplicationContext.current ?: return null
        val callbacks = object : ComponentCallbacks2 {
            // Android 14 stopped the first two. The one for a hidden window says nothing about memory.
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                val low = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                if (low) onLow()
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = onLow()
        }
        context.registerComponentCallbacks(callbacks)
        return AutoCloseable { context.unregisterComponentCallbacks(callbacks) }
    }
}

/** A phone sold with 2 GB reports a little less. */
private const val SMALL_DEVICE_BYTES = 2_200_000_000L

internal actual fun platformDeviceMemory(): DeviceMemory = AndroidMemory
