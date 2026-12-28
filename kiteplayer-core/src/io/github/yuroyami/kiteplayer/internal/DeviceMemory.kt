package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.BufferPolicy
import io.github.yuroyami.kiteplayer.IoCachePolicy

/** What the system says about the memory of the device (#1696). */
internal interface DeviceMemory {
    /** True for a device with little memory, where the default limits of the player are lower. */
    val isSmall: Boolean

    /** Calls [onLow], from any thread, each time that the system warns that memory runs out, until the handle closes. */
    fun watch(onLow: () -> Unit): AutoCloseable?

    /** A platform that says nothing. */
    object Unknown : DeviceMemory {
        override val isSmall: Boolean get() = false
        override fun watch(onLow: () -> Unit): AutoCloseable? = null
    }
}

internal expect fun platformDeviceMemory(): DeviceMemory

/** The budgets of a player where a value of the app wins, and a default gives way on a device with little memory. */
internal class MemoryBudget(small: Boolean, private val buffer: BufferPolicy, private val cache: IoCachePolicy) {
    private val lowers = small

    val packetBytes: Long
        get() = if (lowers && buffer.totalBytes == USUAL_BUFFER.totalBytes) SMALL_PACKET_BYTES else buffer.totalBytes

    val ioCache: IoCachePolicy
        get() {
            if (!lowers) return cache
            val window = cache.backWindowBytes == USUAL_CACHE.backWindowBytes && cache.forwardWindowBytes == USUAL_CACHE.forwardWindowBytes
            return cache.copy(
                backWindowBytes = if (window) SMALL_BACK_BYTES else cache.backWindowBytes,
                forwardWindowBytes = if (window) SMALL_WINDOW_BYTES else cache.forwardWindowBytes,
                wholeFileBytes = if (cache.wholeFileBytes == USUAL_CACHE.wholeFileBytes) SMALL_FILE_BYTES else cache.wholeFileBytes,
            )
        }

    private companion object {
        val USUAL_BUFFER = BufferPolicy()
        val USUAL_CACHE = IoCachePolicy()
        const val SMALL_PACKET_BYTES = 12L * 1024 * 1024
        const val SMALL_BACK_BYTES = 2L * 1024 * 1024
        const val SMALL_WINDOW_BYTES = 8L * 1024 * 1024
        const val SMALL_FILE_BYTES = 24L * 1024 * 1024
    }
}
