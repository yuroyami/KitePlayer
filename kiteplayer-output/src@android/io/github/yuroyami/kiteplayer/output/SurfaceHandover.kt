package io.github.yuroyami.kiteplayer.output

import android.view.Surface
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Hands the view's Surface from the main thread to the thread that draws into it.
 *
 * [switchTo] waits for a draw in flight, but for a limited time, because that draw can itself wait
 * on the main thread. The newest Surface is written down before the wait, so when the wait runs out
 * the next draw still lets go of the old Surface and takes the new one (#1417).
 */
internal class SurfaceHandover(
    private val timeoutMillis: Long,
    /** Lets go of everything made on the Surface that goes. */
    private val letGo: () -> Unit,
) {
    /** Fair, so a switch goes before the next draw. */
    private val lock = ReentrantLock(true)

    @Volatile private var wanted: Surface? = null

    /** The Surface the drawing is on. Under [lock]. */
    private var current: Surface? = null

    /** False when a draw still held the old Surface at the end of the wait. */
    fun switchTo(surface: Surface?): Boolean {
        wanted = surface
        if (!lock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) return false
        try {
            follow()
        } finally {
            lock.unlock()
        }
        return true
    }

    /** Runs [block] with the newest Surface, which stays until it returns. */
    fun <T> draw(block: (Surface?) -> T): T = lock.withLock {
        follow()
        block(current)
    }

    private fun follow() {
        val next = wanted
        if (next === current) return
        letGo()
        current = next
    }
}
