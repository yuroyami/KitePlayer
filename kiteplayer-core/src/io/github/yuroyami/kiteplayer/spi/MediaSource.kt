@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.DolbyVisionInfo
import io.github.yuroyami.kiteplayer.KeyframeChoice
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/** Nothing calls this interface. The engine opens every item through [MediaBackend.open]. */
@Deprecated("The engine never calls it. Implement MediaBackend, whose open answers a BackendSession with the source.")
public interface MediaSourceFactory {
    /** Opens [media] and returns a cursor at its start. Throws when the media cannot be read. */
    public suspend fun open(media: MediaItem): PlayerMediaSource
}

/**
 * A packet cursor over one opened item, which [MediaBackend.open] answers in its [BackendSession].
 * The engine closes it with its session.
 *
 * The engine never asks a source to decode, to buffer ahead, or to decide anything. A source is a
 * cursor and nothing more, which is what lets an FFmpeg source, a pure-Kotlin MP4 reader, a
 * WebCodecs-fed source and a scripted test fake all sit behind the same interface.
 */
public interface PlayerMediaSource : AutoCloseable {
    /**
     * Every stream the container declares, including streams this build cannot decode.
     *
     * A container can add a stream while it plays, as a live transport stream does when its
     * programme table names a sound that starts after the open (#509). A source that sees one lists
     * it here from the read that found it on, at the end and under a new index, and hands the whole
     * list out on the next packet as [PlayerPacket.newStreams]. A stream is never taken out and never
     * changes its index. The engine reads this list from the actor while the demux lane reads, so a
     * source replaces it whole rather than changing it in place.
     */
    public val streams: List<PlayerStreamInfo>

    /** Null when unknown, for example a live stream. */
    public val duration: Pts?

    /**
     * True when [duration] is an estimate rather than a length the media states, such as FFmpeg's
     * guess from the bit rate of an ADTS AAC file or of an MP3 without its Xing header, which for
     * variable bit rate audio is minutes out (#422). The engine then cuts no seek, start position
     * or clock at it, and once playback passes it, or ends before it, reports the length played.
     */
    public val durationIsEstimate: Boolean get() = false

    /**
     * Reads every packet to find where the media really ends, for a source without a stated [duration] (#1826). It
     * decodes nothing. The engine calls it on a source that it opened for this alone. Null, the default, when the
     * packets do not tell.
     */
    public suspend fun measureDuration(): Pts? = null

    /** From now on [duration] is [measured], which [measureDuration] of another open answered, and no estimate (#1826). */
    public fun learnDuration(measured: Pts) {}

    /**
     * False when the source can only read forward, such as a live stream. The engine then refuses
     * seeks, except inside a live stream's [liveWindow]. It turns false when [seekToKeyframe] was refused.
     */
    public val seekable: Boolean

    /**
     * Container-level tags. Never trusted, always reported. They can change during playback, and
     * each change also arrives on the packet that brings it, as [PlayerPacket.newContainerTags].
     */
    public val metadata: Map<String, String>

    /**
     * What the container declares as its overall bit rate, in bits per second.
     *
     * The container's own claim, not a measurement: the stats report both, and they disagree on
     * variable-bit-rate media by design. Null when the container declares none, which is normal
     * for a live stream. Defaulted so an existing source keeps compiling and keeps saying nothing.
     */
    public val containerBitrateBps: Long? get() = null

    /** Which kind of file or stream this is, from its content, or null when the source cannot tell (#1776). */
    public val container: io.github.yuroyami.kiteplayer.MediaContainer? get() = null

    /** How many bytes the file has, or null when nothing says so. Null for a stream in segments (#1776). */
    public val sizeBytes: Long? get() = null

    /**
     * Fields where the container's declaration and the decoder disagree.
     *
     * Not an error, and not a reason to refuse anything: the file plays and the decoded numbers
     * are the ones to trust. It is worth telling, because a container that declares one picture
     * size and decodes another is exactly what a viewer sees as a wrong-sized picture, and an
     * audio device opened for a rate nothing feeds sounds like a broken player.
     *
     * Only fields the container ACTUALLY declared belong here. A container that says nothing is
     * not disagreeing, and most say nothing about audio sample format.
     *
     * Populated once the decoders have produced something, so it is empty before the first frame.
     * Defaulted so a source that cannot compare it keeps compiling and keeps saying nothing.
     */
    public val streamDivergences: List<StreamDivergence> get() = emptyList()

    /** The container's chapters, in order. Empty when it has none. */
    public val chapters: List<Chapter>

    /**
     * This file's segment UID, 32 lowercase hexadecimal digits, or null when it states none (#501).
     * An ordered edition names the files it plays ranges of by this, not by their names, so the
     * engine reads it from each file it considers. Defaulted, so an existing source keeps compiling.
     */
    public val segmentUid: String? get() = null

    /**
     * The file's editions of its chapters, in stored order, or empty for a container with none
     * (#501). The engine plays an ordered one as a timeline; see [SourceEdition]. [chapters] stays
     * what a player that ignores editions shows. Defaulted, so an existing source keeps compiling.
     */
    public val editions: List<SourceEdition> get() = emptyList()

    /**
     * The stream runs of a stream whose codec changes along it, one per open (#706), or null, the
     * default, for media that one open plays whole. A live stream replaces it whole when it lists
     * more. The engine reads it on its own thread while the demux lane reads, so a source answers
     * from a snapshot, with no I/O and no lock.
     */
    public val streamRuns: SourceRuns? get() = null

    /**
     * A time of this file's segment as the file states it, such as an edition's
     * [SourceEditionPart.start], in the engine's time: the time a packet read there carries (#501).
     * The default is the time unchanged, which is right for a source whose timestamps already start
     * where its segment does.
     */
    public fun fromSegmentTime(time: Pts): Pts = time

    /**
     * Files the container carries beside its streams, Matroska attachments above all. Fonts are
     * the ones that matter: a typeset ASS track ships the faces it was authored with, and the
     * subtitle typesetter loads every [MediaAttachment.isFont] entry before it draws. Empty for a
     * container that carries none, and for a source that cannot read them.
     */
    public val attachments: List<MediaAttachment> get() = emptyList()

    /**
     * True when this container may contain timestamp discontinuities, MPEG-TS above all.
     *
     * The engine uses this to choose between a 10 second and a 3600 second sanity ceiling on frame
     * durations, and to decide how large a timestamp jump is tolerable before a full reset. Getting
     * it wrong in either direction produces either a frozen picture at a splice or a spurious reset
     * on a normal file.
     */
    public val timestampsMayJump: Boolean

