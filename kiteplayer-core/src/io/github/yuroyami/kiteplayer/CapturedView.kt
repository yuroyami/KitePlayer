package io.github.yuroyami.kiteplayer

/**
 * How the screen showed a picture that [KitePlayer.captureView] took (#1658). `toRgba`, `encode` and `encodeImage` of
 * `kiteplayer-ffmpeg` draw it so. An app that draws [CapturedFrame]'s planes itself reads here what to do with them.
 */
public class CapturedView internal constructor(
    /** The width of the drawn view, in pixels. */
    public val width: Int,
    /** The height of the drawn view, in pixels. */
    public val height: Int,
    /** How the picture covers the sphere, or null when it shows flat: no 360 degree video, or [SphericalView.projected] is off. */
    public val projection: VideoProjection?,
    /** Where the viewer looked. It says nothing when [projection] is null. */
    public val sphericalView: SphericalView,
    /** How a flat picture was fitted. */
    public val scale: VideoScale,
    /**
     * The aspect, the zoom and the pan of a flat picture. Its turn and its mirrors are already in
     * [CapturedFrame.rotationDegrees] and [CapturedFrame.mirrored].
     */
    public val transform: VideoTransform,
    /** The picture controls. */
    public val adjustments: VideoAdjustments,
) {
    override fun toString(): String =
        "CapturedView(${width}x$height, projection=$projection, sphericalView=$sphericalView, scale=$scale, transform=$transform, adjustments=$adjustments)"
}
