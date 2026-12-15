package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.sqrt

/**
 * The projection seam of Silk: how a point of the cloth, in pixels with depth toward the viewer,
 * lands on the screen.
 *
 * The view is fixed and flat, with a slight shear: a point that comes toward the viewer moves up and
 * to the right by [SHEAR_X] and [SHEAR_Y] of its depth. That shear is what lets a fold or a twist of
 * the cloth show as overlapping layers instead of collapsing to a line. It replaces Fluctus's stage,
 * its horizon, its floor shadow and its orbiting camera.
 */
internal class SilkStage {
    /** The screen x of a point at [x] and depth [z]. */
    fun screenX(x: Float, z: Float): Float = x + SHEAR_X * z

    /** The screen y of a point at [y] and depth [z]. */
    fun screenY(y: Float, z: Float): Float = y + SHEAR_Y * z

    /** How squarely a surface with unit normal ([nx], [ny], [nz]) faces the viewer, 0 to 1. */
    fun facing(nx: Float, ny: Float, nz: Float): Float {
        val dot = nx * VIEW_X + ny * VIEW_Y + nz * VIEW_Z
        return if (dot < 0f) -dot else dot
    }

    companion object {
        const val SHEAR_X = 0.25f
        const val SHEAR_Y = -0.42f

        // The direction along which points share a screen position, so the view direction, as a unit vector.
        private val VIEW_LENGTH = sqrt(SHEAR_X * SHEAR_X + SHEAR_Y * SHEAR_Y + 1f)
        val VIEW_X = -SHEAR_X / VIEW_LENGTH
        val VIEW_Y = -SHEAR_Y / VIEW_LENGTH
        val VIEW_Z = 1f / VIEW_LENGTH
    }
}