    /**
     * True when a sender pushes this stream at the pace it plays, as RTSP, RTMP, UDP and RTP do.
     *
     * Media from such a source arrives no faster than real time, so whatever has arrived and not
     * yet been heard is delay behind the sender, and a stall that is later made good leaves the
     * picture that much later for good unless the player catches up. The engine keeps that delay
     * bounded for a source that says true here, by playing a little faster for a while.
     *
     * A live HLS or DASH stream is not one: its segments arrive faster than they play, up to the
     * live edge, so its buffer says nothing about how far behind it is. Defaulted to false, so an
     * existing source keeps compiling and keeps playing at the speed it is given.
     */
    public val realTime: Boolean get() = false

    /**
     * True for a [realTime] stream of pictures that say no time of their own, as a camera that sends JPEG
     * pictures over HTTP (#1803). The source dates each one when it arrives. The engine then shows a
     * picture as soon as it has it, keeps none in reserve, and does not take the wait for the next one for
     * a stream that ran dry. When a keyframe arrives, the packets still waiting for the decoder are dropped. Defaulted to false, so an existing source keeps compiling and buffers as before.
     */
    public val showsOnArrival: Boolean get() = false

    /**
     * True when each alternate sound arrives by a download of its own, as an HLS or a DASH audio
     * rendition does (#455), rather than in the same bytes as the picture, as every track of a file
     * does. Reading such a sound costs bandwidth whether anyone hears it or not, so the engine then
     * reads only the sound being heard. A switch to another one reads it from the moment playing,
     * by a seek of the reads that keeps what the other streams already hold when the source can
     * seek, and the sound being heard goes on until the new one covers that moment.
     *
     * False, the default, keeps every sound read into a cache, which is what makes a switch on a
     * file instant.
     */
    public val separateAudioRenditions: Boolean get() = false

    /**
     * True when the stream itself says that it has nothing between [from] and [until], as an HLS stream
     * does with `EXT-X-GAP` after its encoder failed for some seconds (#1708). The engine asks when the
     * sound has a hole there, and then plays silence for that long, so the position goes on and the
     * last picture stays. False, the default, has the sound go on right away after the hole.
     */
    public fun leavesOut(from: Pts, until: Pts): Boolean = false

    /**
     * True when the file stores a subtitle line once, at its start, among the packets around it, as
     * Matroska does. A seek of such a source goes on from a keyframe and does not give a line that
     * began before that keyframe and still runs (#1387).
     *
     * The engine then looks for that line itself: once for each seek, after the picture and the sound
     * are there, and with the read-ahead full enough to wait for it. It seeks this source up to 10
     * seconds before the keyframe, reads on to the keyframe and never more than 32 MiB, and seeks back
     * to where the reads were. It does not look where the lines were read before, or for a source that
     * is not [seekable].
     *
     * False, the default, is right for a source whose seek gives the running line, as a seek in an
     * MP4 file does.
     */
    public val subtitlesStoredOnce: Boolean get() = false

    /**
     * The time of day at which [position] was broadcast, in milliseconds since 1970 UTC, for a
     * stream that states it, such as HLS with `EXT-X-PROGRAM-DATE-TIME` (#444). Null when the
     * stream states nothing, or nothing for that position.
     *
     * The engine calls this and the two members below from its own thread and from the callers'
     * threads while the demux lane reads, so a source keeps what they answer behind a lock. They
     * must return at once. Defaulted to null, so an existing source keeps compiling and states no
     * time.
     */
    public fun timeOfDayAt(position: Pts): Long? = null

    /** The position broadcast at [epochMillis], milliseconds since 1970 UTC, or null where the stream states none. */
    public fun positionAtTimeOfDay(epochMillis: Long): Pts? = null

    /**
     * The earliest and the latest moment the stream lists, in milliseconds since 1970 UTC, or null
     * when it states no time. For a live stream, the latest is the live edge.
     */
    public val timeOfDaySpan: LongRange? get() = null

    /**
     * The part of a live stream that an open of it can start in, from the oldest moment its
     * playlist or manifest lists to its live edge, in the time this source's packets carry, or
     * null, the default, for media with no such window (#677). It moves forward as the stream
     * reloads. [seekable] stays false: the engine reaches a moment of the window by opening the
     * item again with [io.github.yuroyami.kiteplayer.DemuxPolicy.liveStart].
     *
     * A source that reports a window dates its packets on the stream's own clock, so that two
     * opens of one stream, started at different moments of it, give one moment the same time. The
     * engine keeps the position across the open a seek makes on that promise.
     *
     * Read from the engine's thread while the demux lane reads, so it answers at once from a
     * snapshot.
     */
    public val liveWindow: io.github.yuroyami.kiteplayer.LiveWindow? get() = null

    /**
     * How far behind the edge of [liveWindow] this stream asks to be played, or null, the default,
     * for a stream that asks for nothing (#458). A low-latency HLS playlist asks with its
     * `PART-HOLD-BACK`. While it is set the engine holds the position that far behind the edge as
     * it holds a [realTime] stream behind its sender: when the distance grows by a stall or a slow
     * start, it plays a little faster until it is back. A source that answers here answers
     * [liveWindow] too.
     *
     * Read from the engine's thread while the demux lane reads, so it answers at once.
     */
    public val liveHoldBack: kotlin.time.Duration? get() = null

    /**
     * How far from [liveHoldBack] this stream lets a player drift, and at what speeds it may come back, or null, the
     * default, for a stream that says nothing of it (#1582). Low-latency DASH says it with `Latency` and `PlaybackRate`.
     * It has no effect without [liveHoldBack].
     *
     * Read from the engine's thread while the demux lane reads, so it answers at once.
     */
    public val liveLimits: LiveLimits? get() = null

    /**
     * How much of a live stream with a [liveWindow] the engine gathers before it plays on after it ran
     * dry (#1891), or null, the default, to play on as soon as anything is there. HLS gives its `HOLD-BACK`,
     * or three target durations. When the stream runs dry again and again, the engine gathers more.
     *
     * Read from the engine's thread while the demux lane reads, so it answers at once.
     */
    public val liveReserve: kotlin.time.Duration? get() = null

    /**
     * Tells the sender of a [realTime] stream that the player has stopped reading because it is
     * paused (#441), and says whether the source has any notion of that: true when it has and is
     * now paused, false when it has none, in which case nothing was sent and the source reads on.
     *
     * An RTSP camera ends a session it has not heard from within its timeout, usually 60 seconds,
     * and a paused player reads nothing. So while paused the engine calls this again about every
     * second, and the source sends whatever keeps the session alive when it is due: KiteFFmpeg
     * sends RTSP's PAUSE once and then the keepalive, GET_PARAMETER or OPTIONS, at half the
     * session timeout. [resumeReading] asks the sender to play on.
     *
     * The engine calls it on the demux lane, between two reads, and reads nothing until
     * [resumeReading] succeeds. Defaulted to false, so an existing source keeps compiling and keeps
     * reading through a pause as it always did.
     *
     * @throws Exception when the sender or the connection refuses, for example because the
     *   server already ended the session. The engine then opens the stream again on play.
     */
    public fun pauseReading(): Boolean = false

