package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Stereo3dArrangement
import io.github.yuroyami.kiteplayer.Stereo3dLayout
import io.github.yuroyami.kiteplayer.Stereo3dMode
import io.github.yuroyami.kiteplayer.StereoEye
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize

/** True for a layout whose eyes are halves of each picture, the only ones the player cuts or blends (#697). */
internal val Stereo3dLayout?.isHalves: Boolean
    get() = this != null && (arrangement == Stereo3dArrangement.SideBySide || arrangement == Stereo3dArrangement.TopBottom)

/**
 * The layout a renderer draws as an anaglyph under [mode], or null when it draws the picture as it
 * comes: only under [Stereo3dMode.Anaglyph], on a renderer that [drawsAnaglyph], for a stream whose
 * eyes are halves of each picture (#697).
 */
internal fun PlayerStreamInfo.anaglyphLayout(mode: Stereo3dMode, drawsAnaglyph: Boolean): Stereo3dLayout? =
    stereo3d?.takeIf { mode == Stereo3dMode.Anaglyph && drawsAnaglyph && it.isHalves }

/**
 * This stream as the engine hands it to a video decoder under [mode] (#697): its layout naming the
 * eye to show as its primary one, which the decoder cuts each frame to through
 * [io.github.yuroyami.kiteplayer.spi.frameCrop], or no layout when the whole picture is drawn, as
 * stored or as an anaglyph. A stream whose eyes are not halves of each picture is handed on with no
 * layout, so nothing is cut.
 */
internal fun PlayerStreamInfo.forDecoding(mode: Stereo3dMode, drawsAnaglyph: Boolean): PlayerStreamInfo {
    val layout = stereo3d ?: return this
    if (!layout.isHalves) return copy(stereo3d = null)
    if (mode == Stereo3dMode.AsStored || anaglyphLayout(mode, drawsAnaglyph) != null) return copy(stereo3d = null)
    val eye = when (mode) {
        Stereo3dMode.LeftEye -> StereoEye.Left
        Stereo3dMode.RightEye -> StereoEye.Right
        else -> layout.primaryEye ?: StereoEye.Left
    }
    return copy(stereo3d = layout.copy(primaryEye = eye))
}

/** What the decoder of [stream] cuts under [mode], as an equality key: the eye's layout, or null for the whole picture. */
internal fun decodedCut(stream: PlayerStreamInfo, mode: Stereo3dMode, drawsAnaglyph: Boolean): Stereo3dLayout? =
    stream.forDecoding(mode, drawsAnaglyph).stereo3d

/**
 * The size of what a frame of [presented] size shows of this stream under [mode] (#697): the frame
 * less the container's crop and, for one eye, less the other half. [presented] is a frame's own
 * size, which already carries the stretch of a half packed eye.
 */
internal fun PlayerStreamInfo.shownOfFrame(presented: VideoSize, mode: Stereo3dMode, drawsAnaglyph: Boolean): VideoSize =
    presented.cropped(forDecoding(mode, drawsAnaglyph).frameCrop(presented))

/**
 * The size the stream shows under [mode] before any frame says otherwise (#697): its stored
 * [PlayerStreamInfo.videoSize] cut and stretched as the decoder will, or null with no size.
 */
internal fun PlayerStreamInfo.shownOfStream(mode: Stereo3dMode, drawsAnaglyph: Boolean): VideoSize? {
    val stored = videoSize ?: return null
    val cut = forDecoding(mode, drawsAnaglyph)
    return cut.frameSize(stored).cropped(cut.frameCrop(stored))
}
