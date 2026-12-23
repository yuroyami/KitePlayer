package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.VideoFrame

/**
 * The viewer's framing controls, on top of [VideoScale]: force a display aspect the container
 * did not declare (mpv's `video-aspect-override`), magnify (mpv's `video-zoom`), and pan the
 * magnified picture (mpv's `video-pan-x`/`-y`). The engine owns the value and every renderer is
 * told it, the same delivery law as [VideoScale] and [VideoAdjustments]; the renderers fold it
 * into the same one-pass geometry that letterboxes, so it costs nothing per frame.
 *
 * Order, applied by the geometry: the aspect override reshapes the content, the scale mode fits
 * that shape to the viewport, the zoom scales the fitted rectangle about its centre, and the pan
 * then moves it by a fraction of its own drawn size. Pixel aspect and rotation are folded in
 * before all four, as always.
 *
 * It also turns and mirrors the picture (#428), on top of what the file asks for, as mpv's
 * `video-rotate` and VLC's transform do: for a phone clip filmed sideways with no rotation tag, a
 * webcam that recorded mirrored, or a screen mounted on its side. The mirrors apply to the picture
 * as the file shows it, and the turn after them. Every renderer folds the result into the turn it
 * already draws, through [orient], so it costs nothing per frame and keeps hardware decoding, and
 * everything that follows the picture's shape follows it.
 */