    /**
     * Lifts a [pauseReading]: the sender plays on, which for a live stream is the live edge, so the
     * engine drops what it had buffered before the pause and plays what arrives from here (#441).
     * Called on the demux lane, only after a [pauseReading] that answered true.
     *
     * @return true when a pause was lifted, false when there was none
     * @throws Exception when the sender or the connection refuses, for example because the server
     *   ended the session while the player was paused. The engine then opens the stream again, at
     *   the live edge. Defaulted to false, as [pauseReading] is.
     */
    public fun resumeReading(): Boolean = false

    /**
     * Packets for streams outside this set are read and discarded by the source.
     *
     * Every index must be one this source offers. A set naming one it does not is a caller
     * mistake and an implementation must refuse the whole call, never quietly select the subset it
     * recognised: a caller that asked for two streams and silently got one has no way to find out.
     *
     * The engine calls this once before the first read, and again on the demux lane, between two
     * reads, to add a stream that [PlayerPacket.newStreams] announced (#509). Called again before the
     * read after the announcing packet, it should deliver the new stream from its first packet, as
     * KiteFFmpeg does by holding that stream's packets until then. The cursor does not move.
     *
     * @throws IllegalArgumentException when [indices] is empty or names a stream this source does
     *   not have.
     */
    public fun selectStreams(indices: Set<Int>)

    /**
     * Requests that a blocking call another lane is stuck inside return promptly with a typed
     * failure, and that every later blocking call on this source fail fast.
     *
     * One-way: an interrupted source is being abandoned, and the session that owns it is on its
     * way down. The engine calls this from the actor while the demux lane is wedged inside a
     * read or seek, which is the ONE concurrency this contract permits; it never runs
     * concurrently with, or after, the backend session's close.
     *
     * @return false when this source cannot interrupt, in which case the caller must keep
     *         waiting.
     */
    public fun interrupt(): Boolean = false

    /**
     * True when [cancelRead] leaves this source able to read again after a seek. Fixed at open.
     * Defaulted to false, so an existing source keeps today's behaviour.
     */
    public val recoversFromCancel: Boolean get() = false

    /**
     * Whether reads can go on: [ReadState.Ready], [ReadState.NeedsSeek] after a [cancelRead] of a
     * source that [recoversFromCancel], or [ReadState.Stopped] after [interrupt] or a [cancelRead]
     * of a source that does not. Safe from any thread, like [interrupt].
     */
    public val readState: ReadState get() = ReadState.Ready

    /**
     * Cuts the read or seek in flight short, so that the engine can seek during a slow read without
     * opening the input again. Safe from any thread, never waits, and a second call changes nothing.
     *
     * When [recoversFromCancel] is true, the source moves to [ReadState.NeedsSeek], and every read
     * fails until a seek succeeds. When it is false, this acts as [interrupt]. Defaulted to nothing,
     * so an existing source keeps today's behaviour.
     */
    public fun cancelRead() {}

    /**
     * Reads the next packet from any selected stream.
     *
     * @return the packet, or null at the end of the media. The engine turns that null into the
     *         in-band drain signal each decoder needs.
     */
    public suspend fun readPacket(): PlayerPacket?

    /**
     * Moves the read cursor to a keyframe at or before [target].
     *
     * This call moves the cursor and nothing else. It does not flush queues and it does not flush
     * decoders, because only the engine knows the generation those flushes belong to. A source that
     * flushes on the caller's behalf makes the engine's seek
     * ordering rules impossible to honour.
     *
     * @return where the cursor actually landed, when the source can tell. Null means unknown, and
     *         the engine then discovers it from the first decoded frame.
     * @throws UnsupportedOperationException when the media refuses the seek and nothing broke. From then on
     *         [seekable] is false, and the source goes on reading from where it stands. The engine asks
     *         once more, for the place that played, and then plays on. Any other failure ends the item.
     */
    public suspend fun seekToKeyframe(target: Pts): Pts?

    /**
     * Moves the read cursor to the keyframe [choice] names around [target], under the same rules as
     * the call without a choice.
     *
     * The engine resolves [KeyframeChoice.InSeekDirection] itself, so
     * [choice] is one of `Before`, `After` and `Closest`. `After` and `Closest` fall back to the
     * keyframe before [target] when none follows it.
     *
     * The default serves every choice as `Before`, which is what a source that cannot look for a
     * keyframe after the target can honestly do.
     */
    public suspend fun seekToKeyframe(target: Pts, choice: KeyframeChoice): Pts? =
        seekToKeyframe(target)

    /**
     * Moves the read cursor to the sound at [target], or a little before it, wherever the pictures lie.
     *
     * A film of slides can hold minutes of sound before the slide shown with it, and [seekToKeyframe] then
     * lands behind the sound of the place. The engine calls this when it finds that, and drops the packets
     * it already has.
     *
     * @return false when the source cannot, which is the default. The cursor then has to stay where it was.
     */
    public suspend fun seekToSound(target: Pts): Boolean = false

    /**
     * The versions of this media at other qualities, such as the variants of an HLS master
     * playlist, or empty for media with one version. The engine lists them in [io.github.yuroyami.kiteplayer.Tracks.variants].
     * With several [angles], those of every camera, each with its [io.github.yuroyami.kiteplayer.StreamVariant.angle].
     */
    public val variants: List<io.github.yuroyami.kiteplayer.StreamVariant> get() = emptyList()

    /**
     * The cameras that [variants] show, or empty, the default, when they all show one (#1592). The engine moves to another
     * camera with [switchVariant]. A file with a video track for each camera needs none here.
     */
    public val angles: List<io.github.yuroyami.kiteplayer.CameraAngle> get() = emptyList()

    /**
     * The [io.github.yuroyami.kiteplayer.StreamVariant.index] of the variant this source reads, or
     * null. After [switchVariant] answered true it is the new variant, from that moment.
     */
    public val selectedVariant: Int? get() = null

    /**
     * True when this build decodes every codec the variant at [index] names (#625), so the engine's
     * quality steps never move the stream onto a variant that would play with no sound or no
     * picture. The default answers true, for a source that cannot tell.
     */
    public fun decodesVariant(index: Int): Boolean = true

