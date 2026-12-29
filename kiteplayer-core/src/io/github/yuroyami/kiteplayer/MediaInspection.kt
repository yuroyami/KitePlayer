package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.inspectMedia
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import kotlin.time.Duration

/**
 * What a file says about itself, read without playing it.
 *
 * A library screen wants the length, the tracks and the chapters of a thousand files and wants to
 * play none of them. This is the answer to that question, and it holds the fields
 * [KitePlayer.open] would have published, so a caller can show the same thing either way. The
 * editions of a file are left out, and so is its cover unless the inspection asked for it.
 */
public class MediaInspection(
    /** Null when the container declares none, for example a live stream. */
    public val duration: Duration?,
    /** The tracks. For a stream in runs, those of its first run, as [runs] lists it. */
    public val tracks: Tracks,
    /** The container's own tags: `title`, `artist`, and whatever else it wrote. */
    public val metadata: Map<String, String>,
    /** The chapters. For a stream in runs, those of its first run, as [runs] lists it. */
    public val chapters: List<Chapter>,
    public val seekable: Boolean,
    /** What the container claims its overall bit rate is, in bits per second. */
    public val containerBitrateBps: Long? = null,
    /**
     * The stream runs of a finished stream whose codec changes along it, such as a DASH Period in
     * another codec (#706, #1019), in the order they play, each with its own tracks and chapters
     * on the item's timeline. Empty for media that plays in one open, and for a live stream. With
     * a [MediaItem.clip], the runs the clip spans, cut to it. [tracks] and [chapters] stay the
     * first run's, as they were before runs were listed. A run that cannot be read is left out,
     * and [KitePlayer.inspect] says so with [PlaybackWarning.StreamRunSkipped].
     */
    public val runs: List<InspectedRun> = emptyList(),
    /**
     * The cover picture as the file carries it, the one [KitePlayer.coverArt] holds while the item
     * plays, or null when the file has none or the inspection did not ask for it (#1330).
     */
    public val coverArt: CoverArt? = null,
    /** Which kind of file or stream it is, read from the content, or null when the backend cannot tell (#1776). */
    public val container: MediaContainer? = null,
    /**
     * How many bytes the file has, or null when nothing says so, as with a server that does not state it. An HLS or
     * a DASH stream has none.
     */
    public val sizeBytes: Long? = null,
    /**
     * The songs of an album in one file, by the cue sheet in its tag `CUESHEET` (#1882), each as the item to queue. Empty
     * for every other file. [KitePlayer.openPlaylist] with the address of the file plays them.
     */
    public val songs: List<MediaItem> = emptyList(),
    /**
     * True when [duration] is only a guess from the bit rate, as [PlayerSnapshot.durationIsEstimate] is. An inspection
     * that asks for the exact length finds the real one.
     */
    public val durationIsEstimate: Boolean = false,
) {
    /** The constructor from before [runs], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        duration: Duration?,
        tracks: Tracks,
        metadata: Map<String, String>,
        chapters: List<Chapter>,
        seekable: Boolean,
        containerBitrateBps: Long? = null,
    ) : this(duration, tracks, metadata, chapters, seekable, containerBitrateBps, emptyList())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaInspection) return false
        return duration == other.duration &&
            tracks == other.tracks &&
            metadata == other.metadata &&
            chapters == other.chapters &&
            seekable == other.seekable &&
            containerBitrateBps == other.containerBitrateBps &&
            runs == other.runs &&
            coverArt == other.coverArt &&
            container == other.container &&
            sizeBytes == other.sizeBytes &&
            songs == other.songs &&
            durationIsEstimate == other.durationIsEstimate
    }

    override fun hashCode(): Int {
        var result = duration.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + metadata.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + seekable.hashCode()
        result = 31 * result + containerBitrateBps.hashCode()
        result = 31 * result + runs.hashCode()
        result = 31 * result + coverArt.hashCode()
        result = 31 * result + container.hashCode()
        result = 31 * result + sizeBytes.hashCode()
        result = 31 * result + songs.hashCode()
        result = 31 * result + durationIsEstimate.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaInspection(duration=$duration, tracks=$tracks, metadata=$metadata, " +
            "chapters=$chapters, seekable=$seekable, containerBitrateBps=$containerBitrateBps, runs=$runs, " +
            "coverArt=$coverArt, container=$container, sizeBytes=$sizeBytes, songs=$songs, durationIsEstimate=$durationIsEstimate)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        duration: Duration? = this.duration,
        tracks: Tracks = this.tracks,
        metadata: Map<String, String> = this.metadata,
        chapters: List<Chapter> = this.chapters,
        seekable: Boolean = this.seekable,
        containerBitrateBps: Long? = this.containerBitrateBps,
        runs: List<InspectedRun> = this.runs,
        coverArt: CoverArt? = this.coverArt,
        container: MediaContainer? = this.container,
        sizeBytes: Long? = this.sizeBytes,
        songs: List<MediaItem> = this.songs,
        durationIsEstimate: Boolean = this.durationIsEstimate,
    ): MediaInspection = MediaInspection(
        duration = duration,
        tracks = tracks,
        metadata = metadata,
        chapters = chapters,
        seekable = seekable,
        containerBitrateBps = containerBitrateBps,
        runs = runs,
        coverArt = coverArt,
        container = container,
        sizeBytes = sizeBytes,
        songs = songs,
        durationIsEstimate = durationIsEstimate,
    )

    /** The copy from before [runs], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        duration: Duration? = this.duration,
        tracks: Tracks = this.tracks,
        metadata: Map<String, String> = this.metadata,
        chapters: List<Chapter> = this.chapters,
        seekable: Boolean = this.seekable,
        containerBitrateBps: Long? = this.containerBitrateBps,
    ): MediaInspection = copy(duration, tracks, metadata, chapters, seekable, containerBitrateBps, runs)
}

/**
 * One stream run of a [MediaInspection] (#1019): a stretch of a stream that plays in one open of
 * the item, such as a DASH Period in another codec, with what an open of it would list.
 */
public class InspectedRun(
    /** Where the run starts on the item's timeline. */
    public val start: Duration,
    /** How long the run plays, or null when the stream does not state it, as for a last run of no stated length. */
    public val duration: Duration?,
    /** The run's tracks, as an open of the run lists them. Its track ids are that open's own. */
    public val tracks: Tracks,
    /** The run's chapters, on the item's timeline. */
    public val chapters: List<Chapter>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InspectedRun) return false
        return start == other.start && duration == other.duration && tracks == other.tracks && chapters == other.chapters
    }

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + chapters.hashCode()
        return result
    }

    override fun toString(): String = "InspectedRun(start=$start, duration=$duration, tracks=$tracks, chapters=$chapters)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        start: Duration = this.start,
        duration: Duration? = this.duration,
        tracks: Tracks = this.tracks,
        chapters: List<Chapter> = this.chapters,
    ): InspectedRun = InspectedRun(start = start, duration = duration, tracks = tracks, chapters = chapters)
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

/**
 * [inspect] with the cover picture of the file in [MediaInspection.coverArt] when [cover] is true
 * (#1330). It reads the cover's own packet and decodes nothing. Off elsewhere, because the covers of
 * a thousand files take memory.
 */
@Throws(Exception::class)
public suspend fun inspect(media: MediaItem, backend: MediaBackend, cover: Boolean): MediaInspection =
    inspectMedia(backend, media, cover = cover)

/**
 * [inspect] that also finds the length of a file that does not state it when [exactDuration] is true (#1826),
 * such as a recording of a web page or an AAC song without a container. It decodes nothing. It can read the
 * whole file, a file on a server too, so a library asks once and keeps the answer.
 */
@Throws(Exception::class)
public suspend fun inspect(media: MediaItem, backend: MediaBackend, cover: Boolean, exactDuration: Boolean): MediaInspection =
    inspectMedia(backend, media, cover = cover, exactDuration = exactDuration)
