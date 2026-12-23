package io.github.yuroyami.kiteplayer

/**
 * How a 360 degree video's pictures cover the sphere around the viewer, as its file states it
 * (#460): in Google's spherical video boxes or Apple's video extension box in MP4 or MOV, or in a
 * Matroska track's `Projection` element. [TrackInfo.projection] is this for a 360 degree video and
 * null for a flat one.
 *
 * The pose turns the sphere so the view starts where the file asks, and a viewer's
 * [SphericalView] turns the view from there.
 */
public class VideoProjection(
    /** The shape the picture takes on the sphere. */
    public val kind: ProjectionKind,
    /** The pose's yaw, in degrees: a positive yaw puts the picture's front to the right of where the view starts. */
    public val yaw: Double = 0.0,
    /** The pose's pitch, in degrees: a positive pitch puts the picture's front above where the view starts. */
    public val pitch: Double = 0.0,
    /** The pose's roll, in degrees: a positive roll tilts the picture clockwise. */
    public val roll: Double = 0.0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoProjection) return false
        return kind == other.kind &&
            yaw.compareTo(other.yaw) == 0 &&
            pitch.compareTo(other.pitch) == 0 &&
            roll.compareTo(other.roll) == 0
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + yaw.hashCode()
        result = 31 * result + pitch.hashCode()
        result = 31 * result + roll.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoProjection(kind=$kind, yaw=$yaw, pitch=$pitch, roll=$roll)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        kind: ProjectionKind = this.kind,
        yaw: Double = this.yaw,
        pitch: Double = this.pitch,
        roll: Double = this.roll,
    ): VideoProjection = VideoProjection(
        kind = kind,
        yaw = yaw,
        pitch = pitch,
        roll = roll,
    )
}

/** The shape a 360 degree video's picture takes on the sphere (#460). See [VideoProjection]. */
public sealed interface ProjectionKind {
    /**
     * The whole sphere: longitude runs across the width, from 180 degrees left of the front at the
     * left edge to 180 degrees right of it at the right edge, and latitude down the height, from
     * straight up at the top to straight down at the bottom.
     */
    public data object Equirectangular : ProjectionKind

    /**
     * A part of an [ProjectionKind.Equirectangular] picture. Each bound is the share of the whole
     * picture that lies beyond this part's edge on that side, from 0 to 1, so a tile of the middle
     * half of the width and the whole height has a [left] and a [right] of 0.25 and a [top] and a
     * [bottom] of 0.
     */
    public data class EquirectangularTile(
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
    ) : ProjectionKind

    /** Six cube faces in one picture, with [padding] pixels at each face's edges. */
    public data class Cubemap(val padding: Int) : ProjectionKind

    /**
     * A projection with no shape of its own here, by its [name] as FFmpeg gives it: "half
     * equirectangular", "fisheye" or "parametric immersive", Apple's.
     */
    public data class Other(val name: String) : ProjectionKind
}

/**
 * Where the viewer looks into a 360 degree video, and how wide the view is (#460). Set with
 * [KitePlayer.setSphericalView] and published as [PlayerSnapshot.sphericalView]. A flat video
 * ignores it.
 */
public class SphericalView @Throws(IllegalArgumentException::class) constructor(
    /** Degrees to the right of where the file starts the view. Any value: a whole turn is 360. */
    public val yaw: Float = 0f,
    /** Degrees up, from -90, straight down, to 90, straight up. */
    public val pitch: Float = 0f,
    /** Degrees the view is turned clockwise, as a phone held at an angle turns it. */
    public val roll: Float = 0f,
    /** The angle the view spans across its shorter side, from 30 to 120 degrees. */
    public val fieldOfView: Float = 80f,
    /** False draws the whole picture flat, as for a video that is not 360. */
    public val projected: Boolean = true,
) {
    init {
        require(yaw.isFinite()) { "yaw must be finite, was ${yaw}" }
        require(pitch.isFinite() && pitch in -90f..90f) { "pitch must be within -90..90, was ${pitch}" }
        require(roll.isFinite()) { "roll must be finite, was ${roll}" }
        require(fieldOfView.isFinite() && fieldOfView in 30f..120f) {
            "fieldOfView must be within 30..120, was ${fieldOfView}"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SphericalView) return false
        return yaw.compareTo(other.yaw) == 0 &&
            pitch.compareTo(other.pitch) == 0 &&
            roll.compareTo(other.roll) == 0 &&
            fieldOfView.compareTo(other.fieldOfView) == 0 &&
            projected == other.projected
    }

    override fun hashCode(): Int {
        var result = yaw.hashCode()
        result = 31 * result + pitch.hashCode()
        result = 31 * result + roll.hashCode()
        result = 31 * result + fieldOfView.hashCode()
        result = 31 * result + projected.hashCode()
        return result
    }

    override fun toString(): String =
        "SphericalView(yaw=$yaw, pitch=$pitch, roll=$roll, fieldOfView=$fieldOfView, " +
            "projected=$projected)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        yaw: Float = this.yaw,
        pitch: Float = this.pitch,
        roll: Float = this.roll,
        fieldOfView: Float = this.fieldOfView,
        projected: Boolean = this.projected,
    ): SphericalView = SphericalView(
        yaw = yaw,
        pitch = pitch,
        roll = roll,
        fieldOfView = fieldOfView,
        projected = projected,
    )
}
