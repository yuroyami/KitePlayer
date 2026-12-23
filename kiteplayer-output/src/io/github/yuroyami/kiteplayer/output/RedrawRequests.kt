package io.github.yuroyami.kiteplayer.output

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The redraws a render loop owes the picture it holds (#1508).
 *
 * An animated subtitle changes with each picture, and drawing the change alone draws the whole
 * picture a second time, which on a 60 Hz display also leaves it one refresh late. So a frame takes
 * every change asked for before it reads what to draw, and a cue that changes while frames arrive
 * waits for the next one. With no frame for [ALONE_AFTER_NANOS] the picture is held, and the change
 * is drawn over it.
 *
 * The askers call from any thread, and everything else is called by the render loop alone.
 */
internal class RedrawRequests(private val clock: () -> Long) {

    private val lock = SynchronizedObject()
    private var atOnce = false
    private var withPicture = false

    /** When the last frame was drawn, or null before one and after a clear. */
    private val lastFrame = atomic<Long?>(null)

    /** The held picture needs drawing again now, as at a new size. */
    fun ask() = synchronized(lock) { atOnce = true }

    /** The cues changed, which the next frame shows as well. */
    fun askWithPicture() = synchronized(lock) { withPicture = true }

    /** Called before a frame reads what to draw. Answers what [putBack] needs when that draw fails. */
    fun take(): Boolean = synchronized(lock) {
        val any = atOnce || withPicture
        atOnce = false
        withPicture = false
        any
    }

    /** The frame that took [taken] did not reach the screen, so the held picture still owes it. */
    fun putBack(taken: Boolean) {
        if (taken) ask()
    }

    /** A frame reached the screen. */
    fun frameDrawn() {
        lastFrame.value = clock()
    }

    /** No picture is on screen, so nothing is worth waiting for. */
    fun pictureGone() {
        lastFrame.value = null
    }

    /** True, once for each round of changes, when the held picture is to be drawn again now. */
    fun due(): Boolean {
        val wait = nanosUntilDue() ?: return false
        return wait <= 0L && take()
    }

    /** How long until [due] answers true if no frame comes, or null when nothing was asked for. */
    fun nanosUntilDue(): Long? {
        val (now, later) = synchronized(lock) { atOnce to withPicture }
        if (now) return 0L
        if (!later) return null
        val last = lastFrame.value ?: return 0L
        return (last + ALONE_AFTER_NANOS - clock()).coerceAtLeast(0L)
    }

    companion object {
        /** Longer than a frame of any film lasts, and short enough that a paused cue looks prompt. */
        const val ALONE_AFTER_NANOS: Long = 200_000_000L
    }
}