public class VideoTransform @Throws(IllegalArgumentException::class) constructor(
    /**
     * The display aspect (width over height) to present the picture at, replacing the
     * container's own, or null to trust the container. The classic use is a DVD rip that
     * stored 4:3 pixels and lost its 16:9 flag.
     */
    public val aspectOverride: Float? = null,
    /** Magnification of the fitted picture about its centre. 1 is none. */
    public val zoom: Float = 1f,
    /** Horizontal shift as a fraction of the drawn width, positive right. 0 is centred. */
    public val panX: Float = 0f,
    /** Vertical shift as a fraction of the drawn height, positive down. 0 is centred. */
    public val panY: Float = 0f,
    /** A clockwise turn of the picture, after the file's own: 0, 90, 180 or 270 degrees. */
    public val rotationDegrees: Int = 0,
    /** Mirrors the picture left to right, as the file shows it. */
    public val mirrorHorizontal: Boolean = false,
    /** Mirrors the picture top to bottom, as the file shows it. */
    public val mirrorVertical: Boolean = false,
) {
    init {
        val aspect = aspectOverride
        require(aspect == null || (aspect.isFinite() && aspect in 0.1f..10f)) {
            "aspectOverride must be within 0.1..10 or null, was $aspect"
        }
        require(zoom.isFinite() && zoom in 0.25f..4f) {
            "zoom must be within 0.25..4, was ${zoom}"
        }
        require(panX.isFinite() && panX in -1f..1f) { "panX must be within -1..1, was ${panX}" }
        require(panY.isFinite() && panY in -1f..1f) { "panY must be within -1..1, was ${panY}" }
        require(rotationDegrees in setOf(0, 90, 180, 270)) {
            "rotationDegrees must be 0, 90, 180 or 270, was ${rotationDegrees}"
        }
    }

    /** True for the neutral value, which keeps every geometry on its untouched fast path. */
    public val isIdentity: Boolean
        get() = aspectOverride == null && zoom == 1f && panX == 0f && panY == 0f && !turnsOrMirrors

    /** True when this turns or mirrors the picture at all. */
    public val turnsOrMirrors: Boolean
        get() = rotationDegrees != 0 || mirrorHorizontal || mirrorVertical

    /**
     * How a picture whose file asks for [rotationDegrees] and [mirrored] is drawn under this
     * transform: as one mirror and one turn, the form every renderer draws a frame's own in (#428).
     * A turn that is not a quarter turn counts as none, as a renderer draws it.
     */
    public fun orient(rotationDegrees: Int, mirrored: Boolean): PictureOrientation {
        val own = ((rotationDegrees % 360) + 360) % 360
        var turn = if (own % 90 == 0) own else 0
        var mirror = mirrored
        // The picture is mirrored first and turned second; a mirror applied after a turn is the
        // same mirror before the opposite turn, which is what the two steps below fold in.
        if (mirrorHorizontal) {
            turn = -turn
            mirror = !mirror
        }
        if (mirrorVertical) {
            // Top to bottom is left to right and a half turn.
            turn = 180 - turn
            mirror = !mirror
        }
        turn += this.rotationDegrees
        return PictureOrientation((((turn % 360) + 360) % 360), mirror)
    }

    /** [orient] for [frame]'s own turn and mirror. */
    public fun orient(frame: VideoFrame): PictureOrientation = orient(frame.rotationDegrees, frame.mirrored)

    /**
     * The aspect of [size] as drawn under this transform, for a picture whose file asks for
     * [rotationDegrees] and [mirrored] (#936). The override is already the aspect after the turn,
     * as every renderer draws it, so only the picture's own aspect is turned. Renderers ignore an
     * override that is not a positive finite number, and so does this.
     */
    internal fun shownAspect(size: VideoSize?, rotationDegrees: Int, mirrored: Boolean): Float? {
        val own = size?.displayAspect?.takeIf { it > 0f } ?: return null
        aspectOverride?.takeIf { it > 0f && it.isFinite() }?.let { return it }
        return if (orient(rotationDegrees, mirrored).isQuarterTurn) 1f / own else own
    }

    public companion object {
        /** The neutral value every player starts at. */
        public val Identity: VideoTransform = VideoTransform()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoTransform) return false
        return aspectOverride == other.aspectOverride &&
            zoom.compareTo(other.zoom) == 0 &&
            panX.compareTo(other.panX) == 0 &&
            panY.compareTo(other.panY) == 0 &&
            rotationDegrees == other.rotationDegrees &&
            mirrorHorizontal == other.mirrorHorizontal &&
            mirrorVertical == other.mirrorVertical
    }

    override fun hashCode(): Int {
        var result = aspectOverride.hashCode()
        result = 31 * result + zoom.hashCode()
        result = 31 * result + panX.hashCode()
        result = 31 * result + panY.hashCode()
        result = 31 * result + rotationDegrees.hashCode()
        result = 31 * result + mirrorHorizontal.hashCode()
        result = 31 * result + mirrorVertical.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoTransform(aspectOverride=$aspectOverride, zoom=$zoom, panX=$panX, panY=$panY, " +
            "rotationDegrees=$rotationDegrees, mirrorHorizontal=$mirrorHorizontal, " +
            "mirrorVertical=$mirrorVertical)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        aspectOverride: Float? = this.aspectOverride,
        zoom: Float = this.zoom,
        panX: Float = this.panX,
        panY: Float = this.panY,
        rotationDegrees: Int = this.rotationDegrees,
        mirrorHorizontal: Boolean = this.mirrorHorizontal,
        mirrorVertical: Boolean = this.mirrorVertical,
    ): VideoTransform = VideoTransform(
        aspectOverride = aspectOverride,
        zoom = zoom,
        panX = panX,
        panY = panY,
        rotationDegrees = rotationDegrees,
        mirrorHorizontal = mirrorHorizontal,
        mirrorVertical = mirrorVertical,
    )
}

/**
 * How a picture is drawn (#428): mirrored left to right first when [mirrored], then turned
 * clockwise by [rotationDegrees], 0, 90, 180 or 270, as [VideoFrame.mirrored] and
 * [VideoFrame.rotationDegrees] describe a frame's own. See [VideoTransform.orient].
 */
public data class PictureOrientation(val rotationDegrees: Int, val mirrored: Boolean) {
    /** True when the turn swaps the picture's width and height. */
    public val isQuarterTurn: Boolean get() = rotationDegrees == 90 || rotationDegrees == 270
}