    /**
     * Where the media itself asks playback to start, or null, the default, when it names no place
     * (#627): a finished HLS playlist's `EXT-X-START`, which FFmpeg applies only to a live one.
     * The engine starts there when the item names no [io.github.yuroyami.kiteplayer.MediaItem.startPosition]
     * of its own, and from the media's start, with nothing said, when the source cannot seek or
     * the place is past the end.
     */
    public val suggestedStart: kotlin.time.Duration? get() = null

    /**
     * The protected part that follows what this source plays, or null, the default, for none (#1522).
     * The engine plays the packets to their end, seeks among them as in any media, and then fails
     * the item with [ProtectedPart.error]. It publishes the start as
     * [io.github.yuroyami.kiteplayer.PlayerSnapshot.protectedFrom].
     */
    public val protectedPart: ProtectedPart? get() = null

    /**
     * Moves this source to the variant at [index], or to the one it would open by itself for null,
     * while it plays (#464). True means that the packets change to that variant at the next point
     * where the media allows it, on the same streams and the same timestamps, and that a decoder
     * finds the new picture size in the packets. False means that this source cannot do that for
     * this variant, and the engine opens the item again on it. Throw when the variant could not be
     * read, as with a playlist that a server refuses: the engine then goes on with the variant that
     * plays, warns, and does not choose the other one for a minute (#1459).
     *
     * The engine calls this off its own loop while packets are read, so it may wait for the
     * network. The default answers false.
     */
    public suspend fun switchVariant(index: Int?): Boolean = false

    /**
     * What counts the pictures of [stream] (#1788), or null, the default, when they cannot be counted. It may read
     * the whole file with a reader of its own, so the engine calls it off its own loop, and only when the app asks.
     */
    public suspend fun frameCounter(stream: PlayerStreamInfo): FrameCounter? = null

    /**
     * The seek bar pictures the media carries, such as a DASH thumbnail set or an HLS image
     * playlist, or null when it carries none (#433). The engine lists them in
     * [io.github.yuroyami.kiteplayer.Tracks.thumbnails].
     *
     * A source in stream runs, whose [streamRuns] is set, dates its pictures on the whole stream,
     * from the start of the first run, and gives them for every run, whichever run it opened (#1019).
     */
    public val thumbnails: PlayerThumbnails? get() = null

    /**
     * What the stream says of the closed captions inside its pictures, or empty, the default, when it says nothing
     * (#1643). The engine gives each caption track the language from here. Asked from the lane that decodes the
     * pictures too, so it answers at once.
     */
    public val captionServices: List<CaptionServiceInfo> get() = emptyList()

    /** What the stream carries for the app, such as the `EXT-X-SESSION-DATA` entries of an HLS main playlist (#1590). */
    public val sessionData: List<io.github.yuroyami.kiteplayer.HlsSessionData> get() = emptyList()

    /**
     * Opens [address], which the stream names, as the segments of the stream are opened: with the same login, cookies and
     * headers, and with the same refusals (#1590). The caller closes the reader. Null when the source opens no other
     * address, or not this one. The engine calls it beside the reads of the stream, and the source can be closed meanwhile.
     */
    public suspend fun openRelated(address: String): io.github.yuroyami.kiteplayer.MediaIo? = null

    /**
     * The channels of a multiplex, each a set of [streams] that play together, or empty when the
     * container declares none (#505). Every [io.github.yuroyami.kiteplayer.MediaProgram.tracks]
     * entry names one of [streams] by its index, and every number is one only that programme has.
     * The engine lists them in [io.github.yuroyami.kiteplayer.Tracks.programs] and, when there are
     * two or more, picks every track from one of them.
     *
     * A live transport stream can change them while it plays, as when a channel moves its sound to a
     * new stream at a programme boundary. A source that sees a change lists it here from the read that
     * found it on and hands it out on the next packet as [PlayerPacket.newPrograms] (#509).
     */
    public val programs: List<io.github.yuroyami.kiteplayer.MediaProgram> get() = emptyList()
}

