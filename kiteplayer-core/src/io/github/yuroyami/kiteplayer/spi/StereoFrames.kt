package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Stereo3dArrangement
import io.github.yuroyami.kiteplayer.StereoEye
import io.github.yuroyami.kiteplayer.VideoSize

/**
 * The crop a decoder hands out with a frame of [stored] size from this stream (#497, #697): the
 * container's [PlayerStreamInfo.crop] when it fits, and then, for a side by side or top and bottom
 * [PlayerStreamInfo.stereo3d], the half of what is left that holds the eye its
 * [io.github.yuroyami.kiteplayer.Stereo3dLayout.primaryEye] names, or the left eye's when it names
 * neither, swapped when the layout is inverted. Null when nothing is cut.
 *
 * The engine hands a video decoder a copy of the stream whose layout names the eye the viewer
 * chose, or no layout when the whole picture is to be drawn, so a decoder that takes each frame's
 * crop from here shows one eye under [io.github.yuroyami.kiteplayer.Stereo3dMode] with no work of
 * its own. It works from each frame's own size, so a stream that changes size as it plays is cut
 * right at every size.
 */
public fun PlayerStreamInfo.frameCrop(stored: VideoSize): PictureCrop? {
    val container = crop?.takeIf { !it.isEmpty && it.fits(stored.width, stored.height) }
    val base = container ?: PictureCrop()
    val layout = stereo3d ?: return container
    val secondHalf = (layout.primaryEye == StereoEye.Right) != layout.inverted
    return when (layout.arrangement) {
        Stereo3dArrangement.SideBySide -> {
            val width = stored.width - base.left - base.right
            val dropped = width - width / 2
            when {
                width / 2 == 0 -> container
                secondHalf -> base.copy(left = base.left + dropped)
                else -> base.copy(right = base.right + dropped)
            }
        }
        Stereo3dArrangement.TopBottom -> {
            val height = stored.height - base.top - base.bottom
            val dropped = height - height / 2
            when {
                height / 2 == 0 -> container
                secondHalf -> base.copy(top = base.top + dropped)
                else -> base.copy(bottom = base.bottom + dropped)
            }
        }
        Stereo3dArrangement.MultiView, Stereo3dArrangement.Other -> container
    }
}

/**
 * [stored] as a decoder hands it out with each frame of this stream (#697): itself, or, when
 * [frameCrop] cuts one eye that was packed at half its size, the same size with its pixel aspect
 * stretched back, twice as wide for side by side and twice as tall for top and bottom, so the eye
 * shows at the aspect it was filmed at.
 *
 * A file does not say whether its views are packed at half size, so this reads the shape of the
 * whole picture after the container's crop: side by side is half packed when the picture is
 * narrower than 2.5 times its height, as a 16:9 picture of two squeezed 16:9 views is and a 32:9
 * picture of two whole ones is not, and top and bottom is half packed when the picture is wider
 * than 1.5 times its height.
 */
public fun PlayerStreamInfo.frameSize(stored: VideoSize): VideoSize {
    val layout = stereo3d ?: return stored
    // A pixel aspect that is not a positive ratio says "unknown", which is square.
    val square = stored.pixelAspectNumerator <= 0 || stored.pixelAspectDenominator <= 0
    val pixels = if (square) stored.copy(pixelAspectNumerator = 1, pixelAspectDenominator = 1) else stored
    val visible = pixels.cropped(crop)
    if (visible.height <= 0) return stored
    val aspect = visible.displayAspect
    return when (layout.arrangement) {
        Stereo3dArrangement.SideBySide -> {
            val numerator = visible.pixelAspectNumerator.toLong() * 2
            if (aspect >= SIDE_BY_SIDE_FULL_ASPECT || visible.width / 2 == 0 || numerator > Int.MAX_VALUE) {
                stored
            } else {
                pixels.copy(pixelAspectNumerator = numerator.toInt())
            }
        }
        Stereo3dArrangement.TopBottom -> {
            val denominator = visible.pixelAspectDenominator.toLong() * 2
            if (aspect <= TOP_BOTTOM_FULL_ASPECT || visible.height / 2 == 0 || denominator > Int.MAX_VALUE) {
                stored
            } else {
                pixels.copy(pixelAspectDenominator = denominator.toInt())
            }
        }
        Stereo3dArrangement.MultiView, Stereo3dArrangement.Other -> stored
    }
}

/** A side by side picture at least this many times wider than tall holds two views at their own size. */
private const val SIDE_BY_SIDE_FULL_ASPECT: Float = 2.5f

/** A top and bottom picture at most this many times wider than tall holds two views at their own size. */
private const val TOP_BOTTOM_FULL_ASPECT: Float = 1.5f
