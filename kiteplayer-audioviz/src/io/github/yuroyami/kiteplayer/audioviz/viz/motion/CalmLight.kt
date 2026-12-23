package io.github.yuroyami.kiteplayer.audioviz.viz.motion

import io.github.yuroyami.kiteplayer.audioviz.viz.GuardedLight
import kotlin.math.pow

/**
 * The shared light of a drawing whose picture already carries the music's past, such as rings or
 * strips that travel (#1456).
 *
 * Such a picture shows each note again as it passes a place. A light that also dips between the
 * notes adds a second flash there for every note. So this light rises at once with the music and
 * comes down slowly: in 0.3 seconds it falls by less than the step of a flash.
 */
internal class CalmLight {
    private var linear = Float.NaN

    /** The encoded light to show when the music asks for [wanted], [deltaSeconds] after the last. */
    fun next(wanted: Float, deltaSeconds: Float): Float {
        val asked = wanted.coerceIn(0f, 1f).pow(GuardedLight.GAMMA)
        val passed = if (deltaSeconds.isFinite() && deltaSeconds > 0f) deltaSeconds else 0f
        linear = if (linear.isNaN()) asked else maxOf(asked, linear - FALL * passed)
        return linear.pow(1f / GuardedLight.GAMMA)
    }

    fun reset() {
        linear = Float.NaN
    }

    private companion object {
        /** How much linear light may go in a second: 0.09 in 0.3 seconds, inside the policy's step of 0.10. */
        const val FALL = 0.3f
    }
}
