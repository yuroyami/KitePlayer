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
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamVariant) return false
        return index == other.index &&
            bitrate == other.bitrate &&
            width == other.width &&
            height == other.height &&
            frameRate == other.frameRate &&
            codecs == other.codecs &&
            hdr == other.hdr
    }

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + bitrate.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + frameRate.hashCode()
        result = 31 * result + codecs.hashCode()
        result = 31 * result + hdr.hashCode()
        return result
    }

    override fun toString(): String =
        "StreamVariant(index=$index, bitrate=$bitrate, width=$width, height=$height, " +
            "frameRate=$frameRate, codecs=$codecs, hdr=$hdr)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        bitrate: Long = this.bitrate,
        width: Int? = this.width,
        height: Int? = this.height,
        frameRate: Double? = this.frameRate,
        codecs: String? = this.codecs,
        hdr: Boolean = this.hdr,
    ): StreamVariant = StreamVariant(
        index = index,
        bitrate = bitrate,
        width = width,
        height = height,
        frameRate = frameRate,
        codecs = codecs,
        hdr = hdr,
    )
}
