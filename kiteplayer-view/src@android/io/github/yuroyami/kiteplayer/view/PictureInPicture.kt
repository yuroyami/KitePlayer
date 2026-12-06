package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.math.abs
import kotlin.math.roundToInt

/** A width to height ratio as the integer pair `android.util.Rational` wants. */
internal data class PipAspect(val numerator: Int, val denominator: Int)

/**
 * The aspect a picture-in-picture window should ask for, from the player's shown aspect (#936):
 * the smallest whole pair within one part in ten thousand of it, clamped to the widest and tallest
 * the OS accepts (2.39:1 either way). No aspect yet answers 16:9 rather than throwing at the
 * moment the viewer is leaving the app.
 */
internal fun pictureInPictureAspect(shownAspect: Float?): PipAspect {
    if (shownAspect == null || !shownAspect.isFinite() || shownAspect <= 0f) return PipAspect(16, 9)
    // The limits as the OS states them: no wider than 2.39:1, no taller than 1:2.39.
    if (shownAspect > 2.39f) return PipAspect(239, 100)
    if (shownAspect < 1f / 2.39f) return PipAspect(100, 239)
    var denominator = 1
    while (denominator < 10_000) {
        val numerator = (shownAspect * denominator).roundToInt()
        if (abs(numerator.toFloat() / denominator - shownAspect) <= shownAspect * 1e-4f) break
        denominator++
    }
    val numerator = (shownAspect * denominator).roundToInt()
    val divisor = gcd(numerator, denominator)
    return PipAspect(numerator / divisor, denominator / divisor)
}

private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

/** The two things picture-in-picture parameters carry that this view can work out. */
internal data class PipUpdate(val aspect: PipAspect, val autoEnter: Boolean)

/**
 * Decides when fresh parameters are worth pushing.
 *
 * Auto-enter is why this exists. The OS reads it from the parameters it was last given rather than
 * watching the player, so parameters built once while paused leave auto-enter off for the whole
 * session. Anything that moves the aspect or the play state has to be pushed again.
 */
internal class PipUpdatePump(private val autoEnterWhilePlaying: Boolean) {
    private var last: PipUpdate? = null

    /** The update to push, or null when nothing a window would notice has changed. */
    fun next(shownAspect: Float?, status: PlaybackStatus): PipUpdate? {
        val update = PipUpdate(
            aspect = pictureInPictureAspect(shownAspect),
            autoEnter = autoEnterWhilePlaying && status == PlaybackStatus.Playing,
        )
        if (update == last) return null
        last = update
        return update
    }
}
