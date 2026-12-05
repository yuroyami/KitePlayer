package io.github.yuroyami.kiteplayer.spi

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The mix of two frames for one refresh, for [io.github.yuroyami.kiteplayer.RenderQuality.smoothMotion]
 * (#696).
 *
 * A renderer that answers true to [VideoRenderer.blendsFrames] draws on every refresh. It keeps the
 * frame it shows and the next one, asks [nextFrameWeight] at each refresh, and draws
 * `shown * (1 - weight) + next * weight` in linear light.
 *
 * The weight is the share of the refresh that the next frame covers. So a refresh with no frame
 * change inside it shows one frame unmixed, and only the refresh that a change falls inside is
 * mixed. Each frame then gets the same share of the light, which turns the 3:2 cadence of a 24 fps
 * film on a 60 Hz display into an even one.
 */
public object SmoothMotion {

    /**
     * How far the frame interval may be from a whole number of refreshes and still count as one,
     * as a share of that whole number. 0.2 percent takes 23.976 fps on 24 Hz and 29.97 fps on 60 Hz.
     */
    private const val WHOLE_MULTIPLE_TOLERANCE = 0.002

    /**
     * The weight of the next frame, from 0 to 1, for the refresh that starts at [refreshNanos] and
     * lasts [refreshIntervalNanos]. All times are on the engine's monotonic clock.
     *
     * The answer is 0 or 1, with no mix, in these cases:
     * - [sameGeneration] is false, so the two frames are from either side of a seek or a track
     *   change;
     * - [paused] is true, so a held picture stays still;
     * - the frame interval is a whole number of refreshes, or shorter than one refresh;
     * - an interval is not positive.
     *
     * Then the answer is 1 when the next frame is due by [refreshNanos], as without smooth motion.
     *
     * @param shownTargetNanos the target of the frame on screen.
     * @param nextTargetNanos the target of the frame after it.
     */
    public fun nextFrameWeight(
        shownTargetNanos: Long,
        nextTargetNanos: Long,
        refreshNanos: Long,
        refreshIntervalNanos: Long,
        sameGeneration: Boolean = true,
        paused: Boolean = false,
    ): Float {
        val step = if (nextTargetNanos <= refreshNanos) 1f else 0f
        if (!sameGeneration || paused || refreshIntervalNanos <= 0) return step
        val frameIntervalNanos = nextTargetNanos - shownTargetNanos
        if (!mixes(frameIntervalNanos, refreshIntervalNanos)) return step
        val covered = refreshNanos + refreshIntervalNanos - nextTargetNanos
        return (covered.toDouble() / refreshIntervalNanos).coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * True when frames [frameIntervalNanos] apart are mixed on a display that refreshes every
     * [refreshIntervalNanos]: the frame interval is at least one refresh long and not a whole number
     * of refreshes.
     */
    public fun mixes(frameIntervalNanos: Long, refreshIntervalNanos: Long): Boolean {
        if (frameIntervalNanos <= 0 || refreshIntervalNanos <= 0) return false
        if (frameIntervalNanos < refreshIntervalNanos) return false
        val ratio = frameIntervalNanos.toDouble() / refreshIntervalNanos
        val whole = ratio.roundToLong()
        return abs(ratio - whole) > WHOLE_MULTIPLE_TOLERANCE * whole
    }
}
