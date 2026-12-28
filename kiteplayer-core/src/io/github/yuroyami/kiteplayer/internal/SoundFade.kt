package io.github.yuroyami.kiteplayer.internal

import kotlin.time.Duration

/**
 * A level on its way [from] one value to another over [duration] (#1759). The owner passes on the time that went by, so
 * a fade can wait while no sound is heard, and one whose owner was late is where it belongs and not a step behind.
 */
internal class SoundFade(private val from: Float, val to: Float, duration: Duration) {
    private val totalNanos = duration.inWholeNanoseconds.coerceAtLeast(1)
    private var goneNanos = 0L

    /** The clock at the last [advance], or null when the fade waits. */
    private var seenAtNanos: Long? = null

    val done: Boolean get() = goneNanos >= totalNanos

    val level: Float get() = if (done) to else from + (to - from) * (goneNanos.toDouble() / totalNanos).toFloat()

    /** Moves the fade on to [nowNanos], or holds it when [runs] is false. */
    fun advance(nowNanos: Long, runs: Boolean = true) {
        val seen = seenAtNanos
        if (runs && seen != null) goneNanos = (goneNanos + (nowNanos - seen).coerceAtLeast(0)).coerceAtMost(totalNanos)
        seenAtNanos = if (runs) nowNanos else null
    }
}
