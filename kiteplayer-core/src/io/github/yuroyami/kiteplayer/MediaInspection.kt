package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.inspectMedia
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import kotlin.time.Duration

/**
 * What a file says about itself, read without playing it.
 *
 * A library screen wants the length, the tracks and the chapters of a thousand files and wants to
 * play none of them. This is the answer to that question, and it holds exactly the fields
 * [KitePlayer.open] would have published, so a caller can show the same thing either way.
 */
public class MediaInspection(
    /** Null when the container declares none, for example a live stream. */
    public val duration: Duration?,
    public val tracks: Tracks,
    /** The container's own tags: `title`, `artist`, and whatever else it wrote. */
    public val metadata: Map<String, String>,
    public val chapters: List<Chapter>,
    public val seekable: Boolean,
    /** What the container claims its overall bit rate is, in bits per second. */
    public val containerBitrateBps: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaInspection) return false
        return duration == other.duration &&
            tracks == other.tracks &&
            metadata == other.metadata &&
            chapters == other.chapters &&
            seekable == other.seekable &&
            containerBitrateBps == other.containerBitrateBps
    }

    override fun hashCode(): Int {
        var result = duration.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + metadata.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + seekable.hashCode()
        result = 31 * result + containerBitrateBps.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaInspection(duration=$duration, tracks=$tracks, metadata=$metadata, " +
            "chapters=$chapters, seekable=$seekable, containerBitrateBps=$containerBitrateBps)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        duration: Duration? = this.duration,
        tracks: Tracks = this.tracks,
        metadata: Map<String, String> = this.metadata,
        chapters: List<Chapter> = this.chapters,
        seekable: Boolean = this.seekable,
        containerBitrateBps: Long? = this.containerBitrateBps,
    ): MediaInspection = MediaInspection(
        duration = duration,
        tracks = tracks,
        metadata = metadata,
        chapters = chapters,
        seekable = seekable,
        containerBitrateBps = containerBitrateBps,
    )
}

/**
 * Reads what [KitePlayer.open] would publish about [media], through [backend] alone.
 *
 * No player, no output device, no clock. A library screen listing a thousand files wants the
 * length and the tracks of every one of them and wants to play none, and building a player for
 * that would ask a device for an audio route it is never going to use.
 *
 * The session it makes to read the container is closed before this returns, and the reading runs
 * off the caller's thread. It resolves no reader: an item without its own `io` reaches [backend]
 * by its URI alone, so an https item needs a reader of its own here. [KitePlayer.inspect] resolves
 * the reader the way [KitePlayer.open] does.
 *
 * @throws PlaybackException when the media cannot be reached or is not media.
 */
@Throws(Exception::class)
public suspend fun inspect(media: MediaItem, backend: MediaBackend): MediaInspection =
    inspectMedia(backend, media)
