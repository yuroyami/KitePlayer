package io.github.yuroyami.kiteplayer

/**
 * One version of the media at another quality, such as one variant of an HLS master playlist.
 * [Tracks.variants] lists them, and [KitePlayer.selectVariant] plays one of them.
 */
public class StreamVariant(
    /** The variant's place in its master playlist, counting from 0. [KitePlayer.selectVariant] takes it. */
    public val index: Int,
    /** The peak bitrate, in bits per second. */
    public val bitrate: Long,
    /** The picture width in pixels, or null when the variant does not state its size. */
    public val width: Int? = null,
    /** The picture height in pixels, or null when the variant does not state its size. */
    public val height: Int? = null,
    /** The highest frame rate, or null when the variant does not state it. */
    public val frameRate: Double? = null,
    /** The codecs in RFC 6381 form, such as `avc1.64001f,mp4a.40.2`, or null when not stated. */
    public val codecs: String? = null,
    /** True for a PQ or HLG picture, as the playlist or the manifest states it (#447). */
    public val hdr: Boolean = false,
    /**
     * The codecs that a decoder of [codecs] may also use, with the brands they fit, such as `dvh1.08.07/db4h` for
     * Dolby Vision on top of HDR, or null when not stated. HLS calls them `SUPPLEMENTAL-CODECS` (#1709).
     */
    public val supplementalCodecs: String? = null,
    /**
     * How much the service wants this variant to play, a larger number more, or null when not stated. When every variant
     * of an HLS stream has one, it decides among those that fit the screen and the network, in place of [bitrate] (#1709).
     */
    public val score: Double? = null,
    /** The layout a 3D or a 360 degree picture needs, as HLS writes it, such as `CH-STEREO/PROJ-HEQU`, or null (#1709). */
    public val videoLayout: String? = null,
    /** The [CameraAngle.index] of the camera it shows, or null when the stream has only one (#1592). */
    public val angle: Int? = null,
) {
    /** True when [videoLayout] states a picture for each eye. */
    public val isStereo3d: Boolean get() = "CH-STEREO" in layoutWords

    /** How many degrees around the viewer [videoLayout] states, 360 or 180, or null for a flat picture. */
    public val degrees: Int? get() = if ("PROJ-EQUI" in layoutWords) 360 else if ("PROJ-HEQU" in layoutWords) 180 else null

    private val layoutWords get() = videoLayout.orEmpty().split(',', '/').map { it.trim() }

    @Deprecated("Use the constructor with supplementalCodecs", level = DeprecationLevel.HIDDEN)
    public constructor(
        index: Int,
        bitrate: Long,
        width: Int? = null,
        height: Int? = null,
        frameRate: Double? = null,
        codecs: String? = null,
        hdr: Boolean = false,
    ) : this(index, bitrate, width, height, frameRate, codecs, hdr, supplementalCodecs = null)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamVariant) return false
        return index == other.index &&
            bitrate == other.bitrate &&
            width == other.width &&
            height == other.height &&
            frameRate == other.frameRate &&
            codecs == other.codecs &&
            hdr == other.hdr &&
            supplementalCodecs == other.supplementalCodecs &&
            score == other.score &&
            videoLayout == other.videoLayout &&
            angle == other.angle
    }

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + bitrate.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + frameRate.hashCode()
        result = 31 * result + codecs.hashCode()
        result = 31 * result + hdr.hashCode()
        result = 31 * result + supplementalCodecs.hashCode()
        result = 31 * result + score.hashCode()
        result = 31 * result + videoLayout.hashCode()
        result = 31 * result + angle.hashCode()
        return result
    }

    override fun toString(): String =
        "StreamVariant(index=$index, bitrate=$bitrate, width=$width, height=$height, " +
            "frameRate=$frameRate, codecs=$codecs, hdr=$hdr, supplementalCodecs=$supplementalCodecs, " +
            "score=$score, videoLayout=$videoLayout, angle=$angle)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        bitrate: Long = this.bitrate,
        width: Int? = this.width,
        height: Int? = this.height,
        frameRate: Double? = this.frameRate,
        codecs: String? = this.codecs,
        hdr: Boolean = this.hdr,
        supplementalCodecs: String? = this.supplementalCodecs,
        score: Double? = this.score,
        videoLayout: String? = this.videoLayout,
        angle: Int? = this.angle,
    ): StreamVariant = StreamVariant(
        index = index,
        bitrate = bitrate,
        width = width,
        height = height,
        frameRate = frameRate,
        codecs = codecs,
        hdr = hdr,
        supplementalCodecs = supplementalCodecs,
        score = score,
        videoLayout = videoLayout,
        angle = angle,
    )

    @Deprecated("Use the copy with supplementalCodecs", level = DeprecationLevel.HIDDEN)
    public fun copy(
        index: Int = this.index,
        bitrate: Long = this.bitrate,
        width: Int? = this.width,
        height: Int? = this.height,
        frameRate: Double? = this.frameRate,
        codecs: String? = this.codecs,
        hdr: Boolean = this.hdr,
    ): StreamVariant = copy(index, bitrate, width, height, frameRate, codecs, hdr, supplementalCodecs = this.supplementalCodecs)
}
