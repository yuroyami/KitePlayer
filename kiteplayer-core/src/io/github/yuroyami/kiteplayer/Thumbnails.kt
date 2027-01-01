package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri
import kotlin.time.Duration

/**
 * The pictures a stream carries for a seek bar's preview (#433): a DASH adaptation set of
 * thumbnail tiles, an HLS image playlist, or a WebVTT or BIF thumbnail file the item names in
 * [MediaItem.thumbnails], or else pictures made from the film ([MediaItem.thumbnailsFromVideo]).
 * Each image is a grid of tiles, one tile for each stretch of time.
 * [Tracks.thumbnails] lists the set, and [KitePlayer.thumbnailAt] gives the tile for a position.
 */
public class ThumbnailSet(
    /** A tile's width in pixels, or null when the stream does not state it. */
    public val width: Int? = null,
    /** A tile's height in pixels, or null when the stream does not state it. */
    public val height: Int? = null,
    /** How much of the item one tile stands for, or null when the tiles are not evenly spaced. */
    public val interval: Duration? = null,
) {
    /** [interval] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val intervalMillis: Long? get() = interval?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ThumbnailSet) return false
        return width == other.width &&
            height == other.height &&
            interval == other.interval
    }

    override fun hashCode(): Int {
        var result = width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + interval.hashCode()
        return result
    }

    override fun toString(): String =
        "ThumbnailSet(width=$width, height=$height, interval=$interval)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        width: Int? = this.width,
        height: Int? = this.height,
        interval: Duration? = this.interval,
    ): ThumbnailSet = ThumbnailSet(
        width = width,
        height = height,
        interval = interval,
    )
}

/**
 * The seek bar picture for a stretch of the item (#433): the region of [image] at [x], [y], [width]
 * by [height] pixels, which stands for the item from [start] up to [end]. [image] is the whole grid
 * image as the stream serves it, a JPEG, PNG or WebP that [mimeType] names when the stream says,
 * so the application decodes it with its platform's image decoder and draws that region. A region
 * of 0, 0 and a zero size stands for the whole image, for a stream that does not cut its images
 * into tiles.
 */
public class StreamThumbnail(
    public val image: ByteArray,
    public val mimeType: String?,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val start: Duration,
    public val end: Duration,
) {
    /** True when the region is the whole image. */
    public val isWholeImage: Boolean get() = width == 0 && height == 0

    override fun toString(): String =
        "StreamThumbnail(${image.size} bytes of ${mimeType ?: "an image"}, ${width}x$height at $x,$y, $start..$end)"
}

/**
 * A WebVTT thumbnail file for an item (#433), as many web players publish: each cue's text names
 * an image, relative to the file, and a region of it, `sprite.jpg#xywh=0,0,160,90`, for the cue's
 * time. [uri] is where the file is, and [io], when set, reads it instead, as
 * [SubtitleSource.io] does. The images are read through the file's own reader, or else the
 * player's network, with the item's headers for an image on the item's own server.
 *
 * [uri] can also be a BIF file, the format of Roku and Plex (#1712), which is known by its first bytes. Its index is
 * read first and each picture only when it is asked for, so [io] must be [seekable][MediaIo.seekable] for one.
 */
public class ThumbnailSource(
    public val uri: String,
    public val io: MediaIoFactory? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ThumbnailSource) return false
        return uri == other.uri &&
            io == other.io
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + io.hashCode()
        return result
    }

    override fun toString(): String =
        "ThumbnailSource(uri=${redactUri(uri)}, io=$io)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        io: MediaIoFactory? = this.io,
    ): ThumbnailSource = ThumbnailSource(
        uri = uri,
        io = io,
    )
}
