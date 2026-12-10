package io.github.yuroyami.kiteplayer

/**
 * What the player shows of a stereo 3D video, one whose pictures hold the views of two eyes (#697).
 * Set with [KitePlayer.setStereo3dMode] and published as [PlayerSnapshot.stereo3dMode]. A video
 * whose track has no [TrackInfo.stereo3d] is drawn as it is stored, whatever the mode.
 *
 * The one-eye modes cut the picture to that eye's half before it is fitted, zoomed or mapped onto
 * the sphere of a 360 degree video, so they need nothing of the renderer. They cut only a
 * [Stereo3dArrangement.SideBySide] or [Stereo3dArrangement.TopBottom] picture: a
 * [Stereo3dArrangement.MultiView] stream already decodes as one eye, and an
 * [Stereo3dArrangement.Other] packing is drawn as stored.
 */
public enum class Stereo3dMode {
    /** One eye, the one the file names as its primary, or the left one when it names neither. The default. */
    PrimaryEye,

    /** The left eye's view. */
    LeftEye,

    /** The right eye's view. */
    RightEye,

    /** The whole picture as the file stores it, both views side by side or one above the other. */
    AsStored,

    /**
     * Both views in one picture for red and cyan glasses, the left eye's in red and the right eye's
     * in cyan. A renderer draws it when its [io.github.yuroyami.kiteplayer.spi.VideoRenderer.drawsAnaglyph]
     * is true. On any other renderer the player shows [PrimaryEye] instead and warns
     * [PlaybackWarning.Stereo3dModeUnavailable].
     */
    Anaglyph,
}

/**
 * How a video track's pictures hold the views of two eyes, as its file states it (#697): in MP4 or
 * MOV through the stereoscopic video box or Apple's video extension box, in Matroska through the
 * track's `StereoMode`. [TrackInfo.stereo3d] is this for a stereo 3D video and null for one with a
 * single view.
 *
 * A plain class, because a later player can describe more of a stereo camera here, such as the
 * distance between its lenses or the depth its screen plane sits at, for output to a headset.
 */
public class Stereo3dLayout(
    /** How the two views are packed into each picture. */
    public val arrangement: Stereo3dArrangement,
    /**
     * True when the views are the other way round from what [arrangement] says: the left eye's view
     * is in the right half, or in the bottom half.
     */
    public val inverted: Boolean = false,
    /** The eye whose view to show in 2D, as the file names it, or null when it names neither. */
    public val primaryEye: StereoEye? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Stereo3dLayout) return false
        return arrangement == other.arrangement &&
            inverted == other.inverted &&
            primaryEye == other.primaryEye
    }

    override fun hashCode(): Int {
        var result = arrangement.hashCode()
        result = 31 * result + inverted.hashCode()
        result = 31 * result + primaryEye.hashCode()
        return result
    }

    override fun toString(): String =
        "Stereo3dLayout(arrangement=$arrangement, inverted=$inverted, primaryEye=$primaryEye)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        arrangement: Stereo3dArrangement = this.arrangement,
        inverted: Boolean = this.inverted,
        primaryEye: StereoEye? = this.primaryEye,
    ): Stereo3dLayout = Stereo3dLayout(
        arrangement = arrangement,
        inverted = inverted,
        primaryEye = primaryEye,
    )
}

/** How a stereo 3D video packs its two views into each picture (#697). See [Stereo3dLayout]. */
public enum class Stereo3dArrangement {
    /** The left eye's view in the left half and the right eye's in the right half. */
    SideBySide,

    /** The left eye's view in the top half and the right eye's in the bottom half. */
    TopBottom,

    /**
     * Each eye's view as a picture of its own, as in MV-HEVC, the format of Apple's spatial video.
     * The player decodes the first view only, so it shows one eye whatever the mode.
     */
    MultiView,

    /**
     * Another packing, such as alternate rows, columns or a checkerboard, or one the file does not
     * name. Drawn as stored.
     */
    Other,
}

/** One eye of a stereo 3D video (#697). */
public enum class StereoEye { Left, Right }
