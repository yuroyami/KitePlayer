@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPlayback
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.FrameDropPolicy
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MediaEdition
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.ShownSlot
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoPlayback
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.NO_POSITION
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SCHEDULER_IDLE
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.atomicfu.AtomicLong
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

internal enum class VideoDecoderOrigin { Renderer, Backend }

/** The seek a source needs after a cut (#1152): to where, and whether it is the way back. */
internal class OwedSeek(val at: SeekTarget, val returning: Boolean)

/**
 * What the video lane kept across a park that allows it (#1009): the frame the schedule did not
 * take, the packet the decoder refused, and the epoch and the decoder they belong to.
 *
 * The lane owns it while it runs, and the actor only while the lane is parked, so it needs no
 * lock. A kept frame stays counted in the session's frames in flight, as a held one does, so end
 * of stream cannot be declared under it. Every close runs on the video decode lane.
 *
 * The lane cannot be trusted to close it before a park without keep: a release followed at once
 * by such a park finds the lane still in its checkpoint, and it parks again without running. So
 * the actor closes it after every park without keep and before any change, through
 * `closeVideoStash`. A seek that goes on does the same after its own park.
 */
internal class VideoStash {
    var frame: VideoFrame? = null
        private set
    private var packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket? = null
    private var epoch: Generation? = null
    private var decoder: VideoDecoder? = null

    val isEmpty: Boolean get() = frame == null && packet == null

    /** Whether what is kept, if anything, belongs to [epoch] and [decoder]. */
    fun heldFor(epoch: Generation, decoder: VideoDecoder): Boolean =
        isEmpty || (this.epoch == epoch && this.decoder === decoder)

    fun keepFrame(frame: VideoFrame, epoch: Generation, decoder: VideoDecoder, session: OpenSession) {
        dropFrame(session)
        session.videoInFlight.incrementAndGet()
        this.frame = frame
        this.epoch = epoch
        this.decoder = decoder
    }

    fun keepPacket(packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket, epoch: Generation, decoder: VideoDecoder) {
        this.packet?.close()
        this.packet = packet
        this.epoch = epoch
        this.decoder = decoder
    }

    /** The schedule took the kept frame, so it is no longer in flight here. */
    fun frameTaken(session: OpenSession) {
        frame = null
        session.videoInFlight.decrementAndGet()
    }

    fun takePacket(): io.github.yuroyami.kiteplayer.spi.PlayerPacket? = packet.also { packet = null }

    fun close(session: OpenSession) {
        dropFrame(session)
        packet?.close()
        packet = null
        decoder = null
    }

    private fun dropFrame(session: OpenSession) {
        frame?.let {
            it.close()
            session.videoInFlight.decrementAndGet()
        }
        frame = null
    }
}

/** One audio selection, published as a unit so workers never observe a mixed trio. */
internal class AudioLane(
    val stream: PlayerStreamInfo,
    val decoder: AudioDecoder,
    val queue: PacketQueue,
)

/** A sound lane whose decoder threw [cause] (#1139). */
internal class BrokenSound(val lane: AudioLane, val cause: Throwable)

internal class AudioRouting(
    val lane: AudioLane?,
    val selectedQueues: List<PacketQueue>,
)

/** A session's per-stream caches, with every packet-owning queue listed once. */
internal class QueueTable(
    val video: PacketQueue?,
    val audio: Map<Int, PacketQueue>,
    val subtitle: Map<Int, PacketQueue>,
    /**
     * One cache for each picture the demux lane reads besides the one the open chose: each that
     * appeared after the open, and the open's own once another took its place (#527). The
     * picture that plays may be one of them, and is then [video] too.
     */
    val pictures: Map<Int, PacketQueue> = emptyMap(),
) {
    val all: List<PacketQueue> =
        listOfNotNull(video) + audio.values + subtitle.values + pictures.values.filter { it !== video }
}

/** The picture stream at [index] played from [fromUs] on (#527). */
internal class PictureSpan(val fromUs: Long, val index: Int)

/**
 * The picture a session plays: its stream, its packet queue and its schedule, replaced together
 * and only by the actor, when a picture appears after the open or the one that played gives way
 * to another (#527). Null throughout is a session with no picture.
 */
internal class PictureLane(
    val stream: PlayerStreamInfo?,
    val queue: PacketQueue?,
    val playback: VideoPlayback?,
)

/** The damaged packets of one lane, over every decoder the lane had (#1335). Actor only. */
internal class DamageCount {
    private var before = 0L
    private var decoder: Any? = null
    private var now = 0L

    fun read(count: Long?, of: Any?): Long {
        if (of !== decoder) {
            before += now
            now = 0L
            decoder = of
        }
        if (count != null) now = maxOf(now, count)
        return before + now
    }
}

/** Where the time of a live item with a window starts, and what its opens keep for each other (#677). */
internal class LiveTime {
    /** The window's start at the item's first open, on the stream's own clock. Every later open keeps it, so the position runs on. */
    var originUs: Long? = null
    val memory = io.github.yuroyami.kiteplayer.spi.LiveMemory()
}

/**
 * Everything one opened media item owns.
 *
 * Held as one object so teardown is one place, and so the workers get a single reference rather than
 * a handful of fields that could be swapped underneath them.
 */