/** What the container declares about one stream. */
public class PlayerStreamInfo(
    public val index: Int,
    public val kind: TrackKind,
    public val codec: String,
    public val language: String? = null,
    public val title: String? = null,
    public val isDefault: Boolean = false,
    public val isForced: Boolean = false,
    public val isAccessibility: Boolean = false,
    public val bitrate: Long? = null,
    public val startTime: Pts? = null,
    /** The size of the picture. A track of the CEA-708 captions inside a picture carries that picture's. */
    public val videoSize: VideoSize? = null,
    /**
     * Clockwise rotation the container asks a renderer to apply, in degrees.
     *
     * Zero for everything a camera did not turn on its side. See [VideoFrame.rotationDegrees] for what
     * it means to a renderer and why [videoSize] does not change with it.
     */
    public val rotationDegrees: Int = 0,
    /** The container's declared frame rate. Used to snap measured durations. */
    public val frameRate: Double? = null,
    public val colorSpace: ColorSpaceInfo? = null,
    /** A single still image, for example album art. Never the sync master. */
    public val isCoverArt: Boolean = false,
    /** Frames arrive rarely and irregularly, for example a slideshow. Not A/V synced. */
    public val isSparse: Boolean = false,
    // Audio.
    public val sampleRate: Int? = null,
    public val channels: Int? = null,
    /** Typed VP9 sequence metadata. Present only for VP9; unknown declarations remain null inside. */
    public val vp9: Vp9CodecConfiguration? = null,
    /**
     * An owned copy of the container's codec configuration record, such as avcC or hvcC. Null
     * when the stream has no separate configuration record.
     */
    public val codecExtradata: ByteArray? = null,
    /**
     * The stream's own tags, as the container wrote them: `language`, `title`, `handler_name` and
     * whatever else it carried. Reported, never repaired.
     */
    public val metadata: Map<String, String> = emptyMap(),
    /**
     * Whether a video stream is interlaced, and which field comes first. [FieldOrder.Unknown] on
     * most files, because most containers do not say, and never a synonym for progressive.
     */
    public val fieldOrder: FieldOrder = FieldOrder.Unknown,
    /** The stream's static HDR metadata, or null when the container and the codec say none. */
    public val hdr: HdrStaticMetadata? = null,
    /**
     * True when the container's display matrix also mirrors the picture. See
     * [VideoFrame.mirrored] for the order in which a renderer mirrors and turns it.
     */
    public val mirrored: Boolean = false,
    /**
     * The Dolby Vision configuration the container declares, or null when the stream is not Dolby
     * Vision. When [DolbyVisionInfo.baseLayerPlaysAlone] is false, a frame means nothing until it is
     * composed with its RPU, so a decoder whose frames do not carry the RPU cannot play the stream.
     */
    public val dolbyVision: DolbyVisionInfo? = null,
    /**
     * The container marks this stream as commentary, such as a director talking over the film.
     * Never chosen in place of the main mix for its channel count (#466).
     */
    public val isCommentary: Boolean = false,
    /**
     * The edges of each stored picture that the container says are not part of the image, or null
     * when it says none (#497). [videoSize] stays the stored size; [visibleVideoSize] is what is
     * shown. See [PictureCrop].
     */
    public val crop: PictureCrop? = null,
    /**
     * How the stream's pictures cover the sphere, for a 360 degree video, or null for a flat one
     * (#460). A rectilinear projection is a flat picture, and a backend reports it as null.
     */
    public val projection: VideoProjection? = null,
    /**
     * How the stream's pictures hold the views of two eyes, for a stereo 3D video, or null for one
     * with a single view (#697). [videoSize] is the whole stored picture.
     */
    public val stereo3d: io.github.yuroyami.kiteplayer.Stereo3dLayout? = null,
    /**
     * FFmpeg's profile number for the stream's codec, or null when neither the container nor the
     * probe found one (#180). For example 30 is E-AC-3 with Atmos (JOC) and 60 is DTS-HD Master
     * Audio. Passthrough reads it to tell those from plain E-AC-3 and core DTS.
     */
    public val codecProfile: Int? = null,
    /**
     * The container marks this stream as made for hearing impaired viewers, such as subtitles that
     * name each sound. [isAccessibility] is true for it too.
     */
    public val isHearingImpaired: Boolean = false,
    /**
     * The container marks this stream as made for visually impaired viewers, such as a sound with
     * audio description. [isAccessibility] is true for it too.
     */
    public val isVisualImpaired: Boolean = false,
    /**
     * The largest picture this stream can change to while it plays, such as the largest variant of
     * an HLS master playlist, or null when it does not change (#1411). The engine fills it in for a
     * VideoDecoderFactory, so a decoder that keeps one buffer size for its whole life can plan for
     * it.
     */
    public val largestVideoSize: VideoSize? = null,
    /**
     * The loudness that the file states about this sound outside its tags, as LAME does in the header of
     * an MP3, or null when it states none (#1285). A tag for the same value in [metadata] wins over it.
     */
    public val replayGain: StreamReplayGain? = null,
    /** The container marks this sound as karaoke, such as a song without its lead voice (#1735). */
    public val isKaraoke: Boolean = false,
    /**
     * The range of brightness this video is made for, or null when the file does not say (#1777). HDR10+ is known only from
     * the first pictures of a file, so a track can go from [io.github.yuroyami.kiteplayer.TrackDynamicRange.Hdr10] to [io.github.yuroyami.kiteplayer.TrackDynamicRange.Hdr10Plus] just after the open.
     */
    public val dynamicRange: io.github.yuroyami.kiteplayer.TrackDynamicRange? = null,
    /**
     * How many bits a colour of this video has, such as 8 or 10, or how many bits a sample of this sound has, such as 16 or
     * 24 (#1777). Null when the file does not say, and for a lossy sound, which has no such number.
     */
    public val bitDepth: Int? = null,
    /**
     * The layout of the channels by its FFmpeg name, such as `stereo`, `5.1` or `5.1(side)`, or null when the file states
     * none (#1777). A layout with no name reads as a list of its channels.
     */
    public val channelLayout: String? = null,
    /** Whether this sound carries Dolby Atmos or DTS:X. Null when it carries neither or the file does not say (#1777). */
    public val objectAudio: io.github.yuroyami.kiteplayer.ObjectAudio? = null,
    /**
     * FFmpeg's name for the profile of the codec, such as `Main 10` or `DTS-HD MA`, or null when it has none (#1777). It is a
     * text to show, and a new version can change it.
     */
    public val codecProfileName: String? = null,
) {
    /** The constructor from before [stereo3d], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        index: Int,
        kind: TrackKind,
        codec: String,
        language: String? = null,
        title: String? = null,
        isDefault: Boolean = false,
        isForced: Boolean = false,
        isAccessibility: Boolean = false,
        bitrate: Long? = null,
        startTime: Pts? = null,
        videoSize: VideoSize? = null,
        rotationDegrees: Int = 0,
        frameRate: Double? = null,
        colorSpace: ColorSpaceInfo? = null,
        isCoverArt: Boolean = false,
        isSparse: Boolean = false,
        sampleRate: Int? = null,
        channels: Int? = null,
        vp9: Vp9CodecConfiguration? = null,
        codecExtradata: ByteArray? = null,
        metadata: Map<String, String> = emptyMap(),
        fieldOrder: FieldOrder = FieldOrder.Unknown,
        hdr: HdrStaticMetadata? = null,
        mirrored: Boolean = false,
        dolbyVision: DolbyVisionInfo? = null,
        isCommentary: Boolean = false,
        crop: PictureCrop? = null,
        projection: VideoProjection? = null,
    ) : this(
        index, kind, codec, language, title, isDefault, isForced, isAccessibility, bitrate, startTime,
        videoSize, rotationDegrees, frameRate, colorSpace, isCoverArt, isSparse, sampleRate, channels, vp9,
        codecExtradata, metadata, fieldOrder, hdr, mirrored, dolbyVision, isCommentary, crop, projection,
        stereo3d = null,
    )

    /**
     * The size of the picture as it is shown: [videoSize] with [crop]'s edges taken away, or
     * [videoSize] itself when the crop is absent or does not fit it.
     */
    public val visibleVideoSize: VideoSize? get() = videoSize?.cropped(crop)

    /**
     * By CONTENT, including [codecExtradata].
     *
     * A data class holding a `ByteArray` gets an `equals` that compares that field by REFERENCE,
     * so two descriptions of the same stream came out unequal and a `Set` of them held duplicates.
     * The sibling's own `StreamInfo` has compared extradata by content from the start; this is the
     * same rule on this side of the boundary.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerStreamInfo) return false
        return index == other.index &&
            kind == other.kind &&
            codec == other.codec &&
            language == other.language &&
            title == other.title &&
            isDefault == other.isDefault &&
            isForced == other.isForced &&
            isAccessibility == other.isAccessibility &&
            bitrate == other.bitrate &&
            startTime == other.startTime &&
            videoSize == other.videoSize &&
            rotationDegrees == other.rotationDegrees &&
            frameRate == other.frameRate &&
            colorSpace == other.colorSpace &&
            isCoverArt == other.isCoverArt &&
            isSparse == other.isSparse &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            vp9 == other.vp9 &&
            metadata == other.metadata &&
            fieldOrder == other.fieldOrder &&
            hdr == other.hdr &&
            mirrored == other.mirrored &&
            dolbyVision == other.dolbyVision &&
            isCommentary == other.isCommentary &&
            crop == other.crop &&
            projection == other.projection &&
            stereo3d == other.stereo3d &&
            codecProfile == other.codecProfile &&
            (codecExtradata?.contentEquals(other.codecExtradata) ?: (other.codecExtradata == null)) &&
            isHearingImpaired == other.isHearingImpaired &&
            isVisualImpaired == other.isVisualImpaired &&
            largestVideoSize == other.largestVideoSize &&
            replayGain == other.replayGain &&
            isKaraoke == other.isKaraoke &&
            dynamicRange == other.dynamicRange &&
            bitDepth == other.bitDepth &&
            channelLayout == other.channelLayout &&
            objectAudio == other.objectAudio &&
            codecProfileName == other.codecProfileName
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + kind.hashCode()
        result = 31 * result + codec.hashCode()
        result = 31 * result + (language?.hashCode() ?: 0)
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + isForced.hashCode()
        result = 31 * result + isAccessibility.hashCode()
        result = 31 * result + (bitrate?.hashCode() ?: 0)
        result = 31 * result + (startTime?.hashCode() ?: 0)
        result = 31 * result + (videoSize?.hashCode() ?: 0)
        result = 31 * result + rotationDegrees
        result = 31 * result + (frameRate?.hashCode() ?: 0)
        result = 31 * result + (colorSpace?.hashCode() ?: 0)
        result = 31 * result + isCoverArt.hashCode()
        result = 31 * result + isSparse.hashCode()
        result = 31 * result + (sampleRate ?: 0)
        result = 31 * result + (channels ?: 0)
        result = 31 * result + (vp9?.hashCode() ?: 0)
        result = 31 * result + metadata.hashCode()
        result = 31 * result + fieldOrder.hashCode()
        result = 31 * result + (hdr?.hashCode() ?: 0)
        result = 31 * result + mirrored.hashCode()
        result = 31 * result + (dolbyVision?.hashCode() ?: 0)
        result = 31 * result + isCommentary.hashCode()
        result = 31 * result + (crop?.hashCode() ?: 0)
        result = 31 * result + (projection?.hashCode() ?: 0)
        result = 31 * result + (stereo3d?.hashCode() ?: 0)
        result = 31 * result + (codecProfile ?: 0)
        result = 31 * result + (codecExtradata?.contentHashCode() ?: 0)
        result = 31 * result + isHearingImpaired.hashCode()
        result = 31 * result + isVisualImpaired.hashCode()
        result = 31 * result + largestVideoSize.hashCode()
        result = 31 * result + replayGain.hashCode()
        result = 31 * result + isKaraoke.hashCode()
        result = 31 * result + dynamicRange.hashCode()
        result = 31 * result + bitDepth.hashCode()
        result = 31 * result + channelLayout.hashCode()
        result = 31 * result + objectAudio.hashCode()
        result = 31 * result + codecProfileName.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerStreamInfo(index=$index, kind=$kind, codec=$codec, language=$language, " +
            "title=$title, isDefault=$isDefault, isForced=$isForced, " +
            "isAccessibility=$isAccessibility, bitrate=$bitrate, startTime=$startTime, " +
            "videoSize=$videoSize, rotationDegrees=$rotationDegrees, frameRate=$frameRate, " +
            "colorSpace=$colorSpace, isCoverArt=$isCoverArt, isSparse=$isSparse, " +
            "sampleRate=$sampleRate, channels=$channels, vp9=$vp9, " +
            "codecExtradata=${codecExtradata.contentToString()}, metadata=$metadata, " +
            "fieldOrder=$fieldOrder, hdr=$hdr, mirrored=$mirrored, dolbyVision=$dolbyVision, " +
            "isCommentary=$isCommentary, crop=$crop, projection=$projection, stereo3d=$stereo3d, " +
            "codecProfile=$codecProfile, isHearingImpaired=$isHearingImpaired, " +
            "isVisualImpaired=$isVisualImpaired, largestVideoSize=$largestVideoSize, " +
            "replayGain=$replayGain, isKaraoke=$isKaraoke, " +
            "dynamicRange=$dynamicRange, bitDepth=$bitDepth, channelLayout=$channelLayout, objectAudio=$objectAudio, codecProfileName=$codecProfileName)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        kind: TrackKind = this.kind,
        codec: String = this.codec,
        language: String? = this.language,
        title: String? = this.title,
        isDefault: Boolean = this.isDefault,
        isForced: Boolean = this.isForced,
        isAccessibility: Boolean = this.isAccessibility,
        bitrate: Long? = this.bitrate,
        startTime: Pts? = this.startTime,
        videoSize: VideoSize? = this.videoSize,
        rotationDegrees: Int = this.rotationDegrees,
        frameRate: Double? = this.frameRate,
        colorSpace: ColorSpaceInfo? = this.colorSpace,
        isCoverArt: Boolean = this.isCoverArt,
        isSparse: Boolean = this.isSparse,
        sampleRate: Int? = this.sampleRate,
        channels: Int? = this.channels,
        vp9: Vp9CodecConfiguration? = this.vp9,
        codecExtradata: ByteArray? = this.codecExtradata,
        metadata: Map<String, String> = this.metadata,
        fieldOrder: FieldOrder = this.fieldOrder,
        hdr: HdrStaticMetadata? = this.hdr,
        mirrored: Boolean = this.mirrored,
        dolbyVision: DolbyVisionInfo? = this.dolbyVision,
        isCommentary: Boolean = this.isCommentary,
        crop: PictureCrop? = this.crop,
        projection: VideoProjection? = this.projection,
        stereo3d: io.github.yuroyami.kiteplayer.Stereo3dLayout? = this.stereo3d,
        codecProfile: Int? = this.codecProfile,
        isHearingImpaired: Boolean = this.isHearingImpaired,
        isVisualImpaired: Boolean = this.isVisualImpaired,
        largestVideoSize: VideoSize? = this.largestVideoSize,
        replayGain: StreamReplayGain? = this.replayGain,
        isKaraoke: Boolean = this.isKaraoke,
        dynamicRange: io.github.yuroyami.kiteplayer.TrackDynamicRange? = this.dynamicRange,
        bitDepth: Int? = this.bitDepth,
        channelLayout: String? = this.channelLayout,
        objectAudio: io.github.yuroyami.kiteplayer.ObjectAudio? = this.objectAudio,
        codecProfileName: String? = this.codecProfileName,
    ): PlayerStreamInfo = PlayerStreamInfo(
        index = index,
        kind = kind,
        codec = codec,
        language = language,
        title = title,
        isDefault = isDefault,
        isForced = isForced,
        isAccessibility = isAccessibility,
        bitrate = bitrate,
        startTime = startTime,
        videoSize = videoSize,
        rotationDegrees = rotationDegrees,
        frameRate = frameRate,
        colorSpace = colorSpace,
        isCoverArt = isCoverArt,
        isSparse = isSparse,
        sampleRate = sampleRate,
        channels = channels,
        vp9 = vp9,
        codecExtradata = codecExtradata,
        metadata = metadata,
        fieldOrder = fieldOrder,
        hdr = hdr,
        mirrored = mirrored,
        dolbyVision = dolbyVision,
        isCommentary = isCommentary,
        crop = crop,
        projection = projection,
        stereo3d = stereo3d,
        codecProfile = codecProfile,
        isHearingImpaired = isHearingImpaired,
        isVisualImpaired = isVisualImpaired,
        largestVideoSize = largestVideoSize,
        replayGain = replayGain,
        isKaraoke = isKaraoke,
        dynamicRange = dynamicRange,
        bitDepth = bitDepth,
        channelLayout = channelLayout,
        objectAudio = objectAudio,
        codecProfileName = codecProfileName,
    )

    /** The copy from before [stereo3d], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        index: Int = this.index,
        kind: TrackKind = this.kind,
        codec: String = this.codec,
        language: String? = this.language,
        title: String? = this.title,
        isDefault: Boolean = this.isDefault,
        isForced: Boolean = this.isForced,
        isAccessibility: Boolean = this.isAccessibility,
        bitrate: Long? = this.bitrate,
        startTime: Pts? = this.startTime,
        videoSize: VideoSize? = this.videoSize,
        rotationDegrees: Int = this.rotationDegrees,
        frameRate: Double? = this.frameRate,
        colorSpace: ColorSpaceInfo? = this.colorSpace,
        isCoverArt: Boolean = this.isCoverArt,
        isSparse: Boolean = this.isSparse,
        sampleRate: Int? = this.sampleRate,
        channels: Int? = this.channels,
        vp9: Vp9CodecConfiguration? = this.vp9,
        codecExtradata: ByteArray? = this.codecExtradata,
        metadata: Map<String, String> = this.metadata,
        fieldOrder: FieldOrder = this.fieldOrder,
        hdr: HdrStaticMetadata? = this.hdr,
        mirrored: Boolean = this.mirrored,
        dolbyVision: DolbyVisionInfo? = this.dolbyVision,
        isCommentary: Boolean = this.isCommentary,
        crop: PictureCrop? = this.crop,
        projection: VideoProjection? = this.projection,
    ): PlayerStreamInfo = copy(
        index = index, kind = kind, codec = codec, language = language, title = title, isDefault = isDefault,
        isForced = isForced, isAccessibility = isAccessibility, bitrate = bitrate, startTime = startTime,
        videoSize = videoSize, rotationDegrees = rotationDegrees, frameRate = frameRate,
        colorSpace = colorSpace, isCoverArt = isCoverArt, isSparse = isSparse, sampleRate = sampleRate,
        channels = channels, vp9 = vp9, codecExtradata = codecExtradata, metadata = metadata,
        fieldOrder = fieldOrder, hdr = hdr, mirrored = mirrored, dolbyVision = dolbyVision,
        isCommentary = isCommentary, crop = crop, projection = projection, stereo3d = this.stereo3d,
    )
}

/** How a video stream's fields are ordered, in display order. */
public enum class FieldOrder {
    /** The container did not say. Not a synonym for [Progressive]. */
    Unknown,
    Progressive,

    /** Interlaced, top field shown first. */
    TopFirst,

    /** Interlaced, bottom field shown first. */
    BottomFirst,
    ;

    /** True for the two interlaced answers. */
    public val isInterlaced: Boolean get() = this == TopFirst || this == BottomFirst
}

/** The VP9 profile, level, bit depth and chroma subsampling the container declares. A null field was not declared. */
public data class Vp9CodecConfiguration(
    val profile: Vp9Profile?,
    val level: Vp9Level?,
    val bitDepth: Vp9BitDepth?,
    val chromaSubsampling: Vp9ChromaSubsampling?,
)

/** A VP9 profile. [number] is its number in the VP9 bitstream specification. */
public enum class Vp9Profile(public val number: Int) {
    Profile0(0),
    Profile1(1),
    Profile2(2),
    Profile3(3),
}

/** A VP9 level. [code] is the level times ten, as a codec string writes it. */
public enum class Vp9Level(public val code: Int) {
    Level1(10),
    Level1_1(11),
    Level2(20),
    Level2_1(21),
    Level3(30),
    Level3_1(31),
    Level4(40),
    Level4_1(41),
    Level5(50),
    Level5_1(51),
    Level5_2(52),
    Level6(60),
    Level6_1(61),
    Level6_2(62),
}

/** Bits per sample. */
public enum class Vp9BitDepth(public val bits: Int) {
    Eight(8),
    Ten(10),
    Twelve(12),
}

/** The chroma subsampling. [code] names it with the usual digits, such as 420. */
public enum class Vp9ChromaSubsampling(public val code: Int) {
    Monochrome(400),
    Yuv420(420),
    Yuv422(422),
    Yuv444(444),
}

/**
 * One compressed packet.
 *
 * The source-to-decoder handoff keeps the payload opaque so native backends can pass a referenced
 * packet through without copying it. Platform decoders that require Kotlin-visible bytes may opt
 * into the explicit copy provided by [copyBytes].
 */
public interface PlayerPacket : AutoCloseable {
    /** The stream this packet belongs to, as [PlayerStreamInfo.index]. */
    public val streamIndex: Int

    /** Null when the container gave none, which is normal and not an error. */
    public val pts: Pts?
    /** The decode time. Null when the container gave none. */
    public val dts: Pts?

    /** Null when the container gave none. */
    public val duration: Pts?

    /** True when a decoder can start at this packet. */
    public val isKeyframe: Boolean

    /** The size of the compressed payload. */
    public val sizeBytes: Int

    /**
     * Returns a new, caller-owned copy of the compressed payload.
     *
     * The returned array remains valid after this packet is closed and may be modified freely.
     * Avoid this on native decoder paths, where handing the opaque packet through is copy-free.
     */
    public fun copyBytes(): ByteArray

    /**
     * Copies [length] bytes of the payload, from [offset], into [destination] at
     * [destinationOffset], and returns [length]. Use it to read a packet into an array that is used
     * again for each packet, as the engine's caption scan does on a hardware decoder (#889).
     *
     * The default copies through [copyBytes]. A source whose packets can copy part of their payload
     * directly should override it.
     *
     * @throws IndexOutOfBoundsException when the range is not inside the payload or not inside
     *         [destination].
     */
    public fun copyInto(
        destination: ByteArray,
        destinationOffset: Int = 0,
        offset: Int = 0,
        length: Int = sizeBytes - offset,
    ): Int {
        if (offset < 0 || length < 0 || offset + length > sizeBytes) {
            throw IndexOutOfBoundsException("range $offset..${offset + length} is outside a payload of $sizeBytes bytes")
        }
        if (destinationOffset < 0 || destinationOffset + length > destination.size) {
            throw IndexOutOfBoundsException("range $destinationOffset..${destinationOffset + length} is outside a destination of ${destination.size} bytes")
        }
        copyBytes().copyInto(destination, destinationOffset, offset, offset + length)
        return length
    }

    /** Byte offset in the container, when known. Used for progress on streams with broken times. */
    public val bytePosition: Long?

    /**
     * The source's [PlayerMediaSource.streams] as they stand from this packet on, present only on the
     * first packet a source hands out after its list changed, and null on every other packet (#509).
     * It is the whole list: a stream is new when its index was not in the list before, and an entry
     * that differs from the one before was corrected, as FFmpeg corrects a sound's sample rate at its
     * first packet. Null for a source whose streams never change.
     */
    public val newStreams: List<PlayerStreamInfo>? get() = null

    /**
     * The source's [PlayerMediaSource.metadata] as it stands from this packet on, present only on
     * the first packet a source hands out after its tags changed, and null on every other packet
     * (#423): a radio station's next song, the comments of a chained Ogg's next song, an ID3 tag
     * between ADTS frames. The engine shows them when this packet is heard, not when it is read,
     * since a stream is read seconds ahead. Null for a source whose tags never change.
     */
    public val newContainerTags: Map<String, String>? get() = null

    /**
     * The source's [PlayerMediaSource.programs] as they stand from this packet on, present only on the
     * first packet a source hands out after they changed, and null on every other packet (#509). A
     * stream the container stopped carrying has left its programme here.
     */
    public val newPrograms: List<io.github.yuroyami.kiteplayer.MediaProgram>? get() = null

    /**
     * The timed events the source learned of since the packet before, or null when it learned of
     * none (#702): the date ranges of a playlist it read, the events of a manifest, a splice of a
     * data stream. Each [io.github.yuroyami.kiteplayer.TimedEvent.position] is on the source's own
     * timeline, the one of [pts], and the player moves it onto the item's. An event may come long
     * before playback reaches it, and an event the source gives again, with the same identity, as
     * a live playlist's reload lists it, replaces the one before. Null for a source that has none.
     */
    public val newTimedEvents: List<io.github.yuroyami.kiteplayer.TimedEvent>? get() = null
}

/**
 * One file attached to a container, as the container wrote it. See [PlayerMediaSource.attachments].
 *
 * [mimeType] is the container's own claim and may be missing or wrong, so [isFont] also accepts
 * the file extensions font files actually carry.
 */
public class MediaAttachment(
    /** The name the container stored the file under. */
    public val fileName: String,
    /** The media type the container declares, when it declares one. */
    public val mimeType: String?,
    /** SHARED, not copied: a font can be megabytes and is read once. Treat it as read-only. */
    public val data: ByteArray,
) {
    /** True for the TrueType and OpenType files a typesetter can shape with. */
    public val isFont: Boolean
        get() {
            val mime = mimeType?.lowercase()
            if (mime != null && (mime.startsWith("font/") || mime in FONT_MIME_TYPES)) return true
            val extension = fileName.substringAfterLast('.', "").lowercase()
            return extension in FONT_EXTENSIONS
        }

    override fun toString(): String = "MediaAttachment($fileName, ${mimeType ?: "no type"}, ${data.size} bytes)"

    private companion object {
        val FONT_MIME_TYPES: Set<String> = setOf(
            "application/x-truetype-font", "application/x-font-ttf", "application/x-font-otf",
            "application/x-font-truetype", "application/x-font-opentype", "application/vnd.ms-opentype",
            "application/font-sfnt", "application/x-font", "application/octet-stream+font",
        )
        val FONT_EXTENSIONS: Set<String> = setOf("ttf", "otf", "ttc", "otc", "sfnt")
    }
}

/**
 * One field where a container's declaration and its decoder disagree.
 *
 * A core type rather than the media library's own, so a backend's dependency does not become part
 * of this project's public surface.
 */
public class StreamDivergence(
    public val streamIndex: Int,
    /** The field that disagrees, for example `Width` or `SampleRate`. */
    public val field: String,
    /** What the container said, formatted for reading. */
    public val declared: String,
    /** What the decoder actually produced. */
    public val decoded: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamDivergence) return false
        return streamIndex == other.streamIndex &&
            field == other.field &&
            declared == other.declared &&
            decoded == other.decoded
    }

    override fun hashCode(): Int {
        var result = streamIndex.hashCode()
        result = 31 * result + field.hashCode()
        result = 31 * result + declared.hashCode()
        result = 31 * result + decoded.hashCode()
        return result
    }

    override fun toString(): String =
        "StreamDivergence(streamIndex=$streamIndex, field=$field, declared=$declared, " +
            "decoded=$decoded)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        streamIndex: Int = this.streamIndex,
        field: String = this.field,
        declared: String = this.declared,
        decoded: String = this.decoded,
    ): StreamDivergence = StreamDivergence(
        streamIndex = streamIndex,
        field = field,
        declared = declared,
        decoded = decoded,
    )
}

