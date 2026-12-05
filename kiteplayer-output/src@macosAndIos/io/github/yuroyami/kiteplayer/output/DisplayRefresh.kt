package io.github.yuroyami.kiteplayer.output

/**
 * The refresh interval of the display, in nanoseconds, or null when the system reports no rate.
 * Smooth motion needs it to know how long each refresh lasts (#696).
 */
internal expect fun displayRefreshNanos(): Long?
