package io.github.yuroyami.kiteplayer.output

import kotlinx.atomicfu.atomic

/** Tells the system that a picture is on screen, at most once in [EVERY_NANOS]. Any thread. */
internal class DisplayAwake(
    private val clock: () -> Long = { AppleHostClock.nanos() },
    private val tell: () -> Unit = ::keepSystemDisplayAwake,
) {
    private val on = atomic(true)
    private val lastTold = atomic(Long.MIN_VALUE)

    /** False lets the display sleep as it does for an app that shows no video. */
    var wanted: Boolean
        get() = on.value
        set(value) {
            on.value = value
        }

    fun pictureShown() {
        if (!on.value) return
        val now = clock()
        val last = lastTold.value
        if (last != Long.MIN_VALUE && now - last < EVERY_NANOS) return
        if (lastTold.compareAndSet(last, now)) tell()
    }

    private companion object {
        /** Well under the two seconds the hold lasts after a picture. */
        const val EVERY_NANOS = 500_000_000L
    }
}

/** Keeps the display awake for the next two seconds on a Mac, and does nothing elsewhere. Any thread. */
internal expect fun keepSystemDisplayAwake()
