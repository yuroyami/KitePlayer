@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import kotlinx.atomicfu.atomic
import platform.Foundation.NSThread
import platform.QuartzCore.CALayer
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.time.TimeSource

/**
 * The refresh interval of the display that shows [layer], in nanoseconds, or null when the system
 * reports no rate. A layer in no window, or none at all, answers for the main display. Smooth motion
 * needs it to know how long each refresh lasts (#696). Main thread only when a layer is given.
 */
internal expect fun displayRefreshNanos(layer: CALayer?): Long?

/**
 * The refresh interval of the display under [layer], from any thread (#1431). Only the main thread
 * may ask which screen a layer is on, so a call answers the last reading and asks for a new one at
 * most twice a second.
 */
internal class LayerRefresh(private val layer: CALayer) : () -> Long? {
    private val clock = TimeSource.Monotonic.markNow()
    private val askedAt = atomic(0L)
    private val interval = atomic(displayRefreshNanos(if (NSThread.isMainThread) layer else null) ?: 0L)

    override fun invoke(): Long? {
        val now = clock.elapsedNow().inWholeMilliseconds
        val last = askedAt.value
        if (now - last >= EVERY_MILLIS && askedAt.compareAndSet(last, now)) {
            dispatch_async(dispatch_get_main_queue()) { interval.value = displayRefreshNanos(layer) ?: 0L }
        }
        return interval.value.takeIf { it > 0 }
    }

    private companion object {
        const val EVERY_MILLIS = 500L
    }
}