/**
 * The seek bar pictures of a source (#433). [at] reads an image only when it is asked for, through
 * the source's own transport, and keeps a few recent ones, so a finger that scrubs back and forth
 * over one image downloads it once. Safe to call from any coroutine while the source is read.
 */
public interface PlayerThumbnails {
    /** What the pictures are: the size of a tile and the time one stands for. */
    public val set: io.github.yuroyami.kiteplayer.ThumbnailSet

    /**
     * True when each picture takes work of its own, as one decoded from the film does, so of the asks
     * that wait only the newest is worth it (#1274). The player then answers the older ones with
     * null. False for images that several positions share.
     */
    public val newestOnly: Boolean get() = false

    /**
     * The picture for [position], on the source's own timeline, with its start and end on that
     * timeline too, or null where no picture stands for it.
     */
    public suspend fun at(position: io.github.yuroyami.kiteplayer.Pts): io.github.yuroyami.kiteplayer.StreamThumbnail?
}

/** The kind of image [bytes] are, read from their first bytes, else guessed from [uri]. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun thumbnailMimeType(uri: String, bytes: ByteArray): String? {
    fun at(index: Int) = bytes.getOrNull(index)?.toInt()?.and(0xFF)
    return when {
        at(0) == 0xFF && at(1) == 0xD8 -> "image/jpeg"
        at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> "image/png"
        bytes.size >= 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
            bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
        else -> when (uri.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> null
        }
    }
}