internal class OpenSession(
    val token: Long,
    backendSession: BackendSession,
    source: PlayerMediaSource,
    /** Where the warnings of [backendSession] go, for one that takes its place (#1297). */
    val reportsTo: (PlaybackWarning) -> Unit,
    /** The item's own video filter, which keeps the stream off a renderer's decoder (#609). */
    val videoFilter: String?,
    /** The item as the app gave it, for the level of its sound (#1267). */
    val levelledAs: MediaItem,
    videoStream: PlayerStreamInfo?,
    /**
     * Set before the video decode worker starts: at build, at the swap for a preload, or with
     * the worker parked when a picture appears after the open (#527).
     */
    var videoDecoder: VideoDecoder?,
    var videoDecoderOrigin: VideoDecoderOrigin?,
    /** The name of the factory that made [videoDecoder], for the diagnostics dump (#642). */
    var videoDecoderName: String? = null,
    /** What each decoder asked before it gave as its reason, for the diagnostics dump (#1409). */
    var videoDecodersPassedOver: List<String> = emptyList(),
    /** The renderer whose factory made [videoDecoder], null for a backend decoder. */
    var coupledRenderer: VideoRenderer?,
    videoQueue: PacketQueue?,
    audioLane: AudioLane?,
    /** One epoch-aligned compressed cache for every audio stream in the container. */
    audioQueues: Map<Int, PacketQueue>,
    // The subtitle trio is mutable for exactly one writer: the actor. Demux routes through the
    // per-track maps below, so a live swap needs no video or demux interruption, and learns
    // which queues a lane reads only from subtitleQueuesInUse (#807).
    var subtitleStream: PlayerStreamInfo?,
    var subtitleDecoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder?,
    subtitleQueue: PacketQueue?,
    /** One epoch-aligned compressed cache for every container subtitle stream. */
    subtitleQueues: Map<Int, PacketQueue>,
    video: VideoPlayback?,
    /** Actor-owned; created lazily when a session initially opened with audio deselected. */
    var audio: AudioPlayback?,
    var sink: AudioSink?,
    val renderer: AttachableRenderer,
    var negotiatedFormat: AudioFormat?,
    /** Non-null when this open reads through the byte cache; progress reads its window. */
    val cachingIo: BufferedMediaIo? = null,
    /** What the readers opened for the media's other addresses did, such as HLS segments. */
    val relatedTraffic: RelatedTraffic? = null,
    /** How long the demux lane has waited for the source; see `BufferPolicy.stallTimeout`. */
    val stallWatch: StallWatch,
    /** Watches the video decoder for a hang (#1147). The video decode lane's alone. */
    val decoderWatch: DecoderWatch,
    /** The reader the item's address resolved to, before the engine's own layers, for its network rate. */
    val networkIo: MediaIo? = null,
    /**
     * The external subtitle track the build chose over the container's own by language, which
     * the open selects once the track exists, or null (#514).
     */
    val preferredExternalSubtitle: TrackId? = null,
    /** What this item's sound is, resolved at the build, for every device it opens (#446). */
    val audioContent: AudioContent = AudioContent.Music,
    /**
     * The streams the open asked the source for. The demux lane adds to its own copy of this as
     * streams appear after the open (#509), because it is the lane that talks to the source.
     */
    val readStreams: Set<Int> = emptySet(),
    unreadSounds: Set<Int> = emptySet(),
    /** The player's one overlay counter, which every session shares (#891). */
    val overlayGeneration: AtomicLong,
) {
    /**
     * The lane this session's source is read on, its own and no other session's. The demux worker holds
     * its lane from one packet to the next until the read-ahead is full. On one lane for all, the
     * session that ended could not finish at a join until then, and the picture stood still.
     */
    lateinit var readingLane: kotlin.coroutines.CoroutineContext

    private val opened = atomic(backendSession)

    /** Replaced by the demux lane alone, between two reads, when an audio file is added (#1297). */
    var backendSession: BackendSession
        get() = opened.value
        set(value) {
            opened.value = value
        }
    val source: PlayerMediaSource get() = opened.value.source

    /** The audio files the actor added, which the demux lane joins to the source before its next read (#1297). */
    val inputsToJoin = atomic<List<JoiningAudio>>(emptyList())

    /**
     * The sounds the source does not read, because each is a download of its own and nobody
     * hears it (#455). The actor changes it and the demux lane reads it, so a stream that
     * appears in a new list is not taken for one to read.
     */
    val unreadSounds = atomic(unreadSounds)

    /** The pictures with a queue that the source no longer reads, because the viewer chose another one (#1859). Actor only. */
    var unreadPictures: Set<Int> = emptySet()

    /** The change to what the source reads that the actor wants, which the demux lane makes before its next read (#455). */
    val readChange = atomic<ReadChange?>(null)

    /** Why the demux lane could not make the last change, for the switch that waits on it (#455). */
    val readChangeFailure = atomic<String?>(null)

    /**
     * The sound that plays when a full read-ahead found its stream empty, so that it is over
     * for now (#570), or null. The demux lane writes it and the actor plays the sound again
     * once it [SoundGap.returned].
     */
    val soundGap = atomic<SoundGap?>(null)

    /** The sound whose decoder threw, until the actor gives it a new one (#1139). The decode lane writes it. */
    val brokenSound = atomic<BrokenSound?>(null)

    /** When the sound last got a new decoder after a failure, or the lowest Long. Actor only. */
    var soundRepairedNanos = Long.MIN_VALUE

    /** The sound a switch is fetching, and the clock reading by which it must cover the position (#455). Actor only. */
    var arrivingSound: ArrivingSound?
        get() = arrivingSoundRef.value
        set(value) {
            arrivingSoundRef.value = value
        }

    /** Written by the actor. The demux lane reads it, to go on for that sound when nothing else plays (#1839). */
    private val arrivingSoundRef = atomic<ArrivingSound?>(null)

    /** True once the source refused to move to another variant in place (#464). Actor only. */
    var variantMoveRefused = false

    /** The stored size of the last frame the actor saw presented (#464). Actor only. */
    var presentedSize: VideoSize? = null

    /** The shown size the frames changed to while the stream played, or null while it is the stream's (#464). Actor only. */
    var changedVideoSize: VideoSize? = null

    /** What the player cut from the picture shown last, over what the file asks for (#1649). Actor only. */
    var cutEdges: io.github.yuroyami.kiteplayer.PictureCrop? = null

    /**
     * True once the source answered that it cannot interrupt a stalled read. The session then
     * keeps waiting, because a teardown around a read that never returns would hang. Actor only.
     */
    var stallInterruptRefused: Boolean = false

    /**
     * Where the item this session plays starts in its file, in microseconds: its clip's start,
     * or zero (#456). Actor only.
     */
    var clipStartUs: Long = 0L

    /** Where the item ends in its file, in microseconds, or [NO_CLIP_END]. Actor only. */
    var clipEndUs: Long = NO_CLIP_END

    /**
     * Where the lanes stop, in microseconds of the file, or [NO_CLIP_END] (#456). The demux lane
     * ends the queues once every playing stream has read a packet that decodes there or later,
     * the feeder cuts the sound there to the sample, and the video lane drops every picture from
     * there on. The item's own end, read by the workers.
     */
    val lanesEndUs = atomic(NO_CLIP_END)

    /**
     * The next queue item, when it is the next part of this item's file and plays on these reads
     * rather than from an open of its own (#456). Actor only.
     */
    var join: Join? = null

    /**
     * How far [join] has got: [JOIN_NONE], [JOIN_ARMED] while the reads go on past the item's
     * end, [JOIN_COMMITTED] once the lanes let sound or a picture of the next item through, and
     * [JOIN_WITHDRAWN] once the item ends at its end after all. The lane that commits and the
     * actor that withdraws meet in a compare and set, so the item either ends exactly at its
     * end or joins.
     */
    val joinState = atomic(JOIN_NONE)

    /** Where the joined item starts, which is this item's end, or [NO_CLIP_END]. */
    val joinAtUs = atomic(NO_CLIP_END)

    /**
     * Where the demux lane ended the queues at the item's end, as it stood then, or
     * [NO_CLIP_END] while it reads on (#456). An end at the item's own end, before a join was
     * armed, strands the join, because the next part's reads never came.
     */
    val readsEndedAtUs = atomic(NO_CLIP_END)

    /** Commits [join], or answers that it stands committed. False once it was withdrawn. */
    fun commitJoin(): Boolean =
        joinState.compareAndSet(JOIN_ARMED, JOIN_COMMITTED) || joinState.value == JOIN_COMMITTED

    /** Takes [item]'s clip as this session's start and end. */
    fun applyClip(item: MediaItem) {
        clipStartUs = item.clip.startUs
        clipEndUs = item.clip.endUs
        lanesEndUs.value = clipEndUs
        itemStill = item.stillDuration
    }

    /**
     * The item's chapters as the caller sees them: the file's, cut to the clip and counted from
     * its start, or the file's own for an item with no clip (#456).
     */
    val chapters: List<Chapter>
        get() {
            // An item of several files lists those of all of them (#1686).
            source.partSource?.let { return it.chaptersIn(openedItem.clip) }
            // An ordered edition's are its parts, on its timeline (#501).
            timeline?.takeIf { it.edition != null }?.let { return it.chapters }
            // A stream run's are its open's, at the run's place on the item's timeline (#706).
            timeline?.runs?.getOrNull(run)?.takeIf { it.key != null }?.let { played ->
                val shift = played.atUs.microseconds
                return source.chapters.map { it.copy(start = it.start + shift, end = it.end?.plus(shift)) }
            }
            val file = editionChapters ?: source.chapters
            if (clipStartUs == 0L && clipEndUs == NO_CLIP_END) return file
            clippedChapters?.takeIf { clippedFrom === file && clippedAt == clipStartUs to clipEndUs }?.let { return it }
            return file.inClip(clipStartUs, clipEndUs.takeIf { it != NO_CLIP_END }).also {
                clippedChapters = it
                clippedFrom = file
                clippedAt = clipStartUs to clipEndUs
            }
        }
    private var clippedChapters: List<Chapter>? = null
    private var clippedFrom: List<Chapter>? = null
    private var clippedAt: Pair<Long, Long>? = null

    /**
     * The media's editions as the caller sees them (#501), empty for media with none: the main
     * file's, also while a linked file of its ordered edition plays. Actor only.
     */
    var mediaEditions: List<MediaEdition> = emptyList()

    /** The [MediaEdition.index] of the edition that plays, or null (#501). Actor only. */
    var edition: Int? = null

    /**
     * The chapters of the edition the item asks for, when it plays plainly with an edition other
     * than the one the backend reads its chapters from, or null (#501). Actor only.
     */
    var editionChapters: List<Chapter>? = null

    /**
     * The ordered edition this session plays as a timeline, or null when the media plays plainly
     * (#501). The session plays one of its runs at a time, as it plays a clip: [clipStartUs] and
     * [clipEndUs] are the run's, and the next run follows as a pass of its own. Actor only.
     */
    var timeline: EditionTimeline? = null

    /** The index in [timeline]'s runs of the run this session plays. Actor only. */
    var run: Int = 0

    /** The key of the stream run this session's open plays, or null for media one open plays whole (#706). Actor only. */
    var openedKey: String? = null

    /**
     * Where the item's time starts in the file, in microseconds: [clipStartUs], or for a
     * timeline, the start of the run less its place on the timeline (#501). A time of the file
     * less this is a position the caller sees.
     */
    val originUs: Long get() = timeline?.runs?.getOrNull(run)?.originUs ?: liveOriginUs ?: clipStartUs

    /**
     * Where the item's time starts on the stream's own clock, for a live stream with a window
     * (#677): the window's start at the item's first open, the same for every open of the item.
     */
    var liveOriginUs: Long? = null

    /** Plays run [index] of [timeline] from here on: the run's range is this session's clip (#501). */
    fun applyRun(index: Int) {
        val target = checkNotNull(timeline).runs[index]
        run = index
        clipStartUs = target.startUs
        // A stream run plays its open to the open's end, which may differ from its stated length
        // (#706), unless a clip ends it sooner (#1019).
        val endUs = if (target.key != null && !target.cut) NO_CLIP_END else target.endUs
        clipEndUs = endUs
        lanesEndUs.value = endUs
        // The item's external audio is timed on the item's timeline, so it moves into this open
        // and stops where the run ends, unless the run is the last and plays to its open's end.
        externalAudioPlace()?.let { (originUs, untilUs) -> (source as? ExternalAudioSource)?.placeOnItem(originUs, untilUs) }
    }

    /** Where the item's external audio starts in this open of one stream run, and where it stops, or null outside a run. */
    fun externalAudioPlace(): Pair<Long, Long?>? {
        val runs = timeline?.runs ?: return null
        val target = runs[run]
        if (target.key == null) return null
        // The file counts from the start of the whole, whose clip the item plays.
        val originUs = target.originUs - checkNotNull(timeline).clipFromUs
        val untilUs = if (playsToItsEnd(target)) null else target.endUs - originUs
        return originUs to untilUs
    }

    private fun playsToItsEnd(target: TimelineRun): Boolean =
        target.endUs == NO_RUN_END || run == checkNotNull(timeline).runs.lastIndex && !target.cut

    /** The run of an open of its own that an external file gives the sound of, or null. */
    private val runWithOtherSound: TimelineRun?
        get() = timeline?.runs?.getOrNull(run)?.takeIf { it.key != null && (audioStream?.index ?: 0) >= EXTERNAL_AUDIO_STREAM_BASE }

    /** Where the sound of an external file starts in this open: its packets start before the run does. */
    val otherSoundFromUs: Long get() = runWithOtherSound?.startUs ?: Long.MIN_VALUE

    /** Where the sound of an external file ends in this open: its last packet goes on past the run. */
    val otherSoundUntilUs: Long get() = runWithOtherSound?.takeUnless(::playsToItsEnd)?.endUs ?: NO_CLIP_END

    /**
     * Where the item ends in its file, in microseconds (#456): its clip's end, or the media's
     * length when that comes first or the clip has no end, or null when neither is known.
     */
    val itemEndUs: Long?
        get() = if (isPictureFile) stillFor.takeIf { it.isFinite() }?.let { clipStartUs + it.inWholeMicroseconds } else itemEndUs(clipEndUs, source)

    /** The item as it opened, with the address that the app's lookup answered (#1573). Actor only after the build. */
    lateinit var openedItem: MediaItem

    /** The reading rules of the lookup's answer alone, for the next pass at the same address. */
    var answeredRules: DemuxPolicy = DemuxPolicy()

    /** When the address of [openedItem] ends, or null when nobody said. */
    var addressEnds: AddressEnd? = null

    /** What the item says of [stillFor], or null for the player's own setting (#1662). Actor only. */
    var itemStill: Duration? = null

    /** How long the picture of a picture file stays on the screen, which is the item's length (#1662). Actor only. */
    var stillFor: Duration = Duration.INFINITE

    /** Whether [itemEndUs] is the media's estimated length (#422) rather than a clip end or a stated length. */
    val itemEndIsEstimate: Boolean get() = !isPictureFile && itemEndIsEstimate(clipEndUs, source)

    /** How far a seek may go, in microseconds of the file: the item's end, unless that is an estimate. */
    val seekCeilingUs: Long? get() = if (isPictureFile) itemEndUs else itemSeekCeilingUs(clipEndUs, source)

    /** Where this session started reading, in microseconds of its file: a pass's A, or the item's start. Actor only. */
    var startUs: Long = 0L

    /** True once this session said that its live stream's later runs are left out (#1019). Actor only. */
    var liveRunsLeftOutTold: Boolean = false

    /**
     * False once a gapless handoff gave [audio] and [sink] to the next item: this session's
     * release then leaves the device and the ring alone. Actor only.
     */
    var ownsAudio: Boolean = true

    /** The format the audio device was opened for, which a gapless handoff compares against. Actor only. */
    var deviceRequest: AudioFormat? = null

    /** Whether [audio] was opened for an item of another format, which a pause or a seek puts right (#1878). Actor only. */
    var outputOfAnother: Boolean = false

    /** The sound tracks that no longer pass through to a receiver, and why (#1148). Actor only. */
    val passthroughBlocked = HashMap<Int, String>()

    /** Passthrough outputs that died in this session. A second one is the last (#1148). Actor only. */
    var passthroughDeaths = 0

    /**
     * True while a preloaded item waits for its video decoder, which the renderer's own
     * factory makes at the swap, once the item before it has freed the surface. Actor only.
     */
    var videoDecoderDeferred: Boolean = false

    /**
     * True when the video decoder of this session was chosen with an attached renderer's own
     * factories in the running. A renderer that arrives later rebuilds the path only while this
     * is false, so a session asks a renderer once (#384). Actor only.
     */
    var rendererDecodersAsked: Boolean = false

    /** How fast the source delivers media while the demuxer reads, for the variant step down (#376). */
    val readRate: ReadRate = ReadRate()

    /**
     * True while this session is the next queue item, open in the background. Its workers then
     * judge nothing by the published position, which belongs to the item still playing.
     */
    val preloading = atomic(false)

    private val pictureLane = atomic(PictureLane(videoStream, videoQueue, video))

    /** The picture that plays, or null. */
    val videoStream: PlayerStreamInfo? get() = pictureLane.value.stream

    /** The picture's packets. */
    val videoQueue: PacketQueue? get() = pictureLane.value.queue

    /** The picture's schedule, which hands its frames to [renderer]. */
    val video: VideoPlayback? get() = pictureLane.value.playback

    private val audioRouting = atomic(
        AudioRouting(audioLane, listOfNotNull(videoQueue, audioLane?.queue)),
    )

    /** The primary subtitle lane's packets. The actor's alone, as its decoder is. */
    var subtitleQueue: PacketQueue? = subtitleQueue
        set(value) {
            field = value
            publishSubtitleQueuesInUse()
        }

    private val subtitleQueuesRead = atomic(listOfNotNull(subtitleQueue))

    /**
     * The subtitle queues a lane reads, the primary's and the secondary's, which the demux
     * lane's prune leaves alone (#807). The actor writes both fields; this is how the demux
     * lane sees them.
     */
    val subtitleQueuesInUse: List<PacketQueue> get() = subtitleQueuesRead.value

    private fun publishSubtitleQueuesInUse() {
        subtitleQueuesRead.value = listOfNotNull(subtitleQueue, subtitle2Queue)
    }

    val audioLane: AudioLane? get() = audioRouting.value.lane
    val audioStream: PlayerStreamInfo? get() = audioLane?.stream
    val audioDecoder: AudioDecoder? get() = audioLane?.decoder
    val audioQueue: PacketQueue? get() = audioLane?.queue

    fun installAudioLane(lane: AudioLane?) {
        audioRouting.value = AudioRouting(lane, listOfNotNull(videoQueue, lane?.queue))
    }

    /**
     * Makes [stream] the picture, read from its cache [queue] and shown through [playback]
     * (#527). Every table changes at once, so the demux lane routes the stream's next packet to
     * the same queue it filled before. The picture that played stays a cache of its own, because
     * the lane goes on reading it: a seek back can find it again. Actor only, with the video
     * lanes parked or not started.
     */
    fun installPicture(stream: PlayerStreamInfo, queue: PacketQueue, playback: VideoPlayback) {
        replacePicture(PictureLane(stream, queue, playback))
    }

    /**
     * Takes the picture off (#529). The queue it read stays a cache the demux lane goes on
     * filling, so choosing the picture again plays in place. Actor only, with the video lanes
     * parked.
     */
    fun removePicture() {
        replacePicture(PictureLane(null, null, null))
    }

    private fun replacePicture(next: PictureLane) {
        val before = pictureLane.value
        pictureLane.value = next
        val left = before.stream?.index
        queueTable.update { table ->
            val pictures = if (left != null && before.queue != null && left !in table.pictures) {
                table.pictures + (left to before.queue)
            } else {
                table.pictures
            }
            QueueTable(next.queue, table.audio, table.subtitle, pictures)
        }
        audioRouting.value = AudioRouting(audioLane, listOfNotNull(next.queue, audioLane?.queue))
    }

    /**
     * The per-stream caches, replaced whole and only by the actor when a stream appears after
     * the open (#509), so the demux lane reads one table or the next and never half of one.
     */
    private val queueTable = atomic(QueueTable(videoQueue, audioQueues, subtitleQueues))

    val audioQueues: Map<Int, PacketQueue> get() = queueTable.value.audio

    val subtitleQueues: Map<Int, PacketQueue> get() = queueTable.value.subtitle

    /** The picture caches, by stream; see [QueueTable.pictures]. */
    val pictureQueues: Map<Int, PacketQueue> get() = queueTable.value.pictures

    /** Every packet-owning queue, each exactly once, for byte accounting/flush/teardown. */
    val allPacketQueues: List<PacketQueue> get() = queueTable.value.all

    /**
     * Adds the cache of a stream that appeared after the open. Actor only. The table is changed
     * by a compare and set, because the video lane adds the cache of a caption track to it.
     */
    fun addQueue(kind: TrackKind, queue: PacketQueue) {
        val index = queue.streamIndex
        if (kind == TrackKind.Subtitle) subtitleCueCaches[index] = mutableListOf()
        queueTable.update { table ->
            when (kind) {
                TrackKind.Audio -> QueueTable(table.video, table.audio + (index to queue), table.subtitle, table.pictures)
                TrackKind.Subtitle -> QueueTable(table.video, table.audio, table.subtitle + (index to queue), table.pictures)
                TrackKind.Video -> QueueTable(table.video, table.audio, table.subtitle, table.pictures + (index to queue))
            }
        }
    }

    /**
     * Adds [queue], the cache of the caption track inside the picture (#236), unless the track has
     * one already. Video lane, which is the only one that writes such a queue. False when it was
     * there before.
     */
    fun addCaptionQueue(queue: PacketQueue): Boolean {
        val index = queue.streamIndex
        while (true) {
            val table = queueTable.value
            if (index in table.subtitle) return false
            val next = QueueTable(table.video, table.audio, table.subtitle + (index to queue), table.pictures)
            if (queueTable.compareAndSet(table, next)) return true
        }
    }

    /**
     * Every queue the demux lane fills, which is every queue but those of the caption tracks
     * inside the picture: the video lane fills those, and ends them when the picture ends (#236).
     */
    val demuxQueues: List<PacketQueue> get() = allPacketQueues.filterNot { isCaptionTrack(it.streamIndex) }

    /** The queues of the caption tracks inside the picture of [videoIndex], CC1 to CC4 and each CEA-708 service (#678). */
    fun captionQueuesOf(videoIndex: Int): List<PacketQueue> =
        queueTable.value.subtitle.values.filter { isCaptionTrack(it.streamIndex) && captionVideoOf(it.streamIndex) == videoIndex }

    /** The CEA-708 packets of the picture, read across pictures (#678). Video lane only. */
    val captionServices: DtvccServices = DtvccServices()

    /** Each caption track made so far, by its index. Video lane only. */
    private val captionTracks = HashMap<Int, PlayerStreamInfo>()

    /** The track of a caption channel or service inside [video], with what the stream says of it (#1643). Video lane only. */
    fun captionTrack(video: PlayerStreamInfo, digital: Boolean, number: Int): PlayerStreamInfo {
        val made = if (digital) cea708StreamOf(video, number) else captionStreamOf(video, number)
        return captionTracks.getOrPut(made.index) {
            val said = saidOfCaptions(source, video.index, digital, number) ?: return@getOrPut made
            if (digital) cea708StreamOf(video, number, said) else captionStreamOf(video, number, said)
        }
    }

    /** The CEA-608 channels past CC1 seen so far, as bit n for CCn (#892). Video lane only. */
    var captionChannels: Int = 0

    /** Each CEA-708 service seen, by number, and the time of the last packet it was given (#880). Video lane only. */
    val captionServiceTicks: HashMap<Int, Long> = HashMap()

    /**
     * The tracks the engine made of the captions inside the picture (#236), each listed from the
     * first picture that carried captions. Actor only.
     */
    var madeStreams: List<PlayerStreamInfo> = emptyList()

    /** The source's streams and the tracks the engine made, which every lookup of a track reads. */
    val streams: List<PlayerStreamInfo>
        get() = if (madeStreams.isEmpty()) source.streams else source.streams + madeStreams

    /**
     * The caption track a rebuild carried in selected (#236), which this session has not made
     * yet: chosen as soon as its picture's captions make it. Actor only.
     */
    var wantedCaptions: Int? = null

    /**
     * True once the source announced a stream or a programme change after the open (#509). Only
     * then does the engine look for a sound or subtitles to choose again, so media whose streams
     * never change plays exactly as it did. Actor only.
     */
    var layoutChanged: Boolean = false

    /** True when subtitles appeared or the programmes changed, until the choice runs again. Actor only. */
    var subtitlesToChoose: Boolean = false

    /** The sounds the player chose on its own after the open, each tried once. Actor only. */
    val soundsTried: MutableSet<Int> = HashSet()

    /**
     * The pictures that could not take over in place, each refused once (#527), so one no decoder
     * takes is not asked for again on every pass. Actor only.
     */
    val picturesRefused: MutableSet<Int> = HashSet()

    /**
     * Which picture played from where, once the player moved the picture in place (#527), so a
     * seek plays the picture that played at its target. Empty until then. Actor only.
     */
    val pictureTimeline: MutableList<PictureSpan> = ArrayList()

    /** Between the audio decoder and the feeder. Small, because the ring is the real buffer. */
    val decodedAudio: Channel<AudioBuffer> = Channel(capacity = 4)

    /** Written before worker start or with the audio workers parked. Read once per tap block. */
    val audioGeneration = atomic(0L)

    /**
     * Pinged when a worker records a first timestamp for a new epoch, and when the schedule
     * releases the frame a one-frame request asked for, so the actor's waits wake when the
     * thing happens instead of at their next 50 ms sample. Conflated: one token is enough,
     * every waiter re-reads its own conditions.
     */
    val landingArrived: Channel<Unit> =
        Channel(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Pinged by the actor when it changes [schedulerMode] and needs the schedule to act on it
     * now, so an idle scheduler wakes instead of sleeping out the rest of its 50 ms nap.
     */
    val schedulerNudge: Channel<Unit> =
        Channel(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Decoded audio that has left the decoder and has not yet reached the device.
     *
     * Counts what is queued in [decodedAudio] AND the one buffer the feeder is converting, so
     * a reading of zero means the handoff really is empty rather than momentarily so. The end
     * of stream reads it: the packet queue emptying says only that demuxing finished, and up
     * to five buffers of real audio can still be in here when it does.
     *
     * Raised by the decoder before it offers a buffer and lowered by the feeder once the
     * buffer is done with, in that order, so the count is an upper bound and never negative.
     */
    val audioInFlight = atomic(0)

    /**
     * Video frames the decoder has produced that have not reached the frame queue yet.
     *
     * The audio twin above exists because a drained decoder and an empty packet queue say
     * "demuxing and decoding finished", not "nothing is still on its way". The
     * video lane has the same gap between `videoDecoderReceive` returning a frame and
     * `handOver` submitting it, and end-of-stream questions asked in that gap would answer
     * that no frame can arrive while one is in a worker's hand.
     */
    val videoInFlight = atomic(0)

    /** What the video lane kept across a park that allows it (#1009). */
    val videoStash = VideoStash()

    /**
     * The end-of-stream token for the audio lane, set by the session and read by the feeder.
     *
     * The feeder answers by flushing the DSP tail and setting [audioTailFlushed]. Both are
     * cleared by a flush, because a seek away from the end makes the stream un-ended.
     */
    val audioEosRequested = atomic(false)

    /** Set by the feeder once the DSP tail is in the ring. The terminal state waits for it. */
    val audioTailFlushed = atomic(false)

    /**
     * Where the picture of an item ends whose sound ended before it, for the feeder to write
     * silence up to, or Long.MIN_VALUE; and how far the feeder answered (#1162).
     */
    val padSoundToUs = atomic(Long.MIN_VALUE)
    val soundPaddedToUs = atomic(Long.MIN_VALUE)

    /**
     * Where this turn of the item stops, so that the next pass of an A-B loop follows its last
     * sample before B in the ring (#467), or null. Given and lifted by the actor; the feeder
     * and the video lane hold everything at or after it. See [PassEnd].
     */
    val passEnd = atomic<PassEnd?>(null)

    /** The crossfade into the next item that the feeder mixes, or null (#434). */
    val crossfade = atomic<Crossfade?>(null)

    /** The epoch a crossfade was armed in, so an item fades out once an epoch. Actor only. */
    var crossfadeEpoch: Generation? = null

    /**
     * For a next item that a crossfade handed the ring to, where its feeder picks up (#434).
     * Set before the feeder starts, and read by it once.
     */
    var fadeInRest: FadeInRest? = null

    /**
     * Whether this turn of an A-B loop was given its end, or none, and the B it was given for.
     * Actor-owned, but for a pass, whose build gives them before it is handed over.
     */
    var turnDecided: Boolean = false
    var turnEndUs: Long? = null

    /**
     * Where to seek once the ring was taken back from an A-B loop's next pass, which loses the
     * sound the ring held before B, or [NO_POSITION]. Actor-owned; a seek clears it.
     */
    var resumeAfterTakeBackUs: Long = NO_POSITION

    val decodedVideoFrames = atomic(0L)

    /** Wall time each decoded frame took on the receive side; sorted only at the stats tick. */
    val decodeTimes = Percentiles(240)

    /** Set once [PlaybackWarning.CropIgnored] has been said for this session's video stream. */
    val cropIgnoredWarned = atomic(false)

    /** Packets thrown away before the decoder ever saw them. See FrameDropPolicy.LateAndDecode. */
    val droppedVideoBeforeDecode = atomic(0L)
    val lastVideoPtsUs = atomic(NO_POSITION)
    /**
     * The frame on screen and the end of its slot, as the scheduler last published them, or
     * null while the schedule is idle. A silent item's next pass starts at that end (#524).
     */
    val shownSlot = atomic<ShownSlot?>(null)
    val driftUs = atomic(0L)

    /**
     * How often the sound decoder was flushed. The actor raises it while the lanes are parked, so a
     * lane that kept a buffer through a park knows that it is void. The epoch cannot say it: a seek
     * that lands too late flushes again under the same one (#1840).
     */
    val soundFlushes = atomic(0)
    val discardBeforeUs = atomic(Long.MIN_VALUE)

    /**
     * The start of a pass whose reads begin a little before it for the sound. The pictures before the last
     * keyframe up to here are of no use, and decoding them can take as long as the pass has (#1849).
     */
    var pictureRunUpEndsAtUs = Long.MIN_VALUE

    /**
     * The target of an exact seek whose sound landed while the decoder was still on its way to
     * the picture. The video lane goes on throwing away what comes before it, and lifts it with
     * the first picture at or after it (#1101).
     */
    val latePictureTargetUs = atomic(Long.MIN_VALUE)

    /**
     * True while the first picture stands well after the sound that plays (#1830). The schedule shows
     * it when the sound reaches it, then lifts this. Set by the actor, cleared by a flush too.
     */
    val pictureJoinsLate = atomic(false)

    /** Packets the source gave, so the wait for a seek's landing can see that data still comes (#1128). */
    val packetsRead = atomic(0L)

    /** Before this, the video lane shows nothing. */
    val picturesFromUs: Long get() = maxOf(discardBeforeUs.value, latePictureTargetUs.value)

    /**
     * True while a backward step lands: the video lane keeps the newest frame below
     * [discardBeforeUs] instead of closing it, and shows that frame when the first one at or
     * after the target arrives. Set and cleared by the seek machine with [discardBeforeUs].
     */
    val landsBeforeTarget = atomic(false)
    /**
     * True while the video lane is parked: packets are discarded before the decoder.
     *
     * Not a drop. The drop counters mean the engine could not keep up, and reporting a
     * deliberate park through them would turn every backgrounded application into a
     * performance bug report.
     */
    val videoParked = atomic(false)
    /** The start of every line each subtitle stream has delivered, which no seek clears (#491). Actor only. */
    val subtitleLineStarts: MutableMap<Int, MutableSet<Long>> = HashMap()
    /** What ended the reads while memory still held something to play, or null (#1144). Actor only. */
    var readFailure: PlaybackError? = null
    /** The seek the source needs before it reads again, or null (#1152). Actor only. */
    var owedSeek: OwedSeek? = null
    /**
     * The position that stands while the clocks read another place, or [NO_POSITION]: during a redraw
     * of the held picture (#438), and before a picture that comes later than its sound (#1830).
     * Actor only.
     */
    var heldPositionUs: Long = NO_POSITION
    /** What a paused player told the sender of a real-time stream (#441). */
    val liveHold = LiveHold()

    /**
     * The container's tags as the listener has heard them (#423): those of the open, replaced by
     * a packet's new tags once that packet is heard. The snapshot shows these, not the source's
     * own, which change as soon as a packet is read, seconds early. Actor only.
     */
    var shownTags: Map<String, String> = source.metadata

    /** Tag changes the demux lane read, each with the media time it belongs at, until they are heard. */
    val tagChanges = atomic(emptyList<Pair<Long, Map<String, String>>>())

    /**
     * Timed events the demux lane read (#702), on the source's timeline, until the actor takes
     * them into the item's list.
     */
    val timedEventsRead = atomic(emptyList<io.github.yuroyami.kiteplayer.TimedEvent>())

    /** The item's cover picture, copied by the demux lane from the cover's one packet (#425). */
    val coverArt = atomic<io.github.yuroyami.kiteplayer.CoverArt?>(null)
    /** Set when the lane un-parks: packets are discarded until a keyframe the decoder can start from. */
    val videoWaitingForKeyframe = atomic(false)
    /** Audio-only precise boundary for a lane swap; video remains on the current epoch. */
    val audioSwitchDiscardBeforeUs = atomic(Long.MIN_VALUE)

    /**
     * Where a picture taken in place starts (#527). Its cache starts at the keyframe before the
     * position, so the frames before this are decoded and not shown, as a precise seek does.
     * Set by the actor with the video lanes parked, and cleared by the decode lane at the first
     * frame past it, or by a seek.
     */
    val pictureSwitchDiscardBeforeUs = atomic(Long.MIN_VALUE)
    val schedulerMode = atomic(SCHEDULER_IDLE)
    val damagedVideo = DamageCount()
    val damagedAudio = DamageCount()

    val firstVideo = FirstTimestamp()

    /** Before the precise discard, so the overshoot ladder judges the landing and not the filter. */
    val firstDecodedVideo = FirstTimestamp()
    val firstAudio = FirstTimestamp()
    val firstWorkerOutcome = atomic<WorkerOutcome?>(null)

    var demuxWorker: Worker? = null
    var videoDecodeWorker: Worker? = null
    var audioDecodeWorker: Worker? = null
    var audioFeedWorker: Worker? = null
    var videoScheduler: Worker? = null
    val jobs: MutableList<Job> = mutableListOf()

    /** The sole device-event collector, including a lazily-created audio path. */
    var audioEventJob: Job? = null

    /** A live swap refills the empty ring before restarting the device, without buffering video. */
    var audioDeviceNeedsStart: Boolean = false

    /**
     * True from a frame step until playback resumes or another seek starts. A step moves the
     * picture and leaves both clocks where they stopped, so the frame on screen is the position.
     */
    var pictureHoldsPosition: Boolean = false

    /** Demux-lane-only cadence cursor for inactive compressed-cache pruning. */
    var lastSwitchCachePrunePositionUs: Long = Long.MIN_VALUE

    /** The one in-flight subtitle rasterisation; a newer cue edge cancels and replaces it. */
    var rasterJob: RasterJob? = null

    /** Said once: the condition lasts as long as the file does. */
    var warnedAboutInterleaving: Boolean = false
    var warnedAboutDeviceUnderrun: Boolean = false

    /**
     * The furthest position this session has played or landed at, which is how long the media
     * has proved to be. Read when its length is only an estimate (#422). Actor-confined.
     */
    var furthestPositionUs: Long = 0L

    /** The starts of the lines each cache kept through the last seek, by the stream's index (#1387). */
    val keptLineStarts: MutableMap<Int, Set<Long>> = HashMap()

    /**
     * True while the demux lane is to look for the line that began before the place where the reads
     * landed (#1387). An open that starts at a position wants it from the start. See [LineLook].
     */
    val linesWanted = atomic(true)

    /**
     * How far each stream had been read when a [LineLook] took the reads elsewhere, or null while
     * they are where they play from. The lane goes back there before its next read, unless a seek
     * moves the reads first.
     */
    val readsAway = atomic<Map<Int, Long>?>(null)

    /**
     * The part of the file that was read in one go, and up to where the lines that ended were thrown
     * away since. The demux lane writes these, and the actor while that lane is parked.
     */
    var linesReadFromUs: Long = PlaybackCore.NO_POSITION
    var linesReadToUs: Long = PlaybackCore.NO_POSITION
    var linesDroppedToUs: Long = PlaybackCore.NO_POSITION

    /** Per-container-track cue history. Only the actor mutates these start-sorted tables. */
    val subtitleCueCaches: MutableMap<Int, MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>> =
        subtitleQueues.keys.associateWith { mutableListOf<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>() }
            .toMutableMap()

    /** The lines of each lane around the position as an app's filter made them (#1638). */
    val filteredLines = FilteredLines()
    val filteredLines2 = FilteredLines()

    /** The events of the typeset track that shows, with a filter or before one is set (#1638). */
    var assEvents: AssEventTable? = null

    /** The lookup cache over [subtitleCues]. Derived, so nothing has to keep it in step by hand. */
    val cueIndex: io.github.yuroyami.kiteplayer.subtitle.CueIndex =
        io.github.yuroyami.kiteplayer.subtitle.CueIndex()

    /** The cue store currently timed by the selector; external tracks use a detached table. */
    var subtitleCues: MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> =
        subtitleStream?.let { subtitleCueCaches.getValue(it.index) } ?: mutableListOf()

    /**
     * True while the primary lane reads a track nobody selected, only to draw its forced
     * pictures with subtitles off (#513). [Tracks.selectedSubtitle] then says null, and every
     * path that carries the selection into a new session reads [selectedSubtitleStream].
     */
    var subtitleFallback: Boolean = false

    /** The primary lane's track as the viewer knows it: none while it only draws forced pictures. */
    val selectedSubtitleStream: PlayerStreamInfo? get() = subtitleStream.takeUnless { subtitleFallback }

    /** Streams no decoder would take for the forced pictures, so they are not asked again each pass. */
    val forcedPicturesRefused: MutableSet<Int> = mutableSetOf()

    // The secondary subtitle lane: the same shape as the primary fields above, driven by
    // its own budgeted pass and timed by its own index; its cues are forced to the top before
    // rasterising. One slot per direction, exactly mpv's secondary-sid.
    var subtitle2Stream: PlayerStreamInfo? = null
    var subtitle2Decoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder? = null
    var subtitle2Queue: PacketQueue? = null
        set(value) {
            field = value
            publishSubtitleQueuesInUse()
        }
    var pendingSubtitle2Packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket? = null
    var subtitle2DecoderMayHaveOutput: Boolean = false
    var subtitle2Drained: Boolean = false
    var subtitle2DrainRefusals: Int = 0
    var subtitle2Cues: MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> = mutableListOf()
    var lastSubtitle2PruneCutoffUs: Long = Long.MIN_VALUE
    val cue2Index: io.github.yuroyami.kiteplayer.subtitle.CueIndex =
        io.github.yuroyami.kiteplayer.subtitle.CueIndex()

    /**
     * Whether [queue] is full enough to play from [positionUs]. A picture that stands for [readyUs] past it is
     * enough, however few packets there are: the slides of a lecture stand a minute apart, and waiting for a
     * second of them held the sound (#1920).
     */
    fun isReady(queue: PacketQueue, readyUs: Long, readyPackets: Int, positionUs: Long): Boolean {
        if (queue.isReady(readyUs, readyPackets)) return true
        return queue === videoQueue && pictureStands(maxOf(positionUs, originUs) + readyUs)
    }

    /**
     * Whether the last picture the decoder gave stands on the screen until [untilUs]: it says that it lasts that
     * long, or the next one, which waits in the queue or in the decoder, is only due then. A decoder keeps a
     * picture back until it has the packets after it, so one that is due sooner needs more reads (#1920).
     * A live stream has no position to measure from at its start.
     */
    fun pictureStands(untilUs: Long): Boolean {
        val queue = videoQueue ?: return false
        val pictures = video ?: return false
        if (preloading.value || source.realTime || firstVideo.of(queue.epoch) == null) return false
        // One is out and waits for its time, so the others that were read follow it.
        if (pictures.queuedFrames > 0 && (queue.newestEndUs ?: Long.MIN_VALUE) >= untilUs) return true
        val next = videoOwed.firstUs
        if (next != Long.MAX_VALUE) return next >= untilUs
        return pictureLastsToUs.value >= untilUs || (queue.firstStartUs ?: return false) >= untilUs
    }

    /** Until when the last picture the decoder gave says that it lasts. The video lane writes it. */
    val pictureLastsToUs = atomic(Long.MIN_VALUE)

    /** The times of the pictures the decoder took and has not given yet. */
    val videoOwed = OwedPictures()

    /**
     * A subtitle packet the decoder refused because its output side was full, retained so the
     * next pass retries it instead of losing the cue. Session thread only; closed on flush
     * and teardown like any other queued packet.
     */
    var pendingSubtitlePacket: io.github.yuroyami.kiteplayer.spi.PlayerPacket? = null

    /** True when receive() must be drained before another subtitle packet may be sent. */
    var subtitleDecoderMayHaveOutput: Boolean = false

    /** Last cutoff that paid a full cue-table prune scan; reset with every seek flush. */
    var lastSubtitlePruneCutoffUs: Long = Long.MIN_VALUE

    /** What the last published overlay showed, so an unchanged set publishes nothing. */
    var publishedCueKey: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>? = null

    /**
     * Whether the primary lane's decoder has taken the null packet that tells it the stream has
     * ended, and how often it refused it (#480). A decoder may hold its last cue until then.
     * Reset by every flush and every decoder change, because a drained decoder takes packets
     * again only after a flush. The secondary lane keeps its own pair.
     */
    var subtitleDrained: Boolean = false
    var subtitleDrainRefusals: Int = 0

    /** True while a recording holds what the viewer watches, so the demux lane tells it how far that is (#1842). */
    val recordsWatched = atomic(false)

    /**
     * Asks the demux lane to give back the packets past this time, in the file's microseconds (#1696), or [NO_POSITION] for no
     * wish. [Long.MAX_VALUE] keeps every packet and gives back only what the reader holds.
     */
    val giveBackPast = atomic(NO_POSITION)

    /** How far the reads for such a recording got, in the file's time. The demux lane writes it. */
    val recordingReadUs = atomic(Long.MIN_VALUE)

    /** The stop of a recording that waits for the reads to reach the picture it ends on. Actor only. */
    var recordingStop: RecordingStop? = null

    /**
     * Why a recording this session's source still makes ends when the session is released,
     * warned as [PlaybackWarning.RecordingStopped], or null when the caller ended it and nothing
     * is warned. The release finishes the file, after the workers are joined (#473).
     */
    var recordingEnd: String? = "the player closed the media being recorded"

    /** The surface size the published overlay was rasterised for, so a resize can redraw it. */
    var publishedCanvas: Pair<Int, Int>? = null

    /** Where the video lay under the published picture subtitles (#1491). */
    var publishedPicture: io.github.yuroyami.kiteplayer.spi.PictureArea? = null


    /** The typesetting lane drawing the selected ASS track, or null when the Kotlin tier does. */
    var typeset: TypesetLane? = null

    /** The [TypesetLane.key] of each track the typesetter gave back (#1363). */
    val typesetRefusedKeys = HashSet<String>()

    var videoStatus: StreamStatus = StreamStatus.Syncing
    var audioStatus: StreamStatus = StreamStatus.Syncing

    val workers: List<Worker>
        get() = listOfNotNull(demuxWorker, videoDecodeWorker, audioDecodeWorker, audioFeedWorker, videoScheduler)

    /**
     * One atomic snapshot: video plus only the audio lane that currently carries playback.
     *
     * A parked video lane is left out. Its packets are thrown away as they arrive, so its queue
     * is always empty, and counting it made the open wait 10 s for a picture and the
     * interleaving relief cut the audio as if video were starved (#374).
     */
    fun selectedQueues(): List<PacketQueue> {
        val queues = audioRouting.value.selectedQueues
        val idle = videoQueue?.takeIf { videoParked.value || !pictureComes } ?: return queues
        return queues.filter { it !== idle }
    }

    /** True once the video lane has put a picture on the schedule or thrown one away before a target. */
    val pictureArrived = atomic(false)

    /**
     * False when no picture is to be waited for: there is no video track, its lane is parked, or
     * it is the cover of a song whose one picture has already come (#1091). A cover is one
     * packet at the start of a file, which a seek reads again and discards.
     */
    val pictureComes: Boolean
        get() = videoStream != null && !videoParked.value &&
            !(videoStream?.isCoverArt == true && audioStream != null && pictureArrived.value)

    /**
     * True while the picture is over for now and its decoder holds nothing back. That decoder is not drained,
     * because a drained one starts again only on a keyframe, and a film of slides may have one in all (#1920).
     */
    val pictureRests = atomic(false)

    /** Where a picture that is read again after it was off joins what plays, from its keyframe on (#1859). */
    val pictureJoinsAtUs = atomic(Long.MIN_VALUE)

    /** True from the wish to read the picture again until the demux lane has emptied its queue for that (#1859). */
    val pictureReadAgain = atomic(false)

    /** The time of the last picture given to the schedule in this epoch. Video lane only. */
    var videoOfferedUs = Long.MIN_VALUE

    /** Packets the picture's decoder took since its last flush, less the pictures it gave. Video lane only. */
    var videoInDecoder = 0
        private set

    /** The decoder took a packet whose picture is due at [ptsUs], or at no time it states. Video lane only. */
    fun decoderTook(ptsUs: Long?) {
        videoInDecoder++
        if (ptsUs != null) videoOwed.took(ptsUs)
    }

    /** The decoder gave [frame]. Video lane only. */
    fun decoderGave(frame: io.github.yuroyami.kiteplayer.spi.VideoFrame) {
        videoInDecoder--
        pictureLastsToUs.value = frame.pts.micros + (frame.duration?.micros ?: 0L)
        videoOwed.gave(frame.pts.micros)
    }

    /** The decoder starts over, and holds nothing. Video lane only. */
    fun decoderEmptied() {
        videoInDecoder = 0
        pictureLastsToUs.value = Long.MIN_VALUE
        videoOwed.clear()
    }

    val videoDrained: Boolean get() = videoDecoder?.isDrained != false || pictureRests.value || keepsParkedPicture

    /**
     * True while the picture is off and its packets stay in the queue, from the keyframe before the position on,
     * so that the picture comes back without a seek and the sound plays on (#1859). They count toward the bytes
     * of the read-ahead, as they do while the picture plays, and are the first to go when the sound needs room.
     */
    val keepsParkedPicture: Boolean
        get() = videoParked.value && audioLane != null && videoStream?.isCoverArt == false

    /** True when the video track alone has ended and shown everything, while the sound may go on. */
    fun pictureIsOver(): Boolean {
        val queue = videoQueue ?: return true
        return queue.isEndOfStream && queue.count == 0 && videoDrained &&
            videoInFlight.value == 0 && (video?.queuedFrames ?: 0) == 0
    }

    fun decodersDrained(): Boolean =
        videoDrained && (audioDecoder?.isDrained ?: true)

    fun anyWorkerFinished(): Boolean = workers.any { it.isFinished }

    /** [anyWorkerFinished] without the worker named [but]. */
    fun anyWorkerFinished(but: String): Boolean = workers.any { it.isFinished && it.name != but }

    /** Frames that reached a screen, or would have if one were attached. */
    fun framesOut(video: VideoPlayback?): Long {
        if (video == null) return 0
        return video.submittedFrames + video.headlessFrames
    }

    /**
     * Frames the schedule let go of, refusals included.
     *
     * What "one frame went out" must mean for any wait: a renderer that refuses everything
     * still consumed the frame, and a wait that only counted successes never ended.
     */
    fun framesReleased(video: VideoPlayback?): Long = video?.releasedFrames ?: 0

    /** True for one picture that is the whole item, as a PNG file is, and not the cover of a song. */
    val isPictureFile: Boolean get() = videoStream?.isSparse == true && audioStream == null

    /** Whether a seek can go back in it. A picture file needs no source for that: its time is the player's own (#1662). */
    val goesBack: Boolean get() = source.seekable || isPictureFile

    val isStillImage: Boolean
        get() = videoStream.let { it != null && audioStream == null && (it.isCoverArt || it.isSparse) }
}

/** One draw of the subtitle overlay. Whoever sets [published] first, the draw or its retirer, decides whether it shows. */
internal class RasterJob(val published: kotlinx.atomicfu.AtomicBoolean, val job: kotlinx.coroutines.Job)
