// onTimeout is the select clause that makes an actor's wait cancellation free. Its alternative, a
// timeout wrapped around a receive, can consume a message and then be cancelled, which loses a command
// and suspends its caller for ever.
@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioPlayback
import io.github.yuroyami.kiteplayer.AudioClockSnapshot
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.spi.PassthroughAudioSink
import io.github.yuroyami.kiteplayer.AudioOutputState
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.chapterHolding
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HdrPolicy
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.LatencyQuality
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MasterClock
import io.github.yuroyami.kiteplayer.MediaInspection
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.Marker
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.SecondarySubtitlePlacement
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.HearingImpairedNotes
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.AudioSettings
import io.github.yuroyami.kiteplayer.AudioOutputDevice
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.PlaybackStats
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.QueueItemFailure
import io.github.yuroyami.kiteplayer.TimedWarning
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.ProbeDepth
import io.github.yuroyami.kiteplayer.EqualizerSettings
import io.github.yuroyami.kiteplayer.ReplayGainMode
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.FrameDropPolicy
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.SyncMode
import io.github.yuroyami.kiteplayer.TrackChange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoPlayback
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.SphericalView
import io.github.yuroyami.kiteplayer.StereoMode
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VariantFit
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.round
import kotlin.math.roundToLong
import kotlin.math.sign
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import io.github.yuroyami.kiteplayer.spi.ReadState
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import io.github.yuroyami.kiteplayer.KeyframeChoice
import io.github.yuroyami.kiteplayer.KiteTrace
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import io.github.yuroyami.kiteplayer.subtitle.sameAs
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The engine's session: one actor owning all playback state, and five workers doing the work.
 *
 * ### Why an actor
 *
 * Every piece of playback state lives here and is touched by one coroutine on one dispatcher: the
 * status, the epoch, the track selection, the published snapshot, and the decision about what happens
 * next. Accepted state-changing commands are messages: suspending calls carry one reply each, while
 * fire-and-forget calls discard or omit theirs. Terminal close is different by design: every close route
 * shares one result owned independently of any caller. After the actor returns, one independent finalizer
 * receives its immutable terminal outcome, closes the owned dispatchers, and becomes the sole writer of
 * the final snapshot and result. Those ownership periods never overlap. There is no lock to forget and no
 * field that two threads can disagree about. The workers own exactly what a single thread must own, a
 * demuxer cursor or a decoder context, and they communicate only through the queues and this actor's
 * messages.
 *
 * ### Why the loop is level triggered
 *
 * Each pass reads the state, decides, and may lower one shared wake-up deadline. No handler is a
 * transition hook, and no handler is the only chance to notice something. A condition that becomes true
 * at an inconvenient moment is simply noticed on the next pass, which is what makes it impossible for a
 * command sequence to wedge the player: there is no edge to miss. Handlers run in one fixed order, and
 * that order is data rather than a hand-written sequence of calls, so a test asserts it directly.
 *
 * ### Why quiescence and not just generations
 *
 * Every packet, frame and clock carries the epoch it belongs to, and anything stale is discarded at the
 * next hop. That is defence in depth and it is not enough on its own. A tag says that work is stale; it
 * does not say whether a worker is inside a decoder, a queue or a real-time device callback right now.
 * So a seek stops the sink, asks every worker to park at a boundary of its own choosing, waits for the
 * acknowledgements, and only then flushes decoders and clears buffers. See [runSeek].
 */
internal class PlaybackCore(
    config: PlayerConfig,
    private val backend: MediaBackend,
    private val output: OutputBackend,
    private val dispatchers: PlaybackDispatchers,
    /**
     * Whether tearing the session down also closes [dispatchers].
     *
     * True by default, because the usual owner is a player whose `close` is the last thing anyone calls
     * and whose worker threads must not outlive it. False when a caller shares one dispatcher set
     * between sessions, which a virtual-time test does.
     */
    private val closeDispatchers: Boolean = true,
    /**
     * How long teardown is allowed to run before it reports a compromised runtime.
     *
     * Production uses [CLOSE_DEADLINE]. A direct core test supplies zero to make the failure path
     * deterministic; the facade never exposes this override.
     */
    private val closeDeadline: Duration = CLOSE_DEADLINE,
    /**
     * The job this session's coroutines hang under.
     *
     * Null makes the session's lifetime its own, which is what a player whose `close` is the only end it
     * has wants. A caller that already has a lifetime, a test scope or an application scope, passes it
     * here so that cancelling that lifetime takes the session with it rather than leaving five workers
     * running.
     */
    parent: Job? = null,
    /**
     * Whether [statusHistory] and [illegalTransitions] are kept. Tests turn it on; a player does
     * not, because it lives as long as its application and both lists would grow at every pause
     * and every seek for all that time (#481).
     */
    private val recordTransitions: Boolean = false,
    /** Whether a browser owns this player's connections, so the proxy is left out (#703). A test overrides it. */
    private val browserOwnsSockets: Boolean = io.github.yuroyami.kiteplayer.internal.browserOwnsSockets,
) : AutoCloseable {

    private val clock = output.clock

    /** The configuration in force. [CoreCommand.Reconfigure] replaces it, on the actor (#1246). */
    private val configCell = atomic(config)
    private val config: PlayerConfig get() = configCell.value

    private val scope = CoroutineScope(
        dispatchers.session + SupervisorJob(parent) + CoroutineName("kiteplayer-session"),
    )

    /**
     * The work the player starts outside a session's jobs: a thumbnail read and an in-place variant
     * switch. Close cancels it, so neither reads the network for a released player nor reports a
     * warning after the terminal state (#796).
     */
    private val looseWork = SupervisorJob(scope.coroutineContext[Job])

    /**
     * The rasterizer with the application's fonts (#1382). Read on the raster lane only, because a font
     * takes a while to read.
     */
    private val fontedRasterizer by lazy {
        output.subtitleRasterizer?.also { rasterizer ->
            val fonts = config.subtitles.fonts
            // A cue in another font is better than none.
            if (fonts.isNotEmpty()) { val _ = runCatching { rasterizer.useFonts(fonts) } }
        }
    }

    private val commands = Channel<CoreCommand>(Channel.UNLIMITED)
    private val outcomes = Channel<WorkerOutcome>(Channel.UNLIMITED)

    /** What the worker loops see of the player (#1281). */
    private val workerHost = object : WorkerHost {
        override val config: PlayerConfig get() = configCell.value
        override val positionUs: Long get() = publishedPositionMicros.value
        override val speed: Double get() = speedCell.value
        override val audioDelay: Duration get() = audioDelayCell.value
        override val audibleRate: Double get() = publishedAudioClock.value.rate
        override val transportStamp: TransportStamp get() = transport.value
        override fun warn(warning: PlaybackWarning) = this@PlaybackCore.warn(warning)
        override fun emitEvent(event: PlayerEvent) = this@PlaybackCore.emitEvent(event)
        override fun onActor(step: suspend () -> Unit) {
            commands.trySend(CoreCommand.StreamsChanged(step))
        }
        override fun finished(outcome: WorkerOutcome) {
            outcomes.trySend(outcome)
        }
        override fun askForOutput(change: (OutputChange?) -> OutputChange?) = outputChangeAsked.update(change)
        override fun deliverToTaps(epoch: Generation, pts: Pts, samples: FloatArray, frames: Int, format: AudioFormat) =
            this@PlaybackCore.deliverToTaps(epoch, pts, samples, frames, format)
        override suspend fun adoptCaptions(session: OpenSession, stream: PlayerStreamInfo) =
            this@PlaybackCore.adoptCaptions(session, stream)
        override suspend fun adoptJoinedAudio() = this@PlaybackCore.adoptJoinedAudio()
        override fun adoptLines(session: OpenSession, epoch: Generation, lines: List<FoundLines>) =
            this@PlaybackCore.adoptLines(session, epoch, lines)
        override suspend fun adoptLayout(
            session: OpenSession,
            listed: List<PlayerStreamInfo>?,
            programs: List<MediaProgram>?,
            reading: List<Int>,
        ) = this@PlaybackCore.adoptLayout(session, listed, programs, reading)
        override fun itemFloorUs(session: OpenSession): Long = this@PlaybackCore.itemFloorUs(session)
        override fun pictureEndUs(session: OpenSession, ptsUs: Long): Long = this@PlaybackCore.pictureEndUs(session, ptsUs)
        override fun soundEndUs(session: OpenSession, untilUs: Long): Long = this@PlaybackCore.soundEndUs(session, untilUs)
        override fun readyUs(session: OpenSession): Long = this@PlaybackCore.readyUs(session)
        override fun readyPackets(session: OpenSession): Int = this@PlaybackCore.readyPackets(session)
    }

    private val workers = SessionWorkers(workerHost, dispatchers, clock, scope)

    /** Starts the workers of [session], with what the actor keeps for them brought up to date first. */
    private fun startWorkers(session: OpenSession) {
        tapsDiscontinuous(session)
        armJoin(session)
        workers.start(session, requestedEpoch)
    }

    /** Commands taken off the channel but not yet executed, so nothing is lost to a preemption check. */
    private val heldCommands = ArrayDeque<CoreCommand>()

    /**
     * The newest waiting value of each latest-value setting, by its kind (#483). A kind with a
     * value here has exactly one [CoreCommand.ApplyLatest] in the mailbox, so a storm of volume
     * changes holds one command, not one per call.
     */
    private val latestSettings = HashMap<kotlin.reflect.KClass<out CoreCommand>, CoreCommand>()
    private val latestLock = kotlinx.atomicfu.locks.SynchronizedObject()

    /** Requests of the public calls in the mailbox, which [MAX_WAITING_REQUESTS] bounds (#483). */
    private val waitingRequests = atomic(0)

    /** Waiting requests and settings, for a test that checks the mailbox stays bounded. */
    internal val waitingInMailbox: Int
        get() = waitingRequests.value + kotlinx.atomicfu.locks.synchronized(latestLock) { latestSettings.size }

    /**
     * The reply of the request that built the session that is open or being opened, or null after a
     * stop. A cancelled request's stop names its reply, and only stops while it is still this (#410).
     * The queue's own advance builds with a reply nobody holds, so no earlier request owns the next item.
     */
    private var sessionOwner: Any? = null
    private val heldOutcomes = ArrayDeque<WorkerOutcome>()

    private val snapshotState = MutableStateFlow(PlayerSnapshot())
    private val progressState = MutableStateFlow(Progress())
    private val statsState = MutableStateFlow(PlaybackStats())

    /**
     * The cues showing right now.
     *
     * Its own flow rather than a field on the snapshot, because it changes on every cue edge, which
     * on a dense track is several times a second: putting it in the snapshot would make every
     * consumer of any other field recompose at that rate.
     */
    private val cuesState =
        MutableStateFlow<List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>>(emptyList())

    /** The open item's cover picture (#425). Written by the actor. */
    private val coverArtState = MutableStateFlow<io.github.yuroyami.kiteplayer.CoverArt?>(null)
    val coverArt: StateFlow<io.github.yuroyami.kiteplayer.CoverArt?> get() = coverArtState

    /** The timed events of the open item, by position (#702). Published by the actor only. */
    private val timedEventsState = MutableStateFlow<List<io.github.yuroyami.kiteplayer.TimedEvent>>(emptyList())
    val timedEvents: StateFlow<List<io.github.yuroyami.kiteplayer.TimedEvent>> get() = timedEventsState
    private val interstitialState = MutableStateFlow<io.github.yuroyami.kiteplayer.InterstitialPlayback?>(null)
    val interstitial: StateFlow<io.github.yuroyami.kiteplayer.InterstitialPlayback?> get() = interstitialState

    suspend fun skipInterstitial(): Boolean {
        val reply = CompletableDeferred<Boolean>()
        send(CoreCommand.SkipInterstitial(reply))
        return awaitReply(reply)
    }
    private val eventSink = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 64)

    /** The loudest volume this player accepts, from its configuration. See `AudioConfig.volumeCeiling`. */
    val volumeCeiling: Float get() = config.audio.volumeCeiling

    val subtitleCues: StateFlow<List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>>
        get() = cuesState.asStateFlow()

    val snapshots: StateFlow<PlayerSnapshot> get() = snapshotState.asStateFlow()
    val progress: StateFlow<Progress> get() = progressState.asStateFlow()
    val stats: StateFlow<PlaybackStats> get() = statsState.asStateFlow()
    val events: SharedFlow<PlayerEvent> get() = eventSink.asSharedFlow()

    /** The queues of the lossless collectors, replaced whole so [emitEvent] reads them without a lock. */
    private val eventTaps = atomic(emptyList<SendChannel<PlayerEvent>>())

    /**
     * Every event, with none dropped: each collector gets a queue of its own with no limit, fed
     * beside [events] rather than from it, so a collector of [events] that falls behind cannot cost
     * this one an event (#414). The queue is registered before the first suspension, so a collector
     * started undispatched has every event from then on.
     */
    val losslessEvents: Flow<PlayerEvent> = flow {
        val tap = Channel<PlayerEvent>(Channel.UNLIMITED)
        eventTaps.update { it + tap }
        try {
            for (event in tap) emit(event)
        } finally {
            eventTaps.update { taps -> taps.filterNot { it === tap } }
            tap.cancel()
        }
    }

    // Actor-confined state until the actor returns. The close finalizer then owns status, lastError and
    // the one terminal snapshot exclusively; every other field is immutable to it.
    private var status: PlaybackStatus = PlaybackStatus.Idle
    private var media: MediaItem? = null
        set(value) {
            // Another item has its own window, and the item's time starts at the window it opens with (#677).
            // Only an interstitial comes back to the item it left, which goes on counting (#1111).
            if (value?.uri != field?.uri) liveOriginUs = keptLiveOrigin?.takeIf { it.first == value?.uri }?.second
            // The same item with one field changed, such as a title or a variant, keeps where its
            // time starts, which is the session's to say (#1102).
            val same = value != null && value.uri == field?.uri && value.clip == field?.clip
            field = value
            if (!same) itemOriginMicros.value = value.clipOriginUs()
        }

    /** Where the time of this item starts in its file before a session says better: its clip's start. */
    private fun MediaItem?.clipOriginUs(): Long = this?.clip?.start?.inWholeMicroseconds ?: 0L

    /**
     * Where the open item's time starts on its stream's own clock, for a live stream with a window
     * (#677): the window's start at the item's first open. Every later open of the item, a seek's
     * included, keeps it, so the position runs on across them. Actor only.
     */
    private var liveOriginUs: Long? = null

    /** The address and [liveOriginUs] of the live stream an interstitial interrupted, while its assets play (#1111). */
    private var keptLiveOrigin: Pair<String, Long>? = null

    /** Told once per open: the same disagreement does not become a warning per seek. */
    private var divergencesReported: Boolean = false

    /**
     * The queue: the items and the cursor. Empty and -1 outside queue playback.
     *
     * The items are the actor's own and published in every snapshot, so they sit in a list nobody
     * can change, this actor included: every edit builds a new one. The list a caller passed used
     * to be kept as it was, and an edit to it, or through a snapshot from Java, changed the queue
     * under the session (#409).
     */
    private var queueItems: List<MediaItem> = emptyList()
        set(value) {
            field = if (value is ReadOnlyList) value else ReadOnlyList(value.toList())
        }
    private var queueIndex: Int = -1

    /** Positions into [queueItems] that failed to open and were skipped, until each opens (#487). */
    private var failedQueueIndices: Set<Int> = emptySet()

    /**
     * Shuffle as an order OVER the queue rather than a reorder OF it.
     *
     * [queueOrder] holds positions into [queueItems] in play order, and everything that walks the
     * queue walks it: next, previous, and the advance at the end of an item. With shuffle off it
     * is the plain 0, 1, 2. The items themselves never move, so the list an application shows is
     * always the list someone built, and turning shuffle off needs nothing put back.
     */
    private var shuffleEnabled = false

    /** Positions to announce on crossing, sorted. Player-level: they outlive the item. */
    private var markers: List<Marker> = emptyList()

    /** The published position at the last marker pass, and the seek epoch it was read in. */
    private var markerCursorUs: Long = NO_POSITION
    private var markerCursorEpoch: Generation? = null

    /** The same cursor for the item's timed events (#702), which follow the markers' rules. */
    private var timedCursorUs: Long = NO_POSITION
    private var timedCursorEpoch: Generation? = null
    private var shuffleRandom: Random = Random.Default
    private var queueOrder: List<Int> = emptyList()

    /**
     * The order of the next lap, drawn once when the queue first looks past the end of this one
     * with [io.github.yuroyami.kiteplayer.QueueConfig.reshuffleEachLap] on, so the preload and the
     * advance agree on what follows, and taken up when the queue moves forward from [lapEndIndex]
     * to its first item (#488). Any other move, an edit or a new order drops it.
     */
    private var nextLapOrder: List<Int>? = null
    private var lapEndIndex: Int = -1

    /** The chapter the last ChapterChanged named, as an index; MIN_VALUE forces the first emit. */
    private var lastChapterIndex: Int = Int.MIN_VALUE

    /** One parsed external subtitle file: a synthetic track and its ready cue table. */
    private class ExternalSubtitleTrack(
        val id: TrackId,
        val info: TrackInfo,
        val cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        /** The whole text of an ASS or SSA file, for the typesetter. Null for other formats. */
        val script: String? = null,
        /** Where the file came from and how it was asked to be read, for a reload (#515). */
        val source: SubtitleSource,
        /** How many times this track was read again, so the typesetter knows a reload from a reselection. */
        val revision: Int = 0,
        /** True for the lyrics of the media's own tags (#443), which have no file to read again. */
        val fromTags: Boolean = false,
        /**
         * The frame rate the cue times were counted at by assumption, until the video's own rate
         * replaces it (#492). Null once it has, and for a file whose times are times.
         */
        val assumedFrameRate: Double? = null,
        /** The read of a file listed before it came in (#1386), or null once the track has its cues. */
        val reading: Deferred<ExternalSubtitleParse>? = null,
    )

    /** What waits for the files of the open item that were listed before they were read (#1386). */
    private var listedSubtitleReads: Job? = null

    /** The media item's parsed external subtitle files, in declaration order. */
    private var externalSubtitleTracks: List<ExternalSubtitleTrack> = emptyList()

    /** The external track currently timing cues, or null when none is. */
    private var selectedExternalSubtitle: TrackId? = null
    private var selectedExternalSubtitle2: TrackId? = null

    /** An external selection waiting for handleTrackChanges to finish its container rebuild. */
    private var pendingExternalSubtitle: TrackId? = null

    private fun isExternalSubtitle(track: TrackId?): Boolean =
        track != null && externalSubtitleTracks.any { it.id == track }

    /**
     * Parses the media item's external subtitle files: each becomes a selectable
     * synthetic subtitle track whose cues run through the SAME timing path container cues use.
     * A file that cannot be read or parsed warns typed and is skipped; the open never fails
     * over a subtitle.
     *
     * Reads the declared subtitle files, before any session exists.
     *
     * Split from [adoptExternalSubtitles] so an open can know whether a file flagged
     * [SubtitleSource.selectImmediately] will really load BEFORE it decides whether to select the
     * container's own subtitle stream. Deciding first and finding out afterwards is how a flagged
     * file that turned out to be unreadable left the viewer with no subtitles at all, which is
     * worse than the defect it was fixing. Nothing here touches the session.
     *
     * The files are read side by side, and this waits only for those that can decide the choice at
     * open: a flagged one, one the language preferences match, and one of this device. Any other
     * file still on its way is listed by what its name says, and [readListedSubtitles] brings its
     * lines in later (#1386). One subtitle server that did not answer used to hold the film for
     * thirty seconds.
     */
    private suspend fun parseExternalSubtitles(
        item: MediaItem,
        report: (PlaybackWarning) -> Unit = ::warn,
    ): List<ExternalSubtitleTrack> {
        if (item.externalSubtitles.isEmpty()) return emptyList()
        val preferences = LanguagePreferences(config.subtitles.preferredLanguages)
        val listed = item.externalSubtitles.mapIndexed { index, source ->
            // TrackId's own convention: external ids are negative, printed external1, external2...
            val id = TrackId(-(index + 1))
            val hints = subtitleNameHints(source.uri)
            TrackInfo(
                id = id,
                kind = TrackKind.Subtitle,
                codec = externalSubtitleCodecNamed(source.uri),
                language = source.language ?: hints.language,
                title = source.title ?: source.uri.substringAfterLast('/'),
                isForced = hints.forced,
                isAccessibility = hints.hearingImpaired,
            )
        }
        val decides = item.externalSubtitles.indices.filterTo(HashSet()) { index ->
            val source = item.externalSubtitles[index]
            // A file of this device is read at once, so it is listed as what it holds.
            source.selectImmediately || source.io == null && !source.uri.contains("://") ||
                preferences.match(listed[index].language, listed[index].title) != null
        }
        val places = Semaphore(SUBTITLE_READS_AT_ONCE)
        val reads = arrayOfNulls<Deferred<ExternalSubtitleParse>>(listed.size)
        // The deciding ones ask first, so a server that hangs on another file cannot take their place.
        for (index in listed.indices.sortedBy { it !in decides }) {
            reads[index] = scope.async {
                try {
                    places.withPermit { parseExternalSubtitle(item.externalSubtitles[index], listed[index].id, item, report) }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Throwable) {
                    ExternalSubtitleParse.Failed("the external subtitle file could not be read${causeDetail(failure)}")
                }
            }
        }
        try {
            decides.forEach { reads[it]?.await() }
        } catch (failure: Throwable) {
            reads.forEach { it?.cancel() }
            throw failure
        }
        return listed.mapIndexedNotNull { index, info ->
            val source = item.externalSubtitles[index]
            val reading = checkNotNull(reads[index])
            if (!reading.isCompleted) {
                ExternalSubtitleTrack(id = info.id, info = info, cues = emptyList(), source = source, reading = reading)
            } else {
                when (val parsed = reading.await()) {
                    is ExternalSubtitleParse.Loaded -> parsed.track
                    is ExternalSubtitleParse.Failed -> {
                        report(PlaybackWarning.SubtitleSourceUnreadable(source.uri, parsed.reason))
                        null
                    }
                }
            }
        }
    }

    /** Waits for each file of [files] that is still on its way, and has the actor take it in (#1386). */
    private fun readListedSubtitles(files: List<ExternalSubtitleTrack>) {
        listedSubtitleReads?.cancel()
        listedSubtitleReads = null
        val waiting = files.filter { it.reading != null }
        if (waiting.isEmpty()) return
        listedSubtitleReads = scope.launch {
            try {
                coroutineScope {
                    for (track in waiting) launch {
                        val parsed = checkNotNull(track.reading).await()
                        commands.trySend(CoreCommand.ExternalSubtitleRead { adoptListedSubtitle(track, parsed) })
                    }
                }
            } finally {
                waiting.forEach { it.reading?.cancel() }
            }
        }
    }

    /**
     * Puts the lines of a listed file in its place in the track table. A track that a reload replaced,
     * or that another item's table took the place of, is not [listed] any more and takes nothing.
     */
    private suspend fun adoptListedSubtitle(listed: ExternalSubtitleTrack, parsed: ExternalSubtitleParse) {
        val at = externalSubtitleTracks.indexOfFirst { it === listed }
        if (at < 0) return
        when (parsed) {
            is ExternalSubtitleParse.Failed -> {
                warn(PlaybackWarning.SubtitleSourceUnreadable(listed.source.uri, parsed.reason))
                if (selectedExternalSubtitle2 == listed.id) {
                    selectedExternalSubtitle2 = null
                    tracks = tracks.copy(selectedSecondarySubtitle = null)
                }
                withdrawExternalSubtitle(listed.id)
            }
            is ExternalSubtitleParse.Loaded -> replaceExternalSubtitle(at, onVideoFrameRate(parsed.track))
        }
    }

    /**
     * [parseExternalSubtitles] for an open, while the actor keeps reading its mailbox (#412).
     *
     * A stop or a close cancels the read and preempts the open, as it preempts the backend open. The
     * read runs in the player's scope rather than under this call, so a reader that ignores the
     * cancel cannot hold the actor, and a reader it makes anyway is closed by the read itself.
     *
     * @throws OpenPreempted when a stop or a close came first.
     */
    private suspend fun readOpenSubtitles(item: MediaItem): List<ExternalSubtitleTrack> {
        if (item.externalSubtitles.isEmpty()) return emptyList()
        val reading = scope.async { parseExternalSubtitles(item) }
        while (!reading.isCompleted) {
            if (preempted()) {
                reading.cancel()
                throw OpenPreempted()
            }
            withTimeoutOrNull(WORKER_POLL) { reading.join() }
        }
        return reading.await()
    }

    /**
     * Merges what [parseExternalSubtitles] read into the session's track table, with the lyrics of
     * the media's own tags (#443): a track when their lines carry LRC stamps, and the snapshot's
     * [PlayerSnapshot.lyrics] when they carry none.
     */
    private fun adoptExternalSubtitles(item: MediaItem, parsed: List<ExternalSubtitleTrack>) {
        // Every DECLARED file mints an id, loaded or not: the count of loaded tracks
        // used to seed addExternalSubtitle's next id, which collided with a declared track as
        // soon as one earlier declaration had failed to load.
        externalSubtitleIdsMinted = item.externalSubtitles.size
        tagLyricsText = null
        val lyricsTrack = tagLyricsTrack(item)
        val files = parsed.map(::onVideoFrameRate)
        val adopted = if (lyricsTrack == null) files else files + lyricsTrack
        externalSubtitleTracks = adopted
        if (adopted.isNotEmpty()) {
            tracks = tracks.copy(all = tracks.all + adopted.map { it.info })
        }
        readListedSubtitles(files)
    }

    /**
     * The track of the lyrics the open media's tags carry with LRC stamps, minted after the declared
     * files, or null. Lyrics without stamps, and stamped lyrics no parser here reads, are kept as
     * [tagLyricsText] for the snapshot instead.
     */
    private fun tagLyricsTrack(item: MediaItem): ExternalSubtitleTrack? {
        val active = session ?: return null
        val found = tagLyrics(active.source.metadata)
            ?: active.audioStream?.let { tagLyrics(it.metadata) }
            ?: return null
        val cues = if (looksLikeLrc(found.text)) {
            runCatching { backend.subtitleFileParser()?.parse(found.text, false) }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        if (cues.isEmpty()) {
            tagLyricsText = found.text
            return null
        }
        externalSubtitleIdsMinted++
        val id = TrackId(-externalSubtitleIdsMinted)
        return ExternalSubtitleTrack(
            id = id,
            info = TrackInfo(
                id = id,
                kind = TrackKind.Subtitle,
                codec = TAG_LYRICS_CODEC,
                language = found.language,
                title = "Lyrics",
                isDefault = true,
            ),
            cues = cues,
            source = SubtitleSource(uri = item.uri, language = found.language, title = "Lyrics"),
            fromTags = true,
        )
    }

    /**
     * Selects the lyrics of the media's own tags when the open chose no other subtitle (#443): by a
     * language preference they match, or as the media's default when the configuration selects one.
     * A song's lyrics are its only words, so nothing else competes with them.
     */
    private suspend fun selectTagLyricsIfNoneShows() {
        if (tracks.selectedSubtitle != null || selectedExternalSubtitle != null) return
        val lyrics = externalSubtitleTracks.firstOrNull { it.fromTags } ?: return
        val preferred = LanguagePreferences(config.subtitles.preferredLanguages).matches(lyrics.info.language)
        if (!preferred && !config.subtitles.autoSelect) return
        applyExternalSubtitle(lyrics.id)
    }

    private sealed interface SubtitleBytes {
        class Read(val bytes: ByteArray) : SubtitleBytes
        class Refused(val reason: String) : SubtitleBytes
    }

    /**
     * The bytes of one external subtitle file, from whichever door it has.
     *
     * The caller's own reader first. An address with a scheme then goes through the same resolver
     * as a film's, so an `smb:` address, a resource or a scheme of the app's own loads too, and a
     * `file:` address no resolver takes is read as the path it names (#1250). A bare path is read
     * as a file, and goes to the app's own resolver when there is no such file. The network road carries the [parent] item's headers only to the item's own
     * scheme, host and port, where a subtitle beside a signed URL is almost always served.
     */
    private suspend fun readSubtitleBytes(
        source: SubtitleSource,
        parent: MediaItem?,
        limit: FileLimit = SubtitleFileLimit,
    ): SubtitleBytes {
        // The stall limit starts before the reader exists, so a factory or a resolver that never
        // answers is bounded as a silent read is (#412).
        val stallLimit = config.buffer.stallTimeout
        val factory = source.io
        if (factory != null) {
            val reader = when (val opened = openSubtitleReader(stallLimit) { factory.open() }) {
                is SubtitleReader.Opened -> opened.reader ?: return SubtitleBytes.Refused("its reader opened nothing")
                SubtitleReader.TimedOut -> return SubtitleBytes.Refused("its reader did not open within $stallLimit")
                is SubtitleReader.Failed -> return SubtitleBytes.Refused("its reader failed${causeDetail(opened.cause)}")
            }
            return readOrRefuse(reader, source.uri, limit) { "its reader failed${causeDetail(it)}" }
        }
        val path = localPathOf(source.uri)
        val barePath = path != null && !source.uri.startsWith("file:", ignoreCase = true)
        if (barePath) {
            val local = withContext(dispatchers.parse) { readLocalSubtitle(path, limit) }
            if (local != null || config.network.ioResolver == null) return local ?: SubtitleBytes.Refused(NO_SUCH_FILE)
        }
        val headers = if (parent != null && sameHttpOrigin(source.uri, parent.uri)) parent.headers else emptyMap()
        val opened = openSubtitleReader(stallLimit) {
            resolveMediaIo(MediaItem(source.uri, headers = headers), config.network, openContext())
        }
        val reader = when (opened) {
            is SubtitleReader.Opened -> opened.reader
            SubtitleReader.TimedOut -> return SubtitleBytes.Refused("the address did not answer within $stallLimit")
            is SubtitleReader.Failed ->
                return SubtitleBytes.Refused("the address could not be reached${causeDetail(opened.cause)}")
        }
        if (reader != null) return readOrRefuse(reader, source.uri, limit) { "the address could not be read${causeDetail(it)}" }
        if (path == null) {
            return SubtitleBytes.Refused(
                "nothing here can fetch an address; add the network module or give the source its own reader",
            )
        }
        return (if (barePath) null else withContext(dispatchers.parse) { readLocalSubtitle(path, limit) }) ?: SubtitleBytes.Refused(NO_SUCH_FILE)
    }

    /** The file at [path], or null when there is none to read. */
    private fun readLocalSubtitle(path: String, limit: FileLimit): SubtitleBytes? = when (val file = readExternalFile(path, limit)) {
        is ExternalFile.Read -> SubtitleBytes.Read(file.bytes)
        ExternalFile.TooLarge ->
            SubtitleBytes.Refused("it holds more than ${limit.bytes} bytes, and a ${limit.noun} that large is not one")
        ExternalFile.Unreadable -> null
    }

    private sealed interface SubtitleReader {
        class Opened(val reader: MediaIo?) : SubtitleReader
        object TimedOut : SubtitleReader
        class Failed(val cause: Throwable) : SubtitleReader
    }

    /**
     * A subtitle file's reader from [open], within [limit] (#412).
     *
     * A reader that [open] hands back after the limit has passed, or after the task was cancelled,
     * has no one else to close it, so it is closed here, and a reader handed on is closed by
     * [readWholly] alone: either way, exactly once. A cancellation of the task itself is its own
     * end and is thrown on. One the reader threw while the task still runs, such as the timeout of
     * an app's own `withTimeout`, is a failed reader (#589): thrown on, it closed the whole player.
     */
    private suspend fun openSubtitleReader(limit: Duration, open: suspend () -> MediaIo?): SubtitleReader {
        var made: MediaIo? = null
        try {
            val opened = withTimeoutOrNull(limit) {
                made = open()
                true
            }
            if (opened == true) return SubtitleReader.Opened(made)
            val _ = made?.let { runCatching { it.close() } }
            return SubtitleReader.TimedOut
        } catch (failure: Throwable) {
            val _ = made?.let { runCatching { it.close() } }
            throwIfOwnCancellation(failure)
            return SubtitleReader.Failed(failure)
        }
    }

    /** [readWholly], with a failure read as a refusal that [reason] words, and the task's own cancellation thrown on. */
    private suspend fun readOrRefuse(reader: MediaIo, uri: String, limit: FileLimit, reason: (Throwable) -> String): SubtitleBytes = try {
        readWholly(reader, uri, limit)
    } catch (failure: Throwable) {
        throwIfOwnCancellation(failure)
        SubtitleBytes.Refused(reason(failure))
    }

    /**
     * Reads a whole subtitle file, and refuses one that is not a subtitle file.
     *
     * Subtitles are small. The cap is what stops a wrong address, or a server answering with a
     * film, from being pulled entirely into memory before anything notices it is not text.
     */
    private suspend fun readWholly(reader: MediaIo, uri: String, limit: FileLimit): SubtitleBytes = reader.use { io ->
        val declared = io.size
        var bytes = ByteArray(0)
        var total = 0
        // How a file begins says what it is, and a film's worth of pictures may be larger (#1094).
        var most = limit.most
        val chunk = ByteArray(SUBTITLE_READ_CHUNK)
        // The open waits for this file on the actor, so a reader that stops answering would hold
        // the open for ever. The stall timeout bounds each read, and the file is then skipped.
        val stallLimit = config.buffer.stallTimeout
        // A 0 means "nothing yet, more may come", as MediaIo.read says. Only -1 ends the file, and
        // a run of zeros shares the same stall bound (#215).
        var waitingSinceNanos: Long? = null
        while (true) {
            val read = withTimeoutOrNull(stallLimit) { io.read(chunk, 0, chunk.size) }
                ?: return@use SubtitleBytes.Refused("no bytes arrived for $stallLimit")
            if (read < 0) break
            if (read == 0) {
                val now = clock.nanos()
                val since = waitingSinceNanos ?: now.also { waitingSinceNanos = it }
                if ((now - since).nanoseconds >= stallLimit) {
                    return@use SubtitleBytes.Refused("no bytes arrived for $stallLimit")
                }
                delay(SUBTITLE_EMPTY_READ_RETRY)
                continue
            }
            waitingSinceNanos = null
            if (total + read > bytes.size) {
                val known = declared?.takeIf { it <= most && it >= total + read }?.toInt()
                bytes = bytes.copyOf(known ?: maxOf(total + read, bytes.size * 2))
            }
            chunk.copyInto(bytes, total, 0, read)
            total += read
            if (total >= SUBTITLE_HEAD_BYTES) most = limit.of(bytes, total)
            if (declared != null && declared > most) {
                return@use SubtitleBytes.Refused(
                    "it declares $declared bytes, and a ${limit.noun} over $most is not one",
                )
            }
            if (total > most) {
                return@use SubtitleBytes.Refused(
                    "it is over $most bytes, which no ${limit.noun} is",
                )
            }
        }
        if (total == 0) return@use SubtitleBytes.Refused("it is empty")
        if (total != bytes.size) bytes = bytes.copyOf(total)
        SubtitleBytes.Read(bytes)
    }

    private sealed interface ExternalSubtitleParse {
        class Loaded(val track: ExternalSubtitleTrack) : ExternalSubtitleParse
        class Failed(val reason: String) : ExternalSubtitleParse
    }

    /** One external subtitle file to one synthetic track, or the sentence saying why not. */
    private suspend fun parseExternalSubtitle(
        sourceFile: SubtitleSource,
        id: TrackId,
        parent: MediaItem?,
        report: (PlaybackWarning) -> Unit = ::warn,
    ): ExternalSubtitleParse {
        val parser = backend.subtitleFileParser()
            ?: return ExternalSubtitleParse.Failed(
                "this backend supplies no subtitle file parser, so external files cannot load",
            )
        val bytes = when (val read = readSubtitleBytes(sourceFile, parent)) {
            is SubtitleBytes.Read -> read.bytes
            is SubtitleBytes.Refused -> return ExternalSubtitleParse.Failed(read.reason)
        }
        // Decoding and parsing do not suspend, and on the actor's lane a large file held every command
        // until it was read: a seek bar stopped and a pause waited for the parse (#594).
        return withContext(dispatchers.parse) { parseSubtitleBytes(parser, bytes, sourceFile, id, report) }
    }

    /** [bytes] of [sourceFile] decoded and parsed, on the parse lane. */
    private suspend fun parseSubtitleBytes(
        parser: io.github.yuroyami.kiteplayer.spi.SubtitleFileParser,
        bytes: ByteArray,
        sourceFile: SubtitleSource,
        id: TrackId,
        report: (PlaybackWarning) -> Unit,
    ): ExternalSubtitleParse {
        // A film's worth of pictures is no text, and read as one it took twice its size again (#1094).
        val pictures = isPictureSubtitle(bytes)
        // The encoding is decided from the bytes, not assumed. A file that needed a guess says so,
        // because a viewer looking at mojibake can act on "I read this as windows-1252" and cannot
        // act on silence. The East Asian tables are the parser's, because they live above the core.
        // A caller's language wins; without one, the file's name may say it (#514). An encoding the
        // caller named is used as it is, and one the player prefers stands in for the guess (#515).
        val hints = subtitleNameHints(sourceFile.uri)
        val language = sourceFile.language ?: hints.language
        val named = sourceFile.encoding
        val decoded = if (pictures) {
            DecodedSubtitleText("", charset = "", confident = true)
        } else if (named != null) {
            decodeSubtitleBytesAs(bytes, named, eastAsian = parser::decode)
                ?: return ExternalSubtitleParse.Failed(
                    "it was to be read as $named, and this backend's subtitle parser has no table for that encoding",
                )
        } else {
            decodeSubtitleBytes(bytes, language, config.subtitles.fallbackEncoding, eastAsian = parser::decode)
        }
        if (!decoded.confident) {
            report(
                PlaybackWarning.SubtitleCharsetGuessed(
                    uri = sourceFile.uri,
                    charset = decoded.charset,
                    detected = decoded.unsupportedGuess,
                ),
            )
        }
        val trimmed = decoded.text.removePrefix("﻿")
        val isVtt = trimmed.startsWith("WEBVTT") || sourceFile.uri.endsWith(".vtt", ignoreCase = true)
        // The same self-announcement the backend's parser routes on: labelling every
        // non-VTT file SubRip told a track list that an ASS script was something it is not.
        val isAss = trimmed.trimStart(' ', '\r', '\n').startsWith("[Script Info]", ignoreCase = true)
        val parsed = if (pictures) emptyList() else runCatching { parser.parse(trimmed, isVtt) }.getOrElse { failure ->
            return ExternalSubtitleParse.Failed(
                "the external subtitle file failed to parse: ${redactUri(sourceFile.uri)}${causeDetail(failure)}",
            )
        }
        // A SubViewer 1 file has a tag and time stamps in brackets too, and no words after them, so it
        // is lyrics only when the lyrics reader found some (#1360).
        val isLrc = !isAss && !isVtt && parsed.isNotEmpty() && looksLikeLrc(trimmed)
        // A format the text readers do not know is the parser's other readers' to read (#492).
        val other = if (parsed.isNotEmpty() || isAss || isVtt && !pictures) {
            null
        } else {
            try {
                parser.parseOther(bytes, trimmed, sourceFile.uri)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                return ExternalSubtitleParse.Failed(
                    "the external subtitle file failed to parse: ${redactUri(sourceFile.uri)}${causeDetail(failure)}",
                )
            }
        }
        // The notes of hearing-impaired subtitles go as the file is read, but never an ASS script's
        // (#493), nor a song's lyrics, whose brackets are sung (#443).
        val read = other?.cues ?: parsed
        val cues = if (isAss || isLrc) read else hideHearingImpairedNotes(read, config.subtitles.hearingImpairedNotes)
        if (cues.isEmpty()) {
            val reason = if (read.isEmpty()) unreadSubtitleReason(sourceFile.uri, trimmed) else null
            return ExternalSubtitleParse.Failed(
                if (reason != null) {
                    "the external subtitle file is $reason: ${redactUri(sourceFile.uri)}"
                } else {
                    "the external subtitle file parsed to no cues: ${redactUri(sourceFile.uri)}"
                },
            )
        }
        return ExternalSubtitleParse.Loaded(
            ExternalSubtitleTrack(
                id = id,
                info = TrackInfo(
                    id = id,
                    kind = TrackKind.Subtitle,
                    codec = when {
                        other != null -> "external/${other.format}"
                        isVtt -> "external/webvtt"
                        isAss -> "external/ass"
                        isLrc -> "external/lrc"
                        else -> "external/subrip"
                    },
                    language = language,
                    title = sourceFile.title ?: sourceFile.uri.substringAfterLast('/'),
                    isForced = hints.forced,
                    isAccessibility = hints.hearingImpaired,
                    isHearingImpaired = hints.hearingImpaired,
                ),
                cues = cues.sortedBy { cue -> cue.startMicros },
                script = if (isAss) trimmed else null,
                source = sourceFile,
                assumedFrameRate = other?.assumedFrameRate?.takeIf { it.isFinite() && it > 0.0 },
            ),
        )
    }

    /**
     * [track] with its cue times moved from the frame rate they were counted at by assumption onto
     * the open video's own (#492), as a MicroDVD file without its rate line needs: frame 240 is ten
     * seconds into a 24 frame video, not the reader's guess. The track as it is when nothing was
     * assumed or the video names no rate, which the reader's guess then stands for.
     */
    private fun onVideoFrameRate(track: ExternalSubtitleTrack): ExternalSubtitleTrack {
        val assumed = track.assumedFrameRate ?: return track
        val actual = session?.videoStream?.frameRate?.takeIf { it.isFinite() && it > 0.0 } ?: return track
        val scale = assumed / actual
        val cues = track.cues.map { cue ->
            val start = (cue.startMicros * scale).roundToLong()
            val end = if (cue.endMicros == io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.OPEN_END) {
                cue.endMicros
            } else {
                (cue.endMicros * scale).roundToLong()
            }
            when (cue) {
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Text -> cue.copy(startMicros = start, endMicros = end)
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Bitmap -> cue.copy(startMicros = start, endMicros = end)
            }
        }
        return ExternalSubtitleTrack(
            id = track.id,
            info = track.info,
            cues = cues,
            script = track.script,
            source = track.source,
            revision = track.revision,
            fromTags = track.fromTags,
            assumedFrameRate = null,
        )
    }

    /**
     * Loads one subtitle file DURING playback, appends it as a selectable external track, and
     * selects it, because a viewer who just picked a file wants to see it, not to find it in a
     * menu. Unlike the open path, a file that cannot load fails the call typed and loudly: this
     * is a direct answer to a direct request, not a best-effort side dish of an open.
     */
    private fun addExternalSubtitle(command: CoreCommand.AddExternalSubtitle) {
        val active = session
        if (active == null) {
            command.reply.completeExceptionally(
                IllegalStateException("addExternalSubtitle needs an open media item"),
            )
            return
        }
        externalSubtitleIdsMinted++
        val id = TrackId(-externalSubtitleIdsMinted)
        // The reading and the parsing run as a task this request owns, so the actor keeps reading its
        // mailbox: a reader that is slow to open or to answer used to hold every stop and close behind
        // it (#412). The answer comes back to the actor as a command, and only the actor changes the
        // track table. A stop or a close cancels the task, and so does the caller leaving.
        val parent = media
        val acquisition = SubtitleAcquisition(id, command.reply, active, select = command.select)
        acquisition.job = scope.launch(start = CoroutineStart.LAZY) {
            val parsed = try {
                parseExternalSubtitle(command.source, id, parent)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                ExternalSubtitleParse.Failed("the external subtitle file could not be read${causeDetail(failure)}")
            }
            commands.trySend(CoreCommand.ExternalSubtitleRead { adoptExternalSubtitle(acquisition, parsed) })
        }
        subtitleAcquisitions += acquisition
        command.reply.invokeOnCompletion { cause -> if (cause is CancellationException) acquisition.job?.cancel() }
        acquisition.job?.start()
    }

    /**
     * One [addExternalSubtitle] or [reloadExternalSubtitle] whose file is still being read, owned by
     * the request that asked. [reply] answers the track's id for an add and nothing for a reload.
     */
    private class SubtitleAcquisition<T>(
        val id: TrackId,
        val reply: CompletableDeferred<T>,
        /** The session the file was asked for. A file that comes back to another one is not added. */
        val session: OpenSession,
        /** True when the track is already there and this reads its file again. */
        val reloading: Boolean = false,
        /** False for an add that only lists its track (#1386). */
        val select: Boolean = true,
    ) {
        var job: Job? = null
    }

    /** The external subtitle reads in flight. Actor-confined. */
    private val subtitleAcquisitions = mutableListOf<SubtitleAcquisition<*>>()

    /**
     * Opens an audio file or stream to play beside the media that plays (#1297), as a task this
     * request owns, so the actor keeps reading its mailbox. The demux lane then joins it to the
     * source between two reads, because it is the lane that talks to the source, and the ordinary
     * change of track selects its first sound.
     */
    private fun addExternalAudio(command: CoreCommand.AddExternalAudio) {
        val active = session
        val item = media
        if (active == null || item == null) {
            command.reply.completeExceptionally(IllegalStateException("addExternalAudio needs an open media item"))
            return
        }
        audioAddRefusal(active, item)?.let {
            command.reply.completeExceptionally(it)
            return
        }
        val acquisition = AudioAcquisition(command.source, command.reply, active)
        acquisition.job = scope.launch(dispatchers.pictures, start = CoroutineStart.LAZY) {
            val opened = try {
                Result.success(
                    openExternalAudio(backend, item, command.source, openContext()) { input ->
                        resolveMediaIo(input, config.network, openContext())?.let { ProgressReportingMediaIo(it, active.stallWatch) }
                    },
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
            acquisition.opened.value = opened.getOrNull()
            // A cancel that came during the open found nothing to close yet.
            if (!currentCoroutineContext().isActive) {
                acquisition.closeOpened()
                return@launch
            }
            commands.trySend(CoreCommand.ExternalAudioOpened { adoptExternalAudio(acquisition, opened.exceptionOrNull()) })
        }
        audioAcquisitions += acquisition
        command.reply.invokeOnCompletion { cause -> if (cause is CancellationException) acquisition.job?.cancel() }
        acquisition.job?.start()
    }

    /** Why the media that plays takes no separate sound now, or null when it does. */
    private fun audioAddRefusal(active: OpenSession, item: MediaItem): Throwable? = when {
        item.externalAudio.size >= EXTERNAL_AUDIO_INPUT_LIMIT ->
            IllegalStateException("an item plays at most $EXTERNAL_AUDIO_INPUT_LIMIT separate audio files")
        (active.source as? io.github.yuroyami.kiteplayer.spi.RecordingCapable)?.recordingPath != null ->
            IllegalStateException("a recording copies one source, so stop it before adding an audio file")
        active.timeline?.let { it.edition != null || it.growing } == true ->
            UnsupportedOperationException("an item that plays an ordered edition or a live stream in runs plays no separate audio file")
        else -> null
    }

    /** One [addExternalAudio] whose file is still being opened or joined. */
    private class AudioAcquisition(
        val source: io.github.yuroyami.kiteplayer.AudioSource,
        val reply: CompletableDeferred<TrackId>,
        val session: OpenSession,
    ) {
        var job: Job? = null

        /** The file once it opened, until the session's source takes it or it is closed. */
        val opened = atomic<OpenedExternalAudio?>(null)

        fun closeOpened() {
            val _ = opened.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    /** The external audio opens in flight. Actor-confined. */
    private val audioAcquisitions = mutableListOf<AudioAcquisition>()

    /** Cancels every external audio open in flight and answers its caller with [failure]. */
    private fun cancelAudioAcquisitions(failure: () -> Throwable) {
        if (audioAcquisitions.isEmpty()) return
        val cancelled = audioAcquisitions.toList()
        audioAcquisitions.clear()
        for (acquisition in cancelled) {
            acquisition.job?.cancel()
            acquisition.closeOpened()
            acquisition.reply.completeExceptionally(failure())
        }
    }

    /** Hands a file that opened to the demux lane, on the actor, if it is still wanted. */
    private suspend fun adoptExternalAudio(acquisition: AudioAcquisition, failure: Throwable?) {
        // Gone means a stop, a close or a later choice of sound cancelled it and answered its caller.
        if (!audioAcquisitions.remove(acquisition)) return
        val active = session
        val item = media
        val refusal = when {
            acquisition.reply.isCompleted -> CancellationException("the caller left")
            failure != null -> IllegalArgumentException("the audio file ${redactUri(acquisition.source.uri)} cannot be added: ${failure.message}", failure)
            active == null || item == null || active !== acquisition.session ->
                IllegalStateException("the media changed before the audio file finished opening")
            else -> audioAddRefusal(active, item)
        }
        if (refusal != null || active == null || item == null) {
            acquisition.closeOpened()
            acquisition.reply.completeExceptionally(refusal ?: IllegalStateException("nothing is open"))
            return
        }
        val number = item.externalAudio.size
        val input = acquisition.opened.getAndSet(null)?.inputAt(number) ?: return
        // A pass of the item prepared for a repeat was opened without the file.
        dropPending(null)
        // The item holds the file from here on, so every later open of it, and the memento, has it too.
        val changed = item.copy(externalAudio = item.externalAudio + acquisition.source)
        media = changed
        if (queueIndex in queueItems.indices && queueItems[queueIndex] == item) {
            queueItems = queueItems.toMutableList().also { it[queueIndex] = changed }
        }
        // Set before the source lists them, so the demux lane does not take them for streams to read.
        active.unreadSounds.update { it + input.streams.map { stream -> stream.index } }
        val place = active.externalAudioPlace()
        active.inputsToJoin.update { it + JoiningAudio(input, place?.first, place?.second) }
        // Another add may be waiting on the same pass; each has its own answer below.
        joiningAudio += JoinedAudioReply(active, input, acquisition.reply)
    }

    /** An added audio file on its way into the source, and the caller it answers. */
    private class JoinedAudioReply(val session: OpenSession, val input: ExternalAudioInput, val reply: CompletableDeferred<TrackId>)

    /** The added files the demux lane has not joined yet. Actor-confined. */
    private val joiningAudio = mutableListOf<JoinedAudioReply>()

    /** Lists the tracks of the files the demux lane has joined, and selects the first of each (#1297). */
    private fun adoptJoinedAudio() {
        if (joiningAudio.isEmpty()) return
        for (joining in joiningAudio.toList()) {
            val active = session
            val first = TrackId(joining.input.streams.first().index)
            if (active !== joining.session) {
                joiningAudio -= joining
                // Opened again meanwhile, with the file among the item's own.
                if (active != null && tracks.find(first) != null) selectAdded(first, joining.reply) else {
                    joining.reply.completeExceptionally(IllegalStateException("the media changed before the audio file was added"))
                }
                continue
            }
            // The lane has not joined this one yet, and says so when it has.
            if (active.source.streams.none { it.index == first.value }) continue
            joiningAudio -= joining
            adoptLayout(active, active.source.streams, null, joining.input.streams.map { it.index })
            selectAdded(first, joining.reply)
        }
    }

    /** Selects [track] of a file just added, and answers [reply] once it plays. */
    private fun selectAdded(track: TrackId, reply: CompletableDeferred<TrackId>) {
        soundOffByViewer = false
        rememberWantedStream(TrackKind.Audio, track)
        val selection = CompletableDeferred<TrackChange>()
        queueSelection(TrackKind.Audio, track, selection)
        scope.launch(looseWork) {
            val outcome = try {
                selection.await()
            } catch (failure: Throwable) {
                reply.completeExceptionally(failure)
                if (failure is CancellationException) throw failure
                return@launch
            }
            when (outcome) {
                is TrackChange.Applied -> reply.complete(track)
                is TrackChange.Superseded -> reply.completeExceptionally(
                    IllegalStateException("the audio file was added as $track, and a later track selection replaced it"),
                )
                is TrackChange.Discarded -> reply.completeExceptionally(
                    IllegalStateException("the audio file was added as $track, and its selection did not apply: ${outcome.reason}"),
                )
            }
        }
    }

    /** Cancels every external subtitle read in flight and answers its caller with [failure] (#412). */
    private fun cancelSubtitleAcquisitions(failure: () -> Throwable) {
        if (subtitleAcquisitions.isEmpty()) return
        val cancelled = subtitleAcquisitions.toList()
        subtitleAcquisitions.clear()
        for (acquisition in cancelled) {
            acquisition.job?.cancel()
            acquisition.reply.completeExceptionally(failure())
        }
    }

    /** Adds the track a finished [SubtitleAcquisition] read, on the actor, if it is still wanted. */
    private suspend fun adoptExternalSubtitle(acquisition: SubtitleAcquisition<TrackId>, parsed: ExternalSubtitleParse) {
        // Gone means a stop or a close cancelled it and already answered its caller.
        if (!subtitleAcquisitions.remove(acquisition)) return
        // A caller that left wants nothing added.
        if (acquisition.reply.isCompleted) return
        val active = session
        if (active == null || active !== acquisition.session) {
            acquisition.reply.completeExceptionally(
                IllegalStateException("the media changed before the subtitle file finished loading"),
            )
            return
        }
        val id = acquisition.id
        when (parsed) {
            is ExternalSubtitleParse.Failed -> acquisition.reply.completeExceptionally(
                IllegalArgumentException(parsed.reason),
            )
            is ExternalSubtitleParse.Loaded -> {
                val added = onVideoFrameRate(parsed.track)
                externalSubtitleTracks = externalSubtitleTracks + added
                tracks = tracks.copy(all = tracks.all + added.info)
                if (!acquisition.select) {
                    acquisition.reply.complete(id)
                    publishSnapshot()
                    return
                }
                subtitleChosenByPlayer = false
                if (active.selectedSubtitleStream != null) {
                    // A container stream is timing cues: go through the ordinary selection, which
                    // swaps the cues in place, so one selection owner survives. The caller is
                    // deliberately NOT answered here. It asked for a subtitle to be SHOWING, and a
                    // selection waits behind a seek and can be replaced before it applies.
                    pendingExternalSubtitle = id
                    val selection = CompletableDeferred<TrackChange>()
                    queueSelection(TrackKind.Subtitle, id, selection)
                    awaitSubtitleAdd(id, selection, acquisition.reply)
                } else {
                    applyExternalSubtitle(id)
                    acquisition.reply.complete(id)
                }
                publishSnapshot()
            }
        }
    }

    /**
     * Reads an external track's file again, in the encoding the command names or decided from its
     * bytes when it names none (#515), as a task the request owns, as an add is (#412).
     *
     * The track keeps its id and its place, so an application's menu and selection stay valid. A
     * later reload of the same track replaces one still reading, which is answered as replaced.
     */
    private fun reloadExternalSubtitle(command: CoreCommand.ReloadExternalSubtitle) {
        val active = session
        if (active == null) {
            command.reply.completeExceptionally(IllegalStateException("reloadExternalSubtitle needs an open media item"))
            return
        }
        val loaded = externalSubtitleTracks.firstOrNull { it.id == command.track }
        if (loaded == null) {
            command.reply.completeExceptionally(
                IllegalArgumentException("${command.track} is not an external subtitle track of the open media"),
            )
            return
        }
        if (loaded.fromTags) {
            command.reply.completeExceptionally(
                IllegalArgumentException("${command.track} holds the lyrics of the media's own tags, which have no file to read again"),
            )
            return
        }
        subtitleAcquisitions.filter { it.reloading && it.id == command.track }.forEach { earlier ->
            subtitleAcquisitions.remove(earlier)
            earlier.job?.cancel()
            earlier.reply.completeExceptionally(IllegalStateException("a later reload of ${command.track} replaced this one"))
        }
        val source = loaded.source.copy(encoding = command.encoding)
        val parent = media
        val acquisition = SubtitleAcquisition(command.track, command.reply, active, reloading = true)
        acquisition.job = scope.launch(start = CoroutineStart.LAZY) {
            val parsed = try {
                parseExternalSubtitle(source, command.track, parent)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                ExternalSubtitleParse.Failed("the external subtitle file could not be read${causeDetail(failure)}")
            }
            commands.trySend(CoreCommand.ExternalSubtitleRead { adoptReloadedSubtitle(acquisition, parsed) })
        }
        subtitleAcquisitions += acquisition
        command.reply.invokeOnCompletion { cause -> if (cause is CancellationException) acquisition.job?.cancel() }
        acquisition.job?.start()
    }

    /**
     * Puts a track's new reading where the old one was, on the actor (#515).
     *
     * A track showing as the primary subtitle swaps its cue table in place, as an external selection
     * does, and its typesetter takes the new script. One showing as the secondary subtitle swaps that
     * slot's table. Neither moves playback. A read that failed leaves the track as it was.
     */
    private suspend fun adoptReloadedSubtitle(acquisition: SubtitleAcquisition<Unit>, parsed: ExternalSubtitleParse) {
        if (!subtitleAcquisitions.remove(acquisition)) return
        if (acquisition.reply.isCompleted) return
        val active = session
        if (active == null || active !== acquisition.session) {
            acquisition.reply.completeExceptionally(
                IllegalStateException("the media changed before the subtitle file finished loading again"),
            )
            return
        }
        val id = acquisition.id
        val at = externalSubtitleTracks.indexOfFirst { it.id == id }
        if (at < 0) {
            acquisition.reply.completeExceptionally(
                IllegalStateException("$id was taken out before its file finished loading again"),
            )
            return
        }
        val read = when (parsed) {
            is ExternalSubtitleParse.Failed -> {
                acquisition.reply.completeExceptionally(IllegalArgumentException(parsed.reason))
                return
            }
            is ExternalSubtitleParse.Loaded -> onVideoFrameRate(parsed.track)
        }
        replaceExternalSubtitle(at, read)
        acquisition.reply.complete(Unit)
    }

    /** Puts [read] at place [at] of the external tracks, and on the screen where that track shows. */
    private suspend fun replaceExternalSubtitle(at: Int, read: ExternalSubtitleTrack) {
        val old = externalSubtitleTracks[at]
        val id = old.id
        val track = ExternalSubtitleTrack(
            id = id,
            info = read.info,
            cues = read.cues,
            script = read.script,
            source = read.source,
            revision = old.revision + 1,
        )
        externalSubtitleTracks = externalSubtitleTracks.toMutableList().also { it[at] = track }
        tracks = tracks.copy(all = tracks.all.map { if (it.id == id) track.info else it })
        if (selectedExternalSubtitle == id) applyExternalSubtitle(id)
        val active = session
        if (active != null && selectedExternalSubtitle2 == id) {
            active.subtitle2Cues = externalCuesIn(active, track.cues)
            active.publishedCueKey = null
        }
        publishSnapshot()
    }

    /**
     * Answers an [addExternalSubtitle] only once the rebuild its selection triggered has landed.
     *
     * A selection that did not apply takes the appended track back out again: a row in the track
     * table that nothing can ever show is worse than a call that failed and said so. The wait runs
     * beside the actor, under the work close cancels, and the rollback goes back to the actor as a
     * command, because only the actor changes the track table: run here, it changed it in the gaps
     * where the actor suspended inside a handler, and after close beside the close finalizer (#795).
     */
    private fun awaitSubtitleAdd(
        id: TrackId,
        selection: CompletableDeferred<TrackChange>,
        reply: CompletableDeferred<TrackId>,
    ) {
        scope.launch(looseWork) {
            val outcome = try {
                selection.await()
            } catch (cancellation: CancellationException) {
                reply.completeExceptionally(cancellation)
                throw cancellation
            } catch (failure: Throwable) {
                withdrawOnActor(id, reply, failure)
                return@launch
            }
            if (outcome is TrackChange.Applied) {
                reply.complete(id)
                return@launch
            }
            val why = when (outcome) {
                is TrackChange.Superseded -> "a later track selection replaced it"
                is TrackChange.Discarded -> outcome.reason
                is TrackChange.Applied -> ""
            }
            withdrawOnActor(id, reply, IllegalStateException("the subtitle file loaded but its selection did not apply: $why"))
        }
    }

    /**
     * Asks the actor to take [id] back out and then answers [reply] with [failure]. The command
     * carries [reply] as its own, so a close that drains it unrun still answers it; a closed
     * mailbox answers it here.
     */
    private fun withdrawOnActor(id: TrackId, reply: CompletableDeferred<TrackId>, failure: Throwable) {
        if (!commands.trySend(CoreCommand.WithdrawExternalSubtitle(id, failure, reply)).isSuccess) {
            reply.completeExceptionally(failure)
        }
    }

    /** Takes an external subtitle track back out after its selection failed to apply. */
    private suspend fun withdrawExternalSubtitle(id: TrackId) {
        externalSubtitleTracks = externalSubtitleTracks.filterNot { it.id == id }
        tracks = tracks.copy(all = tracks.all.filterNot { it.id == id })
        if (selectedExternalSubtitle == id) {
            selectedExternalSubtitle = null
            session?.subtitleCues?.clear()
            tracks = tracks.withSelection(TrackKind.Subtitle, null)
            refreshTypesetting()
        }
        if (pendingExternalSubtitle == id) pendingExternalSubtitle = null
        publishSnapshot()
    }

    /**
     * Puts back the subtitle state that a rebuild does not carry (#212).
     *
     * A rebuild replaces the track table with the container's own and starts a session with an
     * empty secondary slot. This re-adds the external rows, re-applies the external primary
     * selection, and selects [secondary] again with a fresh decoder. Running it twice is harmless,
     * which matters because a decoder recovery inside a track change runs it once for each.
     */
    private suspend fun restoreSubtitleState(secondary: TrackId?) {
        val missing = externalSubtitleTracks.filter { external -> tracks.all.none { it.id == external.id } }
        if (missing.isNotEmpty()) tracks = tracks.copy(all = tracks.all + missing.map { it.info })
        val primary = pendingExternalSubtitle ?: selectedExternalSubtitle
        pendingExternalSubtitle = null
        if (primary != null && isExternalSubtitle(primary)) applyExternalSubtitle(primary)
        if (secondary == null || tracks.selectedSecondarySubtitle == secondary) return
        // The command's own path, so the restored slot gets exactly what a caller's selection gets.
        // It answers before it returns on every path that does not throw.
        val reply = CompletableDeferred<TrackChange>()
        applySecondarySubtitle(CoreCommand.SelectSecondarySubtitle(secondary, reply))
        val outcome = if (reply.isCompleted) runCatching { reply.await() } else null
        val change = outcome?.getOrNull()
        if (change !is TrackChange.Applied) {
            selectedExternalSubtitle2 = null
            val reason = (change as? TrackChange.Discarded)?.reason
                ?: outcome?.exceptionOrNull()?.message
                ?: "the selection was not answered"
            warn(PlaybackWarning.TrackDeselected(secondary, "the secondary subtitle could not follow the rebuild: $reason"))
        }
    }

    /** Swaps the timed cue table in place: no container reopen, one publish. */
    private suspend fun applyExternalSubtitle(target: TrackId?) {
        val active = session ?: return
        // A file takes the primary lane's cue table, so a lane drawing forced pictures goes first.
        if (target != null) releaseForcedPictures(active)
        selectedExternalSubtitle = target
        active.subtitleCues = target
            ?.let { id -> externalSubtitleTracks.firstOrNull { it.id == id } }
            ?.cues
            ?.let { externalCuesIn(active, it) }
            ?: mutableListOf()
        tracks = tracks.withSelection(TrackKind.Subtitle, target)
        refreshTypesetting()
        publishSnapshot()
    }
    /**
     * [cues] of an external subtitle file as times of [target]'s file (#1019). The file is timed on
     * the item's timeline, and a stream run's open counts its own time from zero, so in a stream
     * run its cues move by where the item's time starts in that open. Anywhere else they stand.
     */
    private fun externalCuesIn(
        target: OpenSession,
        cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ): MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> {
        val shiftUs = target.timeline?.runs?.getOrNull(target.run)?.takeIf { it.key != null }?.originUs ?: 0L
        if (shiftUs == 0L) return cues.toMutableList()
        return cues.mapTo(ArrayList(cues.size)) { cue ->
            val start = cue.startMicros + shiftUs
            val end = if (cue.endMicros == io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.OPEN_END) cue.endMicros else cue.endMicros + shiftUs
            when (cue) {
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Text -> cue.copy(startMicros = start, endMicros = end)
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Bitmap -> cue.copy(startMicros = start, endMicros = end)
            }
        }
    }

    /**
     * The session that plays. Each one it becomes moves [itemOriginMicros] to where the item's time
     * starts in that session's file, which for an ordered edition is the run it plays (#501).
     */
    private var session: OpenSession? = null
        set(value) {
            field = value
            if (value != null) {
                itemOriginMicros.value = value.originUs
                // Before the session's first frame, so its picture is drawn as its projection asks
                // (#460). Not when a session ends: the picture it leaves on screen keeps its view.
                tellProjection()
                tellFrameRate()
            }
        }
    private var tracks: Tracks = Tracks.Empty
    private var lastError: PlaybackError? = null
    private var playRequested = false

    /**
     * True while a queue move opens the next item with play carried over. An open clears
     * [playRequested] until it lands, and this keeps the intent published meanwhile (#226).
     */
    private var openCarriesPlay = false

    /** True while an interstitial's asset opens in place of the item, which announces no open (#1010). */
    private var openQuietly = false

    /** [PlayerSnapshot.playRequested]: playing, buffering, or opening with play carried over. */
    private fun publishedPlayIntent(): Boolean = when (status) {
        PlaybackStatus.Playing, PlaybackStatus.Buffering -> true
        // A play or a pause asked for during the open waits for its end, and is the intent already (#1248).
        PlaybackStatus.Opening ->
            heldCommands.lastOrNull { it is CoreCommand.Play || it is CoreCommand.Pause }?.let { it is CoreCommand.Play }
                ?: openCarriesPlay
        // The item has opened and the play that goes on is given back in the next step.
        PlaybackStatus.Paused -> openCarriesPlay || playRequested
        else -> false
    }
    private var loop: LoopMode = LoopMode.Off

    /** Once per media: handleLoop refusing an unseekable repeat runs on every Ended pass. */
    private var loopRefusalWarned = false

    /** Ids ever minted for external subtitle tracks this media, failed loads included. */
    private var externalSubtitleIdsMinted = 0

    /** The open media's unsynced lyrics, for [PlayerSnapshot.lyrics] (#443). Actor only. */
    private var tagLyricsText: String? = null

    /**
     * The armed A-B loop. A player property like [speed]: it survives seeks and reopen,
     * because the caller armed the loop, not the media. With only A armed the loop wraps at the
     * end of the media; with both armed the crossing check in [handlePlaybackTime] owns B.
     */
    private var abLoopA: Duration? = null
    private var abLoopB: Duration? = null
    /** Written by the actor alone, and read by the picture schedule. */
    private val speedCell = atomic(1.0)
    private var speed: Double
        get() = speedCell.value
        set(value) {
            speedCell.value = value
        }

    /*
     * Following an external clock (#91). The trim multiplies the caller's speed while a small
     * difference closes; it is 1 whenever nothing is being followed. All actor-confined.
     */
    private var externalClock: io.github.yuroyami.kiteplayer.ExternalClock? = null
    private var externalTrim: Double = 1.0
    private var externalAskedAtNanos: Long = NO_POSITION
    private var externalLastAnswerUs: Long = NO_POSITION
    private var externalSilentSinceNanos: Long = NO_POSITION
    private var externalSilentWarned: Boolean = false
    private var externalSeekAtNanos: Long = NO_POSITION
    private var externalSeekInFlight: Boolean = false
    private var externalSeekLatencyNanos: Long = 0L

    /*
     * Holding the delay behind a live sender (#395). The trim multiplies the caller's speed while the
     * player catches up with a source that pushes in real time; it is 1 whenever nothing is being
     * caught up. All actor-confined.
     */
    private var liveTrim: Double = 1.0
    private var liveCheckedAtNanos: Long = NO_POSITION

    /** The speed the pipelines run at: the caller's, times the external clock's and the live trims. */
    private val effectiveSpeed: Double get() = pipelineSpeed(speed)

    /**
     * The speed the sound is fed at: [effectiveSpeed], or that of the pass which holds the ring
     * already and is heard next, since an interstitial can allow another speed (#1481).
     */
    private val feedSpeed: Double get() = pipelineSpeed(speed, fedInterstitial())

    /** The interstitial whose asset plays, or opens now, or null for the item itself. Actor only. */
    private fun playingInterstitial(): PlannedBreak? = detour?.planned ?: openingInterstitial

    /** The interstitial whose asset the sound is fed from, or null for the item itself. Actor only. */
    private fun fedInterstitial(): PlannedBreak? =
        when (val step = pendingNext?.takeIf { it.handedOff }?.detour) {
            is DetourStep.Into -> step.planned
            is DetourStep.Out -> null
            null -> playingInterstitial()
        }

    /**
     * [requested] times the external clock's and the live trims, held inside the tempo stage's range.
     *
     * A trim corrects a drift of a fraction of a percent, so at either end of the legal range it
     * saturates rather than asking the pipeline for a speed it refuses, which failed the session at
     * 4x or 0.25x as soon as the clock pulled outwards (#413). A requested speed outside the range is
     * left for the pipeline to refuse, as before.
     *
     * An asset of [during] that cannot be skipped plays no faster than normal (#1481).
     */
    private fun pipelineSpeed(
        requested: Double,
        during: PlannedBreak? = playingInterstitial(),
    ): Double {
        val allowed = if (requested > 1.0 && requested <= TempoStage.MAX_SPEED && during?.skippable == false) 1.0 else requested
        val trimmed = allowed * externalTrim * liveTrim
        if (requested < TempoStage.MIN_SPEED || requested > TempoStage.MAX_SPEED) return trimmed
        return trimmed.coerceIn(TempoStage.MIN_SPEED, TempoStage.MAX_SPEED)
    }

    /** Whether speed keeps pitch, seeded from config. A live change applies at once, like speed. */
    private var preservePitch: Boolean = config.audio.preservePitch
    private var volume: Float = 1.0f

    /** The duck multiplier the session guards set, kept for every audio path this core builds. */
    private var duckLevel: Float = 1f
    private var muted: Boolean = false
    private var balance: Float = 0f

    /** What the two front speakers play (#462). A player property, like the balance. */
    private var stereoMode: StereoMode = StereoMode.Stereo

    /** Whether the night mode is on (#442). A player property, like the stereo mode. */
    private var nightMode: Boolean = false

    /** How far the dialogue is raised or lowered in a downmix, in decibels (#442). A player property. */
    private var dialogueLevelDb: Float = 0f

    /** How far the pitch is moved, in semitones (#465). A player property, like the speed. */
    private var pitchSemitones: Double = 0.0

    /** Whether the silent stretches are shortened (#429). A player property; see [cutsSilence]. */
    private var skipSilence: Boolean = false
    private var equalizer: EqualizerSettings = config.audio.equalizer

    /** The sound settings a caller can change on the way (#1267). */
    private var audioSettings = AudioSettings(
        config.audio.replayGain, config.audio.replayGainPreampDb, config.audio.replayGainFallbackDb,
        config.audio.binauralDownmix, config.audio.outputMode, config.audio.passthrough,
    )
    private var videoEnabled: Boolean = config.videoEnabled

    /** The armed sleep timer and its fade length. */
    private var sleepTimer: SleepTimer? = null
    private var sleepFade: Duration = Duration.ZERO

    /**
     * What is left of an [SleepTimer.After], and the instant it was last counted down from, or
     * [NO_POSITION] while playback is not advancing. A remaining time rather than a deadline, so a
     * pause does not run the timer down (#216).
     */
    private var sleepRemainingNanos: Long = 0L
    private var sleepCountedAtNanos: Long = NO_POSITION
    private var videoScale: VideoScale = VideoScale.Fit
    private var videoAdjustments: VideoAdjustments = VideoAdjustments.Identity
    private var renderQuality: io.github.yuroyami.kiteplayer.RenderQuality = config.renderQuality
    private var hdrPolicy: io.github.yuroyami.kiteplayer.HdrPolicy = config.hdrPolicy
    private var flashGuard: io.github.yuroyami.kiteplayer.FlashGuard = config.flashGuard

    /** What the renderer last said the screen shows of this open's dynamic range. Reset with the session. */
    private var videoDynamicRange: io.github.yuroyami.kiteplayer.VideoDynamicRange =
        io.github.yuroyami.kiteplayer.VideoDynamicRange.Standard
    private var videoTransform: VideoTransform = VideoTransform.Identity

    /** What the viewer asked to see of a stereo 3D video (#697). */
    private var stereo3dMode: io.github.yuroyami.kiteplayer.Stereo3dMode = io.github.yuroyami.kiteplayer.Stereo3dMode.PrimaryEye

    /** The viewer's view into a 360 degree video (#460), told to every renderer with the picture's projection. */
    private var sphericalView: SphericalView = SphericalView()

    /** The renderers already warned that they draw this item's 360 degree video flat (#460). */
    private val projectionWarned = mutableListOf<VideoRenderer>()

    /** The renderers already warned that they draw no anaglyph, for this item (#697). */
    private val stereo3dWarned = mutableListOf<VideoRenderer>()

    /** The renderers already warned that they do not draw every picture control that is set (#610). */
    private val adjustmentsWarned = mutableListOf<VideoRenderer>()

    /**
     * Warns once for [renderer] when the picture controls are set and it does not draw them (#610).
     * They were stored, published and told to the renderer, and dropped with nothing said.
     */
    private fun warnIfAdjustmentsIgnored(renderer: VideoRenderer?) {
        renderer ?: return
        val drawn = renderer.appliesAdjustments && (videoAdjustments.gamma == 1f || renderer.appliesGamma)
        if (videoAdjustments.isIdentity || drawn) return
        if (adjustmentsWarned.any { it === renderer }) return
        adjustmentsWarned += renderer
        val name = typeName((renderer as? AttachableRenderer)?.delegate ?: renderer) ?: "renderer"
        warn(PlaybackWarning.PictureControlsUnavailable(name))
    }

    /** Whether [openContext] has told that the proxy is not applied (#703). */
    private val proxyIgnoredTold = atomic(false)

    /**
     * The settings of an open (#1005). In a browser the proxy is left out, and the first open with
     * one set warns [PlaybackWarning.ProxyIgnored] (#703). An open of [item] gets its keys.
     */
    private fun openContext(item: MediaItem? = null): io.github.yuroyami.kiteplayer.spi.OpenContext {
        if (browserOwnsSockets && config.network.proxy != null && proxyIgnoredTold.compareAndSet(false, true)) {
            warn(PlaybackWarning.ProxyIgnored("the browser makes every connection and applies its own proxy settings"))
        }
        return config.openContext(browserOwnsSockets, itemKeysOf(item?.drm))
    }

    /** The renderers already warned that they apply no render quality pass (#769). */
    private val renderQualityWarned = mutableListOf<VideoRenderer>()

    /**
     * Warns once for [renderer] when a render quality is set and it applies none of it (#769), or
     * when smooth motion is on and it cannot mix frames (#696). The quality was stored, published
     * and told to the renderer, and dropped with nothing said.
     */
    private fun warnIfRenderQualityIgnored(renderer: VideoRenderer?) {
        renderer ?: return
        val ignoresSmoothMotion = renderQuality.smoothMotion && !renderer.blendsFrames
        if (!ignoresSmoothMotion && (renderQuality.isNeutral || renderer.appliesRenderQuality)) return
        if (renderQualityWarned.any { it === renderer }) return
        renderQualityWarned += renderer
        val name = typeName((renderer as? AttachableRenderer)?.delegate ?: renderer) ?: "renderer"
        warn(PlaybackWarning.RenderQualityUnavailable(name))
    }

    /** Runtime subtitle timing shift, seeded from config. Positive shows cues later. */
    private var subtitleDelay: Duration = config.subtitles.delay

    /** Runtime subtitle size, seeded from config, applied at the next rasterisation. */
    private var appSubtitleScale: Float = config.subtitles.fontScale

    /** The system's caption look while something follows it, which stands above the app's own (#1303). */
    private var systemCaptionLook: io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook? = null
    private val subtitleScale: Float get() = systemCaptionLook?.scale ?: appSubtitleScale

    /** The size and the style the app chose, which a followed system look covers and a memento keeps. */
    val appCaptionLook = atomic(io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook(config.subtitles.style, config.subtitles.fontScale))

    /** True once the installed typesetter failed to start or threw: this player stays on the Kotlin tier. */
    private var typesetterRefused: Boolean = false

    /**
     * True once `AudioConfig.resampler` refused: this player stays on the engine's own sinc. Set on
     * the audio feeder, read by the actor when it builds the next audio path.
     */
    private val resamplerRefused = atomic(false)

    /**
     * Monotonic overlay identity, the contentHash of every subtitle overlay this player publishes.
     * A hash of the cue content is collision-prone; a counter bumped on every real change can never
     * claim two different overlays are the same. One counter for the whole player, because the
     * renderer outlives each session and caches by this number: a counter per session started at
     * zero again, so a new item's first line could carry the last item's number and draw its
     * pictures (#891).
     *
     * Bumped on the actor, read by the raster lane's stale-work guard.
     */
    private val overlayGenerations = atomic(0L)

    /** The viewer's style override, seeded from config, applied at the next rasterisation. */
    private var appSubtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = config.subtitles.style
    private val subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?
        get() = systemCaptionLook.let { if (it != null) it.style else appSubtitleStyle }

    /**
     * Where the implicit bottom stack anchors, as a fraction of the viewport height (mpv's
     * sub-pos over 100). 1.0 is the ordinary bottom edge; explicitly positioned cues never move.
     */
    private var subtitlePosition: Float = 1f

    /** Whether only the forced pictures of an image subtitle track draw (#513), seeded from config. Actor only. */
    private var forcedPicturesOnly: Boolean = config.subtitles.forcedPicturesOnly

    /**
     * The part of the output the Kotlin tier lays text out in, as insets that are fractions of the
     * output. Typeset tracks keep their author's placement. Actor only.
     */
    private var subtitleSafeArea: io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea =
        io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea.None

    /**
     * How far up the output the player's own controls cover the picture, as a fraction of its
     * height, while they show (#648). Kept apart from [subtitleSafeArea], the application's, so
     * neither replaces the other, and never in the snapshot or a memento. Actor only.
     */
    private var controlsInset: Float = 0f

    /** The safe area the text is laid out in: the application's, raised above the controls while they show. */
    private fun effectiveSafeArea(): io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea {
        val app = subtitleSafeArea
        return if (controlsInset <= app.bottom) app else app.copy(bottom = controlsInset)
    }

    /**
     * Runtime audio timing shift. Positive means the sound reaches the ear late (a Bluetooth
     * stack, a receiver), so the master clock the video chases is read that much AHEAD and every
     * frame is presented earlier by the same amount. The audio samples themselves are never
     * touched, which is what makes the setting cheap and instant.
     */
    private val audioDelayCell = atomic(Duration.ZERO)
    private var audioDelay: Duration
        get() = audioDelayCell.value
        set(value) {
            audioDelayCell.value = value
        }
    private var closed = false
    private var terminated = false

    /** The closed flag as the non-suspending commands see it, from whatever thread calls them. */
    private val closedNow = atomic(false)

    /** One parentless terminal result shared by every close caller. */
    private val terminalCloseResult = CompletableDeferred<Unit>(parent = null)

    /** Completed the moment a close is first asked for, for helpers that go away with the player. */
    private val closeAsked = CompletableDeferred<Unit>(parent = null)

    /** The actor's final handoff to the independent dispatcher finalizer. */
    private val terminalCloseOutcome = atomic<TerminalCloseOutcome?>(null)

    private var requestedEpoch: Generation = Generation.Initial
    private var seekPhase: SeekPhase = SeekPhase.Idle
    private var pendingSeek: SeekRequest? = null
    private val pendingSeekReplies = mutableListOf<CompletableDeferred<SeekResult>>()
    private var seekHeldSinceNanos: Long = 0
    private var lastSeekAtNanos: Long = 0

    /** Where the last seek was asked to go, in the time of the file, and the keyframe it took (#1248). */
    private var lastSeekTargetUs = 0L
    private var lastSeekChoice = KeyframeChoice.Before
    private var framesShownAtLastSeek: Long = 0

    /** Whether the last seek ended for a newer one before its picture came (#1854). */
    private var lastSeekGaveWay = false
    /**
     * The desired track selection: at most one request per kind, each with its caller waiting.
     *
     * A map, and not the single pending command it used to be, for two separate reasons. A caller
     * that changed the audio track and then the subtitle track before the first rebuild ran lost
     * the audio change entirely AND was told it had applied; one rebuild now carries every kind
     * that has been asked for, and only a second request for the SAME kind displaces the first,
     * which is told so.
     */
    private val pendingSelections = mutableMapOf<TrackKind, SelectionRequest>()

    /**
     * A variant choice waiting for the source to take it in place (#464), or for the rebuild that
     * reopens the item on it (#376), or null.
     */
    private var pendingVariant: VariantRequest? = null

    /** [lowered] is what the player says once its own step down has applied. */
    private class VariantRequest(
        val index: Int?,
        val reply: CompletableDeferred<Unit>,
        val lowered: PlaybackWarning.VariantLowered? = null,
        /** Whether the variant that plays was the player's own choice, which stands again when this one fails (#1459). */
        val chosenBefore: Boolean = false,
    )

    /** A variant the player chose. Nobody waits on its reply. */
    private fun ownVariantRequest(index: Int?, lowered: PlaybackWarning.VariantLowered? = null) =
        VariantRequest(index, CompletableDeferred(), lowered, chosenBefore = true)

    /** The variant choice the source is asked to make in place, with no new open, or null (#464). */
    private var variantInPlace: VariantRequest? = null

    /** The variant choice the source could not make in place, so the rebuild takes it (#464). */
    private var variantReopens: VariantRequest? = null

    /** A programme choice waiting for the rebuild that reopens the item on it, or null (#505). */
    private var pendingProgram: ProgramRequest? = null

    /** An edition choice waiting for the open that plays it, or null (#501). */
    private var pendingEdition: EditionRequest? = null

    /** The callers of a [CoreCommand.Reconfigure] whose settings wait for the rebuild that takes them (#1246). */
    private val pendingReconfigures = mutableListOf<CompletableDeferred<Unit>>()

    private class EditionRequest(val index: Int, val reply: CompletableDeferred<Unit>)

    private class ProgramRequest(val number: Int?, val reply: CompletableDeferred<Unit>)

    /**
     * True when the sender of a live stream ended the session while the player was paused, so play
     * opens the stream again, at the live edge, through the same rebuild (#441).
     */
    private var pendingRejoin = false

    /** True while a variant or programme change, a rejoin or changed settings wait for their rebuild. */
    private val reopenPending: Boolean get() = pendingVariant != null || pendingProgram != null || pendingRejoin || pendingReconfigures.isNotEmpty()

    /** True when the item's variant is the player's own step down, which it may lower again. */
    private var variantChosenByPlayer = false

    /**
     * The track of each kind the viewer chose, as a likeness that a later stream run matches, or
     * None for a kind the viewer turned off (#706). An automatic pick is never kept here, so a
     * pre-roll's own sound does not become the programme's. Actor only.
     */
    private val wantedStreams = mutableMapOf<TrackKind, StreamChoice>()

    /** The bitrate cap a pinned variant became when a stream run with another ladder began (#706). Actor only. */
    private var runVariantCap: Long? = null

    /** How long the item has played since its address was last renewed (#453), or null when it never was. */
    private var playedSinceRenewalNanos: Long? = null

    /** When the last pass ran, and whether it left the player playing, for [notePlayed]. */
    private var lastPassNanos = 0L
    private var playedLastPass = false

    /** True once this item put out a picture, or sound when it plays with no picture (#1173). */
    private var outputSeen = false

    /** The wait for the network after the item failed for it (#461), or null. Actor only. */
    private var reconnect: Reconnect? = null

    /** Set by the network status, from any thread, when it reports a network after reporting none (#461). */
    private val networkBack = atomic(false)

    /** Whether the network status reported no network during this wait, from any thread (#461). */
    private val networkWasLost = atomic(false)

    /**
     * True while the primary subtitle is the one the open chose by its rules, which read the audio,
     * so an audio change chooses it again (#506). A selection by the viewer or the application, or a
     * file added or flagged to be shown, makes the subtitle theirs, and it stays through every
     * audio change.
     */
    private var subtitleChosenByPlayer = false

    /** True when a caller's last sound choice for this item was none. Actor only. */
    private var soundOffByViewer = false

    /** True when a caller's last picture choice for this item was none (#527). Actor only. */
    private var pictureOffByViewer = false

    /** When playback began to wait for data while playing, or [NO_POSITION]. */
    private var starvedSinceNanos: Long = NO_POSITION

    /** The variant that played before a parked picture moved the stream to the cheapest one (#595), or null. */
    private var variantBeforePark: Int? = null

    /** The variants that could not be opened, and when the player may choose each again (#1459). */
    private val variantsLeftOut = HashMap<Int, Long>()

    /**
     * The player tries no higher variant before this instant, or [NO_POSITION] for no wait (#376).
     */
    private var stepUpNotBeforeNanos: Long = NO_POSITION

    /** The wait after a step down before a step up. It doubles when a step up was followed by one. */
    private var stepUpWait: Duration = VARIANT_STEP_UP_WAIT

    /** True when the player's last variant change was a step up. */
    private var lastStepWasUp = false

    /** One caller's track selection, waiting for the rebuild that will honour it. */
    private class SelectionRequest(
        val kind: TrackKind,
        val track: TrackId?,
        val reply: CompletableDeferred<TrackChange>,
        /** True for the player's own choice, which no caller asked for and nobody awaits (#506). */
        val automatic: Boolean = false,
        /** True when the sound that plays was over for now and gives packets again (#570). */
        val returned: Boolean = false,
    )

    private var pendingVideoRecovery: VideoRecovery? = null
    private var videoRecoveryAttempted: Boolean = false
    private var forceBackendSoftwareForMedia: Boolean = false
    private var nextSessionToken: Long = 1L

    private var demuxUnderrunSeen = false
    private var rebuffers = 0L

    /**
     * The counters of every session this player has finished with.
     *
     * [PlaybackStats] documents its frame figures as monotonic totals, and they were read straight
     * off the live session, which is a NEW object after every track switch, decoder recovery,
     * queue advance and loop. A viewer who changed the audio track watched every total in an
     * overlay fall back to zero. The published figure is now this plus whatever the live session
     * has reached, so it only ever grows, and the per-session gauges beside it (queue depths,
     * drift, frames per second) stay per-session because that is what a gauge is.
     */
    private var retiredDecodedVideo = 0L
    private var retiredSubmitted = 0L
    private var retiredHeadless = 0L
    private var retiredDroppedLate = 0L
    private var retiredDroppedDecode = 0L
    private var retiredRefused = 0L
    private var retiredRepeated = 0L
    private var retiredUnderruns = 0L
    private var retiredLimited = 0L
    /** How long the picture of a still image has been shown while the player played (#1227). */
    private var stillImageShownNanos: Long = 0

    /** When the last pass counted that time, or null while the player does not play. */
    private var stillImageCountedAtNanos: Long? = null
    private var stillImageFinished = false

    private fun resetStillImage() {
        stillImageShownNanos = 0
        stillImageCountedAtNanos = null
        stillImageFinished = false
    }
    private var firstFrameSeen = false
    private var openedAtNanos: Long = 0
    private var lastProgressAtNanos: Long = 0
    private var lastStatsAtNanos: Long = 0
    private var lastStatsDecoded: Long = 0

    /* Rising-edge state for the two counter-backed warnings: warned when the
     * counter MOVED this stats interval, so the history records onsets rather than flooding. */
    private var lastStatsUnderruns = 0L
    private var lastStatsIoBytes = 0L

    /** Bytes read by sessions that have already closed, so a reopen does not reset the total. */
    private var retiredIoBytes = 0L

    private var lastStatsDroppedLate = 0L

    /** The deadline this pass may sleep until. Handlers lower it; nothing raises it. */
    private var wakeAtNanos: Long = 0

    /** Read from any thread, so it is published rather than computed on demand. */
    private val publishedPositionMicros = atomic(0L)

    /**
     * Where the current item starts in its file, in microseconds: its clip's start, or zero (#456),
     * or for an ordered edition, where the timeline's time starts in the run that plays (#501). The
     * engine works in the file's time, and every position the caller reads or hands in counts from
     * here, so this is taken away on the way out and added on the way in. Follows [media], and then
     * [session] and the run it plays.
     */
    private val itemOriginMicros = atomic(0L)

    /**
     * The first file time that belongs to [session]'s item: its clip's start, or the start of the run
     * that plays, or no bound at all for an item that starts with its file (#456). No picture or
     * sound before it is ever shown, though a seek decodes from a keyframe before it.
     */
    private fun itemFloorUs(session: OpenSession): Long {
        // A run of an ordered edition starts inside its file, later than its origin, which is where
        // the whole timeline would start (#1248). A stream run's own open bounds it.
        val run = session.timeline?.runs?.getOrNull(session.run)?.takeIf { it.key == null }
        return (run?.startUs ?: session.originUs).takeIf { it > 0L } ?: Long.MIN_VALUE
    }

    /** A position of the file as the current item reports it: from its clip's start, never before it. */
    private fun itemTime(fileUs: Long): Long {
        val origin = itemOriginMicros.value
        return if (origin == 0L) fileUs else (fileUs - origin).coerceAtLeast(0L)
    }

    /** A position the caller gave for the current item, as a position of its file. */
    private fun fileTime(itemUs: Long): Long = itemUs + itemOriginMicros.value

    /** Independent of the video epoch: an in-place audio switch retires analysis too. */
    private var audioGeneration = Generation.Initial
    private val publishedAudioClock = atomic(AudioClockSnapshot.unavailable(audioGeneration))

    /**
     * The newest requested seek target, masking [publishedPositionMicros] until the seek machine
     * drains. Written at the public entry points (an absolute target needs no session state) and
     * again at acceptance with the merged request's resolution; cleared by [handlePlaybackTime] on
     * the first pass with nothing queued, and by every teardown that zeroes the position. Without
     * it, every poll between a request and its landing reads the old advancing clock, which a
     * seek bar renders as the thumb snapping back before it jumps to the destination. The landing
     * still writes only [publishedPositionMicros], so a stale landing can never overwrite the mask
     * of a newer request.
     */
    private val maskedSeekTargetMicros = atomic(NO_SEEK_MASK)

    // Observable-for-tests counters. Everything here is written by the actor only.
    var loopPasses: Long = 0
        private set
    var seekFlushCycles: Long = 0
        private set
    /** Subtitle operation counters: monotonic, actor-owned, and intentionally internal. */
    var subtitlePacketAttempts: Long = 0
        private set
    var subtitleMaxPacketAttemptsPerPass: Int = 0
        private set
    var subtitleCueAppendBatches: Long = 0
        private set
    var subtitleCueMergeBatches: Long = 0
        private set
    var subtitlePruneScans: Long = 0
        private set
    val endOfStream: EndOfStreamState = EndOfStreamState()

    /** Where the seek machine is, for the test that drives it. */
    val phase: SeekPhase get() = seekPhase

    /** The schedule's current display interval; read by tests, written at attach and on VsyncChanged. */
    val videoScheduleVsyncNanos: Long? get() = session?.video?.vsyncIntervalNanos

    /**
     * Everything a stuck session needs to explain itself, in one line.
     *
     * A player that will not move is the failure that costs the most to diagnose, because the interesting
     * state is spread over five workers. This is not a log line: the actor builds it on demand, so it is
     * always the truth of the pass that is running rather than something recorded earlier.
     */
    val debugState: String
        get() = buildString {
            append("status=").append(status)
            append(" phase=").append(seekPhase)
            append(" playRequested=").append(playRequested)
            append(" epoch=").append(requestedEpoch)
            append(" pendingSeek=").append(pendingSeek != null)
            append(" demuxUnderrun=").append(demuxUnderrunSeen)
            append(" eos=[demux=").append(endOfStream.demuxerEnded)
            append(" audio=").append(endOfStream.audioDecoderDrained)
            append(" video=").append(endOfStream.videoDecoderDrained)
            append(" draining=").append(endOfStream.draining)
            append(" sink=").append(endOfStream.sinkDrained)
            append(" drainFailed=").append(endOfStream.drainFailed)
            append("]")
            val open = session
            if (open == null) {
                append(" session=none")
            } else {
                append(" video=").append(open.videoStatus).append(" audio=").append(open.audioStatus)
                open.videoQueue?.let { append(" videoQueue=").append(it.count).append("/").append(it.bufferedUs) }
                open.audioQueue?.let { append(" audioQueue=").append(it.count).append("/").append(it.bufferedUs) }
                append(" videoEos=").append(open.videoQueue?.isEndOfStream)
                append(" audioEos=").append(open.audioQueue?.isEndOfStream)
                append(" frames=").append(open.video?.queuedFrames)
                append(" ring=").append(open.audio?.buffered)
                append(" scheduler=").append(open.schedulerMode.value)
                append(" parked=").append(open.workers.count { it.isParked })
                append("/").append(open.workers.size)
                append(" finished=").append(open.workers.count { it.isFinished })
            }
        }
    /** Every status the player has had, from its first Idle, when [recordTransitions] is on, and empty otherwise. */
    val statusHistory: List<PlaybackStatus> get() = recordedStatuses

    /** Every transition the status machine forbids, as "from to to", when [recordTransitions] is on. */
    val illegalTransitions: List<String> get() = recordedIllegal

    private val recordedStatuses = if (recordTransitions) mutableListOf(PlaybackStatus.Idle) else mutableListOf()
    private val recordedIllegal = mutableListOf<String>()

    /** Notes the move from [from] to [to] for the tests that read it. A player keeps nothing. */
    private fun recordTransition(from: PlaybackStatus, to: PlaybackStatus) {
        if (!recordTransitions) return
        if (!StatusMachine.isLegal(from, to)) recordedIllegal += "$from to $to"
        recordedStatuses += to
    }

    /** Called with each handler's name as it runs, so a test can record the real order. */
    var onHandlerRun: ((String) -> Unit)? = null

    private class Handler(val name: String, val run: suspend () -> Unit)

    /**
     * The pass, in the one order it ever runs in.
     *
     * Order is data because it is a contract.
     */
    private val handlers: List<Handler> = listOf(
        Handler("drainCommands") { drainCommands() },
        Handler("handleLateStreams") { handleLateStreams() },
        Handler("handleTrackChanges") { handleTrackChanges() },
        Handler("handleOutputChange") { handleOutputChange() },
        Handler("handleReconnect") { handleReconnect() },
        Handler("handleAudioFill") { handleAudioFill() },
        Handler("handleQueueHandoff") { handleQueueHandoff() },
        Handler("handleVideoWrite") { handleVideoWrite() },
        Handler("handlePlaybackRestart") { handlePlaybackRestart() },
        Handler("handlePlaybackTime") { handlePlaybackTime() },
        Handler("handleBuffering") { handleBuffering() },
        Handler("handleSubtitles") { handleSubtitles() },
        Handler("handleEof") { handleEof() },
        Handler("handleCapture") { handleCapture() },
        Handler("handleLoop") { handleLoop() },
        Handler("handleExternalClock") { handleExternalClock() },
        Handler("handleLiveDelay") { handleLiveDelay() },
        Handler("handleSleepTimer") { handleSleepTimer() },
        Handler("handleQueueAdvance") {
            handleQueueAdvance()
            settleOutputHold()
        },
        Handler("handleQueuedSeek") { handleQueuedSeek() },
        Handler("handlePlaybackEnded") { handlePlaybackEnded() },
        Handler("publishSnapshot") { publishSnapshotIfDirty() },
        Handler("awaitWork") { awaitWork() },
    )

    /** The declared order, for the test that asserts it against the design. */
    val handlerOrder: List<String> = handlers.map { it.name }

    // ---------------------------------------------------------------------------------------------
    // The commands, as the facade calls them.
    // ---------------------------------------------------------------------------------------------

    /**
     * Opens [item] and returns once the first frame is ready and the player is paused on it.
     *
     * Cancelling the caller does not leave a half-open graph behind: the actor is told to stop, which
     * tears down whatever it had built and returns to Idle.
     */
    suspend fun open(item: MediaItem) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.Open(item, reply))
        awaitReply(reply, stopOnCancellation = true)
    }

    suspend fun openQueue(items: List<MediaItem>, startIndex: Int, startAt: Duration? = null) {
        val reply = CompletableDeferred<Unit>()
        // The command copies the list as it is made, before anything can suspend (#409).
        send(CoreCommand.OpenQueue(items, startIndex, reply, startAt))
        awaitReply(reply, stopOnCancellation = true)
    }

    /**
     * Draws whatever subtitles were showing, at the captured frame's own size.
     *
     * Null when nothing was showing, when this build has nothing to draw it with, when the
     * frame's size is not a size, or when the rasterizer failed. A screenshot without its subtitles
     * is half a screenshot, and a screenshot with the text laid out for a screen of a different
     * shape is worse than either. The limits of the on-screen overlay hold here too.
     */
    private suspend fun rasterizeOverlayFor(
        captured: io.github.yuroyami.kiteplayer.CapturedFrame,
        moment: CaptureMoment,
    ): io.github.yuroyami.kiteplayer.spi.SubtitleOverlay? {
        // A typeset track is drawn by its typesetter, and only the cues beside it here (#1349).
        val typeset = moment.typeset?.takeIf { it.failed.value == null }
        val cues = if (typeset == null) moment.cues else moment.typesetOthers
        if (cues.isEmpty() && typeset == null) return null
        // What the screen showed of the picture, so the text sits where it did once the caller crops.
        val shown = captured.size.cropped(captured.crop)
        // Laid out on the picture as it is turned, as the screen lays it out, so the text is upright (#428).
        val quarterTurned = isQuarterTurn(captured.rotationDegrees)
        val width = if (quarterTurned) shown.height else shown.displayWidth
        val height = if (quarterTurned) shown.displayWidth else shown.height
        if (width <= 0 || height <= 0) return null
        val images = withContext(dispatchers.raster) {
            val typesetImages = typeset?.captureNow(
                timeMillis = (captured.pts.micros - moment.subtitleDelayUs).coerceAtLeast(0L) / 1000,
                frame = io.github.yuroyami.kiteplayer.spi.TypesetFrame(
                    width = width,
                    height = height,
                    videoWidth = width,
                    videoHeight = height,
                    fontScale = moment.scale,
                    linePosition = moment.position,
                    videoColor = moment.colorTarget,
                    storageWidth = if (quarterTurned) shown.height else shown.width,
                    storageHeight = if (quarterTurned) shown.width else shown.height,
                ),
                style = moment.style,
            ).orEmpty()
            val drawn = if (cues.isEmpty()) null else fontedRasterizer?.rasterizeWithinLimits(
                io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea.None,
                applyOverride(matchAssColors(cues, moment.colorTarget), moment.style),
                width, height, moment.scale, moment.position,
                io.github.yuroyami.kiteplayer.spi.PictureArea(0, 0, width, height),
                ::warnUndrawnSubtitles,
            )
            typesetImages + drawn.orEmpty()
        }
        if (images.isEmpty()) return null
        return io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
            images = images,
            viewportWidth = width,
            viewportHeight = height,
            contentHash = captured.pts.micros,
        )
    }

    /**
     * Everything a capture draws besides the frame's pixels, as it stood when the frame was copied
     * (#73): the subtitles showing, the viewer's turn, and the look the subtitles were drawn in.
     */
    private class CaptureMoment(
        val transform: io.github.yuroyami.kiteplayer.VideoTransform,
        val cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        val colorTarget: io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo?,
        val style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?,
        val scale: Float,
        val position: Float,
        val subtitleDelayUs: Long,
        /** The lane that typeset the subtitles on the screen, or null, and the cues drawn beside it (#1349). */
        val typeset: TypesetLane?,
        val typesetOthers: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    )

    /** [cues] over the values of the system's caption look that give way to the author (#1216). */
    private fun overSystemLook(
        cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> = applyUnderAuthor(cues, systemCaptionLook?.underAuthor)

    /** The capture state now. The video schedule calls this as it copies a frame, on its own lane. */
    private fun captureMomentNow(): CaptureMoment = CaptureMoment(
        transform = snapshotState.value.videoTransform,
        cues = overSystemLook(subtitleCues.value),
        colorTarget = assColorTargetOf(session),
        style = subtitleStyle,
        scale = subtitleScale,
        position = subtitlePosition,
        subtitleDelayUs = subtitleDelay.inWholeMicroseconds,
        typeset = session?.typeset,
        typesetOthers = session?.typeset?.lastRequestOthers.orEmpty(),
    )

    /** Decodes one audio track without playing it, with playback's reader rules. See [io.github.yuroyami.kiteplayer.KitePlayer.scanAudio]. */
    suspend fun scanAudio(media: MediaItem, track: io.github.yuroyami.kiteplayer.TrackId?,
        range: io.github.yuroyami.kiteplayer.AudioScanRange?,
        sink: io.github.yuroyami.kiteplayer.AudioScanSink): io.github.yuroyami.kiteplayer.AudioScanResult {
        // The backend playback itself opens through, so a scan decodes exactly what playback would.
        // Each open of the scan, one for each stream run of the item (#1019), gets its reader as an
        // open of playback does.
        val context = openContext(media)
        return scanMediaAudio(
            backend, media, track, config.audio.preferredLanguages, range, sink,
            resolve = { input -> resolveMediaIo(input, config.network, openContext(input)) },
            warn = ::reportWarning,
            context = context,
        )
    }

    /** Reads a file's own facts without opening playback. See [io.github.yuroyami.kiteplayer.KitePlayer.inspect]. */
    suspend fun inspect(media: MediaItem, cover: Boolean = false): MediaInspection {
        // The backend and the reader open would use, so an item that plays can be inspected (#202).
        val context = openContext(media)
        val io = resolveMediaIo(media, config.network, context)
        val item = if (io == null) media else media.copy(io = { io })
        return try {
            inspectMedia(backend, item, { input -> resolveMediaIo(input, config.network, openContext(input)) }, ::reportWarning, context, unresolved = media, cover = cover,
                lists = StreamListRules(media.io, config.subtitles.fallbackEncoding))
        } catch (failure: Throwable) {
            // A reader the backend never took over is closed here; close tolerates a second call.
            if (io != null) { val _ = runCatching { io.close() } }
            throw failure
        }
    }

    suspend fun queueNext() {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.QueueNext(reply))
        awaitReply(reply, stopOnCancellation = true)
    }

    suspend fun queuePrevious() {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.QueuePrevious(reply))
        awaitReply(reply, stopOnCancellation = true)
    }

    /**
     * The four queue edits.
     *
     * Only a removal of the item that is playing owns the session, because only it opens
     * something; the other three rearrange a list and cancel on their own.
     */
    suspend fun addToQueue(items: List<MediaItem>, index: Int? = null) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.EditQueue(QueueEdit.Add(items.toList(), index), reply))
        awaitReply(reply)
    }

    suspend fun removeFromQueue(index: Int) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.EditQueue(QueueEdit.Remove(index), reply))
        awaitReply(reply, stopOnCancellation = true)
    }

    suspend fun moveInQueue(from: Int, to: Int) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.EditQueue(QueueEdit.Move(from, to), reply))
        awaitReply(reply)
    }

    suspend fun clearQueue() {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.EditQueue(QueueEdit.Clear, reply))
        awaitReply(reply)
    }

    /**
     * Cancellable on its own, like every request that does not own the session.
     *
     * The step has already been accepted, and a backward step is an ordinary seek; abandoning the
     * wait abandons the answer, not the position and not the player.
     */
    suspend fun stepFrame(direction: StepDirection = StepDirection.Forward) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.StepFrame(direction, reply))
        awaitReply(reply)
    }

    suspend fun startRecording(path: String) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.StartRecording(path, reply) { it.startRecording(path) })
        awaitReply(reply)
    }

    suspend fun startRecording(sink: io.github.yuroyami.kiteplayer.RecordingSink) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.StartRecording(sink.name, reply) { it.startRecording(sink) })
        awaitReply(reply)
    }

    suspend fun stopRecording() {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.StopRecording(reply))
        awaitReply(reply)
    }

    /**
     * The seek bar picture for [position] of the item that plays (#433). The actor names where the
     * pictures come from, and the image is read on the pictures' own lane, so a slow download holds
     * no command and no thread of the caller. The picture's times count from the item's start and
     * stay within it.
     */
    suspend fun thumbnailAt(position: Duration): io.github.yuroyami.kiteplayer.StreamThumbnail? {
        val reply = CompletableDeferred<ThumbnailTarget?>()
        send(CoreCommand.ThumbnailQuery(reply))
        val target = reply.await() ?: return null
        val positionUs = position.inWholeMicroseconds.coerceAtLeast(0L)
        // The span that plays the position: the item's, or a run of its ordered edition (#501).
        val span = target.spans.lastOrNull { it.atUs <= positionUs } ?: return null
        val atUs = span.startUs + (positionUs - span.atUs)
        if (span.endUs != null && atUs >= span.endUs) return null
        val picture = readPicture(target.thumbnails, Pts(atUs)) ?: return null
        fun itemTime(fileTime: Duration): Duration {
            val us = fileTime.inWholeMicroseconds.coerceAtLeast(span.startUs).let { if (span.endUs != null) it.coerceAtMost(span.endUs) else it }
            return (us - span.startUs + span.atUs).microseconds
        }
        return io.github.yuroyami.kiteplayer.StreamThumbnail(
            image = picture.image,
            mimeType = picture.mimeType,
            x = picture.x,
            y = picture.y,
            width = picture.width,
            height = picture.height,
            start = itemTime(picture.start),
            end = itemTime(picture.end),
        )
    }

    /** Held while a picture is read, so one read runs at a time and the next finds its image kept. */
    private val pictureLock = Mutex()

    /** Counts the asks for a picture, so that one which waited can tell that a newer one came. */
    private val pictureAsks = atomic(0)

    /**
     * Reads one picture on the pictures' lane (#1365). A caller that gives up leaves a download that
     * runs to finish, because the next step of its drag wants the same image, and a download given up
     * at every step never ended. A call given up before its turn reads nothing.
     */
    private suspend fun readPicture(
        thumbnails: io.github.yuroyami.kiteplayer.spi.PlayerThumbnails,
        at: Pts,
    ): io.github.yuroyami.kiteplayer.StreamThumbnail? {
        val wanted = atomic(true)
        val ask = pictureAsks.incrementAndGet()
        val read = scope.async(dispatchers.pictures + looseWork) {
            pictureLock.withLock {
                val overtaken = thumbnails.newestOnly && pictureAsks.value != ask
                if (wanted.value && !overtaken) thumbnails.at(at) else null
            }
        }
        return try {
            read.await()
        } catch (cancellation: CancellationException) {
            wanted.value = false
            // The caller's own cancellation goes on. A read that the closing player ended has no picture.
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /** Where the pictures of the item that plays come from, and its clip, or null when it has none. Actor only. */
    private fun thumbnailTarget(): ThumbnailTarget? {
        val session = session ?: return null
        val file = itemThumbnails?.takeIf { it.source == media?.thumbnails }?.file
        val own = file == null
        val thumbnails = file ?: session.source.thumbnails ?: return null
        val timeline = session.timeline
        val spans = when {
            // A stream in runs dates its own pictures on the whole stream, every run's (#1019).
            own && timeline != null && timeline.runs.any { it.key != null } -> {
                val clip = media?.clip
                listOf(ThumbnailSpan(clip.startUs, clip.endUs.takeIf { it != NO_CLIP_END }, 0L))
            }
            timeline != null -> timeline.runs
                .filter { it.segmentUid == null && (it.key == null || it.key == session.openedKey) }
                .map { ThumbnailSpan(it.startUs, it.endUs, it.atUs) }
            else -> listOf(ThumbnailSpan(session.clipStartUs, session.itemEndUs, 0L))
        }
        return ThumbnailTarget(thumbnails, spans)
    }

    /**
     * The item's thumbnail file and what reading it gave: the pictures, or null while it is read and
     * after it failed. Actor only.
     */
    private class ItemThumbnails(val source: io.github.yuroyami.kiteplayer.ThumbnailSource) {
        var file: FileThumbnails? = null
    }

    private var itemThumbnails: ItemThumbnails? = null

    /**
     * Reads the thumbnail file of the item that now plays, when it names one that is not read yet
     * (#433). The read runs off the actor, as an external subtitle file's does after an open, and a
     * file that cannot be read, or holds no picture, warns [PlaybackWarning.ThumbnailsUnreadable].
     */
    private fun readItemThumbnails() {
        val item = media
        val wanted = item?.thumbnails
        if (wanted == null) {
            itemThumbnails = null
            return
        }
        if (itemThumbnails?.source == wanted) return
        val entry = ItemThumbnails(wanted)
        itemThumbnails = entry
        scope.launch(looseWork) {
            val reason = when (val read = readSubtitleBytes(io.github.yuroyami.kiteplayer.SubtitleSource(wanted.uri, io = wanted.io), item)) {
                is SubtitleBytes.Refused -> read.reason
                is SubtitleBytes.Read -> {
                    val cues = parseThumbnailVtt(read.bytes.decodeToString(), wanted.uri)
                    if (cues.isEmpty()) {
                        "it holds no cue that names an image"
                    } else {
                        val file = FileThumbnails(cues) { image -> readThumbnailImage(wanted, image, item) }
                        commands.trySend(
                            CoreCommand.ThumbnailsRead {
                                if (itemThumbnails === entry) {
                                    entry.file = file
                                    snapshotDirty = true
                                }
                            },
                        )
                        null
                    }
                }
            }
            if (reason != null) warn(PlaybackWarning.ThumbnailsUnreadable(wanted.uri, reason))
        }
    }

    /**
     * The image at [address] that a cue of [file] names (#433): through the file's own reader's
     * related reads when it has one, else as a subtitle file's address is read, with the item's
     * headers on the item's own server. Null when it cannot be read.
     */
    private suspend fun readThumbnailImage(
        file: io.github.yuroyami.kiteplayer.ThumbnailSource,
        address: String,
        item: MediaItem,
    ): ByteArray? {
        val factory = file.io
        if (factory == null) {
            return (readSubtitleBytes(io.github.yuroyami.kiteplayer.SubtitleSource(address), item) as? SubtitleBytes.Read)?.bytes
        }
        val root = try {
            factory.open()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            null
        } ?: return null
        return try {
            val related = root.openRelated(address) ?: return null
            (readOrRefuse(related, address, SubtitleFileLimit) { "" } as? SubtitleBytes.Read)?.bytes
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            null
        } finally {
            val _ = runCatching { root.close() }
        }
    }

    suspend fun captureFrame(withSubtitles: Boolean = false): io.github.yuroyami.kiteplayer.CapturedFrame {
        val reply = CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>()
        send(CoreCommand.CaptureFrame(reply))
        try {
            val frame = reply.await()
            // The state of the moment the frame was copied, not of the moment this resumed (#73).
            val moment = frame.moment as? CaptureMoment ?: captureMomentNow()
            // Turned as the viewer turned the picture (#428), so the subtitles are laid out on the turned one.
            val captured = frame.turnedBy(moment.transform)
            if (!withSubtitles) return captured
            // Drawn AFTER the frame is in hand, because the layout depends on the frame's own
            // size, which nothing knows until the frame arrives. The raster lane owns every
            // typesetter call, so this goes through the same door the on-screen overlay does.
            return captured.withOverlay(rasterizeOverlayFor(captured, moment))
        } catch (cancellation: CancellationException) {
            // A cancelled capture withdraws ITS OWN arm and nothing else. Posting Stop here, the
            // way the session-owning commands do, meant abandoning a screenshot killed playback
            // A newer capture that already replaced this arm is left alone.
            if (!closedNow.value) commands.trySend(CoreCommand.WithdrawCapture(reply))
            throw cancellation
        }
    }

    private val transport = atomic(TransportStamp(0L, Long.MIN_VALUE))

    private val outputChangeAsked = atomic<OutputChange?>(null)

    /** See `KitePlayer.transportMark`. */
    val transportMark: Long get() = transport.value.mark

    /**
     * Counts one transport command a caller gave, before the command is checked, so a refused one
     * counts too. The time lets a late notice of headphones leaving be told from a fresh one (#503).
     */
    fun noteTransport() {
        val now = clock.nanos()
        transport.update { TransportStamp(it.mark + 1, maxOf(now, it.atNanos)) }
    }

    /**
     * Asks for playback. Idempotent, and queued rather than refused during an open or a seek.
     *
     * Not a suspending call, because there is nothing useful to wait for: what the caller wants is for
     * playback to start as soon as the pipeline can supply it, and the start rendezvous decides that. A
     * caller that wants to know watches the status.
     */
    fun play() {
        check(!closedNow.value) { "the player is closed, so play cannot run" }
        post(CoreCommand.Play(CompletableDeferred()))
    }

    /**
     * Asks for a pause. Idempotent, and queued the same way.
     *
     * The ordering the design promises is internal: the clocks freeze only after the device is quiet and
     * its last anchor has been consumed, so a late callback cannot re-anchor a frozen clock.
     */
    fun pause() {
        check(!closedNow.value) { "the player is closed, so pause cannot run" }
        post(CoreCommand.Pause(CompletableDeferred()))
    }

    /**
     * Which keyframe a plain keyframe seek lands on (#496). Read when a request is made, so each
     * request keeps the setting it was made under however long it waits; it holds no session state.
     */
    private val keyframeChoice = atomic(config.keyframeChoice)

    /** Sets [keyframeChoice] for the seek requests made from now on. */
    fun setKeyframeChoice(choice: KeyframeChoice) {
        keyframeChoice.value = choice
    }

    /** The [KeyframeChoice] the next seek request takes. */
    val currentKeyframeChoice: KeyframeChoice get() = keyframeChoice.value

    /** The player's own limits on the variant it chooses, for every item (#1175). */
    class VariantLimits(val maxBitrate: Long?, val maxVideoHeight: Int?)

    private val limits = atomic(VariantLimits(config.maxBitrate, config.maxVideoHeight))
    val variantLimits: VariantLimits get() = limits.value

    /** Sets [variantLimits]. The next step of [stepUpWhenFast] and every later open read them. */
    fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) {
        limits.value = VariantLimits(maxBitrate, maxVideoHeight)
    }

    /** The limits of [demux] with the player's own beside them, the stricter one of each. */
    private fun limited(demux: DemuxPolicy): DemuxPolicy {
        val own = limits.value
        if (own.maxBitrate == null && own.maxVideoHeight == null) return demux
        return demux.copy(
            maxBitrate = listOfNotNull(demux.maxBitrate, own.maxBitrate).minOrNull(),
            maxVideoHeight = listOfNotNull(demux.maxVideoHeight, own.maxVideoHeight).minOrNull(),
        )
    }

    /** Seeks and returns what happened to this request: it landed, or a later request replaced it. */
    suspend fun seek(to: Pts, mode: SeekMode): SeekResult {
        val reply = CompletableDeferred<SeekResult>()
        // A closed player refuses the command in send, and must not answer the target as its
        // position meanwhile (#785).
        val write = if (!closedNow.value) writeSeekMask(to) else 0L
        // The caller names a position of the item, and the engine seeks in its file (#456).
        val target = Pts(fileTime(to.micros))
        send(CoreCommand.Seek(SeekRequest(SeekTarget.Absolute(target, itemUs = to.micros), mode, keyframe = keyframeChoice.value), reply, write))
        // A request the mailbox refused is handled, and its mask is no longer waited for.
        if (reply.isCompleted && write != 0L) seekMaskHandled(write)
        return awaitReply(reply)
    }

    /** Goes back to the live edge of the open item's live window (#677), as a seek past its edge does. */
    suspend fun seekToLiveEdge() {
        val reply = CompletableDeferred<SeekResult>()
        send(CoreCommand.SeekToLiveEdge(reply))
        val result = awaitReply(reply)
        if (result is SeekResult.Rejected) throw IllegalStateException(result.reason)
    }

    /** Where the subtitle line [offset] lines from now starts, in the item's time (#491). */
    suspend fun subtitleLineStart(offset: Int): kotlin.time.Duration {
        val reply = CompletableDeferred<Long>()
        send(CoreCommand.SubtitleLine(offset, moveDelay = false, reply))
        return awaitReply(reply).microseconds
    }

    /** Shifts the subtitle delay so the line [offset] lines from now starts now, and answers it (#491). */
    suspend fun stepSubtitleDelay(offset: Int): kotlin.time.Duration {
        val reply = CompletableDeferred<Long>()
        send(CoreCommand.SubtitleLine(offset, moveDelay = true, reply))
        return awaitReply(reply).microseconds
    }

    /** Fire and forget, coalescing by contract. What a seek bar drag calls sixty times a second. */
    fun seekLater(to: Pts, mode: SeekMode) {
        checkOpenFor("requestSeek")
        // The mask is set from this very call, not from the actor's next pass: a fire-and-forget
        // caller polls position() in the gap before the command is drained, and an absolute target
        // needs no session state to name it. A request the drain drops withdraws the mask there.
        val write = writeSeekMask(to)
        val target = Pts(fileTime(to.micros))
        val command = CoreCommand.SeekLater(SeekRequest(SeekTarget.Absolute(target, itemUs = to.micros), mode, keyframe = keyframeChoice.value), write)
        try {
            post(command)
        } catch (refused: Throwable) {
            // A request the mailbox refused is handled, and its mask is no longer waited for.
            seekMaskHandled(write)
            throw refused
        }
        if (closedNow.value) seekMaskHandled(write)
    }

    /**
     * What the mask may answer for [to]: the request, but never a time the media does not have.
     *
     * The mask exists so a caller polling position() through a queued seek reads the timeline it
     * asked for rather than the one it is leaving. That is only true while the request is
     * reachable: a target past the end resolves to the end, so answering the raw request reports a
     * position the media never has, and a seek bar drawn from it sits past its own maximum
     * (owner report 2026-08-23, a shared playlist seeking a short file to a long file's position).
     */
    private fun maskFor(to: Pts): Long {
        // Both sides are the item's, and the mask is kept in the file's time like the position it
        // masks (#456).
        // An estimated length is no end to cut at (#422).
        if (snapshotState.value.durationIsEstimate) return fileTime(to.micros)
        val durationUs = snapshotState.value.duration?.inWholeMicroseconds ?: return fileTime(to.micros)
        return fileTime(to.micros.coerceAtMost(durationUs))
    }

    /**
     * Seeks by an offset from where playback is. What an arrow key produces.
     *
     * Relative because that is what the merge rules are for: holding the key down must move by the total
     * of the presses, not by the last one, and that only works if the request keeps its shape until the
     * moment it is resolved against a position.
     */
    fun seekByLater(offset: Duration, mode: SeekMode) {
        checkOpenFor("requestSeek")
        post(CoreCommand.SeekLater(SeekRequest(SeekTarget.Relative(offset), mode, keyframe = keyframeChoice.value)))
    }

    suspend fun stop() {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.Stop(reply))
        awaitReply(reply)
    }

    suspend fun selectTrack(kind: TrackKind, track: TrackId?): TrackChange {
        val reply = CompletableDeferred<TrackChange>()
        send(CoreCommand.SelectTrack(kind, track, reply))
        return awaitReply(reply)
    }

    suspend fun selectVariant(index: Int?) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SelectVariant(index, reply))
        awaitReply(reply)
    }

    suspend fun selectProgram(number: Int?) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SelectProgram(number, reply))
        awaitReply(reply)
    }

    suspend fun reconfigure(change: io.github.yuroyami.kiteplayer.PlayerConfigBuilder.() -> Unit) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.Reconfigure(change, reply))
        awaitReply(reply)
    }

    suspend fun selectEdition(index: Int) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SelectEdition(index, reply))
        awaitReply(reply)
    }

    /**
     * The secondary slot. In place, like every subtitle change: the demuxer already routes
     * every subtitle stream to its own live queue, so a second stream needs a decoder and a cue
     * table, never a reopen. The spec predated that and said reopen; the tree is better.
     */
    suspend fun selectSecondarySubtitle(track: TrackId?): TrackChange {
        val reply = CompletableDeferred<TrackChange>()
        send(CoreCommand.SelectSecondarySubtitle(track, reply))
        return awaitReply(reply)
    }

    suspend fun attachRenderer(renderer: VideoRenderer) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.AttachRenderer(renderer, reply))
        awaitReply(reply)
    }

    /** Returns only once no submission to the renderer being detached is outstanding. */
    suspend fun detachRenderer(expected: VideoRenderer? = null) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.DetachRenderer(expected, reply))
        awaitReply(reply)
    }

    suspend fun setSpeed(value: Double) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetSpeed(value, reply))
        awaitReply(reply)
    }

    suspend fun setExternalClock(clock: io.github.yuroyami.kiteplayer.ExternalClock?) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetExternalClock(clock, reply))
        awaitReply(reply)
    }

    suspend fun addExternalSubtitle(source: SubtitleSource, select: Boolean = true): TrackId {
        val reply = CompletableDeferred<TrackId>()
        send(CoreCommand.AddExternalSubtitle(source, select, reply))
        return try {
            awaitReply(reply)
        } catch (cancellation: CancellationException) {
            // The caller left, so the read it asked for is cancelled too, and nothing is added (#412).
            reply.cancel(cancellation)
            throw cancellation
        }
    }

    /** See [io.github.yuroyami.kiteplayer.KitePlayer.addExternalAudio] (#1297). */
    suspend fun addExternalAudio(source: io.github.yuroyami.kiteplayer.AudioSource): TrackId {
        val reply = CompletableDeferred<TrackId>()
        send(CoreCommand.AddExternalAudio(source, reply))
        return try {
            awaitReply(reply)
        } catch (cancellation: CancellationException) {
            reply.cancel(cancellation)
            throw cancellation
        }
    }

    /** See [io.github.yuroyami.kiteplayer.KitePlayer.setItemDetails] (#423). */
    suspend fun setItemDetails(title: String?, artist: String?, album: String?) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetItemDetails(title, artist, album, reply))
        awaitReply(reply)
    }

    /**
     * See [io.github.yuroyami.kiteplayer.KitePlayer.readPlaylist] (#490). Off the actor: it is
     * reading, as an external subtitle's bytes are, and touches no player state.
     */
    suspend fun readPlaylist(uri: String, headers: Map<String, String>): List<MediaItem> =
        readPlaylistEntries(uri, headers).map { it.item }

    /** [readPlaylist] with what the list says about each item (#1258). */
    suspend fun readPlaylistEntries(uri: String, headers: Map<String, String>): List<PlaylistEntry> {
        val entries = mutableListOf<PlaylistEntry>()
        for (entry in entriesOf(uri, headers)) {
            val item = entry.item
            if (!namesPlaylist(item.uri)) {
                entries += entry
                continue
            }
            if (item.uri == uri) throw playlistRefused(uri, "the playlist names itself")
            // One level deep. A list that cannot be read is kept as an item, which FFmpeg may still open.
            val nested = try {
                entriesOf(item.uri, item.headers)
            } catch (refused: PlaybackException) {
                if (refused.error !is PlaybackError.SourceUnavailable && refused.error !is PlaybackError.NotMedia) throw refused
                null
            }
            if (nested == null) {
                entries += entry
                continue
            }
            if (nested.any { it.item.uri == uri || it.item.uri == item.uri }) {
                throw playlistRefused(uri, "the playlist ${redactUri(item.uri)} names a list it is in")
            }
            entries += nested
        }
        if (entries.isEmpty()) throw playlistRefused(uri, "the playlist names nothing")
        return entries
    }

    /** A list that was read and cannot become a queue, as the typed error every call throws (#654). */
    private fun playlistRefused(uri: String, detail: String): PlaybackException =
        PlaybackException(PlaybackError.NotMedia(uri, detail))

    /**
     * The entries of the one list at [uri], its own server's entries carrying [headers]. The caller's
     * thread is an app's main one, so the parse lane reads, decodes and parses the list (#1254).
     */
    private suspend fun entriesOf(uri: String, headers: Map<String, String>): List<PlaylistEntry> {
        val parent = MediaItem(uri, headers = headers)
        val bytes = when (val read = readSubtitleBytes(SubtitleSource(uri = uri), parent, PLAYLIST_LIMIT)) {
            is SubtitleBytes.Read -> read.bytes
            is SubtitleBytes.Refused -> throw PlaybackException(
                PlaybackError.SourceUnavailable(uri, cause = null, detail = "the playlist could not be read: ${read.reason}"),
            )
        }
        return withContext(dispatchers.parse) {
            backend.listEntries(bytes, uri, headers, config.subtitles.fallbackEncoding)
                ?: throw playlistRefused(uri, "it is no playlist this player reads; an HLS playlist plays as one item, through open")
        }
    }

    /** Whether [uri] names a playlist file by its name: `.m3u`, `.pls` or `.xspf`, and never `.m3u8`, which is HLS. */
    private fun namesPlaylist(uri: String): Boolean {
        val path = withoutQuery(uri).lowercase()
        return path.endsWith(".m3u") || path.endsWith(".pls") || path.endsWith(".xspf")
    }

    suspend fun reloadExternalSubtitle(track: TrackId, encoding: String?) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.ReloadExternalSubtitle(track, encoding, reply))
        try {
            awaitReply(reply)
        } catch (cancellation: CancellationException) {
            // As for an add: the caller left, so the read stops and the track stays as it was.
            reply.cancel(cancellation)
            throw cancellation
        }
    }

    suspend fun setVolume(value: Float) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetVolume(value, reply))
        awaitReply(reply)
    }

    suspend fun setMuted(value: Boolean) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetMuted(value, reply))
        awaitReply(reply)
    }

    suspend fun setLoop(mode: LoopMode) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetLoop(mode, reply))
        awaitReply(reply)
    }

    suspend fun setShuffle(enabled: Boolean, seed: Long? = null) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetShuffle(enabled, seed, reply))
        awaitReply(reply)
    }

    /** Turns shuffle on with [order] as the play order, as a memento saved it. */
    suspend fun restoreQueueOrder(order: List<Int>) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.RestoreQueueOrder(order.toList(), reply))
        awaitReply(reply)
    }

    suspend fun setMarkers(markers: List<Marker>) {
        val reply = CompletableDeferred<Unit>()
        send(CoreCommand.SetMarkers(markers.toList(), reply))
        awaitReply(reply)
    }

    /** The position as of the last pass, which is never more than the wake floor old; while a seek
     * request is in flight, the newest requested target, which is the timeline the caller asked for. */
    fun position(): Duration {
        val masked = maskedSeekTargetMicros.value
        if (masked == NO_SEEK_MASK) {
            // An interstitial's asset plays: the main content stays where it stopped (#1010).
            val held = heldPositionMicros.value
            if (held != NO_POSITION) return held.microseconds
        }
        return itemTime(if (masked != NO_SEEK_MASK) masked else publishedPositionMicros.value).microseconds
    }

    /**
     * The source whose positions have a time of day (#444), published by the actor on every pass,
     * so a caller on any thread asks the one that is open. A source answers these behind its own
     * lock, and a closed one still answers from what it read.
     */
    private val timeOfDaySource = atomic<PlayerMediaSource?>(null)

    /** The time of day of [position], a position of the current item, or null where none is stated. */
    fun timeOfDayAt(position: Duration): Long? {
        val source = timeOfDaySource.value ?: return null
        return askSource { source.timeOfDayAt(Pts(fileTime(position.inWholeMicroseconds))) }
    }

    /** The position of the current item broadcast at [epochMillis], or null where none is stated. */
    fun positionAtTimeOfDay(epochMillis: Long): Duration? {
        val source = timeOfDaySource.value ?: return null
        return askSource { source.positionAtTimeOfDay(epochMillis) }?.let { itemTime(it.micros).microseconds }
    }

    /** [source]'s live window, or null, asked as a time-of-day question is: a refusal is no window (#677). */
    private fun liveWindowOf(source: PlayerMediaSource): io.github.yuroyami.kiteplayer.LiveWindow? =
        if (source.seekable) null else askSource { source.liveWindow }

    /** [active]'s live window on the item's timeline, as [Progress.liveWindow] shows it (#677). */
    private fun shownLiveWindow(active: OpenSession): io.github.yuroyami.kiteplayer.LiveWindow? {
        val window = liveWindowOf(active.source) ?: return null
        val origin = active.liveOriginUs ?: return null
        val start = (window.start.inWholeMicroseconds - origin).coerceAtLeast(0L)
        val edge = (window.edge.inWholeMicroseconds - origin).coerceAtLeast(start)
        return io.github.yuroyami.kiteplayer.LiveWindow(start.microseconds, edge.microseconds)
    }

    private fun timeOfDaySpan(): LongRange? {
        val source = timeOfDaySource.value ?: return null
        return askSource { source.timeOfDaySpan }
    }

    /** A question about the time of day that the source cannot answer is no answer, never a failure of the player. */
    private inline fun <T> askSource(question: () -> T?): T? = try {
        question()
    } catch (refused: Exception) {
        if (refused is CancellationException) throw refused
        null
    }

    /** One atomic mapping read, projected to the host instant of this call. */
    fun audioClock(): AudioClockSnapshot {
        val snapshot = publishedAudioClock.value
        return if (snapshot.isValid) snapshot.at(clock.nanos()) else snapshot
    }

    /** Terminal and idempotent. Atomically requests the shared close and returns without awaiting it. */
    override fun close() {
        requestClose()
    }

    /**
     * Terminal and idempotent, awaited through the one result shared with [close].
     *
     * @throws PlaybackException with [PlaybackError.RuntimeCompromised] when teardown did not finish
     *         inside its deadline, the Close command could not be queued, the actor terminated before
     *         handing off its outcome, an owned dispatcher did not close, or the independent finalizer
     *         failed. The non-cancellable worker ownership join cannot be cut short by that deadline; a
     *         wedged native call can therefore outlive it and require process termination.
     */
    suspend fun closeAndAwait() {
        requestClose()
        val reportedFailure = try {
            terminalCloseResult.await()
            null
        } catch (cancellation: CancellationException) {
            // This waiter goes away; the parentless result and actor-owned teardown do not.
            throw cancellation
        } catch (failure: Throwable) {
            failure
        }
        // Join on both non-cancelled outcomes. The result is settled only after terminal cleanup, but
        // actor completion is the ownership proof that no tail of the loop remains.
        actor.join()
        reportedFailure?.let { throw it }
    }

    /** Returns once a close has been asked for, at once when it already was. Never closes anything. */
    suspend fun awaitCloseRequest() {
        closeAsked.await()
    }

    private fun requestClose() {
        if (!closedNow.compareAndSet(expect = false, update = true)) return
        closeAsked.complete(Unit)
        if (!commands.trySend(CoreCommand.Close(terminalCloseResult)).isSuccess) {
            terminalCloseOutcome.compareAndSet(
                expect = null,
                update = TerminalCloseOutcome(
                    reply = terminalCloseResult,
                    failure = compromisedClose("the terminal Close command could not be queued"),
                ),
            )
            // Make the completion hook perform the same independent dispatcher finalization as every
            // other abort. The result is never settled early on the caller's thread.
            actor.cancel()
        }
    }

    /**
     * Enqueues a command whose completion the caller does not wait for.
     *
     * The facade's non-suspending setters need this. Ordering is what makes it safe: the command lands on
     * the same channel in the same order the calls were made, so a volume change followed by a mute is
     * applied in that order even though neither call waited. The reply is completed by the actor and
     * dropped, which is honest only because every one of these commands is validated by the caller before
     * it is posted; a rejection that only the actor could find would have nowhere to go.
     */
    fun post(command: CoreCommand) {
        checkOpenFor(command.name)
        // The lifecycle check and the send are two steps; a close landing between them used to
        // drop the command silently. The failed send now completes the reply
        // exceptionally, so even a fire-and-forget caller that chooses to await learns the truth.
        when (enqueue(command)) {
            Enqueued.Queued -> Unit
            Enqueued.Closed -> command.fail(closedCommand(command.name))
            Enqueued.Overloaded -> overloaded(command.name).let { failure ->
                command.fail(failure)
                throw failure
            }
        }
    }

    private suspend fun send(command: CoreCommand) {
        if (closedNow.value) {
            command.fail(closedCommand(command.name))
            return
        }
        when (enqueue(command)) {
            Enqueued.Queued -> Unit
            Enqueued.Closed -> command.fail(closedCommand(command.name))
            Enqueued.Overloaded -> command.fail(overloaded(command.name))
        }
    }

    private enum class Enqueued { Queued, Closed, Overloaded }

    /**
     * Puts a command of a public call in the mailbox, bounded (#483).
     *
     * A latest-value setting, such as the volume or the speed, waits in its kind's slot, and a newer
     * one of the same kind takes the slot: the older call is answered when the newer is, with the
     * same outcome, because the newer value is what it set, and only the first of them puts a command in the channel, which applies
     * whatever the slot holds when the actor reaches it. So a slider dragged while the actor is busy
     * costs one command, and settings of different kinds still apply in the order they were first
     * asked for. Every other request keeps its own place, and order, and counts against
     * [MAX_WAITING_REQUESTS]; one past that is refused with [Enqueued.Overloaded] rather than kept
     * or silently dropped, which no caller sending at a human pace ever meets.
     *
     * Close keeps its place too, so what was asked before it still applies first. That wait is
     * bounded: at most [MAX_WAITING_REQUESTS] requests and one setting of each kind are ahead of it,
     * every long one among them, an open or a seek, gives way to a waiting close, and each pass runs
     * [MAX_COMMANDS_PER_PASS] of them.
     */
    private fun enqueue(command: CoreCommand): Enqueued {
        if (command is LatestValueSetting) {
            val kind = command::class
            // The put and the take-over in one section: in two, the actor could take the new
            // command between them, answer its still empty list, and leave the older call's reply
            // in a list that nobody reads, open for ever (#593).
            val displaced = kotlinx.atomicfu.locks.synchronized(latestLock) {
                latestSettings.put(kind, command)?.also { command.takeOver(it) }
            }
            if (displaced != null) return Enqueued.Queued
            if (commands.trySend(CoreCommand.ApplyLatest(kind)).isSuccess) return Enqueued.Queued
            // The mailbox closed. Whatever the slot holds now has no token to apply it: this call,
            // or a later one that displaced it in between and was told it was queued, which then
            // waited for ever (#790). It is answered here, with every call it took over.
            val orphan = kotlinx.atomicfu.locks.synchronized(latestLock) { latestSettings.remove(kind) }
            if (orphan != null && orphan !== command) {
                orphan.answerReplacedWithThis()
                orphan.fail(closedCommand(orphan.name))
            }
            return Enqueued.Closed
        }
        if (waitingRequests.incrementAndGet() > MAX_WAITING_REQUESTS) {
            waitingRequests.decrementAndGet()
            return Enqueued.Overloaded
        }
        command.counted = true
        if (commands.trySend(command).isSuccess) return Enqueued.Queued
        waitingRequests.decrementAndGet()
        return Enqueued.Closed
    }

    private fun overloaded(command: String): IllegalStateException = IllegalStateException(
        "the player has $MAX_WAITING_REQUESTS requests waiting, so $command was refused: they arrive faster than it applies them",
    )

    /**
     * What a command taken from the mailbox stands for: itself, with its place in the bound given
     * back, or, for a latest-value setting's command, the newest value its kind's slot holds now.
     * Null when the slot is empty.
     */
    private fun fromMailbox(taken: CoreCommand): CoreCommand? {
        if (taken.counted) {
            taken.counted = false
            waitingRequests.decrementAndGet()
        }
        if (taken !is CoreCommand.ApplyLatest) return taken
        return kotlinx.atomicfu.locks.synchronized(latestLock) {
            latestSettings.remove(taken.kind)?.also { it.answerReplacedWithThis() }
        }
    }

    private fun checkOpenFor(command: String) {
        if (closedNow.value) throw closedCommand(command)
    }

    private fun closedCommand(command: String): IllegalStateException =
        IllegalStateException("the player is closed, so $command cannot run")

    /**
     * Awaits one reply.
     *
     * [stopOnCancellation] belongs to the commands that OWN the session, which is open, openQueue
     * and the two queue jumps: cancelling one of those mid-flight can leave a half-built graph, so
     * the actor is told to stop. Every other request is cancellable on its own, and posting a
     * global Stop for one of them is how abandoning a screenshot used to kill playback.
     */
    private suspend fun <T> awaitReply(reply: CompletableDeferred<T>, stopOnCancellation: Boolean = false): T {
        try {
            return reply.await()
        } catch (cancellation: CancellationException) {
            // The caller went away. Nothing half built may be left behind, and cancellation is never
            // reported as a playback failure.
            if (stopOnCancellation && !closedNow.value) {
                // Scoped to this request: the actor stops only a session this reply built (#410).
                commands.trySend(CoreCommand.Stop(CompletableDeferred(), owner = reply))
            }
            throw cancellation
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The loop.
    // ---------------------------------------------------------------------------------------------

    private suspend fun runLoop() {
        while (!terminated) {
            wakeAtNanos = clock.nanos() + WAKE_FLOOR.inWholeNanoseconds
            try {
                for (handler in handlers) {
                    onHandlerRun?.invoke(handler.name)
                    handler.run()
                    if (terminated) return
                }
            } catch (cancellation: CancellationException) {
                // One that code the actor called threw while the actor still runs is a failure of
                // that code, and ends nothing (#589): the actor read it as its own end and closed.
                if (currentCoroutineContext().isActive) {
                    val error = PlaybackError.Internal("a call the session loop made was cancelled from inside", cancellation)
                    resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
                    teardownSession()
                    fail(error)
                    publishSnapshot()
                    loopPasses++
                    continue
                }
                if (closedNow.value) settleOutstandingForClose()
                // Parent-scope cancellation is every bit as terminal as Close. The actor still owns
                // the installed graph here, so it must release that graph before its completion hook
                // takes over terminal publication and dispatcher shutdown.
                withContext(NonCancellable) { teardownSession() }
                throw cancellation
            } catch (failure: Throwable) {
                if (closedNow.value) {
                    // Once close is linearized, ordinary recovery would keep the actor alive and leave
                    // the shared terminal result pending. Reject every outstanding command, then let the
                    // actor completion hook report the compromised close.
                    settleOutstandingForClose()
                    // And release the graph, as the cancellation branch does: the Close command
                    // that would have released it never runs, and without this the workers, the
                    // decoders, the source and the device ran on with no owner (#708). A release
                    // that fails too must not hide the failure that ended the loop.
                    runCatching { withContext(NonCancellable) { teardownSession() } }
                        .exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
                // The actor must not die quietly: a loop that stops is a player that hangs with no
                // explanation, which is the one failure mode worse than a typed error.
                val error = PlaybackError.Internal("the session loop failed", failure)
                resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
                teardownSession()
                fail(error)
                publishSnapshot()
            }
            loopPasses++
        }
    }

    /** Handlers lower this and nothing raises it, which is what makes the pass order safe to reorder. */
    private fun wakeIn(duration: Duration) {
        val candidate = clock.nanos() + duration.inWholeNanoseconds.coerceAtLeast(0)
        if (candidate < wakeAtNanos) wakeAtNanos = candidate
    }

    /**
     * Sleeps until the deadline, or until a message arrives, whichever comes first.
     *
     * The timeout is a select clause and not a `withTimeout` around a receive, and that is not a matter
     * of taste. A receive cancelled by a timeout may already have taken an element, and losing a command
     * that way is a caller suspended for ever on a reply that will never come. A select chooses exactly
     * one clause and cancels nothing, so a message either arrives here or stays in its channel.
     */
    private suspend fun awaitWork() {
        if (heldCommands.isNotEmpty() || heldOutcomes.isNotEmpty()) return
        val waitNanos = wakeAtNanos - clock.nanos()
        if (waitNanos <= 0) return
        select<Unit> {
            commands.onReceive { heldCommands.addLast(it) }
            outcomes.onReceive { heldOutcomes.addLast(it) }
            onTimeout(waitNanos.nanoseconds.atLeastOneTick()) { }
        }
    }

    /**
     * True when a stop or a close is waiting.
     *
     * Both preempt whatever the actor is in the middle of, which is why the long steps inside an open
     * and a seek ask. Everything taken off the channel to answer the question is held, so the next
     * [drainCommands] still sees it, in order.
     */
    private fun preempted(): Boolean {
        while (true) {
            val command = commands.tryReceive().getOrNull() ?: break
            heldCommands.addLast(command)
        }
        if (status == PlaybackStatus.Opening && publishedPlayIntent() != snapshotState.value.playRequested) publishSnapshot()
        return heldCommands.any { (it is CoreCommand.Stop && stopApplies(it)) || it is CoreCommand.Close }
    }

    /**
     * Whether [stop] is for the session that is open or being built: a plain stop always is, and a
     * cancelled request's stop only while the session is still the one that request built.
     */
    private fun stopApplies(stop: CoreCommand.Stop): Boolean = stop.owner == null || stop.owner === sessionOwner

    /**
     * True when a NEWER seek is waiting in the mailbox. [seekGivesWay] says when the running one ends
     * for it. Drains like [preempted], so every command taken off the channel is held for the next
     * [drainCommands] in order.
     */
    private fun seekSuperseded(): Boolean {
        while (true) {
            val command = commands.tryReceive().getOrNull() ?: break
            heldCommands.addLast(command)
        }
        val waiting = heldCommands.count { it is CoreCommand.Seek || it is CoreCommand.SeekLater }
        if (waiting != newerSeeks) {
            newerSeeks = waiting
            newestSeekAtNanos = clock.nanos()
        }
        return waiting > 0
    }

    /**
     * Whether the seek that began at [beganNanos] ends now for a newer one that waits. A drag asks for
     * one every few milliseconds, so a seek has [SeekTiming.COALESCE_WINDOW_US] for its picture (#1854).
     * It ends then, because each landing that nobody wants any more is time that the newest request pays
     * for, and slow phones ran seconds behind the finger.
     *
     * After a seek that ended like this the next has [SEEK_LONGEST_TURN], or a source where every seek is
     * slower shows nothing in the whole drag. It still ends early once the finger rests.
     */
    private fun seekGivesWay(beganNanos: Long): Boolean {
        if (!seekSuperseded()) return false
        val now = clock.nanos()
        val ran = (now - beganNanos).nanoseconds
        if (ran < COALESCE_WINDOW) return false
        if (!seekTurnIsLong || ran >= SEEK_LONGEST_TURN || (now - newestSeekAtNanos).nanoseconds >= FINGER_RESTS) {
            seekTurnIsLong = true
            return true
        }
        return false
    }

    /** How many newer seeks waited at the last look of [seekSuperseded], and when that number changed. */
    private var newerSeeks = 0
    private var newestSeekAtNanos = 0L

    /** True after a seek that gave way with no picture, until one lands inside the short limit. */
    private var seekTurnIsLong = false

    /**
     * Captures work that arrived while an inline actor handler was running.
     *
     * Subtitle decoding is deliberately actor-confined, but confinement is not permission to
     * monopolise the actor. Taking one item from each mailbox preserves their normal drain order
     * in the held queues and lets the subtitle handler return at the next packet/output boundary.
     */
    private fun actorWorkWaiting(): Boolean {
        if (heldOutcomes.isNotEmpty() || heldCommands.isNotEmpty()) return true
        outcomes.tryReceive().getOrNull()?.let(heldOutcomes::addLast)
        commands.tryReceive().getOrNull()?.let(heldCommands::addLast)
        return heldOutcomes.isNotEmpty() || heldCommands.isNotEmpty()
    }

    private suspend fun drainCommands() {
        while (true) {
            val outcome = heldOutcomes.removeFirstOrNull() ?: outcomes.tryReceive().getOrNull() ?: break
            snapshotDirty = true
            handleWorkerOutcome(outcome)
            if (terminated) return
        }
        // A pass runs at most a budget of commands, so a caller that never stops sending cannot starve
        // the clock, the stall watch and the rest of the pass (#483). The next pass carries on at once.
        // Seeks fold into one, so all that wait run in one pass: left for the next, the newest request
        // of a drag stood behind the seek that this pass starts (#1854).
        var ran = 0
        var seeks = 0
        while (true) {
            if (ran == MAX_COMMANDS_PER_PASS || seeks == MAX_WAITING_REQUESTS) {
                wakeIn(Duration.ZERO)
                return
            }
            val taken = heldCommands.removeFirstOrNull() ?: commands.tryReceive().getOrNull() ?: break
            val command = fromMailbox(taken) ?: continue
            if (command is CoreCommand.Seek || command is CoreCommand.SeekLater) seeks++ else ran++
            snapshotDirty = true
            try {
                execute(command)
            } catch (failure: Throwable) {
                // The command is no longer in a queue for close settlement to find. Preserve the
                // exactly-once reply contract before the loop turns the same failure into terminal close.
                if (command !is CoreCommand.Close) {
                    val replyFailure = when (failure) {
                        is CancellationException, is PlaybackException -> failure
                        else -> PlaybackException(
                            PlaybackError.Internal("the ${command.name} command failed", failure),
                        )
                    }
                    command.fail(replyFailure)
                }
                throw failure
            }
            if (terminated) return
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Command legality, and the commands themselves.
    // ---------------------------------------------------------------------------------------------

    /**
     * The legality table.
     *
     * Every command has a documented rule about the states it is legal in, and a command that is not
     * legal is refused rather than queued forever or quietly ignored. A refusal is an
     * [IllegalStateException] or an [UnsupportedOperationException] naming the state and what to do
     * instead, because it is a mistake in the caller's sequence and not a playback failure: a
     * [PlaybackException] means the media or the device failed.
     */
    private fun rejectionFor(command: CoreCommand): Throwable? {
        if (closed && command !is CoreCommand.Close) {
            return IllegalStateException("the player is closed, so ${command.name} cannot run")
        }
        // These would act on the asset as if it were the item, so they wait for the item (#1010).
        if (detour != null && command.name in REFUSED_DURING_INTERSTITIAL) {
            return IllegalStateException("an interstitial plays in place of the item, so ${command.name} cannot run until it ends")
        }
        return when (command) {
            // Failed is in the legal set alongside Idle and Ended, one state wider than digest 8.1's
            // table. A failed open or a dead worker leaves no session and no running worker to replace,
            // so the stop() the table asks for would be pure ceremony between a failure and its retry.
            // Every state the table means by "any playing state" is still refused.
            is CoreCommand.Open -> when (status) {
                PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> null
                else -> IllegalStateException(
                    "open is legal from Idle, Ended and Failed; the player is $status, so call stop() first",
                )
            }
            // Legal in every state a live player can be in, including Opening and Seeking, where they are
            // remembered and applied by the restart handler as soon as the pipeline can honour them.
            // Refusing them there would make a caller time its own play against an open it cannot see.
            is CoreCommand.Play, is CoreCommand.Pause -> null
            is CoreCommand.Seek -> seekRejection()
            is CoreCommand.SeekToLiveEdge -> when {
                session == null -> IllegalStateException("seekToLiveEdge needs an open media item")
                // The stream's own window, not the asset's that plays in its place (#1481).
                detour?.mainHasWindow == true -> null
                session?.source?.let { liveWindowOf(it) } == null ->
                    UnsupportedOperationException("the open item has no live window")
                else -> null
            }
            is CoreCommand.SeekLater -> null
            is CoreCommand.StartRecording -> when {
                session == null -> IllegalStateException("startRecording needs an open media item")
                session?.source !is RecordingCapable -> UnsupportedOperationException(
                    "this backend cannot record: its source does not implement RecordingCapable",
                )
                else -> null
            }
            is CoreCommand.SelectVariant -> when {
                session == null -> IllegalStateException("selectVariant needs an open media item")
                command.index != null && tracks.variants.none { it.index == command.index } ->
                    IllegalArgumentException("the media has no variant ${command.index}")
                else -> null
            }
            is CoreCommand.SelectProgram -> when {
                session == null -> IllegalStateException("selectProgram needs an open media item")
                command.number != null && tracks.programs.none { it.number == command.number } ->
                    IllegalArgumentException("the media has no programme ${command.number}")
                // A live sender is opened again and joined where it is now. Anything else that
                // cannot seek may not be readable twice, as a pipe is not.
                session?.source?.let { it.seekable || it.realTime } != true -> UnsupportedOperationException(
                    "this source can neither seek nor be joined live, so a programme change cannot reopen it; " +
                        "open the item again with DemuxPolicy.program instead",
                )
                else -> null
            }
            is CoreCommand.SelectEdition -> when {
                session == null -> IllegalStateException("selectEdition needs an open media item")
                command.index !in session!!.mediaEditions.indices ->
                    IllegalArgumentException("the media has no edition ${command.index}")
                session?.source?.seekable != true -> UnsupportedOperationException(
                    "this source cannot seek, so an edition change cannot open it again; " +
                        "open the item again with DemuxPolicy.edition instead",
                )
                else -> null
            }
            is CoreCommand.SelectTrack -> when {
                command.kind == TrackKind.Subtitle && command.track != null &&
                    command.track == tracks.selectedSecondarySubtitle ->
                    IllegalArgumentException(
                        "subtitle track ${command.track} is already the secondary; one track cannot fill both slots",
                    )
                session == null && pendingVideoRecovery == null ->
                    IllegalStateException("selectTrack needs an open media item")
                // The sound's rule below, the other way round: a picture with no sound beside it
                // carries the clock, and a reopen without it failed the player for want of a stream.
                command.kind == TrackKind.Video && command.track == null && when {
                    session != null -> session?.videoStream != null && session?.audioLane == null
                    pendingVideoRecovery != null -> pendingVideoRecovery?.audio == StreamChoice.None
                    else -> false
                } ->
                    UnsupportedOperationException(
                        "the picture is the only timeline-carrying stream, so disabling it would leave no playable output",
                    )
                session != null && session?.source?.seekable != true && command.kind == TrackKind.Video &&
                    !pictureChangesInPlace(command.track) ->
                    UnsupportedOperationException(
                        "this source is not seekable, so a video-track switch cannot rebuild and seek " +
                            "back to where playback was; audio and subtitle tracks switch from live caches",
                    )
                command.kind == TrackKind.Audio && command.track == null && when {
                    // A cover carries no time either, so it cannot stand in for the sound (#1227).
                    session != null -> session?.videoStream?.takeUnless { it.isCoverArt || it.isSparse } == null
                    pendingVideoRecovery != null -> pendingVideoRecovery?.video == StreamChoice.None
                    else -> false
                } ->
                    UnsupportedOperationException(
                        "audio is the only timeline-carrying stream, so disabling it would leave no playable output",
                    )
                command.kind == TrackKind.Subtitle &&
                    command.track != null &&
                    !isExternalSubtitle(command.track) &&
                    session?.backendSession?.subtitleDecoders.isNullOrEmpty() &&
                    pendingVideoRecovery?.subtitleSelectionAvailable != true -> UnsupportedOperationException(
                    "this backend decodes no subtitle format, so a subtitle track cannot be selected",
                )
                // Canonicalized against the active session's own track set BEFORE any mutation:
                // an index of the wrong kind, or one this media does not have, used to silently
                // deselect or rebuild the wrong path.
                command.track != null && tracks.all.none { it.id == command.track && it.kind == command.kind } ->
                    IllegalArgumentException(
                        "${command.track} is not a ${command.kind} track of the current media; " +
                            "pass an id from tracks.all whose kind matches",
                    )
                else -> null
            }
            // The same status rule as Open: replacing what plays needs an explicit stop (#256).
            is CoreCommand.OpenQueue -> when {
                command.items.isEmpty() -> IllegalArgumentException("openQueue needs at least one item")
                command.startIndex !in command.items.indices -> IllegalArgumentException(
                    "startIndex ${command.startIndex} is outside the queue of ${command.items.size}",
                )
                status != PlaybackStatus.Idle && status != PlaybackStatus.Ended && status != PlaybackStatus.Failed ->
                    IllegalStateException(
                        "openQueue is legal from Idle, Ended and Failed; the player is $status, so call stop() first",
                    )
                else -> null
            }
            is CoreCommand.EditQueue -> queueEditRejection(command.edit)
            is CoreCommand.SetSpeed -> when {
                !command.value.isFinite() || command.value <= 0.0 ->
                    IllegalArgumentException("speed must be finite and positive, was ${command.value}")
                else -> null
            }
            is CoreCommand.SetVolume -> when {
                !command.value.isFinite() || command.value < 0f || command.value > volumeCeiling ->
                    IllegalArgumentException("volume must be between 0 and $volumeCeiling, was ${command.value}")
                else -> null
            }
            is CoreCommand.SetBalance -> when {
                !command.value.isFinite() || command.value < -1f || command.value > 1f ->
                    IllegalArgumentException("balance must be between -1 and 1, was ${command.value}")
                else -> null
            }
            is CoreCommand.SetSleepTimer -> when {
                command.fade < Duration.ZERO ->
                    IllegalArgumentException("a sleep-timer fade must not be negative, was ${command.fade}")
                command.timer is SleepTimer.After && command.timer.duration <= Duration.ZERO ->
                    IllegalArgumentException("a sleep timer must be set in the future, was ${command.timer.duration}")
                else -> null
            }
            else -> null
        }
    }

    /** The configuration in force, with what the setters of the player have changed since it was given. */
    private fun liveConfig(): PlayerConfig = config.let { given ->
        given.copy(
            renderQuality = renderQuality,
            hdrPolicy = hdrPolicy,
            flashGuard = flashGuard,
            videoEnabled = videoEnabled,
            keyframeChoice = keyframeChoice.value,
            maxBitrate = limits.value.maxBitrate,
            maxVideoHeight = limits.value.maxVideoHeight,
            audio = given.audio.copy(preservePitch = preservePitch, equalizer = equalizer),
            subtitles = given.subtitles.copy(
                delay = subtitleDelay,
                fontScale = subtitleScale,
                style = subtitleStyle,
                forcedPicturesOnly = forcedPicturesOnly,
            ),
        )
    }

    /**
     * Takes a change of the configuration (#1246). What has a setter goes through it, what the engine
     * reads as it works is in force with the new value, and what the open item was built with opens it
     * again at its position, through the rebuild that a track change uses.
     */
    private suspend fun reconfigureNow(command: CoreCommand.Reconfigure) {
        val before = liveConfig()
        val wanted = try {
            io.github.yuroyami.kiteplayer.PlayerConfigBuilder(before).apply(command.change).build()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (refused: Exception) {
            command.reply.completeExceptionally(refused)
            return
        }
        val fixed = before.fixedSettingsChangedBy(wanted)
        if (fixed.isNotEmpty()) {
            command.reply.completeExceptionally(
                UnsupportedOperationException("${fixed.joinToString()} cannot change on a player that exists; build a new player"),
            )
            return
        }
        // An asset in place of the item ends on its own, and the item opens after it with the new settings.
        val source = session?.takeIf { detour == null }?.source
        val reopens = source != null && before.changeTo(wanted) == ConfigChange.Reopens
        if (reopens && !source.seekable && !source.realTime) {
            command.reply.completeExceptionally(
                UnsupportedOperationException(
                    "this source can neither seek nor be joined live, so it cannot open again with these settings; " +
                        "change them before the next item opens",
                ),
            )
            return
        }
        configCell.value = wanted
        if (before.audio.resampler != wanted.audio.resampler) resamplerRefused.value = false
        // A new decoder choice is tried afresh, also on an item whose hardware decoder failed before.
        if (before.hardwareDecode != wanted.hardwareDecode) {
            forceBackendSoftwareForMedia = false
            videoRecoveryAttempted = false
        }
        suspend fun set(setting: (CompletableDeferred<Unit>) -> CoreCommand) = execute(setting(CompletableDeferred()))
        if (before.renderQuality != wanted.renderQuality) set { CoreCommand.SetRenderQuality(wanted.renderQuality, it) }
        if (before.hdrPolicy != wanted.hdrPolicy) set { CoreCommand.SetHdrPolicy(wanted.hdrPolicy, it) }
        if (before.flashGuard != wanted.flashGuard) set { CoreCommand.SetFlashGuard(wanted.flashGuard, it) }
        if (before.videoEnabled != wanted.videoEnabled) set { CoreCommand.SetVideoEnabled(wanted.videoEnabled, it) }
        if (before.audio.preservePitch != wanted.audio.preservePitch) set { CoreCommand.SetPreservePitch(wanted.audio.preservePitch, it) }
        if (before.audio.equalizer != wanted.audio.equalizer) set { CoreCommand.SetEqualizer(wanted.audio.equalizer, it) }
        if (volume > wanted.audio.volumeCeiling) set { CoreCommand.SetVolume(wanted.audio.volumeCeiling, it) }
        if (before.subtitles.delay != wanted.subtitles.delay) set { CoreCommand.SetSubtitleDelay(wanted.subtitles.delay, it) }
        if (before.subtitles.fontScale != wanted.subtitles.fontScale) set { CoreCommand.SetSubtitleScale(wanted.subtitles.fontScale, it) }
        if (before.subtitles.style != wanted.subtitles.style || before.subtitles.secondaryPlacement != wanted.subtitles.secondaryPlacement) {
            set { CoreCommand.SetSubtitleStyle(wanted.subtitles.style, it) }
        }
        if (before.subtitles.forcedPicturesOnly != wanted.subtitles.forcedPicturesOnly) {
            set { CoreCommand.SetForcedPicturesOnly(wanted.subtitles.forcedPicturesOnly, it) }
        }
        keyframeChoice.value = wanted.keyframeChoice
        if (before.maxBitrate != wanted.maxBitrate || before.maxVideoHeight != wanted.maxVideoHeight) {
            setVariantLimits(wanted.maxBitrate, wanted.maxVideoHeight)
        }
        publishSnapshot()
        if (reopens) pendingReconfigures += command.reply else command.reply.complete(Unit)
    }

    /** True when a subtitle change swaps cue tables in place, needing no container reopen. */
    private fun inPlaceExternalSubtitleChange(command: CoreCommand.SelectTrack): Boolean =
        command.kind == TrackKind.Subtitle &&
            session?.selectedSubtitleStream == null &&
            (isExternalSubtitle(command.track) || (command.track == null && selectedExternalSubtitle != null))

    private fun seekRejection(): Throwable? = when {
        pendingVideoRecovery != null -> null
        // A wait for the network moves where the item opens again, for an item that could seek (#461).
        reconnect?.atUs != null -> null
        session == null -> IllegalStateException("seek needs an open media item")
        // An asset plays in place of the stream, and the seek is the stream's (#1481).
        detour?.let { it.mainSeekable || it.mainHasWindow } == true -> null
        // A live stream seeks inside its window by opening again (#677).
        session?.source?.let { liveWindowOf(it) } != null -> null
        session?.source?.seekable != true -> UnsupportedOperationException(
            "this source is not seekable, so there is no position to move the cursor to",
        )
        else -> null
    }

    private suspend fun execute(command: CoreCommand) {
        // The newest mask a caller wrote is the actor's to clear only once its request is here (#786).
        when (command) {
            is CoreCommand.Seek -> seekMaskHandled(command.maskWrite)
            is CoreCommand.SeekLater -> seekMaskHandled(command.maskWrite)
            else -> Unit
        }
        rejectionFor(command)?.let {
            // The caller's thread set the mask before this refusal. With no session, no pass will
            // clear it, and position() would answer the refused target (#255).
            if (command is CoreCommand.Seek) clearSeekMaskUnlessPending()
            command.fail(it)
            return
        }
        if (pendingNext != null && dropsPreload(command)) dropPending(null)
        when (command) {
            // Taken apart into the setting it stands for as it leaves the mailbox, so it never runs.
            is CoreCommand.ApplyLatest -> fromMailbox(command)?.let { execute(it) }
            is CoreCommand.Open -> {
                // A plain open is single-media by contract: whatever queue existed is replaced.
                queueItems = emptyList()
                queueIndex = -1
                failedQueueIndices = emptySet()
                rebuildQueueOrder()
                runOpen(command)
            }
            is CoreCommand.OpenQueue -> {
                queueItems = command.items
                queueIndex = command.startIndex
                failedQueueIndices = emptySet()
                rebuildQueueOrder()
                openQueueItem(command.reply, step = 1, startAt = command.startAt)
            }
            is CoreCommand.QueueNext -> jumpQueue(neighbourInOrder(1), command.reply, "next")
            is CoreCommand.QueuePrevious -> jumpQueue(neighbourInOrder(-1), command.reply, "previous")
            is CoreCommand.EditQueue -> applyQueueEdit(command.edit, command.reply)
            is CoreCommand.SetShuffle -> {
                shuffleEnabled = command.enabled
                // A named seed restarts the sequence, so the same seed on the same queue gives the
                // same order every time; without one, the platform default carries on.
                if (command.enabled) {
                    shuffleRandom = command.seed?.let { Random(it) } ?: Random.Default
                }
                rebuildQueueOrder()
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.RestoreQueueOrder -> {
                // A saved shuffle continues where it was, instead of a fresh draw (#214). An order
                // that is not a permutation of this queue falls back to one.
                shuffleEnabled = true
                nextLapOrder = null
                if (command.order.sorted() == queueItems.indices.toList()) {
                    queueOrder = command.order
                } else {
                    rebuildQueueOrder()
                }
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SkipInterstitial -> command.reply.complete(skipInterstitialNow())
            is CoreCommand.SetMarkers -> {
                markers = command.markers.sortedBy { it.position }
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.StepFrame -> when (command.direction) {
                StepDirection.Forward -> stepOneFrame(command.reply)
                StepDirection.Backward -> stepOneFrameBack(command.reply)
            }
            is CoreCommand.StepIntoPartBefore -> stepBackTo(
                SeekTarget.Absolute(Pts(command.itemUs), itemUs = command.itemUs), command.onScreenUs, command.reply,
            )
            is CoreCommand.StartRecording -> {
                val recorder = session?.source as RecordingCapable
                session?.let { awaitReadsBack(it) }
                try {
                    command.start(recorder)
                    command.reply.complete(Unit)
                } catch (refusal: Exception) {
                    // A second start or a file that cannot be created. Playback goes on either way.
                    command.reply.completeExceptionally(refusal)
                }
            }
            is CoreCommand.StopRecording -> {
                session?.let { endRecording(it, reason = null) }
                command.reply.complete(Unit)
            }
            is CoreCommand.CaptureFrame -> requestCapture(command.reply)
            is CoreCommand.WithdrawCapture ->
                session?.video?.captureRequest?.compareAndSet(command.request, null)
            is CoreCommand.Play -> {
                // Idempotent in its own state, and queued rather than refused while opening or seeking:
                // the restart handler applies it as soon as the pipeline can honour it.
                playRequested = true
                // A failed item is opened again where it stopped (#1375).
                media?.takeIf { status == PlaybackStatus.Failed }?.let { failed ->
                    command.reply.complete(Unit)
                    openFailedAgain(failed)
                    return
                }
                // The item's pre-roll plays before its first sample (#1010).
                if (status == PlaybackStatus.Paused) startPreRoll()
                // mpv's law (owner report 2026-08-17): play at the end IS a restart.
                // The intent flag was already true after a natural end, so pressing play changed
                // nothing and the player sat in Ended for ever. An unseekable source keeps
                // today's honest no-op: there is no way back to the beginning.
                if (status == PlaybackStatus.Ended && session?.source?.seekable == true) {
                    restartFrom(Pts.Zero)
                }
                // Waiting for the network, the player buffers until the item is back (#461).
                if (reconnect != null) setStatus(PlaybackStatus.Buffering)
                command.reply.complete(Unit)
            }
            is CoreCommand.Pause -> {
                playRequested = false
                if (reconnect != null) setStatus(PlaybackStatus.Paused) else applyPause()
                command.reply.complete(Unit)
            }
            is CoreCommand.Seek -> if (detour != null) {
                seekOutOfInterstitial(command.request, command.reply)
            } else if (!leaveColdWait(command.reply)) {
                Unit
            } else if (jumpThroughInterstitial(command.request, command.reply)) {
                Unit
            } else {
                postRollDone = false
                val wait = reconnect
                if (wait != null && session == null) seekWhileReconnecting(wait, command.request, command.reply) else queueSeek(command.request, command.reply)
            }
            is CoreCommand.SeekToLiveEdge -> {
                // Past the edge, which the live seek takes to the edge; the position shows no target meanwhile.
                val edge = SeekRequest(SeekTarget.Absolute(Pts(LIVE_EDGE_US)), SeekMode.Precise)
                if (detour != null) {
                    seekOutOfInterstitial(edge, command.reply)
                } else if (leaveColdWait(command.reply)) {
                    queueSeek(edge, command.reply)
                    maskedSeekTargetMicros.value = NO_SEEK_MASK
                }
            }
            is CoreCommand.SeekLater -> {
                val wait = reconnect?.takeIf { it.atUs != null && session == null }
                if (detour != null) {
                    seekOutOfInterstitial(command.request, null)
                } else if (!leaveColdWait(null)) {
                    Unit
                } else if (jumpThroughInterstitial(command.request, null)) {
                    Unit
                } else if (wait != null) {
                    seekWhileReconnecting(wait, command.request, null)
                } else if (session?.source?.let { it.seekable || liveWindowOf(it) != null } == true || pendingVideoRecovery != null) {
                    queueSeek(command.request, null)
                } else {
                    // Dropped: the mask it set on the caller's thread goes with it (#255).
                    clearSeekMaskUnlessPending()
                }
            }
            is CoreCommand.Stop -> {
                // A cancelled request's stop that finds another request's session leaves it alone.
                if (stopApplies(command)) runStop()
                command.reply.complete(Unit)
            }
            is CoreCommand.Close -> runClose(command.reply)
            is CoreCommand.SelectSecondarySubtitle -> applySecondarySubtitle(command)
            is CoreCommand.SelectVariant -> {
                // The caller's choice, so the player does not lower it by itself.
                val chosenBefore = pendingVariant?.chosenBefore ?: variantChosenByPlayer
                variantChosenByPlayer = false
                runVariantCap = null
                val asked = media?.demux?.variant
                // A no-op only with nothing waiting: a later call for the current variant, or for
                // automatic, replaces a different choice still on its way, as selectEdition does (#792).
                if (command.index == asked && (command.index == null || command.index == tracks.selectedVariant) &&
                    pendingVariant == null
                ) {
                    command.reply.complete(Unit)
                } else {
                    // A later choice replaces one still waiting, which is told so by an error.
                    pendingVariant?.reply?.completeExceptionally(
                        IllegalStateException("a later selectVariant replaced this one before it applied"),
                    )
                    pendingVariant = VariantRequest(command.index, command.reply, chosenBefore = chosenBefore)
                }
            }
            is CoreCommand.Reconfigure -> reconfigureNow(command)
            is CoreCommand.SelectEdition -> {
                if (command.index == session?.edition && pendingEdition == null) {
                    command.reply.complete(Unit)
                } else {
                    pendingEdition?.reply?.completeExceptionally(
                        IllegalStateException("a later selectEdition replaced this one before it applied"),
                    )
                    pendingEdition = EditionRequest(command.index, command.reply)
                }
            }
            is CoreCommand.SelectProgram -> {
                val asked = media?.demux?.program
                if (pendingProgram == null && command.number == asked &&
                    (command.number == null || command.number == tracks.selectedProgram)
                ) {
                    command.reply.complete(Unit)
                } else {
                    pendingProgram?.reply?.completeExceptionally(
                        IllegalStateException("a later selectProgram replaced this one before it applied"),
                    )
                    pendingProgram = ProgramRequest(command.number, command.reply)
                }
            }
            is CoreCommand.SelectTrack -> {
                // Commands apply in the order they were sent: a subtitle choice made after an add
                // whose file is still loading replaces the add's own selection, as it did when the
                // file was read inline, so the add is refused and adds no row (#412).
                if (command.kind == TrackKind.Subtitle) {
                    cancelSubtitleAcquisitions {
                        IllegalStateException("a later track selection replaced it before the subtitle file finished loading")
                    }
                    subtitleChosenByPlayer = false
                }
                // A sound that appears after the open never overrides a viewer who turned it off (#509).
                if (command.kind == TrackKind.Audio) {
                    soundOffByViewer = command.track == null
                    cancelAudioAcquisitions {
                        IllegalStateException("a later track selection replaced it before the audio file finished opening")
                    }
                }
                // Nor does a picture override one who turned the picture off (#527).
                if (command.kind == TrackKind.Video) pictureOffByViewer = command.track == null
                rememberWantedStream(command.kind, command.track)
                traceUntilReplied(command.reply, "track", "switch") {
                    mapOf("kind" to command.kind.name, "track" to (command.track?.value?.toString() ?: "none"))
                }
                val externalTarget = command.track?.takeIf { isExternalSubtitle(it) }
                val externalActive = selectedExternalSubtitle != null
                if (command.kind == TrackKind.Subtitle &&
                    (externalTarget != null || (command.track == null && externalActive))
                ) {
                    if (session?.selectedSubtitleStream != null) {
                        // A container stream is timing cues: the ordinary rebuild deselects it,
                        // and the external table applies once the new graph stands.
                        pendingExternalSubtitle = externalTarget
                        queueSelection(command.kind, command.track, command.reply)
                    } else {
                        // No container stream involved: the swap is a cue-table replacement, in
                        // place, with no reopen and no seek.
                        applyExternalSubtitle(externalTarget)
                        command.reply.complete(TrackChange.Applied(command.kind, externalTarget))
                    }
                } else {
                    // Applied by its own handler, so one pass never reopens the graph twice. An
                    // external file that times cues stays until the new track's decoder is ready,
                    // so a refused track leaves it showing (#1220).
                    queueSelection(command.kind, command.track, command.reply)
                }
            }
            is CoreCommand.AttachRenderer -> {
                val previous = pendingRenderer
                val refusal = attachRefusal(command.renderer)
                if (refusal != null) {
                    // The working renderer stays. Warned as well as thrown, for the same reason as below.
                    warn(PlaybackWarning.CommandRefused("attachRenderer", refusal.message))
                    command.reply.completeExceptionally(PlaybackException(refusal))
                } else if (setRenderer(command.renderer)) {
                    command.reply.complete(Unit)
                    rendererSwapFollowUp(previous, command.renderer)
                } else {
                    // Warned as well as thrown: the facade's fire-and-forget form
                    // discards the reply, and a refused attach with no trace is a permanently
                    // black surface nothing explains.
                    val reason = "the video scheduler did not quiesce, or a subtitle overlay call did not end, within $QUIESCE_DEADLINE"
                    warn(PlaybackWarning.CommandRefused("attachRenderer", reason))
                    command.reply.completeExceptionally(
                        IllegalStateException("renderer attach aborted: $reason"),
                    )
                }
            }
            is CoreCommand.DetachRenderer -> {
                if (command.expected != null && pendingRenderer !== command.expected) {
                    // Stale: something newer is attached, so nothing of the caller's is left to undo.
                    command.reply.complete(Unit)
                } else if (setRenderer(null)) {
                    command.reply.complete(Unit)
                } else {
                    val reason = "the video scheduler did not quiesce, or a subtitle overlay call did not end, within $QUIESCE_DEADLINE"
                    warn(PlaybackWarning.CommandRefused("detachRenderer", reason))
                    command.reply.completeExceptionally(
                        IllegalStateException("renderer detach aborted: $reason"),
                    )
                }
            }
            is CoreCommand.AttachAudioTap -> {
                audioTaps.update { taps -> if (taps.any { it === command.tap }) taps else taps + command.tap }
                command.reply.complete(Unit)
            }
            is CoreCommand.DetachAudioTap -> {
                audioTaps.update { taps -> taps.filter { it !== command.tap } }
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSpeed -> {
                val active = session
                // A receiver decodes the sound itself, at normal speed only (#180). The speed stays,
                // and a new speed applies when the media opens again and decodes its sound here.
                if (active?.audioLane?.decoder.passing != null && command.value != speed) {
                    warn(
                        PlaybackWarning.CommandRefused(
                            "setSpeed",
                            "the sound passes through to a receiver, which plays it at normal speed only; " +
                                "set the output mode to Pcm to change the speed",
                        ),
                    )
                    command.reply.complete(Unit)
                    return
                }
                // A live change needs no seek: the audio feeder applies the rate to the next buffer
                // it converts, the audio already in the ring plays out at the rate it was made at,
                // and the audio clock dates the boundary where the device reaches it. The video
                // schedule paces at the rate the clock reports, so it changes at the same moment.
                // Nothing stops, nothing is flushed, and an unseekable source changes speed too.
                val failure = runCatching {
                    active?.audio?.speed = pipelineSpeed(command.value, fedInterstitial())
                    active?.video?.speed = pipelineSpeed(command.value)
                }.exceptionOrNull()
                if (failure != null) {
                    command.reply.completeExceptionally(failure)
                } else {
                    speed = command.value
                    command.reply.complete(Unit)
                }
            }
            is CoreCommand.SetVolume -> {
                volume = command.value
                session?.audio?.volume = command.value
                command.reply.complete(Unit)
            }
            is CoreCommand.SetBalance -> {
                balance = command.value
                session?.audio?.balance = command.value
                command.reply.complete(Unit)
            }
            is CoreCommand.SetStereoMode -> {
                stereoMode = command.mode
                session?.audio?.stereoMode = command.mode
                command.reply.complete(Unit)
            }
            is CoreCommand.SetNightMode -> {
                nightMode = command.on
                session?.audio?.nightMode = command.on
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetItemDetails -> applyItemDetails(command)
            is CoreCommand.SetPitch -> {
                pitchSemitones = command.semitones
                session?.audio?.pitchSemitones = command.semitones
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSkipSilence -> {
                skipSilence = command.on
                session?.let(::syncSilenceSkip)
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetDialogueLevel -> {
                dialogueLevelDb = command.db
                session?.audio?.dialogueLevelDb = command.db
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetReplayGain -> {
                audioSettings = audioSettings.copy(
                    replayGain = command.mode, replayGainPreampDb = command.preampDb, replayGainFallbackDb = command.fallbackDb,
                )
                session?.let { active ->
                    active.audio?.replayGain = replayGainFor(active.audioLane?.stream, active.source.metadata, active.itemGainDb)
                }
                publishSnapshot()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetBinauralDownmix -> {
                if (audioSettings.binauralDownmix != command.enabled) {
                    audioSettings = audioSettings.copy(binauralDownmix = command.enabled)
                    reopenOutputFor("the binaural downmix changed")
                    publishSnapshot()
                }
                command.reply.complete(Unit)
            }
            is CoreCommand.SetAudioOutputDevice -> {
                deviceChange?.reply?.completeExceptionally(CancellationException("a later call chose another output device"))
                deviceChange = DeviceChange(command.id, command.reply)
            }
            is CoreCommand.SetOutputMode -> {
                if (audioSettings.outputMode != command.mode || audioSettings.passthrough != command.passthrough) {
                    audioSettings = audioSettings.copy(outputMode = command.mode, passthrough = command.passthrough)
                    // A new choice is tried from the start, and its refusal is told again.
                    outputModeRefusalWarned = false
                    session?.let { active ->
                        active.passthroughBlocked.clear()
                        active.passthroughDeaths = 0
                    }
                    reopenOutputFor("the output mode changed to ${command.mode}")
                    publishSnapshot()
                }
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSleepTimer -> {
                sleepTimer = command.timer
                sleepFade = command.fade
                sleepRemainingNanos = (command.timer as? SleepTimer.After)?.duration?.inWholeNanoseconds ?: 0L
                sleepCountedAtNanos = if (status.isActive) clock.nanos() else NO_POSITION
                // Any change to the timer starts from full level. Cancelling has to undo a fade
                // that already started, and so does replacing: a later timer with more time left
                // than its fade never enters the fade branch, so the old multiplier would stay on
                // the ring and the listener hears a quarter of the volume with no way to see why.
                // A replacement already inside its own fade is brought back down on the next pass.
                session?.audio?.setFadeLevel(1f)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetEqualizer -> {
                equalizer = command.settings
                session?.audio?.equalizer = command.settings
                command.reply.complete(Unit)
            }
            is CoreCommand.SetVideoEnabled -> {
                val changed = videoEnabled != command.value
                videoEnabled = command.value
                session?.videoParked?.value = !command.value
                // Where the sound is a download of its own, the picture off is not read at all, and
                // read again as it comes back (#595). The seek below, or the next keyframe, then
                // brings the picture back as for a picture that was only parked.
                session?.let { active ->
                    val picture = active.videoStream?.index
                    if (changed && picture != null && active.audioStream != null && active.source.separateAudioRenditions) {
                        val change = if (command.value) {
                            ReadChange(add = setOf(picture), remove = emptySet(), readFromUs = null)
                        } else {
                            ReadChange(add = emptySet(), remove = setOf(picture), readFromUs = null)
                        }
                        askToRead(active, change)
                    }
                }
                /* Coming back, the decoder needs a keyframe: it has been fed nothing for a while
                 * and the next packet is mid group-of-pictures. A seekable source gets a precise
                 * seek to where playback already is, which flushes the lane and lands on a
                 * keyframe, so the picture returns at the right frame rather than at the next one
                 * the container happens to key. An unseekable source waits for that keyframe. */
                // A session with no picture has nothing to bring back, and the seek would only
                // flush the sound: a music app heard a break on every return to it (#834). Cover art
                // is one picture at the start, so a seek never brings it back and the song stalled (#1024).
                if (changed && command.value && session?.let(::showsPicture) == true) {
                    session?.videoWaitingForKeyframe?.value = true
                    // A seek that waits lands on a keyframe of its own, which the returning picture
                    // takes, and is not replaced by one to the clock's position (#794).
                    if (session?.source?.seekable == true && status.isActive && pendingSeek == null) {
                        queueSeek(
                            SeekRequest(SeekTarget.Absolute(currentPosition()), SeekMode.Precise),
                            CompletableDeferred(),
                        )
                    }
                }
                command.reply.complete(Unit)
            }
            is CoreCommand.SetMuted -> {
                muted = command.value
                session?.audio?.muted = command.value
                command.reply.complete(Unit)
            }
            is CoreCommand.SetDuckLevel -> {
                duckLevel = command.level
                session?.audio?.setDuckLevel(command.level)
                command.reply.complete(Unit)
            }
            is CoreCommand.RedrawPicture -> {
                requestRedraw(forced = true)
                command.reply.complete(Unit)
            }
            is CoreCommand.OverlayReached -> overlayReachedRenderer()
            is CoreCommand.SetVideoScale -> {
                videoScale = command.mode
                // Whichever renderer is live learns immediately; the pending one learns so the
                // session that adopts it starts right; setRenderer re-tells any future one.
                session?.renderer?.setScaleMode(command.mode)
                if (session == null) pendingRenderer?.setScaleMode(command.mode)
                // A held picture shows the change now, not with a frame that is not coming (#463).
                requestRedraw(forced = false)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetVideoAdjustments -> {
                videoAdjustments = command.value
                // The same delivery law as the scale mode, because it is the same kind of value:
                // the engine's, honoured by whichever renderer is or becomes attached.
                session?.renderer?.setAdjustments(command.value)
                if (session == null) pendingRenderer?.setAdjustments(command.value)
                warnIfAdjustmentsIgnored(pendingRenderer)
                // A held picture shows the change now, not with a frame that is not coming (#463).
                requestRedraw(forced = false)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetRenderQuality -> {
                renderQuality = command.value
                session?.renderer?.setRenderQuality(command.value)
                if (session == null) pendingRenderer?.setRenderQuality(command.value)
                warnIfRenderQualityIgnored(pendingRenderer)
                // A held picture shows the change now, not with a frame that is not coming (#463).
                requestRedraw(forced = false)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetExternalClock -> {
                externalClock = command.value
                resetExternalFollowing()
                command.reply.complete(Unit)
            }
            is CoreCommand.SetHdrPolicy -> {
                hdrPolicy = command.value
                session?.renderer?.setHdrPolicy(command.value)
                if (session == null) pendingRenderer?.setHdrPolicy(command.value)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetFlashGuard -> {
                val before = flashGuard
                flashGuard = command.value
                // Delivered like the adjustments it folds into (#500).
                session?.renderer?.setFlashGuard(command.value)
                if (session == null) pendingRenderer?.setFlashGuard(command.value)
                session?.let { active -> followFlashGuardWithDecoder(active, before, command.value) }
                snapshotDirty = true
                command.reply.complete(Unit)
            }
            // The same rule as the tone map warning: only after this open's first frame, so a report
            // about the previous item's last frames does not count for this one.
            is CoreCommand.ReportDynamicRange -> {
                if (firstFrameSeen) videoDynamicRange = command.value
                command.reply.complete(Unit)
            }
            is CoreCommand.SetVideoTransform -> {
                val before = videoTransform
                videoTransform = command.value
                session?.renderer?.setTransform(command.value)
                if (session == null) pendingRenderer?.setTransform(command.value)
                session?.let { active ->
                    // The subtitles are laid out for the turned picture (#428).
                    if (before.orient(0, false) != command.value.orient(0, false)) active.publishedCueKey = null
                    followTurnWithDecoder(active, before, command.value)
                }
                // A held picture shows the change now, not with a frame that is not coming (#463). A host
                // that moves the Surface itself needs none for the zoom, the pan and the aspect (#1398).
                val sameTurn = before.orient(0, false) == command.value.orient(0, false)
                if (!sameTurn || pendingRenderer?.framesHeldPicture != true) requestRedraw(forced = false)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSphericalView -> {
                sphericalView = command.value
                tellProjection()
                // A held picture shows the new view now, when the renderer draws one (#463).
                val projection = session?.videoStream?.projection
                if (projection != null && pendingRenderer?.projects(projection.kind) == true) requestRedraw(forced = false)
                command.reply.complete(Unit)
            }
            is CoreCommand.SetStereo3dMode -> {
                val before = stereo3dMode
                stereo3dMode = command.value
                tellStereo3d()
                session?.let { active -> followStereoWithDecoder(active, before, command.value) }
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSubtitleDelay -> {
                subtitleDelay = command.value
                // Retimed on the very next pass: dropping the published key forces the selector
                // to answer again and the overlay to republish at the shifted timing.
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SubtitleLine -> answerSubtitleLine(command)
            is CoreCommand.SetSubtitleScale -> {
                appSubtitleScale = command.value
                appCaptionLook.value = io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook(appSubtitleStyle, appSubtitleScale)
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSystemCaptionLook -> {
                systemCaptionLook = command.value
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSubtitleStyle -> {
                appSubtitleStyle = command.value
                appCaptionLook.value = io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook(appSubtitleStyle, appSubtitleScale)
                // Re-rasterised on the very next pass, the same key-drop as a scale change.
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSubtitlePosition -> {
                subtitlePosition = command.value
                // Re-rasterised on the very next pass, the same key-drop as a scale change.
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetForcedPicturesOnly -> {
                forcedPicturesOnly = command.value
                // Drawn again on the very next pass, the same key-drop as a scale change.
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetControlsInset -> {
                controlsInset = command.bottom
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetSubtitleSafeArea -> {
                subtitleSafeArea = command.value
                // Re-rasterised on the very next pass, the same key-drop as a scale change.
                session?.publishedCueKey = null
                redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
                command.reply.complete(Unit)
            }
            is CoreCommand.SetAudioDelay -> {
                audioDelay = command.value
                // Nothing else to touch: the video schedule reads the biased master on its next
                // tick and SyncLaw walks the picture over within a frame or two, smoothly.
                command.reply.complete(Unit)
            }
            is CoreCommand.AddExternalSubtitle -> addExternalSubtitle(command)
            is CoreCommand.ReloadExternalSubtitle -> reloadExternalSubtitle(command)
            is CoreCommand.ExternalSubtitleRead -> command.adopt()
            is CoreCommand.AddExternalAudio -> addExternalAudio(command)
            is CoreCommand.ExternalAudioOpened -> command.adopt()
            is CoreCommand.WithdrawExternalSubtitle -> {
                withdrawExternalSubtitle(command.id)
                command.reply.completeExceptionally(command.failure)
            }
            is CoreCommand.ThumbnailsRead -> command.adopt()
            is CoreCommand.VariantMoved -> command.adopt()
            is CoreCommand.ThumbnailQuery -> command.reply.complete(thumbnailTarget())
            is CoreCommand.StreamsChanged -> command.adopt()
            is CoreCommand.SetLoop -> {
                loop = command.mode
                command.reply.complete(Unit)
            }
            is CoreCommand.SetPreservePitch -> {
                // Live, like a speed change: the tempo stage settles onto an exact input frame and
                // carries on with the other law from there, with no seek and no seam.
                preservePitch = command.value
                session?.audio?.preservePitch = command.value
                command.reply.complete(Unit)
            }
            is CoreCommand.SetAbLoop -> {
                val active = session
                // The jump back is an ordinary precise seek, and an unseekable source has no way
                // to make one: the same refusal, for the same reason, as a live speed change.
                // Nobody awaits this reply, so the refusal is published as a warning too (#217).
                if (command.a != null && active != null && !active.source.seekable) {
                    val reason = "the A-B loop jumps back by precise seek, and this source is not seekable"
                    warn(PlaybackWarning.CommandRefused("setAbLoop", reason))
                    command.reply.completeExceptionally(UnsupportedOperationException(reason))
                } else {
                    abLoopA = command.a
                    abLoopB = command.b
                    command.reply.complete(Unit)
                }
            }
        }
    }

    /**
     * Attaches or detaches, with the fence detach promises. Returns whether the swap happened.
     *
     * The scheduler is parked before the delegate changes and released afterwards, and the swap waits
     * for an overlay call of the raster lane (#1042), so when this returns true there is no
     * submission or overlay to the old renderer outstanding anywhere. When the scheduler cannot
     * be parked within the deadline the swap is REFUSED: replacing the delegate under a scheduler that
     * may still be submitting to it is the use-after-free the fence exists to prevent, so the old
     * renderer stays attached and the caller gets an explicit failure.
     */
    private suspend fun setRenderer(renderer: VideoRenderer?): Boolean {
        // The scale mode, picture controls and framing survive renderer swaps: all belong to the
        // player, so whichever renderer arrives is told the ruling values before its first frame.
        renderer?.setScaleMode(videoScale)
        renderer?.setAdjustments(videoAdjustments)
        warnIfAdjustmentsIgnored(renderer)
        renderer?.setRenderQuality(renderQuality)
        warnIfRenderQualityIgnored(renderer)
        renderer?.setHdrPolicy(hdrPolicy)
        renderer?.setFlashGuard(flashGuard)
        renderer?.setTransform(videoTransform)
        val session = this.session
        if (session == null) {
            pendingRenderer = renderer
            tellProjection()
            tellFrameRate()
            watchRendererEvents(renderer)
            // Nothing plays, so whatever its surface still holds from before is not this player's.
            if (renderer != null) clearRendererPicture()
            return true
        }
        val scheduler = session.videoScheduler
        if (scheduler != null) {
            if (!scheduler.quiesce(QUIESCE_DEADLINE)) {
                scheduler.release(requestedEpoch)
                return false
            }
            val swapped = session.renderer.swap(renderer, QUIESCE_DEADLINE)
            scheduler.release(requestedEpoch)
            if (!swapped) return false
        } else if (!session.renderer.swap(renderer, QUIESCE_DEADLINE)) {
            return false
        }
        // The display this renderer draws into, handed to the schedule while it is attached.
        session.video?.vsyncIntervalNanos = renderer?.vsyncIntervalNanos()
        pendingRenderer = renderer
        tellProjection()
        tellFrameRate()
        watchRendererEvents(renderer)
        if (renderer != null && session.videoStream == null) clearRendererPicture()
        return true
    }

    /**
     * Rebuilds a picture whose decoder writes straight to the renderer's surface when the viewer's
     * turn or mirror changes what it shows (#428). Such a decoder, Android's MediaCodec on a direct
     * Surface, is told its turn when it is made and cannot mirror at all, so the ordinary
     * track-change rebuild makes a new one with the new turn, or decodes in software where the
     * picture is to be mirrored. Every other path turns the picture where it draws it.
     */
    private fun followTurnWithDecoder(active: OpenSession, before: VideoTransform, after: VideoTransform) {
        val stream = active.videoStream ?: return
        if (active.videoDecoderOrigin != VideoDecoderOrigin.Renderer) return
        if (before.orient(stream.rotationDegrees, stream.mirrored) == after.orient(stream.rotationDegrees, stream.mirrored)) return
        if (TrackKind.Video in pendingSelections) return
        if (!active.source.seekable) {
            warn(
                PlaybackWarning.CommandRefused(
                    "setVideoTransform",
                    "the picture's decoder turns it as it decodes and this source cannot seek, so the new " +
                        "turn shows once the media is opened again",
                ),
            )
            return
        }
        queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
    }

    /**
     * Builds the video decoder again when the flash guard changes and the renderer's decoders
     * write the picture another way under it (#562), as Android's native view does: MediaCodec
     * writes into the view's Surface while the guard is off, and into a texture a GL pass dims
     * while it is on. The same rebuild as a turn's (#428), with the same refusal for a source that
     * cannot seek.
     */
    private fun followFlashGuardWithDecoder(
        active: OpenSession,
        before: io.github.yuroyami.kiteplayer.FlashGuard,
        after: io.github.yuroyami.kiteplayer.FlashGuard,
    ) {
        if (before == after) return
        val stream = active.videoStream ?: return
        if (active.videoDecoderOrigin != VideoDecoderOrigin.Renderer) return
        if (pendingRenderer?.flashGuardChoosesDecoder != true) return
        if (TrackKind.Video in pendingSelections) return
        if (!active.source.seekable) {
            warn(
                PlaybackWarning.CommandRefused(
                    "setFlashGuard",
                    "the picture's decoder writes it where the guard cannot dim it and this source cannot " +
                        "seek, so the new mode shows once the media is opened again",
                ),
            )
            return
        }
        queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
    }

    /** True when the picture is shown turned a quarter, by the file's turn and the viewer's together (#428). */
    private fun shownQuarterTurn(session: OpenSession): Boolean {
        val stream = session.videoStream ?: return false
        return videoTransform.orient(stream.rotationDegrees, stream.mirrored).isQuarterTurn
    }

    /**
     * What a successful renderer replacement still owes the picture. A decoder coupled to the
     * replaced renderer decodes into that renderer's dead surface, so the video path is rebuilt
     * against the new one through the ordinary track-change rebuild (same pass, position kept,
     * play state kept). A renderer that offers decoders the running path never asked takes over
     * through the same rebuild (#384). An uncoupled swap while not playing repaints once by
     * precise seek, because a parked scheduler presents nothing on its own.
     */
    private fun rendererSwapFollowUp(previous: VideoRenderer?, attached: VideoRenderer) {
        val active = session ?: return
        if (previous === attached) return
        val stream = active.videoStream ?: return
        val coupledElsewhere = active.videoDecoderOrigin == VideoDecoderOrigin.Renderer &&
            active.coupledRenderer !== attached
        if (coupledElsewhere) {
            // A waiting video selection already carries the rebuild; queueing another for the
            // same kind would supersede the caller's.
            if (TrackKind.Video in pendingSelections) return
            if (!active.source.seekable) {
                warn(
                    PlaybackWarning.CommandRefused(
                        "attachRenderer",
                        "the active video decoder is coupled to the replaced renderer and this " +
                            "source cannot seek, so the picture cannot follow the new renderer " +
                            "until the media is reopened",
                    ),
                )
                return
            }
            queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
            return
        }
        // A renderer that composes Dolby Vision gets uncomposed frames, and one that does not gets
        // HDR10, so a swap between the two builds the video path again (#459).
        if (stream.dolbyVision?.baseLayerPlaysAlone == false &&
            active.videoDecoderOrigin == VideoDecoderOrigin.Backend &&
            (previous?.composesDolbyVision == true) != attached.composesDolbyVision
        ) {
            if (TrackKind.Video in pendingSelections) return
            if (!active.source.seekable) {
                warn(
                    PlaybackWarning.CommandRefused(
                        "attachRenderer",
                        "the new renderer composes Dolby Vision differently from the one before and this " +
                            "source cannot seek, so the picture keeps the old composition until the media is reopened",
                    ),
                )
                return
            }
            queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
            return
        }
        // A renderer that draws an anaglyph takes the whole picture, and one that does not takes one
        // eye, so a swap between the two cuts the picture again (#697).
        if (!stream.isCoverArt &&
            decodedCut(stream, stereo3dMode, previous?.drawsAnaglyph == true) !=
            decodedCut(stream, stereo3dMode, attached.drawsAnaglyph)
        ) {
            if (TrackKind.Video in pendingSelections || !active.source.seekable) return
            queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
            return
        }
        if (lateRendererCanDecode(active, stream, attached)) {
            if (TrackKind.Video in pendingSelections) return
            queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
            return
        }
        if (!playRequested && pendingSeek == null) {
            queueSeek(SeekRequest(SeekTarget.Absolute(currentPosition()), SeekMode.Precise), null)
        }
    }

    /**
     * True when [attached] offers decoders that the running video path never asked, and the policy
     * would try them. An open with no renderer, or with one that offered none, decodes on the
     * backend, which on Android copies every frame where the renderer's MediaCodec would write
     * straight to its surface. Only a rebuild lets a renderer that arrives later take over. A
     * session asks once, so a later renderer, or a path swap, does not rebuild it again.
     */
    private fun lateRendererCanDecode(active: OpenSession, stream: PlayerStreamInfo, attached: VideoRenderer): Boolean {
        if (active.videoDecoderOrigin != VideoDecoderOrigin.Backend || active.videoDecoderDeferred) return false
        if (active.rendererDecodersAsked || stream.isCoverArt) return false
        if (attached.videoDecoderFactories().isEmpty()) return false
        // A filtered stream stays on the backend's decoder, which applies the filter, and so does
        // one the backend tunes with settings a renderer's decoder does not take (#609).
        if (rendererDecoderSkipped(active.backendSession, active.videoFilter, stream) != null) return false
        val selection = if (forceBackendSoftwareForMedia) {
            VideoDecoderSelection.BackendSoftwareOnly
        } else {
            VideoDecoderSelection.Configured
        }
        return rendererDecodes(selection, config.hardwareDecode, active.source.seekable)
    }

    /** A renderer attached before anything was open, kept for the session that follows. */
    private var pendingRenderer: VideoRenderer? = null

    /**
     * True when a subtitle setting changed and the overlay it gives has not reached the renderer
     * yet, so its arrival redraws a held picture (#463). An overlay that changes for any other
     * reason, such as a seek, redraws nothing.
     */
    private var redrawOnOverlay = false

    /**
     * Tells the attached renderer the stereo layout to draw as an anaglyph, or null (#697). Under
     * [io.github.yuroyami.kiteplayer.Stereo3dMode.Anaglyph], a stereo picture on a renderer that draws
     * no anaglyph shows its primary eye, cut by its decoder, and is warned about once for each item
     * and renderer.
     */
    private fun tellStereo3d() {
        val renderer = pendingRenderer ?: return
        val stream = session?.videoStream
        renderer.setAnaglyph(stream?.anaglyphLayout(stereo3dMode, renderer.drawsAnaglyph))
        if (stereo3dMode != io.github.yuroyami.kiteplayer.Stereo3dMode.Anaglyph || stream == null) return
        if (!stream.stereo3d.isHalves || renderer.drawsAnaglyph) return
        if (stereo3dWarned.any { it === renderer }) return
        stereo3dWarned += renderer
        warn(
            PlaybackWarning.Stereo3dModeUnavailable(
                io.github.yuroyami.kiteplayer.Stereo3dMode.Anaglyph,
                "the renderer draws no anaglyph",
            ),
        )
    }

    /**
     * Takes the picture through its decoder again when a change of the stereo mode changes what the
     * decoder cuts (#697), through the ordinary track-change rebuild: same pass, position kept, play
     * state kept. A change that leaves the cut as it was costs nothing.
     */
    private fun followStereoWithDecoder(
        active: OpenSession,
        before: io.github.yuroyami.kiteplayer.Stereo3dMode,
        after: io.github.yuroyami.kiteplayer.Stereo3dMode,
    ) {
        val stream = active.videoStream ?: return
        if (stream.isCoverArt || !stream.stereo3d.isHalves) return
        val anaglyph = pendingRenderer?.drawsAnaglyph == true
        if (decodedCut(stream, before, anaglyph) == decodedCut(stream, after, anaglyph)) return
        if (TrackKind.Video in pendingSelections) return
        if (!active.source.seekable) {
            warn(
                PlaybackWarning.CommandRefused(
                    "setStereo3dMode",
                    "the picture is cut to one eye as it decodes and this source cannot seek, so the new " +
                        "mode shows once the media is opened again",
                ),
            )
            return
        }
        queueSelection(TrackKind.Video, TrackId(stream.index), CompletableDeferred())
    }

    /**
     * Tells the attached renderer the projection of the picture that plays, or null for a flat one
     * or none, and the viewer's view into it (#460). Called at every change of either: when a
     * session is installed, when the picture changes in place, when a renderer is attached and when
     * the view changes. A 360 degree picture that the renderer draws flat is warned about once for
     * each item and renderer.
     */
    private fun tellProjection() {
        val renderer = pendingRenderer ?: return
        // Told at the same moments as the projection: an install, a picture changed in place and an attach (#697).
        tellStereo3d()
        val projection = session?.videoStream?.projection
        renderer.setProjection(projection, sphericalView)
        warnOfFlatProjection(renderer, projection)
    }

    /** Tells the application once that [renderer] shows the 360 degree picture that plays flat (#460). */
    private fun warnOfFlatProjection(renderer: VideoRenderer, projection: VideoProjection?) {
        if (projection == null || renderer.projects(projection.kind)) return
        if (projectionWarned.any { it === renderer }) return
        projectionWarned += renderer
        val detail = if (renderer.projects(ProjectionKind.Equirectangular)) {
            "the renderer draws a view into an equirectangular picture, and this one is ${projection.kind.described()}"
        } else {
            "the renderer draws only flat pictures"
        }
        warn(PlaybackWarning.ProjectionUnavailable(projection.kind, detail))
    }

    /** Tells the attached renderer the rate the video states, at the same moments as its projection (#1400). */
    private fun tellFrameRate() {
        val stream = session?.videoStream?.takeUnless { it.isCoverArt }
        pendingRenderer?.setContentFrameRate(stream?.frameRate?.takeIf { it.isFinite() && it > 0.0 })
    }

    /**
     * Tells the attached renderer that no picture plays, so the last one leaves the screen rather
     * than staying there frozen (#530). Called on the actor once nothing can present any more: the
     * lanes that drew the picture have parked or ended. A renderer that throws is warned about and
     * kept, because a picture left on screen is what every renderer did before, not a failure of
     * the playback.
     */
    private fun clearRendererPicture() {
        rendererPictureCleared = true
        val renderer = pendingRenderer ?: return
        try {
            renderer.clearPicture()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            warn(
                PlaybackWarning.RendererFailed(
                    "clearPicture threw ${failure::class.simpleName}: ${failure.message}; " +
                        "the last picture may stay on screen",
                ),
            )
        }
    }

    /**
     * The attached audio taps. The actor adds and removes them and the feed worker drops one that
     * throws, so every change replaces the whole list and the worker reads it once per block.
     */
    private val audioTaps = atomic<List<AudioTap>>(emptyList())

    /** Hands one block to every attached tap and detaches any tap that throws. Runs on the feed worker. */
    private fun deliverToTaps(generation: Generation, pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
        val taps = audioTaps.value
        if (taps.isEmpty()) return
        for (tap in taps) {
            try {
                tap.onAudio(generation, pts, interleaved, frames, format)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                dropTap(tap, failure)
            }
        }
    }

    /**
     * Tells every attached tap that what it holds is stale. Called wherever the engine flushes the
     * ring. With [stillHeard] the ring plays on, and the taps hear that only the next blocks are new
     * and whether they are of the [sameItem].
     */
    private fun tapsDiscontinuous(active: OpenSession? = session, stillHeard: Boolean = false, sameItem: Boolean = true) {
        audioGeneration = audioGeneration.next()
        active?.audioGeneration?.value = audioGeneration.value
        if (!stillHeard) publishedAudioClock.value = AudioClockSnapshot.unavailable(audioGeneration, clock.nanos())
        for (tap in audioTaps.value) {
            try {
                if (stillHeard) tap.onContinuation(audioGeneration, sameItem) else tap.onDiscontinuity(audioGeneration)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                dropTap(tap, failure)
            }
        }
    }

    private fun dropTap(tap: AudioTap, failure: Throwable) {
        audioTaps.update { taps -> taps.filter { it !== tap } }
        warn(PlaybackWarning.AudioTapFailed(failure.message ?: failure::class.simpleName ?: "an exception with no message"))
    }

    /**
     * The renderer's event feed, finally collected: surface loss and hard
     * failure become typed warnings, so they reach the event flow, the bounded history and the
     * dump instead of being visible only as a frozen picture. One collector per attached
     * renderer; replacing or detaching cancels it, and so does close (#602).
     */
    private var rendererEventsJob: kotlinx.coroutines.Job? = null

    /**
     * Frames handed to the renderer since it was last attached. A renderer whose events replay
     * hands a new collector the failure it reported to an earlier one, and a renderer that has been
     * given no frame since this attach cannot have failed one, so a replayed failure that arrives
     * before the first frame is the old one and detaches nothing (#596).
     */
    private val framesHandedSinceAttach = atomic(0L)

    /** Latches [PlaybackWarning.HdrToneMapped] to once per open. Reset with the session. */
    private var toneMapWarned: Boolean = false

    /**
     * Hands what a renderer says the screen shows to the actor, which owns the snapshot. A
     * renderer repeats its report while it lasts, so only a change costs a command.
     */
    private fun reportDynamicRange(range: io.github.yuroyami.kiteplayer.VideoDynamicRange) {
        if (range == videoDynamicRange) return
        commands.trySend(CoreCommand.ReportDynamicRange(range, CompletableDeferred()))
    }

    /** The renderer's colour limits already warned about this open, by detail. Reset with the session. */
    private val colorLimitsWarned = mutableSetOf<String>()

    /** Why the flash guard is lost for the item that plays, each told once (#1402). */
    private val flashGuardLossesWarned = mutableSetOf<String>()

    /** The reasons for a picture that was not drawn already warned about this open. Reset with the session. */
    private val frameFailuresWarned = mutableSetOf<String>()

    /**
     * The video stream currently being fed to the renderer, or -1.
     *
     * Atomic because the renderer's event collector reads it and the actor writes it: a renderer
     * knows nothing about streams, so the engine is the one that can name the stream a tone map
     * happened on, and `session` itself is actor-confined and must not be read from that lane.
     */
    private val renderedStreamIndex = atomic(-1)

    private fun watchRendererEvents(renderer: VideoRenderer?) {
        rendererEventsJob?.cancel()
        framesHandedSinceAttach.value = 0L
        rendererEventsJob = renderer?.let { attached ->
            // The events a replaying flow holds now reach the collector first, and are from before.
            val replayed = (attached.events as? kotlinx.coroutines.flow.SharedFlow<*>)?.replayCache?.size ?: 0
            scope.launch {
                var received = 0
                attached.events.collect { event ->
                    val fromBefore = received++ < replayed
                    // A picture this renderer drew for an earlier player says nothing about this one.
                    val stale = fromBefore && framesHandedSinceAttach.value == 0L
                    when (event) {
                        is RendererEvent.SurfaceLost ->
                            warn(PlaybackWarning.NoRenderSurface(event.detail))
                        // A hard renderer failure used to be a warning and nothing else, so the
                        // schedule went on handing frames to a renderer that had already said it
                        // could not draw: the sound played and the picture stayed black for the
                        // rest of the session with nothing to be done about it.
                        // Detaching is the recovery this engine can actually perform. Playback
                        // continues headless, which is a state it already supports completely, the
                        // frames are counted as headless instead of refused, and the application
                        // is free to attach a working renderer whenever it has one.
                        is RendererEvent.Failed -> if (!stale) {
                            warn(
                                PlaybackWarning.RendererFailed(
                                    "${event.detail}; the renderer was detached and playback " +
                                        "continues without a picture until another is attached",
                                ),
                            )
                            // Identity-checked: a failure event that outlives its replacement
                            // must not remove the healthy renderer attached after it.
                            commands.trySend(CoreCommand.DetachRenderer(attached, CompletableDeferred()))
                        }
                        // Once per open, not once per frame: a renderer repeats this while it
                        // tone maps, and must not flood the warning feed for it. The latch is reset
                        // when a session opens, and the open's first frame must have come out, so
                        // an announcement about the previous item's last frames is not taken for
                        // this one; the renderer repeats it a second later.
                        is RendererEvent.ToneMapEngaged -> if (!stale) {
                            reportDynamicRange(io.github.yuroyami.kiteplayer.VideoDynamicRange.ToneMapped)
                            if (!toneMapWarned && firstFrameSeen) {
                                toneMapWarned = true
                                warn(
                                    PlaybackWarning.HdrToneMapped(
                                        transfer = event.transfer,
                                        // A renderer is handed frames, not streams, so most of
                                        // them answer -1 and the engine names the one it feeds.
                                        streamIndex = event.streamIndex.takeIf { it >= 0 }
                                            ?: renderedStreamIndex.value,
                                    ),
                                )
                            }
                        }
                        is RendererEvent.HdrShown -> if (!stale) reportDynamicRange(io.github.yuroyami.kiteplayer.VideoDynamicRange.High)
                        is RendererEvent.FramePresented -> if (config.frameEvents) {
                            val target = session?.video?.targetFor(event.pts.micros)
                            emitEvent(
                                PlayerEvent.FramePresented(
                                    pts = event.pts,
                                    atNanos = event.atNanos,
                                    latency = target?.let { (event.atNanos - it).nanoseconds } ?: Duration.ZERO,
                                    exact = event.exact,
                                    latencyKnown = target != null,
                                ),
                            )
                        }
                        // Once per detail per open, for the same reason as the tone map above.
                        is RendererEvent.ColorApproximated ->
                            if (colorLimitsWarned.add(event.detail)) {
                                warn(PlaybackWarning.ColorApproximated(event.detail))
                            }
                        // Not held back until the first frame, as the tone map is: the renderer finds
                        // out while its decoder is built, before a picture of the item is out (#1402).
                        is RendererEvent.FlashGuardLost ->
                            if (!stale && flashGuardLossesWarned.add(event.detail)) {
                                warn(PlaybackWarning.FlashGuardUnavailable(event.detail))
                            }
                        // One bad picture says nothing about the next, so the renderer stays (#1391).
                        is RendererEvent.FrameFailed ->
                            if (frameFailuresWarned.size < MAX_FRAME_FAILURES_WARNED && frameFailuresWarned.add(event.detail)) {
                                warn(PlaybackWarning.FrameNotDrawn(event.detail))
                            }
                        // A player opened paused before its view was ready lost its only picture, and
                        // a view that grew holds a picture too small for it (#1501). A renderer that
                        // keeps its picture draws it again by itself.
                        is RendererEvent.SurfaceAvailable -> if (!fromBefore) requestRedraw(forced = false)
                        is RendererEvent.VsyncChanged ->
                            // A display change reaches the running schedule without a reopen: a
                            // window dragged to another monitor, a phone dropping to 60 Hz.
                            session?.video?.vsyncIntervalNanos = event.intervalNanos
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Open.
    // ---------------------------------------------------------------------------------------------

    /**
     * Where an item starts (#456, #501): the run of its ordered edition's [EditionTimeline] that plays
     * first, zero for media that plays plainly, and the time of its file to read from, or null when
     * the open starts where the container does.
     */
    private class ItemStart(val run: Int, val fileUs: Long?)

    /**
     * Where the item asks to start: its clip's start, moved on by its start position (#456), or the
     * place on its edition's [timeline] that the start position names, in the run that plays it
     * (#501). An unhonourable start position (unseekable source, position past the end) is warned
     * typed here rather than ignored silently or failed loudly: the item still plays, from its own
     * start, and the caller is told why. A clip's start is always honoured, on a source that cannot
     * seek by decoding forward to it.
     */
    private fun itemStart(
        media: MediaItem,
        source: PlayerMediaSource,
        timeline: EditionTimeline?,
        report: (PlaybackWarning) -> Unit = ::warn,
    ): ItemStart {
        val requested = media.startPosition?.takeIf { it > Duration.ZERO }
        val clipStartUs = media.clip.startUs
        val ceilingUs = itemSeekCeilingUs(media.clip.endUs, source)
        // The media's own start point (#627), only when the item names none, and quietly dropped
        // where it cannot be honoured, since nobody asked for it by name.
        val suggested = source.suggestedStart?.takeIf { media.startPosition == null && it > Duration.ZERO && source.seekable }
            ?.inWholeMicroseconds
            ?.takeIf { us ->
                if (timeline != null) us < timeline.lengthUs else ceilingUs == null || clipStartUs + us < ceilingUs
            }
        val honoured = when {
            requested == null -> suggested
            !source.seekable -> {
                report(PlaybackWarning.StartPositionIgnored(requested, "this source is not seekable"))
                null
            }
            timeline != null && requested.inWholeMicroseconds >= timeline.lengthUs ||
                timeline == null && ceilingUs != null && clipStartUs + requested.inWholeMicroseconds >= ceilingUs -> {
                report(PlaybackWarning.StartPositionIgnored(requested, "past the end of the media"))
                null
            }
            else -> requested.inWholeMicroseconds
        }
        if (timeline != null) {
            val itemUs = honoured ?: 0L
            val run = timeline.runAt(itemUs)
            return ItemStart(run, timeline.runs[run].fileUsAt(itemUs).takeIf { it > 0L })
        }
        return ItemStart(0, (clipStartUs + (honoured ?: 0L)).takeIf { it > 0L })
    }

    /**
     * Forgets what was chosen and measured for one item, at an ordinary open and at a gapless move
     * alike (#1467): the quality steps, the tracks turned off and the renewed address.
     */
    private fun forgetItemChoices() {
        variantChosenByPlayer = false
        wantedStreams.clear()
        runVariantCap = null
        playedSinceRenewalNanos = null
        soundOffByViewer = false
        pictureOffByViewer = false
        starvedSinceNanos = NO_POSITION
        stepUpNotBeforeNanos = NO_POSITION
        stepUpWait = VARIANT_STEP_UP_WAIT
        lastStepWasUp = false
        variantBeforePark = null
        variantsLeftOut.clear()
        outputSeen = false
        liveDistance = null
    }

    /**
     * What was chosen for one item beside the streams it plays, kept while an interstitial's asset
     * is open in its place, because an open forgets it (#1194).
     */
    private class ItemChoices(
        val variantChosenByPlayer: Boolean,
        val wantedStreams: Map<TrackKind, StreamChoice>,
        val runVariantCap: Long?,
        val soundOffByViewer: Boolean,
        val pictureOffByViewer: Boolean,
        val subtitleChosenByPlayer: Boolean,
        val stepUpNotBeforeNanos: Long,
        val stepUpWait: Duration,
        val lastStepWasUp: Boolean,
        val variantBeforePark: Int?,
        val variantsLeftOut: Map<Int, Long>,
        val outputSeen: Boolean,
        val externals: List<ExternalSubtitleTrack>,
        val externalsMinted: Int,
        val external: TrackId?,
        val secondary: TrackId?,
        val lyrics: String?,
    )

    private fun itemChoices() = ItemChoices(
        variantChosenByPlayer, wantedStreams.toMap(), runVariantCap, soundOffByViewer, pictureOffByViewer,
        subtitleChosenByPlayer, stepUpNotBeforeNanos, stepUpWait, lastStepWasUp, variantBeforePark, variantsLeftOut.toMap(), outputSeen,
        externalSubtitleTracks, externalSubtitleIdsMinted, selectedExternalSubtitle, tracks.selectedSecondarySubtitle, tagLyricsText,
    )

    /** Puts [kept] back, once the item it was chosen for is the open one again (#1194). */
    private fun restoreItemChoices(kept: ItemChoices) {
        variantChosenByPlayer = kept.variantChosenByPlayer
        wantedStreams.clear()
        wantedStreams.putAll(kept.wantedStreams)
        runVariantCap = kept.runVariantCap
        soundOffByViewer = kept.soundOffByViewer
        pictureOffByViewer = kept.pictureOffByViewer
        subtitleChosenByPlayer = kept.subtitleChosenByPlayer
        stepUpNotBeforeNanos = kept.stepUpNotBeforeNanos
        stepUpWait = kept.stepUpWait
        lastStepWasUp = kept.lastStepWasUp
        variantBeforePark = kept.variantBeforePark
        variantsLeftOut.clear()
        variantsLeftOut.putAll(kept.variantsLeftOut)
        outputSeen = kept.outputSeen
        externalSubtitleTracks = kept.externals
        externalSubtitleIdsMinted = kept.externalsMinted
        selectedExternalSubtitle = kept.external
        tagLyricsText = kept.lyrics
    }

    /**
     * What every open resets for a new item, in the order [runOpen] has always reset it, ending in
     * Opening. [epoch] is the epoch the new session's queues and decoders carry: the first one for
     * a fresh open, and the player's own for a preload that was aligned to it (#306).
     */
    private fun resetForOpen(item: MediaItem, epoch: Generation) {
        // An open ends a wait for the network, as it ends any item (#461).
        endReconnect()
        media = item
        itemOriginMicros.value = item.clipOriginUs()
        forgetItemChoices()
        subtitleChosenByPlayer = false
        lastChapterIndex = Int.MIN_VALUE
        markerCursorUs = NO_POSITION
        markerCursorEpoch = null
        // What an open keeps for a later one is the record of an item, and this is another (#1199).
        forgetInterstitialRecord()
        forgetTimedEvents()
        externalSubtitleTracks = emptyList()
        selectedExternalSubtitle = null
        selectedExternalSubtitle2 = null
        pendingExternalSubtitle = null
        // An open ends paused by contract, whatever was asked for before it. A play issued while this one
        // is still running arrives after this line and is honoured, which is what queueing it means.
        playRequested = false
        loopRefusalWarned = false
        toneMapWarned = false
        videoDynamicRange = io.github.yuroyami.kiteplayer.VideoDynamicRange.Standard
        colorLimitsWarned.clear()
        flashGuardLossesWarned.clear()
        frameFailuresWarned.clear()
        projectionWarned.clear()
        stereo3dWarned.clear()
        pendingVideoRecovery = null
        videoRecoveryAttempted = false
        forceBackendSoftwareForMedia = false
        seekPhase = SeekPhase.Idle
        // A pending request aims at the PREVIOUS timeline. Left in place, the
        // handler pass that follows this open would run it against the fresh media: a bar drag
        // on the finished episode became a jump into the next one. Its callers are answered
        // Superseded, exactly as runStop answers them, and the hold state dies with it so the
        // frame barrier never compares the new session against the old session's counters.
        pendingSeek = null
        seekHeldSinceNanos = 0
        lastSeekAtNanos = 0
        framesShownAtLastSeek = 0
        lastSeekGaveWay = false
        seekTurnIsLong = false
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        // The epoch exists to invalidate work still in flight inside ONE session, and the session it
        // referred to has just been torn down. Carrying its number into the replacement is what broke
        // every open after a seek: the queues and workers took the carried epoch while the new
        // decoders and schedule started at the initial one, so handOver dropped every frame decoded,
        // both startup deadlines expired on no picture, and playback landed in Ended at position zero
        // until some later seek happened to realign it (owner report 2026-08-22).
        requestedEpoch = epoch
        // For the same reason as the pending seek above: a waiting selection names a track id from
        // the PREVIOUS media's table, and running it against the new file would rebuild the wrong
        // stream or silently change nothing and report success.
        discardPendingSelections("a new media item was opened before the selection could be applied")
        maskedSeekTargetMicros.value = NO_SEEK_MASK
        publishedPositionMicros.value = 0L
        progressState.value = Progress(position = Duration.ZERO, bufferedAhead = Duration.ZERO)
        firstFrameSeen = false
        damageTold.value = false
        divergencesReported = false
        undrawnSubtitlesLimited.value = false
        endOfStream.reset()
        demuxUnderrunSeen = false
        resetStillImage()
        openedAtNanos = clock.nanos()
        setStatus(PlaybackStatus.Opening)
    }

    /**
     * [absorb] is asked about a failure before the player fails on it. True means its caller moves
     * on: the session is torn down and nothing is published, and the reply is left for the caller.
     */
    private suspend fun runOpen(
        command: CoreCommand.Open,
        /** Set when the main content comes back after an interstitial, with the tracks it played (#1194). */
        returning: Detour? = null,
        absorb: ((PlaybackError) -> Boolean)? = null,
    ) {
        interstitialStopped()
        traceUntilReplied(command.reply, "session", "open") { mapOf("uri" to redactUri(command.media.uri)) }
        sessionOwner = command.reply
        // Open is legal from Ended, and Ended keeps its session alive so the viewer can seek back.
        // That session must be fully torn down and awaited BEFORE the new one is installed:
        // overwriting the field would strand its source, workers, decoders, sink and queues live
        // but unreachable.
        if (session != null) teardownSession()
        resetForOpen(command.media, Generation.Initial)
        try {
            // The subtitle files are read FIRST, because whether one of them loads decides whether
            // the container's own subtitle stream should be selected at all. A file flagged
            // selectImmediately wins over the container's default, and the flag used to be honoured
            // only when no container subtitle happened to be active, which made an unconditional
            // promise conditional on the file. Choosing here rather than
            // afterwards means no rebuild and no moment where both selections exist.
            val parsedExternals = if (returning == null) readOpenSubtitles(command.media) else emptyList()
            val immediateExternal = parsedExternals.firstOrNull { track ->
                command.media.externalSubtitles
                    .getOrNull(-track.id.value - 1)?.selectImmediately == true
            }
            val subtitleChoice = if (immediateExternal != null) StreamChoice.None else StreamChoice.Auto
            var built = buildSession(
                command.media, returning?.video ?: StreamChoice.Auto, returning?.audio ?: StreamChoice.Auto, returning?.subtitle ?: subtitleChoice,
                externalSubtitles = parsedExternals.map { it.info },
            )
            // An external file in a preferred language, picked over the container's own (#514).
            val preferredExternal = built.preferredExternalSubtitle?.let { id -> parsedExternals.firstOrNull { it.id == id } }
            session = built
            // Parked from the first packet when the player was configured that way, so an
            // audio-only application never decodes a frame it is going to throw away.
            built.videoParked.value = !videoEnabled
            // The item's start position, first half: the SOURCE is moved before the
            // workers start, while nothing reads it, so the initial fill decodes from the
            // keyframe at or before the target and nothing from the beginning of the media is
            // decoded, presented or heard. The exact landing is the second half below, made
            // cheap by this half: the refine walks forward within one group of pictures.
            // A restored position that cannot be taken, such as the very end, is left to the restore.
            val start = command.startAt?.let { at ->
                itemStart(command.media.copy(startPosition = at), built.source, built.timeline) { refused ->
                    if (!built.source.seekable) warn(refused)
                }
            } ?: itemStart(command.media, built.source, built.timeline)
            val timeline = built.timeline
            if (timeline != null && timeline.playsApart(start.run, built.openedKey)) {
                // The part the item starts in is in another file, or another stream run, which the
                // open plays it from (#501, #706).
                built = sessionOfRun(built, timeline, start.run, start.fileUs ?: 0L, command.media, tracks, null)
                session = built
            } else if (timeline != null && start.run != built.run) {
                moveToRun(built, start.run)
            }
            val startTargetUs = start.fileUs
            // A loop armed before this open survives it, but cannot jump back on this source.
            if (abLoopA != null && !built.source.seekable) {
                warn(
                    PlaybackWarning.CommandRefused(
                        "setAbLoop",
                        "the armed A-B loop jumps back by precise seek, and this source is not seekable, " +
                            "so the loop does not run on this item",
                    ),
                )
            }
            if (startTargetUs != null) {
                // A clipped item starts as a pass of an A-B loop does, with the lanes dropping what
                // comes before the target, so nothing before the clip is ever shown or heard, even
                // for a moment, and a source that cannot seek decodes forward to it (#456).
                // An item with a start position does the same (#1133).
                if (built.clipStartUs > 0L || built.source.seekable) built.discardBeforeUs.value = startTargetUs
                if (built.source.seekable) boundedContainerSeek(built.source, Pts(startTargetUs), preemptible = true)
                publishedPositionMicros.value = startTargetUs
                built.startUs = startTargetUs
            }
            startWorkers(built)
            var recoveredAndPresented = false
            try {
                when (awaitInitialFill(built)) {
                    FillOutcome.WorkerFinished -> {
                        val observed = recoverObservedVideoFailure(built, Pts(startTargetUs ?: 0L))
                        if (observed == null) throw workerOutcomeException(built, "before the initial fill completed")
                        val recovered = observed.result ?: run {
                            command.reply.completeExceptionally(preemptedByTeardown("open"))
                            return
                        }
                        built = recovered.session
                        recoveredAndPresented = true
                    }
                    // A slow source is not a dead one: the session is real, so Opened stands, but the
                    // caller is told the pipeline was not primed instead of being left to infer it.
                    FillOutcome.TimedOut -> warn(
                        PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE${damageNote(built)}"),
                    )
                    FillOutcome.Ready -> Unit
                    // A stop or a close is already on the channel. Everything below this point
                    // publishes Paused, announces Opened and completes the caller successfully,
                    // and the very next command then tears all of it down: the caller was told an
                    // open succeeded and was left with an Idle player.
                    FillOutcome.Preempted -> {
                        teardownSession()
                        command.reply.completeExceptionally(preemptedByTeardown("open"))
                        return
                    }
                }
                if (!recoveredAndPresented) {
                    reportFirstFrame(built, "open")
                    joinLatePicture(built, requestedEpoch, Pts(startTargetUs ?: 0L))
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                val observed = recoverObservedVideoFailure(built, Pts(startTargetUs ?: 0L)) ?: throw failure
                val recovered = observed.result ?: run {
                    command.reply.completeExceptionally(preemptedByTeardown("open"))
                    return
                }
                built = recovered.session
            }
            // presentFirstFrame itself stops on a preemption, so the check is repeated here: a stop
            // that arrived while the first frame was being pushed out must not be overtaken by the
            // success below either.
            if (preempted()) {
                teardownSession()
                command.reply.completeExceptionally(preemptedByTeardown("open"))
                return
            }
            // External subtitle files: read before the session was built, merged into the
            // container's table now that one exists, so a flagged one starts timing at once.
            if (returning != null) {
                restoreItemChoices(returning.choices)
                restoreSubtitleState(returning.choices.secondary)
            } else {
                adoptExternalSubtitles(command.media, parsedExternals)
                // Unconditional: when this is non-null the container's subtitle stream was left
                // unselected above, so there is never a competing selection to defer to.
                (immediateExternal ?: preferredExternal)?.let { applyExternalSubtitle(it.id) }
                subtitleChosenByPlayer = immediateExternal == null
                selectTagLyricsIfNoneShows()
                selectPreferredSecondarySubtitle()
            }
            refreshTypesetting()
            // Some containers, MPEG-TS among them, land after the target they were asked for, and only
            // the seek machine backs off and tries again, so such an open ends with a seek (#1133).
            val epoch = requestedEpoch
            val readFrom = (built.firstDecodedVideo.of(epoch) ?: built.firstAudio.of(epoch))?.micros
            val startOvershot = startTargetUs != null && readFrom != null &&
                readFrom > startTargetUs + SeekTiming.PRECISE_TOLERANCE_US
            if (startTargetUs != null && built.clipStartUs == 0L && startOvershot) {
                queueSeek(SeekRequest(SeekTarget.Absolute(Pts(startTargetUs)), SeekMode.Precise), null)
            }
            // The item before it may have left a picture, and this one has none to replace it.
            if (built.videoStream == null) clearRendererPicture()
            setStatus(PlaybackStatus.Paused)
            // An interstitial's asset is not the item (#1010).
            if (!openQuietly) {
                emitEvent(PlayerEvent.Opened(command.media, tracks))
                readItemThumbnails()
            }
            command.reply.complete(Unit)
        } catch (preempted: OpenPreempted) {
            // The stop or the close is next in the mailbox, and it finds nothing half built.
            teardownSession()
            command.reply.completeExceptionally(preemptedByTeardown("open"))
        } catch (failure: Throwable) {
            // A cancellation that a source or a factory threw while the actor runs fails this open
            // and leaves the player usable (#589); only the actor's own ends it.
            throwIfOwnCancellation(failure)
            val error = classify(failure, command.media)
            teardownSession()
            if (absorb?.invoke(error) == true) return
            fail(error)
            // A picture still on screen belongs to the item before, which is no longer open.
            clearRendererPicture()
            command.reply.completeExceptionally(PlaybackException(error))
        }
    }

    /**
     * How far an open got before it threw. Read only by [classify], written only below, and safe
     * as a plain field because every write and the read all happen on the session actor.
     */
    private enum class OpenStage {
        Source,
        Decoders,
        Output,
        Assembly,
        ;

        fun describe(): String = when (this) {
            Source -> "opening the source"
            Decoders -> "creating its decoders"
            Output -> "building its audio output"
            Assembly -> "assembling the session"
        }
    }

    private var openStage: OpenStage = OpenStage.Source

    /**
     * The open sequence, in the order the design fixes.
     *
     * Open the backend session on the demux worker; choose the default tracks; create the decoders and
     * deselect a stream whose every candidate refuses; open the device and negotiate a format; then, and
     * only then, tell the source which streams to read. Opening fails only when nothing playable is left,
     * because a file with a video track this build cannot decode is still a file whose sound plays.
     */
    private suspend fun buildSession(
        item: MediaItem,
        videoChoice: StreamChoice,
        audioChoice: StreamChoice,
        subtitleChoice: StreamChoice,
        videoSelection: VideoDecoderSelection = if (forceBackendSoftwareForMedia) {
            VideoDecoderSelection.BackendSoftwareOnly
        } else {
            VideoDecoderSelection.Configured
        },
        /** Set for the gapless preload, which must not touch the player while another item plays. */
        pending: PendingBuild? = null,
        /** The item's external subtitle tracks, which an open weighs against the container's own (#514). */
        externalSubtitles: List<TrackInfo> = emptyList(),
        /**
         * Where a preloaded pass of an A-B loop starts (#467). The source is moved to the keyframe
         * at or before it before anything is read, inside the build so its rollback covers the move.
         */
        startUs: Long = 0L,
        /**
         * True when the preloaded next item starts where it asks to, at its clip's start moved on by
         * its start position (#456), in place of [startUs]. Moved like a pass's A.
         */
        startAtItem: Boolean = false,
        /**
         * The run of the item's ordered edition the session plays (#501), which [startUs] is a time
         * of: the next run for a pass that joins it, or the run that played for a rebuild. Ignored
         * with [startAtItem], and for media that plays plainly.
         */
        run: Int = 0,
        /**
         * The ordered edition the session plays, carried from the session it follows (#501), in
         * which case [item] is the file of [run], which may be a linked one. Null on an open, which
         * reads the edition from the source and searches for its linked files.
         */
        timeline: EditionTimeline? = null,
        /**
         * True for a session that follows one that plays its media plainly (#501), so that the
         * open's search for linked files is not made again.
         */
        plain: Boolean = false,
    ): OpenSession {
        val report: (PlaybackWarning) -> Unit = pending?.report ?: ::warn
        @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
        val itemVideoFilter = item.videoFilter
        fun stage(next: OpenStage) {
            if (pending == null) openStage = next
        }
        fun deselected(base: String): String = when {
            pending == null -> deselectionDetail(base)
            pending.failures.isEmpty() -> base
            else -> "$base (${pending.failures.joinToString("; ")})"
        }
        // The network resolver and the byte cache, both at the one place every open passes. The resolver
        // answers only for an item with a URI and no reader of its own; the cache wraps every
        // reader-fed open. On an open FAILURE a resolver-produced reader is the engine's to
        // close (the item's own reader stays the caller's, matching the backend's contract).
        stage(OpenStage.Source)
        // One reader per session, made HERE and owned here. The item carries a factory rather than
        // a live reader precisely because this line runs again for every rebuild: a track switch, a
        // decoder recovery, a loop and a queue returning to the same item all come back through it,
        // and the reader the previous session was given has been closed since.
        val suppliedIo = resolveReader(item, preemptible = pending == null)
        // A file still being written that nothing installed reads as it grows plays as it stands (#430).
        if (item.growth != null && suppliedIo == null) warn(io.github.yuroyami.kiteplayer.PlaybackWarning.GrowthUnavailable(item.label))
        // A reader that recovers from a dropped connection says so through the player's warnings.
        suppliedIo?.setWarningSink { warning -> report(warning) }
        if (item.growth != null) suppliedIo?.followGrowth()
        // Every byte the reader delivers is progress for the stall timeout, so a slow reader that
        // still delivers is never taken for a stalled one.
        val stallWatch = StallWatch(clock)
        val watchedIo = suppliedIo?.let { ProgressReportingMediaIo(it, stallWatch) }
        val cachingIo = if (watchedIo != null && config.network.ioCache.enabled) {
            CachingMediaIo(watchedIo, config.network.ioCache)
        } else {
            null
        }
        // What the backend will read through: the cache when there is one, the raw reader
        // otherwise. Handed over as a factory that answers with this one reader, because that is
        // what the item's own field is and the backend must not have two shapes to handle.
        val sessionIo = cachingIo ?: watchedIo
        val readItem = if (sessionIo == null) item else item.copy(io = { sessionIo })
        // The variant choice follows what the picture is drawn into, unless the item says (#447).
        val limits = limited(readItem.demux)
        val effectiveItem = readItem.copy(demux = if (limits.fit != null) limits else limits.copy(fit = outputFit()))
        val backendSession = try {
            // Only an open that reads through the engine's reader shows its progress, so only such
            // an open can stall. The backend's own protocols carry their own timeouts instead.
            val stallLimit = if (sessionIo != null) config.buffer.stallTimeout else Duration.INFINITE
            openBackendSession(effectiveItem, stallWatch, stallLimit, report, ownReader = item.io, preemptible = pending == null)
        } catch (failure: Throwable) {
            // Every reader on this path is the engine's, whoever supplied the factory, so an open
            // that never produced a session closes it here. The backend's own unwind may have got
            // there first, which is why MediaIo.close is documented to tolerate a second call.
            if (sessionIo != null) { val _ = runCatching { sessionIo.close() } }
            throw failure
        }
        // The reverse-order construction ledger. Every resource acquired below
        // registers its undo the moment it exists; any failure runs the ledger newest-first under
        // NonCancellable, so nothing half built survives. Ownership transfers to OpenSession only
        // at the successful return.
        val rollback = mutableListOf<suspend () -> Unit>()
        rollback += {
            joinSourceCalls()
            withContext(dispatchers.demux) { backendSession.close() }
        }
        try {
            // Backend degradations (hardware fallback, colour approximation) flow into the same
            // warning stream everything else uses, instead of a backend-private default.
            stage(OpenStage.Decoders)
            // Through warn(), not straight onto the flow: a backend degradation that went only to
            // the event flow was absent from the bounded history and therefore from every support
            // bundle, which is the one place a warning that happened before anyone collected can
            // still be read.
            backendSession.setWarningSink { warning -> report(warning) }
            val source = backendSession.source
            // In a multiplex every automatic choice comes from one channel, so one channel's
            // picture never plays with another's sound (#505).
            val program = chooseProgram(source.programs, source.streams, item.demux.program)
            val candidates = programCandidates(source.streams, source.programs, program)
            var builtTracks = source.toTracks().copy(selectedProgram = program?.number)
            // A linked file of an ordered edition plays under the main file's tracks, which the
            // player keeps listing (#501).
            val playsLinked = timeline?.isLinked(run) == true
            if (pending == null && !playsLinked) tracks = builtTracks

            val videoCandidate =
                resolveStreamChoice(videoChoice, source.streams, TrackKind.Video, report) {
                    candidates.firstOrNull { it.kind == TrackKind.Video && !it.isCoverArt }
                        // A file whose only picture is its cover art still has a picture worth showing, and the
                        // still-image rule is what keeps it from carrying the timeline.
                        ?: candidates.firstOrNull { it.kind == TrackKind.Video }
                }
            val audioCandidate =
                resolveStreamChoice(audioChoice, source.streams, TrackKind.Audio, report) {
                    pickAudio(candidates)
                }
            var preferredExternal: TrackId? = null
            // A caption track inside the picture is made again once the pictures are decoded, and
            // chosen then (#236), so the open selects no subtitle meanwhile and says nothing of it.
            val wantedCaptions = (subtitleChoice as? StreamChoice.At)?.index?.takeIf(::isCaptionTrack)
            val subtitleCandidate =
                resolveStreamChoice(if (wantedCaptions != null) StreamChoice.None else subtitleChoice, source.streams, TrackKind.Subtitle, report) {
                    val container = pickSubtitle(candidates, audioCandidate)
                    // An external file that matches the preferences better leaves the container's unselected,
                    // and the open selects the file once its track exists (#514).
                    val external = preferredExternalSubtitle(container, externalSubtitles, audioCandidate, config.subtitles)
                    if (external != null) {
                        preferredExternal = external.id
                        null
                    } else {
                        container
                    }
                }

            var videoStream = videoCandidate
            var audioStream = audioCandidate
            var subtitleStream = subtitleCandidate
            // The old path would decode this stream with the renderer's own decoder, which needs
            // the surface the current item holds, so a preload leaves that decoder for the swap.
            // Cover art decodes on the backend's decoders either way.
            val deferVideoDecoder = pending != null && videoStream != null && !videoStream.isCoverArt &&
                pendingRenderer?.videoDecoderFactories().orEmpty().isNotEmpty() &&
                rendererDecodes(videoSelection, config.hardwareDecode, source.seekable) &&
                rendererDecoderSkipped(backendSession, itemVideoFilter, videoStream) == null
            val selectedVideoDecoder = if (deferVideoDecoder) null else videoStream?.let {
                createVideoDecoder(
                    session = backendSession,
                    stream = it,
                    sourceSeekable = source.seekable,
                    selection = videoSelection,
                    itemFilter = itemVideoFilter,
                    pending = pending,
                )
            }
            val videoDecoder = selectedVideoDecoder?.decoder
            if (videoDecoder != null) {
                rollback += { withContext(dispatchers.videoDecode) { videoDecoder.close() } }
            }
            if (videoStream != null && videoDecoder == null && !deferVideoDecoder) {
                report(
                    PlaybackWarning.TrackDeselected(
                        TrackId(videoStream.index),
                        deselected("no decoder accepted this video stream"),
                    ),
                )
                videoStream = null
            }
            val audioDecoder = audioStream?.let { createAudioDecoder(backendSession, it, pending) }
            if (audioDecoder != null) {
                rollback += { withContext(dispatchers.audioDecode) { audioDecoder.close() } }
            }
            if (audioStream != null && audioDecoder == null) {
                report(
                    PlaybackWarning.TrackDeselected(
                        TrackId(audioStream.index),
                        deselected("no decoder accepted this audio stream"),
                    ),
                )
                audioStream = null
            }
            // A subtitle decoder that cannot open costs its track and not the file, as on a
            // switch.
            var subtitleRefusal = "no decoder accepted this subtitle stream"
            val subtitleDecoder = subtitleStream?.let { stream ->
                try {
                    backendSession.subtitleDecoders.firstNotNullOfOrNull { factory -> factory.create(stream) }
                } catch (failure: Throwable) {
                    throwIfOwnCancellation(failure)
                    subtitleRefusal = "the subtitle decoder could not be created${causeDetail(failure)}"
                    null
                }
            }
            if (subtitleDecoder != null) {
                rollback += { subtitleDecoder.close() }
            }
            if (subtitleStream != null && subtitleDecoder == null) {
                report(PlaybackWarning.TrackDeselected(TrackId(subtitleStream.index), subtitleRefusal))
                subtitleStream = null
            }
            if (videoStream == null && audioStream == null) {
                throw PlaybackException(
                    if (source.streams.isEmpty()) {
                        PlaybackError.NotMedia(item.uri, "the container declares no audio or video stream")
                    } else {
                        PlaybackError.NoPlayableStream(builtTracks.all)
                    },
                )
            }

            val renderer = AttachableRenderer().also {
                it.delegate = pendingRenderer
                // Any lane may publish, so the actor hears of it through its mailbox (#463).
                it.onOverlay = { commands.trySend(CoreCommand.OverlayReached()) }
                it.onHanded = { frame ->
                    framesHandedSinceAttach.incrementAndGet()
                    // A renderer reports HDR and says nothing when it ends, as after a change to a
                    // standard range variant, so the frames tell that half (#1507).
                    if (!frame.sourceIsHdr) reportDynamicRange(io.github.yuroyami.kiteplayer.VideoDynamicRange.Standard)
                }
            }
            val videoPlayback = videoStream?.let {
                VideoPlayback(
                    renderer = renderer,
                    clock = clock,
                    containerFrameRate = it.frameRate,
                    timestampsMayJump = source.timestampsMayJump,
                    queueCapacity = config.buffer.videoFrameQueue,
                    dropPolicy = config.frameDrop,
                )
            }
            // Seed the schedule with the display the renderer already knows, before first frame.
            videoPlayback?.vsyncIntervalNanos = pendingRenderer?.vsyncIntervalNanos()
            videoPlayback?.sampleCaptureMoment = ::captureMomentNow
            videoPlayback?.keepsShownStill = videoStream.isCoverArt || videoStream.isSparse
            if (videoPlayback != null) {
                rollback += { videoPlayback.close() }
                // Pre-start, so it applies immediately; the scheduler for this playback does not
                // exist yet, which is what makes the immediate path of the setter safe.
                videoPlayback.speed = effectiveSpeed
            }

            stage(OpenStage.Output)
            // Decided once per item, from the picture that plays: cover art is not a film (#446).
            val audioContent = item.audioContent.resolve(hasPicture = videoStream != null && !videoStream.isCoverArt)
            var sink: AudioSink? = null
            var audioPlayback: AudioPlayback? = null
            var negotiated: AudioFormat? = null
            // A preload opens no device: at the handoff it takes over the current item's.
            if (pending == null && audioStream != null && audioDecoder != null) {
                val createdSink = createAudioSink(audioContent)
                sink = createdSink
                // Generalized from AudioPlayback's
                // construction onward the playback owns the sink and its close covers both (it is
                // idempotent). The window between the sink's creation and that construction is one
                // non-suspending line, and the playback entry below covers everything after it,
                // including a throw from AudioPlayback.open itself, which used to leak the sink.
                val createdPlayback = newAudioPlayback(createdSink)
                audioPlayback = createdPlayback
                rollback += { createdPlayback.close() }
                // Before open: open() captures the wanted rate as the fresh path's epoch, so a
                // player already at 2x opens its next file at 2x rather than at 1x until a seek.
                createdPlayback.speed = effectiveSpeed
                createdPlayback.preservePitch = preservePitch
                negotiated = openOutput(createdPlayback, createdSink, audioDecoder)
                warnIfOutputModeRefused(createdSink)
                createdPlayback.volume = volume
                createdPlayback.setDuckLevel(duckLevel)
                createdPlayback.muted = muted
                createdPlayback.replayGain = replayGainFor(audioStream, source.metadata, item.replayGainDb)
                createdPlayback.balance = balance
                createdPlayback.stereoMode = stereoMode
                createdPlayback.nightMode = nightMode
                createdPlayback.dialogueLevelDb = dialogueLevelDb
                createdPlayback.pitchSemitones = pitchSemitones
                createdPlayback.equalizer = equalizer
                emitEvent(PlayerEvent.AudioFormatChanged(negotiated.sampleRate, negotiated.channels))
            }
            stage(OpenStage.Assembly)
            item.clip?.let { refuseClipPastTheEnd(it, clipCeilingUs(item, source), source.durationIsEstimate) }

            // The demux frontier can run seconds ahead of the presentation clock. A
            // stream enabled only at switch time would therefore begin at that frontier, not at
            // the picture the viewer is looking at. Keep bounded compressed caches for every
            // alternate audio/subtitle stream and decode only the selected lanes.
            val cachedAudioStreams = source.streams.filter { it.kind == TrackKind.Audio }
            val cachedSubtitleStreams = source.streams.filter { it.kind == TrackKind.Subtitle }
            // A sound that is a download of its own is read only while it is heard (#455). Its
            // queue is made all the same, empty, so a switch has somewhere to read it into.
            val unreadSounds = if (source.separateAudioRenditions) {
                cachedAudioStreams.map { it.index }.filter { it != audioStream?.index }.toSet()
            } else {
                emptySet()
            }
            // The picture is a download of its own too, so with the picture off it is not read
            // at all (#595), as long as a sound is left to read.
            val pictureUnread = !videoEnabled && source.separateAudioRenditions && audioStream != null
            val readStreams = buildSet {
                if (!pictureUnread) videoStream?.index?.let(::add)
                cachedAudioStreams.forEach { if (it.index !in unreadSounds) add(it.index) }
                cachedSubtitleStreams.forEach { add(it.index) }
            }
            // The ordered edition the item plays as a timeline, which decides where it starts (#501).
            val edition = timeline?.edition ?: chosenEdition(source.editions, item.demux.edition)
            val played = when {
                timeline != null -> timeline
                plain -> null
                else -> streamTimelineOf(item, source.streamRuns)
                    ?: editionTimelineWithLinks(item, source, edition, report, preemptible = pending == null)
            }
            // A stream in runs that plays as one open tells why the rest is not played (#706).
            if (timeline == null && !plain && played == null) streamRunsLeftOut(item, source)?.let(report)
            val start = if (startAtItem) itemStart(item, source, played, report) else null
            val readFromUs = if (start != null) start.fileUs ?: 0L else startUs
            withContext(dispatchers.demux) { source.selectStreams(readStreams) }
            // Bounded as the seek of a user's is (#591), and preempted by a stop or a close when
            // this build runs on the actor; the preload's runs off it and has no mailbox to read.
            if (readFromUs > 0L && source.seekable) boundedContainerSeek(source, Pts(readFromUs), preemptible = pending == null)

            builtTracks = builtTracks
                .withSelection(TrackKind.Video, videoStream?.let { TrackId(it.index) })
                .withSelection(TrackKind.Audio, audioStream?.let { TrackId(it.index) })
                .withSelection(TrackKind.Subtitle, subtitleStream?.let { TrackId(it.index) })
            // A linked file's own tracks are listed nowhere: the main file's stay (#501).
            if (!playsLinked) {
                if (pending == null) tracks = builtTracks else pending.tracks = builtTracks
            }
            videoStream?.visibleVideoSize?.let { size ->
                val event = PlayerEvent.VideoSizeChanged(size)
                if (pending == null) emitEvent(event) else pending.events += event
            }

            val softLimitUs = config.buffer.softTarget.inWholeMicroseconds
            // A queue starts at the initial generation, and a rebuild starts at whatever epoch the
            // player has reached. Aligning them here is what stops the demuxer's very first packet
            // from being rejected as stale, which would leave the new session with nothing. A rebuild
            // realigns the rest of itself afterwards: the recovery reopen and the track change both
            // flush their decoders into the epoch before the workers start.
            val videoQueue = videoStream?.let {
                PacketQueue(it.index, softLimitUs).also { queue -> queue.flushTo(requestedEpoch) }
            }
            val audioQueues = cachedAudioStreams.associate { stream ->
                stream.index to PacketQueue(stream.index, softLimitUs).also { queue ->
                    queue.flushTo(requestedEpoch)
                }
            }
            val subtitleQueues = cachedSubtitleStreams.associate { stream ->
                stream.index to PacketQueue(stream.index, softLimitUs).also { queue ->
                    queue.flushTo(requestedEpoch)
                }
            }
            val audioQueue = audioStream?.let { audioQueues[it.index] }
            val subtitleQueue = subtitleStream?.let { subtitleQueues[it.index] }
            val audioLane = if (audioStream != null && audioDecoder != null && audioQueue != null) {
                AudioLane(audioStream, audioDecoder, audioQueue)
            } else {
                null
            }
            return OpenSession(
                readStreams = readStreams,
                unreadSounds = unreadSounds,
                preferredExternalSubtitle = preferredExternal,
                audioContent = audioContent,
                token = pending?.token ?: nextSessionToken++,
                backendSession = backendSession,
                reportsTo = report,
                source = source,
                videoFilter = itemVideoFilter,
                itemGainDb = item.replayGainDb,
                videoStream = videoStream,
                videoDecoder = if (videoStream == null) null else videoDecoder,
                videoDecoderOrigin = if (videoStream == null) null else selectedVideoDecoder?.origin,
                videoDecoderName = if (videoStream == null) null else selectedVideoDecoder?.name,
                videoDecodersPassedOver = selectedVideoDecoder?.passedOver.orEmpty(),
                coupledRenderer = if (videoStream != null && selectedVideoDecoder?.origin == VideoDecoderOrigin.Renderer) {
                    pendingRenderer
                } else {
                    null
                },
                videoQueue = videoQueue,
                audioLane = audioLane,
                audioQueues = audioQueues,
                subtitleStream = subtitleStream,
                subtitleDecoder = if (subtitleStream == null) null else subtitleDecoder,
                subtitleQueue = subtitleQueue,
                subtitleQueues = subtitleQueues,
                video = videoPlayback,
                audio = audioPlayback,
                sink = sink,
                renderer = renderer,
                negotiatedFormat = negotiated,
                cachingIo = cachingIo,
                relatedTraffic = watchedIo?.related,
                stallWatch = stallWatch,
                decoderWatch = DecoderWatch(config.buffer.decoderTimeout, clock),
                networkIo = suppliedIo,
                overlayGeneration = overlayGenerations,
            ).also { built ->
                built.applyClip(item)
                // A live stream's time counts from its window's start at the item's first open (#677).
                source.liveWindow?.takeIf { timeline == null }?.let { window ->
                    val origin = (if (pending == null) liveOriginUs else pending.liveOriginUs) ?: window.start.inWholeMicroseconds
                    if (pending == null) liveOriginUs = origin
                    built.liveOriginUs = origin
                }
                // A live run opened by its key may list no other run yet (#706).
                built.openedKey = source.streamRuns?.let { it.runs[it.playing].key } ?: item.demux.streamRun?.takeIf { timeline?.growing == true }
                built.edition = edition
                built.mediaEditions = played?.editions ?: mediaEditionsOf(source)
                // An edition the item asks for plays its own chapters as marks when it plays plainly.
                if (played == null && item.demux.edition != null && edition != null) {
                    built.editionChapters = source.editions[edition].chapters
                }
                // The item's tags are the main file's, whichever file of its edition plays (#501).
                if (playsLinked && played != null) built.shownTags = played.metadata
                built.timeline = played
                // A stream timeline made by this open starts at the run the open plays (#706).
                val firstRun = when {
                    start != null -> start.run
                    timeline == null && played != null && played.edition == null -> source.streamRuns?.playing ?: run
                    else -> run
                }
                if (played != null) built.applyRun(firstRun.coerceIn(played.runs.indices))
                built.wantedCaptions = wantedCaptions
                built.startUs = readFromUs
                // What the device was opened for, which a gapless handoff compares the next item against.
                built.deviceRequest = if (audioPlayback != null) audioDecoder?.outputFormat else null
                built.videoDecoderDeferred = deferVideoDecoder && videoStream != null
                built.rendererDecodersAsked = videoStream != null && selectedVideoDecoder?.rendererAsked == true
            }
        } catch (failure: Throwable) {
            // Newest-first, under NonCancellable: a cancelled open must still release everything
            // it acquired, and each undo is isolated so one refusal cannot leak the rest.
            withContext(NonCancellable) {
                for (undo in rollback.asReversed()) {
                    val _ = runCatching { undo() }
                }
            }
            throw failure
        }
    }

    private enum class VideoDecoderSelection { Configured, BackendSoftwareOnly }

    private data class SelectedVideoDecoder(
        val decoder: VideoDecoder,
        val origin: VideoDecoderOrigin,
        /** Whether an attached renderer's own factories were tried before this one was chosen. */
        val rendererAsked: Boolean,
        /** The factory's name, which the diagnostics dump gives (#642). */
        val name: String,
        /** Each decoder asked before this one that gave a reason not to take the stream (#1409). */
        val passedOver: List<String>,
    )

    /**
     * Why each decoder candidate refused the last stream it was offered, for the deselection
     * warning. Actor-confined, overwritten per create attempt. runCatching+getOrNull here used to
     * swallow cancellation and every diagnostic.
     */
    private var decoderCandidateFailures: List<String> = emptyList()

    private suspend fun createVideoDecoder(
        session: BackendSession,
        stream: PlayerStreamInfo,
        sourceSeekable: Boolean,
        selection: VideoDecoderSelection,
        /** The item's own video filter, which the backend's decoders apply and a renderer's do not. */
        itemFilter: String?,
        pending: PendingBuild? = null,
    ): SelectedVideoDecoder? {
        if (stream.kind != TrackKind.Video) return null
        // A stereo 3D picture is cut to one eye as each frame leaves its decoder, so every renderer
        // shows that eye with no work of its own (#697).
        @Suppress("NAME_SHADOWING")
        val stream = stream.forDecoding(stereo3dMode, pendingRenderer?.drawsAnaglyph == true)
            .withLargestVariant(session.source)
        val failures = pending?.failures ?: mutableListOf<String>().also { decoderCandidateFailures = it }
        failures.clear()
        val report = pending?.report ?: ::warn

        val policy = when (selection) {
            VideoDecoderSelection.Configured -> config.hardwareDecode
            VideoDecoderSelection.BackendSoftwareOnly -> HwdecPolicy.Off
        }
        // A filter or the deinterlacer runs on the software frames of the backend's own decoders,
        // and a renderer's decoder knows nothing of either, so a stream that needs one never goes
        // there, and under Require, which asks for hardware, it gets no decoder at all (#609).
        val filtered = softwareFramesNeeded(itemFilter, stream)
        if (filtered != null && policy == HwdecPolicy.Require) {
            failures += "$filtered, and HwdecPolicy.Require asks for hardware"
            report(PlaybackWarning.HardwareDecodeUnavailable(stream.codec, filtered))
            return null
        }
        // A preload never takes a renderer's own decoder: that decoder needs the renderer's
        // surface, which the current item holds until the swap. buildSession refuses a preload
        // that would need one.
        val rendererEligible = pending == null && rendererDecodes(selection, policy, sourceSeekable)
        val offered = if (rendererEligible) pendingRenderer?.videoDecoderFactories().orEmpty() else emptyList()
        // The backend's own decoder settings, such as a profile's, reach only its own decoders, which
        // may still decode in hardware, so they skip the renderer's decoder and refuse nothing (#609).
        val skipped = filtered ?: session.ownVideoDecodersReason
        if (skipped != null && offered.isNotEmpty()) {
            report(
                PlaybackWarning.HardwareDecodeUnavailable(
                    stream.codec,
                    "$skipped, so the renderer's own decoder (${offered.joinToString { it.name }}) is not used",
                ),
            )
        }
        val rendererFactories = if (skipped == null) offered else emptyList()
        val rendererAsked = rendererFactories.isNotEmpty()
        for (factory in rendererFactories) {
            val decoder = tryCreateVideoDecoder(factory, stream, policy, failures)
            if (decoder != null && !passOverUnshowable(factory, decoder, failures)) {
                return SelectedVideoDecoder(decoder, VideoDecoderOrigin.Renderer, rendererAsked, factory.name, failures.toList())
            }
            // A list of Prefer can name a kind of the backend's alone, which is no refusal to report.
            if (policy !is HwdecPolicy.Prefer) warnAboutRefusedHardwareCandidate(factory, stream, policy, report)
        }

        for (factory in session.videoDecoders) {
            val decoder = tryCreateVideoDecoder(factory, stream, policy, failures) ?: run {
                warnAboutRefusedHardwareCandidate(factory, stream, policy, report)
                continue
            }
            if (passOverUnshowable(factory, decoder, failures)) continue
            if (selection == VideoDecoderSelection.BackendSoftwareOnly && decoder.hardware != HwdecStatus.Software) {
                val reported = decoder.hardware
                try {
                    // This candidate is already owned but has not reached buildSession's rollback
                    // ledger. Cancellation must not strand it in that gap.
                    withContext(NonCancellable + dispatchers.videoDecode) { decoder.close() }
                } catch (failure: Throwable) {
                    failures += "${factory.name}: ignored Off and reported $reported; close failed: " +
                        (failure.message ?: failure::class.simpleName)
                    continue
                }
                failures += "${factory.name}: ignored Off and reported $reported"
                continue
            }
            shareDolbyVisionComposition(decoder, stream)
            return SelectedVideoDecoder(decoder, VideoDecoderOrigin.Backend, rendererAsked, factory.name, failures.toList())
        }
        return null
    }

    /** The stream with the size of the largest variant it can move to in the same decoder (#1411). */
    private fun PlayerStreamInfo.withLargestVariant(source: PlayerMediaSource): PlayerStreamInfo {
        val own = videoSize ?: return this
        val largest = source.variants
            .filter { source.decodesVariant(it.index) }
            .mapNotNull { variant -> VideoSize(variant.width ?: return@mapNotNull null, variant.height ?: return@mapNotNull null) }
            .maxByOrNull { it.width.toLong() * it.height }
            ?.takeIf { it.width.toLong() * it.height > own.width.toLong() * own.height }
            ?: return this
        return copy(largestVideoSize = largest)
    }

    /**
     * Leaves the composition of a Dolby Vision profile 5 frame to the renderer when it composes in
     * its shader (#459), which saves the CPU composition of every frame. A decoder that throws here
     * keeps composing, which is always correct.
     */
    private fun shareDolbyVisionComposition(decoder: VideoDecoder, stream: PlayerStreamInfo) {
        if (stream.dolbyVision?.baseLayerPlaysAlone != false) return
        if (pendingRenderer?.composesDolbyVision != true) return
        try {
            decoder.composeDolbyVision(false)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
        }
    }

    /**
     * Closes [decoder] and answers true when it declares frames the attached renderer cannot show,
     * so the next candidate is tried before anything plays (#102). With no renderer attached, or a
     * decoder that cannot say, nothing is checked and the first frame stays the backstop.
     */
    private suspend fun passOverUnshowable(
        factory: VideoDecoderFactory,
        decoder: VideoDecoder,
        failures: MutableList<String>,
    ): Boolean {
        val renderer = pendingRenderer ?: return false
        val shape = decoder.output ?: return false
        if (renderer.accepts(shape)) return false
        try {
            // Owned but not yet in the build's rollback ledger, as for an ignored Off above.
            withContext(NonCancellable + dispatchers.videoDecode) { decoder.close() }
        } catch (failure: Throwable) {
            failures += "${factory.name}: makes $shape frames, and closing it failed: " +
                (failure.message ?: failure::class.simpleName)
            return true
        }
        failures += "${factory.name}: makes $shape frames, which the attached renderer cannot show"
        return true
    }

    /**
     * Why [renderer] cannot replace the attached one, or null when it can. Only a running decoder
     * that declares its frames is checked. A decoder coupled to the renderer being replaced is
     * left to the rebuild that follows the swap, because its frames change with the renderer.
     */
    private fun attachRefusal(renderer: VideoRenderer): PlaybackError.RendererIncompatible? {
        val active = session ?: return null
        val decoder = active.videoDecoder ?: return null
        if (active.videoDecoderOrigin == VideoDecoderOrigin.Renderer && active.coupledRenderer !== renderer) return null
        val shape = decoder.output ?: return null
        if (renderer.accepts(shape)) return null
        return PlaybackError.RendererIncompatible(typeName(renderer) ?: "renderer", shape)
    }

    private suspend fun tryCreateVideoDecoder(
        factory: VideoDecoderFactory,
        stream: PlayerStreamInfo,
        policy: HwdecPolicy,
        failures: MutableList<String>,
    ): VideoDecoder? = acquireAcrossContext(
        context = dispatchers.videoDecode,
        acquire = {
            try {
                factory.create(stream, policy, config.deinterlace)
            } catch (failure: Throwable) {
                throwIfOwnCancellation(failure)
                failures += "${factory.name}: ${failure.message ?: failure::class.simpleName}"
                null
            }
        },
        closeAbandoned = { it.close() },
    )

    /**
     * Why [stream]'s frames must pass a filter, which runs on the software frames of the backend's
     * own decoders, or null when they need none: the item's [itemFilter], or the deinterlacer the
     * policy asks for. The same reasons the FFmpeg backend gives when its own hardware route stands
     * down, decided here so a renderer's decoder, which applies neither, is never handed such a
     * stream (#609).
     */
    private fun softwareFramesNeeded(itemFilter: String?, stream: PlayerStreamInfo): String? = when {
        itemFilter != null -> "a video filter is attached and filters run on software frames"
        config.deinterlace == io.github.yuroyami.kiteplayer.DeinterlacePolicy.Always ||
            (config.deinterlace == io.github.yuroyami.kiteplayer.DeinterlacePolicy.Auto && stream.fieldOrder.isInterlaced) ->
            "the stream is deinterlaced, and the deinterlacer runs on software frames"
        else -> null
    }

    /**
     * Why [stream] must not decode on a renderer's own decoder, or null when it may: a filter that
     * [softwareFramesNeeded] names, or a decoder setting that only [session]'s own decoders apply (#609).
     */
    private fun rendererDecoderSkipped(session: BackendSession, itemFilter: String?, stream: PlayerStreamInfo): String? =
        softwareFramesNeeded(itemFilter, stream) ?: session.ownVideoDecodersReason

    /** True when the configured policy would try the attached renderer's own decoders first. */
    private fun rendererDecodes(selection: VideoDecoderSelection, policy: HwdecPolicy, sourceSeekable: Boolean): Boolean =
        selection == VideoDecoderSelection.Configured && when (policy) {
            HwdecPolicy.Auto -> sourceSeekable
            // Neither goes on in software when the decoder fails, so neither needs to open again there.
            // The factory reads the list of Prefer and answers for its own kind (#1412).
            HwdecPolicy.Require, is HwdecPolicy.Prefer -> true
            HwdecPolicy.Off -> false
        }

    private fun warnAboutRefusedHardwareCandidate(
        factory: VideoDecoderFactory,
        stream: PlayerStreamInfo,
        policy: HwdecPolicy,
        report: (PlaybackWarning) -> Unit = ::warn,
    ) {
        // Named as a hardware problem only when hardware was actually asked for. A factory refusing a
        // stream it cannot decode has nothing to do with hardware, and the caller already learns about
        // that from the TrackDeselected warning and the failed open, each carrying the real reason.
        val askedForHardware = policy is HwdecPolicy.Require || policy is HwdecPolicy.Prefer
        if (askedForHardware) {
            report(PlaybackWarning.HardwareDecodeUnavailable(stream.codec, "${factory.name} refused the stream"))
        }
    }

    private suspend fun createAudioDecoder(
        session: BackendSession,
        stream: PlayerStreamInfo,
        pending: PendingBuild? = null,
        /** Why [stream] must not pass through to a receiver, or null when the plan decides (#1148). */
        decodeBecause: String? = null,
    ): AudioDecoder? {
        if (stream.kind != TrackKind.Audio) return null
        val failures = pending?.failures ?: mutableListOf<String>().also { decoderCandidateFailures = it }
        failures.clear()
        if (decodeBecause != null) {
            passthroughRefusal = decodeBecause
        } else {
            passthroughDecoderFor(stream) { createDecodingDecoder(session, stream, failures) }?.let { return it }
        }
        return createDecodingDecoder(session, stream, failures)
    }

    /** The first of [session]'s decoders that takes [stream]. Each refusal goes into [failures]. */
    private suspend fun createDecodingDecoder(
        session: BackendSession,
        stream: PlayerStreamInfo,
        failures: MutableList<String>,
    ): AudioDecoder? {
        for (factory in session.audioDecoders) {
            val decoder = acquireAcrossContext(
                context = dispatchers.audioDecode,
                acquire = {
                    try {
                        factory.create(stream)
                    } catch (failure: Throwable) {
                        throwIfOwnCancellation(failure)
                        failures += "${factory.name}: ${failure.message ?: failure::class.simpleName}"
                        null
                    }
                },
                closeAbandoned = { it.close() },
            )
            if (decoder != null) return decoder
        }
        return null
    }

    /**
     * A stand-in decoder that hands [stream]'s packets to a receiver undecoded, when the config asks
     * for passthrough and the output takes the format (#180). Null decodes the track, and the reason
     * goes into [passthroughRefusal] for the warning the open gives. The sink that will play answers
     * whether the output takes the format, before any decoder or device exists, and is kept for the
     * open in [probedSink].
     */
    private suspend fun passthroughDecoderFor(stream: PlayerStreamInfo, decoding: suspend () -> AudioDecoder?): AudioDecoder? {
        passthroughRefusal = null
        if (audioSettings.outputMode != AudioOutputMode.Passthrough) return null
        val rate = stream.sampleRate ?: 0
        val channels = stream.channels ?: 0
        if (rate <= 0 || channels <= 0) {
            passthroughRefusal = "the ${stream.codec} track states no sample rate or channel count"
            return null
        }
        // Only a codec a receiver can take is worth a sink.
        val probe = if (encodingOf(stream.codec, stream.codecProfile) == null) {
            null
        } else {
            probedSink ?: runCatching { audioSinks.create() }.getOrNull()?.also { probedSink = it }
        }
        val plan = planPassthrough(
            mode = AudioOutputMode.Passthrough,
            config = audioSettings.passthrough,
            speed = speed,
            codec = stream.codec,
            profile = stream.codecProfile,
            sampleRate = rate,
            channels = channels,
            bitrate = stream.bitrate ?: 0L,
            supports = { format ->
                (probe as? PassthroughAudioSink)?.let { runCatching { it.supportsPassthrough(format) }.getOrDefault(false) } == true
            },
        )
        return when (plan) {
            is PassthroughPlan.Pass -> PassthroughDecoder(plan.format, plan.coreOnly, decoding)
            is PassthroughPlan.Decode -> {
                passthroughRefusal = plan.reason
                null
            }
        }
    }

    /** Why the last audio track was decoded although passthrough was asked for, or null (#180). */
    private var passthroughRefusal: String? = null

    /** The sink [passthroughDecoderFor] asked, which the next [createAudioSink] hands out (#180). */
    private var probedSink: AudioSink? = null

    /** The device a caller waits for, until an output plays on it or refuses (#1182). Actor only. */
    private var deviceChange: DeviceChange? = null

    private class DeviceChange(val id: String?, val reply: CompletableDeferred<Unit>)

    /** Makes the sinks of the chosen device, or of the backend's own (#1182). */
    private val audioSinks: AudioSinkFactory
        get() = audioSettings.outputDeviceId?.let { id -> output.audioDevices?.sinkFor(id) } ?: output.audioSink

    /** See `KitePlayer.audioOutputDevices`. */
    val audioOutputDevices: Flow<List<AudioOutputDevice>> get() = output.audioDevices?.changes ?: flowOf(emptyList())

    /** See `KitePlayer.setAudioOutputDevice`. */
    suspend fun setAudioOutputDevice(id: String?) {
        if (id != null) {
            val devices = output.audioDevices
                ?: throw PlaybackException(PlaybackError.AudioDeviceUnavailable(id, "this platform does not let an app choose the output device"))
            // Asked before the change, so that a device that is gone changes nothing, open or not.
            if (withContext(Dispatchers.Default) { devices.list() }.none { it.id == id }) {
                throw PlaybackException(PlaybackError.AudioDeviceUnavailable(id, "no output device has this id now"))
            }
        }
        val reply = CompletableDeferred<Unit>()
        post(CoreCommand.SetAudioOutputDevice(id, reply))
        reply.await()
    }

    /** Tells the app that a memento's device is gone (#1182). */
    fun warnDeviceNotRestored(error: PlaybackError) {
        warn(PlaybackWarning.AudioDeviceChanged("the saved output device is not used: ${error.message}"))
    }

    /** Ends the wait of a device change, with [failure] when the old device plays on. */
    private fun endDeviceChange(failure: Throwable? = null) {
        val change = deviceChange ?: return
        deviceChange = null
        if (failure == null) change.reply.complete(Unit) else change.reply.completeExceptionally(failure)
    }

    /**
     * Transfers an acquired resource across a dispatcher boundary without a prompt-cancellation gap.
     *
     * [withContext] may finish [acquire] and then discard its result when the caller is cancelled
     * before resumption. The worker therefore records local ownership before returning. Ownership is
     * cleared only after the actor has received the value; otherwise cleanup runs on the resource's
     * own context under [NonCancellable].
     */
    private suspend fun <T : Any> acquireAcrossContext(
        context: CoroutineContext,
        acquire: suspend () -> T?,
        closeAbandoned: suspend (T) -> Unit,
    ): T? {
        var locallyOwned: T? = null
        var primaryFailure: Throwable? = null
        try {
            val acquired = withContext(context) {
                acquire().also { locallyOwned = it }
            }
            locallyOwned = null
            return acquired
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val abandoned = locallyOwned
            if (abandoned != null) {
                try {
                    withContext(context + NonCancellable) { closeAbandoned(abandoned) }
                } catch (closeFailure: Throwable) {
                    val primary = primaryFailure
                    if (primary != null) primary.addSuppressed(closeFailure) else throw closeFailure
                }
            }
        }
    }

    /**
     * A stop or a close cancelled a backend open before it returned. Each caller of [buildSession]
     * answers it the way it answers any other preemption.
     */
    private class OpenPreempted : Exception("a stop or a close preempted the backend open")

    /**
     * Calls into a source that outlived their grace time, a container seek or a live resume that
     * ignored its interrupt (#711). They run in jobs of their own, outside the session's, so the
     * release did not wait for them and a seek still inside the backend could run while its source
     * closed. The actor adds to it. [joinSourceCalls] also runs on the release lane, in a session's
     * release, and the actor waits for that release only up to its deadline.
     */
    private val sourceCalls = mutableListOf<Job>()

    /** Keeps [call] for [joinSourceCalls] when it is still running after the caller gave up on it. */
    private fun keepIfRunning(call: Job) {
        sourceCalls.removeAll { !it.isActive }
        if (call.isActive) sourceCalls += call
    }

    /**
     * Waits, up to [SOURCE_CALL_JOIN], for every call [keepIfRunning] kept, before a source closes. A
     * call that ignores its interrupt for longer is left, and the close goes ahead, rather than a
     * release that never ends.
     */
    private suspend fun joinSourceCalls() {
        sourceCalls.removeAll { !it.isActive }
        if (sourceCalls.isEmpty()) return
        withContext(NonCancellable) {
            withTimeoutOrNull(SOURCE_CALL_JOIN) { sourceCalls.toList().forEach { it.join() } }
        }
        sourceCalls.removeAll { !it.isActive }
    }

    /** Why [boundedSourceCall] came back. */
    private enum class SourceCallEnd {
        /** The call returned by itself, well or not. */
        Returned,

        /** A stop or a close came first, and the source was interrupted for good. */
        Stopped,

        /** A newer seek came first, or the limit passed, and the source reads again after a seek. */
        Cut,

        /** The limit passed, and the source was interrupted for good. */
        Interrupted,
    }

    private class SourceCall(val end: SourceCallEnd, val outcome: Result<*>)

    /**
     * Runs one long native [call] of [source], a seek or a resume, on the demux lane, while the
     * actor goes on looking at its mailbox (#591, #1152). It ends early
     *
     * - for a stop or a close that waits, when [preemptible], by interrupting the source,
     * - for a newer seek, once [givesWay] says so and when the source can read again after a cut,
     * - at [SEEK_NATIVE_DEADLINE], with a cut when there is a [givesWay] and the source can read again
     *   after one, and with the interrupt otherwise.
     *
     * Either way the call has [SEEK_INTERRUPT_GRACE] to return, and a cut it ignores becomes the
     * interrupt. A source that cannot interrupt is waited for, because the demux lane is the call's
     * until it returns. The three callers had a wait each, and only one of them saw a stop.
     */
    private suspend fun boundedSourceCall(
        source: PlayerMediaSource,
        preemptible: Boolean,
        givesWay: (() -> Boolean)?,
        call: suspend () -> Any?,
    ): SourceCall {
        val running = scope.async(dispatchers.demux) { runCatching { call() } }
        val cuttable = givesWay != null && source.recoversFromCancel
        var waited = Duration.ZERO
        var stopped = false
        while (true) {
            withTimeoutOrNull(SEEK_POLL) { running.await() }?.let { return SourceCall(SourceCallEnd.Returned, it) }
            stopped = preemptible && preempted()
            if (stopped || (cuttable && givesWay())) break
            waited += SEEK_POLL
            if (waited >= SEEK_NATIVE_DEADLINE) break
        }
        if (cuttable && !stopped) {
            val _ = runCatching { source.cancelRead() }
            val outcome = withTimeoutOrNull(SEEK_INTERRUPT_GRACE) { running.await() }
            if (outcome != null) {
                // One that got through before the cut reached it left the source where it was asked to go.
                val through = outcome.isSuccess && source.readState == ReadState.Ready
                return SourceCall(if (through) SourceCallEnd.Returned else SourceCallEnd.Cut, outcome)
            }
        }
        val outcome = if (!source.interrupt()) {
            running.await()
        } else {
            withTimeoutOrNull(SEEK_INTERRUPT_GRACE) { running.await() }
                ?: Result.failure(IllegalStateException("the interrupted call did not return within $SEEK_INTERRUPT_GRACE"))
        }
        keepIfRunning(running)
        return SourceCall(if (stopped) SourceCallEnd.Stopped else SourceCallEnd.Interrupted, outcome)
    }

    /**
     * Moves [source] to the keyframe at or before [target], as a user's seek does (#591): under
     * [SEEK_NATIVE_DEADLINE], and, when [preemptible], given up for a stop or a close waiting in the
     * mailbox. See [boundedSourceCall].
     *
     * @throws OpenPreempted when a stop or a close came first.
     * @throws PlaybackException with [PlaybackError.SourceUnavailable] when the seek did not finish
     *         in time, or failed. A key that the item lacks stays [PlaybackError.DrmKeyMissing].
     */
    private suspend fun boundedContainerSeek(source: PlayerMediaSource, target: Pts, preemptible: Boolean) {
        val seek = boundedSourceCall(source, preemptible, givesWay = null) { source.seekToKeyframe(target) }
        if (seek.end == SourceCallEnd.Stopped) throw OpenPreempted()
        val failure = seek.outcome.exceptionOrNull() ?: when (seek.end) {
            SourceCallEnd.Returned -> return
            else -> IllegalStateException("the container seek did not finish within $SEEK_NATIVE_DEADLINE")
        }
        if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
        if (failure is PlaybackException && failure.error is PlaybackError.DrmKeyMissing) throw failure
        throw PlaybackException(
            PlaybackError.SourceUnavailable(media?.uri ?: "", failure, "the container seek did not complete: ${failure.message}"),
        )
    }

    /**
     * [resolveMediaIo] as a job that this actor can cancel, the way [openBackendSession] runs the
     * backend open (#398).
     *
     * The resolve is the item's own reader factory, a configured resolver or the automatic network
     * provider, and the network reader asks the server for its first bytes before it returns. Run
     * inline, a server that took the connection and stayed silent held every stop and close behind
     * it until the reader's read timeout, ten seconds by default, so a cancelled open stayed Opening
     * that long. The actor now reads its mailbox while it waits, and a stop or a close cancels the
     * resolve. A reader the resolve made anyway is closed here.
     *
     * The resolve stays on this actor's own dispatcher, where it always ran, and a gapless preload,
     * which must not answer the player's mailbox, still resolves inline.
     *
     * @throws OpenPreempted when a stop or a close cancelled the resolve.
     */
    private suspend fun resolveReader(item: MediaItem, preemptible: Boolean): MediaIo? {
        if (!preemptible) return resolveMediaIo(item, config.network, openContext(item))
        var outcome: Result<MediaIo?>? = null
        var abandoned = false
        try {
            supervisorScope {
                val resolving = launch {
                    outcome = try {
                        Result.success(resolveMediaIo(item, config.network, openContext(item)))
                    } catch (failure: Throwable) {
                        Result.failure(failure)
                    }
                }
                while (!resolving.isCompleted) {
                    if (!abandoned && preempted()) {
                        abandoned = true
                        resolving.cancel()
                    }
                    // Woken by the resolve's end, or by the poll that reads the mailbox again.
                    withTimeoutOrNull(WORKER_POLL) { resolving.join() }
                }
            }
        } finally {
            val made = outcome?.getOrNull()
            if (made != null && (abandoned || !currentCoroutineContext().isActive)) { val _ = runCatching { made.close() } }
        }
        if (abandoned) throw OpenPreempted()
        val result = outcome ?: error("the reader's resolve ended without an answer")
        val failure = result.exceptionOrNull() ?: return result.getOrThrow()
        // As in openBackendSession: a cancellation this actor did not ask for is a failed resolve,
        // not the actor's own cancellation.
        if (failure is CancellationException) throw IllegalStateException("the reader's resolve was cancelled", failure)
        throw failure
    }

    /**
     * Opens the backend session on the demux lane, as a job that this actor can cancel.
     *
     * The open used to run inline, so a stop or a close waited behind an open that hung. The actor
     * now reads its mailbox while it waits. A stop or a close cancels the open, and so does
     * [stallLimit] when the open waits that long for the engine's reader without a byte. A backend
     * whose open blocks a thread has to let that cancellation reach its read, as the FFmpeg
     * backend's blocking bridge does.
     *
     * After a cancel the actor still waits for the open to end. The demux lane and the reader belong
     * to the open until it returns, and a close under a read is the one thing a blocking bridge must
     * never meet. A session that the open built anyway is closed here.
     *
     * The item's external audio inputs open in the same job, after the media (#392). Each gets a
     * reader by the item's own rule, which tells [watch] of its bytes and [report] of its warnings.
     *
     * @throws OpenPreempted when a stop or a close cancelled the open.
     * @throws PlaybackException with [PlaybackError.SourceStalled] when the open stalled.
     */
    private suspend fun openBackendSession(
        item: MediaItem,
        watch: StallWatch,
        stallLimit: Duration,
        report: (PlaybackWarning) -> Unit,
        /** The application's own reader of [item], which serves the entries of a list of streams too (#1312). */
        ownReader: io.github.yuroyami.kiteplayer.MediaIoFactory?,
        preemptible: Boolean = true,
    ): BackendSession {
        var outcome: Result<BackendSession>? = null
        var abandoned: Throwable? = null
        try {
            supervisorScope {
                watch.begin()
                val opening = launch(dispatchers.demux) {
                    outcome = try {
                        Result.success(
                            openWithExternalAudio(
                                backend, item, openContext(item),
                                StreamListRules(ownReader, config.subtitles.fallbackEncoding),
                            ) { input ->
                                resolveMediaIo(input, config.network, openContext(input))?.let { reader ->
                                    reader.setWarningSink { warning -> report(warning) }
                                    ProgressReportingMediaIo(reader, watch)
                                }
                            },
                        )
                    } catch (failure: Throwable) {
                        Result.failure(failure)
                    }
                }
                try {
                    while (!opening.isCompleted) {
                        if (abandoned == null) {
                            val stalledFor = watch.stalledFor() ?: Duration.ZERO
                            abandoned = when {
                                preemptible && preempted() -> OpenPreempted()
                                stalledFor >= stallLimit ->
                                    PlaybackException(PlaybackError.SourceStalled(item.uri, stalledFor))
                                else -> null
                            }
                            if (abandoned != null) opening.cancel()
                        }
                        // Woken by the open's end, or by the poll that reads the mailbox again.
                        withTimeoutOrNull(WORKER_POLL) { opening.join() }
                    }
                } finally {
                    watch.end()
                }
            }
        } finally {
            val built = outcome?.getOrNull()
            if (built != null && (abandoned != null || !currentCoroutineContext().isActive)) {
                withContext(dispatchers.demux + NonCancellable) { runCatching { built.close() } }
            }
        }
        abandoned?.let { throw it }
        val result = outcome ?: error("the backend open ended without an answer")
        val failure = result.exceptionOrNull() ?: return result.getOrThrow()
        // A cancellation that this actor did not ask for is a failed open. Rethrown as it is, the
        // loop would take it for the actor's own cancellation and stop.
        if (failure is CancellationException) throw IllegalStateException("the backend open was cancelled", failure)
        throw failure
    }

    /** The deselection detail: the plain sentence plus whatever each candidate actually said. */
    private fun deselectionDetail(base: String): String =
        if (decoderCandidateFailures.isEmpty()) base
        else "$base (${decoderCandidateFailures.joinToString("; ")})"

    private fun choiceFor(change: CoreCommand.SelectTrack, kind: TrackKind, current: Int?): StreamChoice = when {
        change.kind == kind -> change.track?.let { StreamChoice.At(it.value) } ?: StreamChoice.None
        current != null -> StreamChoice.At(current)
        else -> StreamChoice.None
    }

    private fun StreamChoice.selectedIndex(): Int? = (this as? StreamChoice.At)?.index

    /**
     * The automatic subtitle choice, per SubtitleConfig and the container's dispositions:
     * an accessibility track in a preferred language wins, then any preferred-language track
     * (default-flagged first), then, when the audio is not in a preferred language and the
     * config allows it, a forced track. No preference means no automatic subtitles.
     */
    private fun pickSubtitle(
        streams: List<PlayerStreamInfo>,
        audio: PlayerStreamInfo?,
    ): PlayerStreamInfo? = pickSubtitleStream(streams, audio, config.subtitles)

    private fun pickAudio(streams: List<PlayerStreamInfo>): PlayerStreamInfo? =
        pickAudioStream(
            streams,
            config.audio.preferredLanguages,
            outputChannels = if (config.audio.matchOutputChannels) {
                runCatching { audioSinks.outputChannelCount() }.getOrNull()?.takeIf { it > 0 }
            } else {
                null
            },
        )

    /**
     * Fills the queues with the device stopped, until every selected stream is at least Ready.
     *
     * Paused, because a device started with nothing to play underruns at once and clicks. Bounded, and
     * preemptible: a stop or a close arriving during a slow network open is answered rather than waited
     * out.
     */
    private suspend fun awaitInitialFill(session: OpenSession): FillOutcome {
        val deadline = clock.nanos() + OPEN_FILL_DEADLINE.inWholeNanoseconds
        while (clock.nanos() < deadline) {
            if (preempted()) return FillOutcome.Preempted
            updateStreamStatuses(session)
            if (session.anyWorkerFinished()) return FillOutcome.WorkerFinished
            if (everySelectedStreamReady(session)) return FillOutcome.Ready
            delay(WORKER_POLL)
        }
        return FillOutcome.TimedOut
    }

    /** True when no frame can arrive any more: every stream ended, every decoder drained, nothing held. */
    private fun atEndOfStream(session: OpenSession): Boolean =
        session.selectedQueues().isNotEmpty() &&
            session.selectedQueues().all { it.isEndOfStream && it.count == 0 } &&
            session.decodersDrained() &&
            session.videoInFlight.value == 0 &&
            (session.video?.queuedFrames ?: 0) == 0

    /** What the initial fill actually established, so open never mistakes a timeout for readiness. */
    private enum class FillOutcome { Ready, Preempted, WorkerFinished, TimedOut }

    /**
     * What the one-frame push achieved, as five separate facts rather than one boolean.
     *
     * They were one number before, `submitted + headless`, and that number was wrong in both
     * directions: a renderer that refused every frame could never satisfy it, so an open burned
     * its whole ten second budget and then reported success anyway, while a frame released with no
     * renderer attached satisfied it instantly. Each outcome now has a name, and
     * the two that mean "the viewer is looking at nothing new" say so.
     */
    private enum class FirstFrame {
        /** A renderer accepted the frame. The strongest signal this engine has for "on screen". */
        Submitted,

        /** Nothing is attached, so the frame was paced and released with nowhere to draw it. */
        Headless,

        /** A renderer was attached and refused it. The surface still shows whatever it showed. */
        Refused,

        /** Nothing left the schedule before the deadline, or a stop cut the wait short. */
        None,

        /** No video track, so there is no first frame and nothing to report. */
        NoVideo,
    }

    /**
     * Says where the container's declaration and the decoder disagree, once per open.
     *
     * Read after the first frames rather than at open, because the comparison only exists once a
     * decoder has produced something: before that the container is the only voice and there is
     * nothing to disagree with.
     *
     * Not a failure. The file plays and the decoded value is the one in force. It is worth saying
     * because this is exactly what a viewer meets as a wrong-sized picture, or as an audio device
     * opened for a rate nothing feeds, with no other clue as to why.
     */
    private fun reportContainerDivergences(session: OpenSession) {
        if (divergencesReported) return
        val divergences = session.source.streamDivergences
        if (divergences.isEmpty()) return
        divergencesReported = true
        divergences.forEach { divergence ->
            warn(
                PlaybackWarning.ContainerDeclarationDiverged(
                    streamIndex = divergence.streamIndex,
                    field = divergence.field,
                    declared = divergence.declared,
                    decoded = divergence.decoded,
                ),
            )
        }
    }

    /**
     * Presents one frame with the clock stopped, so opening ends on a picture rather than on nothing.
     *
     * The scheduler worker does the presenting, because a renderer is documented to be called from it.
     * The actor asks for exactly one frame and waits for it to go out.
     */
    private suspend fun presentFirstFrame(
        session: OpenSession,
        budget: Duration = OPEN_FILL_DEADLINE,
    ): FirstFrame {
        val video = session.video ?: return FirstFrame.NoVideo
        // A parked lane decodes nothing, so no frame can come; the picture returns with the lane.
        if (session.videoParked.value) return FirstFrame.NoVideo
        // Against a baseline and not against zero. A seek ends with this too, and by then frames have
        // already gone out for the position the viewer left, so counting from zero would report the old
        // picture as the new one and present nothing at all.
        // Three baselines, because the difference between them IS the answer. The attachable
        // renderer is the only thing that knows whether a real renderer took the frame or whether
        // there was nothing attached to take it: with no delegate it accepts on the schedule's
        // behalf, so the schedule's own submitted count cannot tell those two apart. The refusal
        // is the schedule's to report, because that is where the renderer's "no" comes back.
        val submittedBefore = session.renderer.submittedFrames
        val headlessBefore = session.renderer.headlessFrames
        val refusedBefore = video.refusedFrames
        session.schedulerMode.value = SCHEDULER_ONE_FRAME
        session.schedulerNudge.trySend(Unit)
        val deadline = clock.nanos() + budget.inWholeNanoseconds
        fun released(): FirstFrame = when {
            session.renderer.submittedFrames > submittedBefore -> FirstFrame.Submitted
            session.renderer.headlessFrames > headlessBefore -> FirstFrame.Headless
            video.refusedFrames > refusedBefore -> FirstFrame.Refused
            else -> FirstFrame.None
        }
        var outcome = FirstFrame.None
        while (clock.nanos() < deadline) {
            session.firstWorkerOutcome.value?.cause?.let { throw it }
            outcome = released()
            if (outcome != FirstFrame.None) break
            if (preempted()) break
            // A pipeline that has reached the end of every selected stream, drained its decoders
            // and holds no frame cannot produce one, so waiting out the rest of the budget buys
            // nothing and costs the caller seconds of a frozen player. This is what a seek to the
            // very end looks like from here, and the whole budget used to be spent on it before
            // the session could even be told it had ended (owner report 2026-08-23).
            // Asked before the hand-over, and the counters after it, because the last picture can leave
            // the queue between any two of these lines (#1798).
            val ended = atEndOfStream(session)
            // The picture alone can be over, as a cover is after its one packet, or a film whose sound
            // goes on past its last picture (#1091).
            val nothingLeft = session.pictureIsOver() ||
                !session.pictureComes && video.queuedFrames == 0 && session.videoInFlight.value == 0
            val noPicture = nothingLeft && session.pictureArrived.value
            if ((ended || noPicture) && !video.isHandingOver) {
                outcome = released()
                if (outcome == FirstFrame.None && !ended) outcome = FirstFrame.NoVideo
                break
            }
            // Woken by the schedule's own release ping; the poll bounds the conditions above.
            withTimeoutOrNull(WORKER_POLL) { session.landingArrived.receive() }
        }
        session.schedulerMode.value = SCHEDULER_IDLE
        return outcome
    }

    /**
     * The same push, with the two silent outcomes said out loud.
     *
     * A headless release is deliberately NOT warned: with no renderer attached there is no picture
     * to be wrong about, `PlaybackStats.headlessFrames` already counts it, and the facade documents
     * that detaching costs the picture and nothing else. The other two are warned because in both
     * of them a renderer exists and the viewer is still looking at the old surface.
     */
    private suspend fun reportFirstFrame(session: OpenSession, what: String): FirstFrame {
        val beganNanos = clock.nanos()
        val outcome = presentFirstFrame(session)
        val waited = ((clock.nanos() - beganNanos) / 1_000_000L).milliseconds
        reportContainerDivergences(session)
        when (outcome) {
            FirstFrame.Submitted, FirstFrame.Headless, FirstFrame.NoVideo -> Unit
            FirstFrame.Refused -> warn(
                PlaybackWarning.StartupIncomplete(
                    "the renderer refused the first frame of the $what, so the surface still shows " +
                        "whatever it showed before",
                ),
            )
            FirstFrame.None -> warn(
                PlaybackWarning.StartupIncomplete(
                    "no frame left the schedule in the $waited that the player waited, so the $what finished " +
                        "on no picture${damageNote(session)}",
                ),
            )
        }
        return outcome
    }

    /**
     * The refusal a preempted open or track change completes with.
     *
     * Not a `CancellationException`: the caller's own coroutine was never cancelled, and handing
     * one back makes structured concurrency treat another part of the application calling stop as
     * this caller's own cancellation. A stop arriving mid-open is a fact about the order the calls
     * were made in, so it reads as one.
     */
    private fun preemptedByTeardown(what: String): IllegalStateException = IllegalStateException(
        "$what was preempted by stop() or close(), so the session it was building was torn down",
    )

    // ---------------------------------------------------------------------------------------------
    // The handlers.
    // ---------------------------------------------------------------------------------------------

    /**
     * The subtitle transaction. Every container subtitle queue is already routed, so the
     * actor can swap only the decoder/cue selector while video, audio and demux continue.
     */
    private suspend fun inPlaceContainerSubtitleChange(session: OpenSession): Boolean {
        val request = pendingSelections[TrackKind.Subtitle] ?: return false
        val targetExternal = request.track?.takeIf(::isExternalSubtitle)
        val targetStream = request.track
            ?.takeUnless(::isExternalSubtitle)
            ?.let { id -> session.streams.firstOrNull { it.index == id.value && it.kind == TrackKind.Subtitle } }
        // Subtitles off may still draw the forced pictures of the audio's language (#513).
        var forced = if (request.track == null) forcedPictureTrack(session) else null
        val laneStream = targetStream ?: forced

        if (targetExternal == null && laneStream?.index == session.subtitleStream?.index &&
            selectedExternalSubtitle == null
        ) {
            // The lane already reads this track; only what it is to the viewer can change, and with
            // it which of its pictures draw.
            if (session.subtitleFallback != (forced != null)) {
                session.subtitleFallback = forced != null
                session.publishedCueKey = null
            }
            val changed = tracks.selectedSubtitle != request.track
            if (changed) {
                tracks = tracks.withSelection(TrackKind.Subtitle, request.track)
                publishSnapshot()
            }
            // The later choice wins over a file that loaded meanwhile (#1248).
            pendingExternalSubtitle = null
            pendingSelections.remove(TrackKind.Subtitle)
            request.reply.complete(TrackChange.Applied(TrackKind.Subtitle, request.track))
            if (changed && request.automatic) emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Subtitle, request.track))
            return true
        }

        var preparedDecoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder? = null
        if (targetStream != null) {
            when (val outcome = alignedSubtitleDecoder(session, targetStream)) {
                is SubtitleDecoderOutcome.Ready -> preparedDecoder = outcome.decoder
                is SubtitleDecoderOutcome.Refused -> {
                    discardSelection(TrackKind.Subtitle, outcome.reason)
                    return true
                }
            }
        } else if (forced != null) {
            // Subtitles off is what was asked, and it is answered whether or not the forced
            // pictures can be drawn.
            when (val outcome = alignedSubtitleDecoder(session, forced)) {
                is SubtitleDecoderOutcome.Ready -> preparedDecoder = outcome.decoder
                is SubtitleDecoderOutcome.Refused -> {
                    session.forcedPicturesRefused += forced.index
                    forced = null
                }
            }
        }

        installPrimaryLane(
            session,
            stream = targetStream ?: forced,
            decoder = preparedDecoder,
            cues = when {
                targetExternal != null -> externalSubtitleTracks.firstOrNull { it.id == targetExternal }
                    ?.cues?.let { externalCuesIn(session, it) } ?: mutableListOf()
                else -> null
            },
            fallback = forced != null,
        )
        selectedExternalSubtitle = targetExternal
        pendingExternalSubtitle = null
        refreshTypesetting()
        tracks = tracks.withSelection(TrackKind.Subtitle, request.track)
        publishSnapshot()
        pendingSelections.remove(TrackKind.Subtitle)
        request.reply.complete(TrackChange.Applied(TrackKind.Subtitle, request.track))
        if (request.automatic) emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Subtitle, request.track))
        return true
    }

    /** What [alignedSubtitleDecoder] made: a decoder ready at the live epoch, or why there is none. */
    private sealed interface SubtitleDecoderOutcome {
        class Ready(val decoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder) : SubtitleDecoderOutcome
        class Refused(val reason: String) : SubtitleDecoderOutcome
    }

    /** A decoder for [stream] from the backend, flushed to the epoch the world is at. */
    private suspend fun alignedSubtitleDecoder(session: OpenSession, stream: PlayerStreamInfo): SubtitleDecoderOutcome {
        val decoder = try {
            session.backendSession.subtitleDecoders.firstNotNullOfOrNull { it.create(stream) }
        } catch (failure: Throwable) {
            throwIfOwnCancellation(failure)
            return SubtitleDecoderOutcome.Refused("the target subtitle decoder could not be created${causeDetail(failure)}")
        } ?: return SubtitleDecoderOutcome.Refused("no decoder accepted subtitle stream ${stream.index}")
        try {
            decoder.flush(requestedEpoch)
        } catch (cancellation: CancellationException) {
            decoder.close()
            throw cancellation
        } catch (failure: Throwable) {
            val _ = runCatching { decoder.close() }
            return SubtitleDecoderOutcome.Refused(
                "the target subtitle decoder could not align to the live epoch${causeDetail(failure)}",
            )
        }
        return SubtitleDecoderOutcome.Ready(decoder)
    }

    /**
     * Points the primary lane at [stream] with [decoder], or at nothing, and retires the decoder it
     * had. The cue table is the stream's own cache, or [cues] when given, as an external file's
     * table is. [fallback] marks a lane that only draws forced pictures with subtitles off (#513).
     * What the track is to the viewer, the external file fields and the typesetter are the
     * caller's to set.
     */
    private suspend fun installPrimaryLane(
        session: OpenSession,
        stream: PlayerStreamInfo?,
        decoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder?,
        cues: MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>?,
        fallback: Boolean,
    ) {
        session.pendingSubtitlePacket?.close()
        session.pendingSubtitlePacket = null
        session.subtitleDecoderMayHaveOutput = false
        session.subtitleDrained = false
        session.subtitleDrainRefusals = 0
        session.lastSubtitlePruneCutoffUs = Long.MIN_VALUE
        withdrawSubtitleOverlay(session)

        val retiredDecoder = session.subtitleDecoder
        session.subtitleStream = stream
        session.subtitleFallback = fallback && stream != null
        session.subtitleDecoder = decoder
        session.subtitleQueue = stream?.let { session.subtitleQueues[it.index] }
        session.subtitleQueue?.dropBefore(
            currentPosition().micros - CUE_PRUNE_BEHIND_MICROS,
            assumedDurationUs = CUE_PRUNE_BEHIND_MICROS,
        )
        session.subtitleCues = cues
            ?: stream?.let { session.subtitleCueCaches.getValue(it.index) }
            ?: mutableListOf()

        if (retiredDecoder != null && retiredDecoder !== decoder) {
            runCatching { retiredDecoder.close() }.exceptionOrNull()?.let { failure ->
                warn(PlaybackWarning.ResourcesNotReleased("retired subtitle decoder: ${failure.message}"))
            }
        }
    }

    /**
     * The Blu-ray or DVD subtitle track whose forced pictures draw while no subtitle is selected,
     * per [SubtitleConfig.forcedPicturesWhenOff] (#513), or null. It is a track in the audio's
     * language, of the channel that plays, that the lane can read: a track the container flags as
     * forced first, because all of it is the forced captions, then the default-flagged one. A
     * secondary subtitle is a subtitle selected, so it ends this. Whether a primary one is selected
     * is the caller's to know, because a selection on its way in changes that.
     */
    private fun forcedPictureTrack(session: OpenSession): PlayerStreamInfo? {
        if (!config.subtitles.forcedPicturesWhenOff || tracks.selectedSecondarySubtitle != null) return null
        val language = session.audioStream?.language?.takeUnless { it.isBlank() } ?: return null
        val source = session.source
        val program = source.programs.firstOrNull { it.number == tracks.selectedProgram }
        return programCandidates(source.streams, source.programs, program)
            .filter { stream ->
                stream.kind == TrackKind.Subtitle && stream.codec.lowercase() in FORCED_PICTURE_CODECS &&
                    stream.index in session.subtitleQueues && stream.index !in session.forcedPicturesRefused &&
                    sameLanguage(stream.language, language)
            }
            .sortedWith(compareBy({ !it.isForced }, { !it.isDefault }))
            .firstOrNull()
    }

    /**
     * Keeps the forced-picture lane on the track [forcedPictureTrack] names while no subtitle is
     * selected (#513): it follows the audio, comes with subtitles off, and goes when a subtitle is
     * selected or the setting finds no track. Run at the top of each subtitle pass, after the
     * selections of the pass, and costs a flag read when the setting is off.
     */
    private suspend fun followForcedPictures(session: OpenSession) {
        if (!config.subtitles.forcedPicturesWhenOff && !session.subtitleFallback) return
        if (pendingVideoRecovery != null || reopenPending || pendingSelections.isNotEmpty()) return
        if (tracks.selectedSubtitle != null || selectedExternalSubtitle != null || pendingExternalSubtitle != null) return
        // A lane on a track nobody selected and not drawing forced pictures is not this one's to move.
        if (session.subtitleStream != null && !session.subtitleFallback) return
        val wanted = forcedPictureTrack(session)
        if (wanted?.index == session.subtitleStream?.index) return
        var decoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder? = null
        if (wanted != null) {
            when (val outcome = alignedSubtitleDecoder(session, wanted)) {
                is SubtitleDecoderOutcome.Ready -> decoder = outcome.decoder
                is SubtitleDecoderOutcome.Refused -> {
                    session.forcedPicturesRefused += wanted.index
                    if (session.subtitleStream == null) return
                }
            }
        }
        installPrimaryLane(session, stream = wanted.takeIf { decoder != null }, decoder = decoder, cues = null, fallback = true)
        refreshTypesetting()
    }

    /** Lets go of the forced-picture lane before something else takes the primary lane or its track. */
    private suspend fun releaseForcedPictures(session: OpenSession) {
        if (!session.subtitleFallback) return
        installPrimaryLane(session, stream = null, decoder = null, cues = null, fallback = false)
    }

    /**
     * [active] as it is drawn: with [forcedOnly] an image cue keeps only its forced pictures, and one
     * left with none is not shown (#513). A text cue has no such mark and stays.
     */
    private fun forcedPicturesOf(
        active: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        forcedOnly: Boolean,
    ): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> {
        if (!forcedOnly) return active
        return active.mapNotNull { cue ->
            when (cue) {
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Text -> cue
                is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Bitmap -> when {
                    cue.regions.all { it.forced } -> cue
                    else -> cue.regions.filter { it.forced }.takeIf { it.isNotEmpty() }?.let { cue.copy(regions = it) }
                }
            }
        }
    }

    /**
     * Chooses the primary subtitle again for the audio [session] now plays, by the open's own rules,
     * while the open's choice still stands (#506). Those rules read the audio: a forced track goes
     * with the audio in its language, so a viewer who switches to the dub gets the signs track made
     * for it, and switching back brings the full track back. Media3 runs its text choice again the
     * same way. A subtitle the viewer or the application chose stays, and so does a secondary.
     */
    private suspend fun chooseSubtitleForAudio(session: OpenSession) {
        if (!subtitleChosenByPlayer || TrackKind.Subtitle in pendingSelections) return
        val source = session.source
        val program = source.programs.firstOrNull { it.number == tracks.selectedProgram }
        val container = pickSubtitle(programCandidates(session.streams, source.programs, program), session.audioStream)
        val target = preferredExternalSubtitle(container, externalSubtitleTracks.map { it.info }, session.audioStream, config.subtitles)?.id
            ?: container?.let { TrackId(it.index) }
        if (target == tracks.selectedSubtitle) return
        // One track cannot fill both slots, and the secondary is the viewer's.
        if (target != null && target == tracks.selectedSecondarySubtitle) return
        pendingSelections[TrackKind.Subtitle] =
            SelectionRequest(TrackKind.Subtitle, target, CompletableDeferred(), automatic = true)
        inPlaceContainerSubtitleChange(session)
    }

    /**
     * Takes in what [target]'s demux lane saw change after the open (#509): a cache for each sound
     * and subtitle stream the lane now reads in [reading], the source's streams and programmes as
     * [listed] and [programs] give them, and an event naming the tracks that appeared. What plays
     * changes later, in [handleLateStreams], once a new stream has reached the position. A preloaded
     * item keeps its tracks and its event for the swap, as everything else of its open does.
     */
    private fun adoptLayout(
        target: OpenSession,
        listed: List<PlayerStreamInfo>?,
        programs: List<MediaProgram>?,
        reading: List<Int>,
    ) {
        val preloaded = pendingNext?.takeIf { it.prepared?.session === target }
        if (target !== session && preloaded == null) return
        // The lane offers under its own epoch, which a seek moves only while the lane is parked.
        val epoch = target.demuxWorker?.epoch ?: requestedEpoch
        val softLimitUs = config.buffer.softTarget.inWholeMicroseconds
        for (index in reading) {
            val stream = listed?.firstOrNull { it.index == index } ?: continue
            target.addQueue(stream.kind, PacketQueue(index, softLimitUs).also { it.flushTo(epoch) })
        }
        target.layoutChanged = true
        val before = preloaded?.build?.tracks ?: tracks
        // The tracks the engine made of the captions inside the picture stay listed (#236).
        val after = before.withLayout(listed?.let { it + target.madeStreams }, programs)
        val added = after.all.filter { row -> before.find(row.id) == null }
        if (programs != null || added.any { it.kind == TrackKind.Subtitle }) target.subtitlesToChoose = true
        if (preloaded != null) {
            preloaded.build.tracks = after
            if (added.isNotEmpty()) preloaded.build.events += PlayerEvent.TracksAdded(added)
            return
        }
        tracks = after
        if (added.isNotEmpty()) emitEvent(PlayerEvent.TracksAdded(added))
        publishSnapshot()
    }

    /**
     * Lists [stream], the caption track the video lane found inside [target]'s picture and already
     * reads into its cache (#236), as [adoptLayout] lists a stream the source found after the open:
     * its cue table, the track and the event naming it, and the choice of subtitles again. A track a
     * rebuild carried in selected is chosen again here, as the viewer left it.
     */
    private fun adoptCaptions(target: OpenSession, stream: PlayerStreamInfo) {
        val preloaded = pendingNext?.takeIf { it.prepared?.session === target }
        if (target !== session && preloaded == null) return
        if (target.madeStreams.any { it.index == stream.index }) return
        target.subtitleCueCaches[stream.index] = mutableListOf()
        target.madeStreams += stream
        adoptLayout(target, target.source.streams, null, emptyList())
        if (target.wantedCaptions == stream.index) {
            target.wantedCaptions = null
            if (TrackKind.Subtitle !in pendingSelections) {
                target.subtitlesToChoose = false
                pendingSelections[TrackKind.Subtitle] =
                    SelectionRequest(TrackKind.Subtitle, TrackId(stream.index), CompletableDeferred())
            }
        }
    }

    /**
     * Plays a sound, a picture or subtitles that appeared after the open (#509, #527), by the open's
     * own rules and from the tracks of the channel that plays. A sound is chosen when none plays, or
     * when the one that plays ran out while another carries on, as when a channel moves its sound to
     * a new stream at a programme boundary; the sound that ran out lends its language first, so a
     * viewer who chose it keeps that language. A picture is chosen the same way, in
     * [choosePicture]. The subtitles are chosen again while the open's choice of them stands. A
     * caller who turned the sound or the picture off, or chose subtitles, keeps that. mpv chooses a
     * stream that surfaces after the open the same way, when nothing of its kind plays.
     *
     * Only a source that announced a change or lost a separate sound file (#1262) gets here, so media
     * whose streams never change plays exactly as before. A sound is chosen once its cache covers the position, because it starts
     * where the position is, and the in-place change later in this pass makes the switch.
     */
    private suspend fun handleLateStreams() {
        val session = session ?: return
        if (session.preloading.value) return
        val soundLost = session.audioLane?.let { lane ->
            (session.source as? ExternalAudioSource)?.isLost(lane.stream.index)
        } == true
        if (!session.layoutChanged && !soundLost) return
        if (seekPhase.isRunning || pendingSeek != null || pendingVideoRecovery != null || reopenPending) return
        if (session.subtitlesToChoose && TrackKind.Subtitle !in pendingSelections) {
            session.subtitlesToChoose = false
            chooseSubtitleForAudio(session)
        }
        val at = currentPosition().micros
        choosePicture(session, at)
        if (TrackKind.Audio in pendingSelections || soundOffByViewer) return
        if (soundLost) {
            playOwnSound(session)
            return
        }
        val lane = session.audioLane
        if (lane != null && !ranOut(session, lane.queue, at)) return
        val program = tracks.programs.firstOrNull { it.number == tracks.selectedProgram }
        val live = programCandidates(session.streams, tracks.programs, program).filter { stream ->
            stream.kind == TrackKind.Audio &&
                stream.index != lane?.stream?.index &&
                stream.index !in session.soundsTried &&
                session.audioQueues[stream.index]?.let { audioCacheRefusal(it, at) == null } == true
        }
        val target = pickAudioStream(
            live,
            listOfNotNull(lane?.stream?.language) + config.audio.preferredLanguages,
            outputChannels = if (config.audio.matchOutputChannels) {
                runCatching { audioSinks.outputChannelCount() }.getOrNull()?.takeIf { it > 0 }
            } else {
                null
            },
        ) ?: return
        // Tried once: a sound no decoder takes must not be asked for again on every pass.
        session.soundsTried += target.index
        pendingSelections[TrackKind.Audio] =
            SelectionRequest(TrackKind.Audio, TrackId(target.index), CompletableDeferred(), automatic = true)
    }

    /**
     * Chooses the item's own sound in place of a separate file that could no longer be read (#1262).
     * An item with no sound of its own plays on in silence.
     */
    private fun playOwnSound(session: OpenSession) {
        val program = tracks.programs.firstOrNull { it.number == tracks.selectedProgram }
        val own = programCandidates(session.streams, tracks.programs, program).filter {
            it.kind == TrackKind.Audio && it.index < EXTERNAL_AUDIO_STREAM_BASE && it.index !in session.soundsTried
        }
        val target = pickAudioStream(own, config.audio.preferredLanguages) ?: return
        session.soundsTried += target.index
        pendingSelections[TrackKind.Audio] =
            SelectionRequest(TrackKind.Audio, TrackId(target.index), CompletableDeferred(), automatic = true)
    }

    /**
     * Whether the sound that [queue] carries has run out at [atUs]: its decoder has taken every packet,
     * every buffer it decoded is in the output, the output has played all of it, and the reads have
     * gone [SOUND_RAN_OUT_US] past the end of its newest packet, so it is not a packet late in the
     * interleaving. Waiting for the output to empty lets the old sound play to its last sample, so a
     * switch to the stream that carries on cuts nothing and the clock does not jump. After a seek
     * nothing has been read yet, so the position stands for the end.
     */
    private fun ranOut(session: OpenSession, queue: PacketQueue, atUs: Long): Boolean {
        if (queue.count > 0 || session.audioInFlight.value > 0) return false
        if ((session.audio?.buffered ?: Duration.ZERO) > Duration.ZERO) return false
        val frontier = session.allPacketQueues.maxOfOrNull { it.newestEndUs ?: Long.MIN_VALUE } ?: return false
        if (frontier == Long.MIN_VALUE) return false
        return frontier - (queue.newestEndUs ?: atUs) >= SOUND_RAN_OUT_US
    }

    /**
     * Plays a picture that appeared after the open (#527), by the open's own rule, the first of the
     * playing channel's pictures that is not cover art: when none plays, as for a radio service that
     * adds a slideshow or a channel joined during a break with no picture, or when the one that plays
     * ran out while another carries on, as when a channel moves its picture to a new stream at a
     * programme boundary. A picture is chosen once its cache holds a keyframe and reaches the
     * position, and plays in place from there.
     */
    private suspend fun choosePicture(session: OpenSession, atUs: Long) {
        if (TrackKind.Video in pendingSelections || pictureOffByViewer) return
        val playing = session.videoStream
        if (playing != null && !pictureRanOut(session, atUs)) return
        val program = tracks.programs.firstOrNull { it.number == tracks.selectedProgram }
        val target = programCandidates(session.streams, tracks.programs, program).firstOrNull { stream ->
            stream.kind == TrackKind.Video && !stream.isCoverArt &&
                stream.index != playing?.index &&
                stream.index !in session.picturesRefused &&
                session.pictureQueues[stream.index]?.let { pictureCacheRefusal(it, atUs) == null } == true
        } ?: return
        val refusal = playPictureInPlace(session, target, byViewer = false)
        if (refusal != null) {
            session.picturesRefused += target.index
            warn(PlaybackWarning.TrackDeselected(TrackId(target.index), refusal))
            return
        }
        emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Video, TrackId(target.index)))
    }

    /**
     * Whether the picture that plays has run out at [atUs], as [ranOut] says for a sound: its decoder
     * has taken every packet, the schedule has let every frame go, and the reads have gone
     * [SOUND_RAN_OUT_US] past the end of its newest packet. The few frames a decoder holds back to put
     * pictures in order go with it, as they do at a seek, because the picture after it starts where
     * they would have shown.
     */
    private fun pictureRanOut(session: OpenSession, atUs: Long): Boolean {
        val queue = session.videoQueue ?: return false
        if (queue.count > 0 || session.videoInFlight.value > 0) return false
        if ((session.video?.queuedFrames ?: 0) > 0) return false
        val frontier = session.allPacketQueues.maxOfOrNull { it.newestEndUs ?: Long.MIN_VALUE } ?: return false
        if (frontier == Long.MIN_VALUE) return false
        return frontier - (queue.newestEndUs ?: atUs) >= SOUND_RAN_OUT_US
    }

    /**
     * Why the cache [queue] of a picture cannot take over at [atUs], or null when it can (#527): it
     * needs a keyframe to start from, and packets that reach the position, so it carries on.
     */
    private fun pictureCacheRefusal(queue: PacketQueue, atUs: Long): String? {
        if (!queue.holdsKeyframe) return "picture stream ${queue.streamIndex} has no keyframe to start from yet"
        val last = queue.lastTimestampUs
            ?: return "picture stream ${queue.streamIndex} has no provable timestamp coverage"
        if (last < atUs) return "picture stream ${queue.streamIndex} ends ${atUs - last}us before the current position"
        return null
    }

    /**
     * A viewer's choice of a picture the demux lane reads into a cache, made in place (#527): a reopen
     * would not list a picture that appeared after the open, and a source that cannot seek could not
     * come back to the position. Turning the picture off happens in place too while a sound carries
     * the clock (#529), and while none plays it changes nothing that plays and only keeps off a
     * picture that appears later. The picture that plays now, or one with no cache, is left to the
     * rebuild, which is what a renderer that needs a new decoder asks for.
     */
    private suspend fun inPlacePictureChange(session: OpenSession) {
        val request = pendingSelections[TrackKind.Video] ?: return
        if (request.track == null) {
            if (session.videoStream != null && session.audioLane == null) return
            pendingSelections.remove(TrackKind.Video)
            val refusal = if (session.videoStream == null) null else pictureOffInPlace(session)
            request.reply.complete(
                if (refusal == null) TrackChange.Applied(TrackKind.Video, null) else TrackChange.Discarded(refusal),
            )
            return
        }
        val index = request.track?.value ?: return
        val queue = session.pictureQueues[index] ?: return
        if (index == session.videoStream?.index) return
        pendingSelections.remove(TrackKind.Video)
        val stream = session.streams.firstOrNull { it.index == index && it.kind == TrackKind.Video }
        val refusal = if (stream == null) {
            "no picture stream has index $index"
        } else {
            pictureCacheRefusal(queue, currentPosition().micros)
                ?: playPictureInPlace(session, stream, byViewer = !request.automatic)
        }
        request.reply.complete(
            if (refusal == null) TrackChange.Applied(TrackKind.Video, request.track) else TrackChange.Discarded(refusal),
        )
        if (refusal == null && request.automatic) {
            emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Video, request.track))
        }
    }

    /**
     * Whether choosing [track] as the picture needs no rebuild (#527, #529), so a source that cannot
     * seek can take it: a picture read into a cache that does not play now, or no picture, while none
     * plays or while a sound carries the clock.
     */
    private fun pictureChangesInPlace(track: TrackId?): Boolean {
        val open = session ?: return false
        val playing = open.videoStream?.index
        return if (track == null) {
            playing == null || open.audioLane != null
        } else {
            track.value != playing && track.value in open.pictureQueues
        }
    }

    /**
     * Takes the picture that plays off, in place (#529): the video lanes stop and end, the frames
     * waiting to be shown and the decoder go, and the sound and the subtitles play on untouched. The
     * picture's queue stays a cache the demux lane goes on filling, so choosing the picture again
     * plays it in place from its keyframe at the position, and the lanes start again then. The
     * renderer is told no picture plays, so the last one leaves the screen (#530).
     *
     * @return null when the picture is off, or why it is not.
     */
    private suspend fun pictureOffInPlace(session: OpenSession): String? {
        val decodeWorker = session.videoDecodeWorker
        val scheduler = session.videoScheduler
        decodeWorker?.requestQuiesce()
        scheduler?.requestQuiesce()
        val decodeParked = decodeWorker?.awaitQuiesced(QUIESCE_DEADLINE) ?: true
        val scheduleParked = scheduler?.awaitQuiesced(QUIESCE_DEADLINE) ?: true
        if (!decodeParked || !scheduleParked) {
            decodeWorker?.release(decodeWorker.epoch)
            scheduler?.release(scheduler.epoch)
            return "the video lanes did not stop within $QUIESCE_DEADLINE"
        }
        // A park right after an aborted seek can find the lane still holding what it kept (#1009).
        closeVideoStash(session)
        val playback = session.video
        val retired = session.videoDecoder
        // The frames go before their decoder, because a hardware frame holds one of its slots.
        playback?.flush(requestedEpoch)
        session.removePicture()
        tellProjection()
        tellFrameRate()
        session.videoDecoder = null
        session.videoDecoderOrigin = null
        session.videoDecoderName = null
        session.videoDecodersPassedOver = emptyList()
        session.coupledRenderer = null
        session.videoDecodeWorker = null
        session.videoScheduler = null
        session.pictureSwitchDiscardBeforeUs.value = Long.MIN_VALUE
        session.lastVideoPtsUs.value = NO_POSITION
        session.shownSlot.value = null
        if (retired != null) {
            withContext(NonCancellable + dispatchers.videoDecode) { runCatching { retired.close() } }
                .exceptionOrNull()?.let { failure ->
                    warn(PlaybackWarning.ResourcesNotReleased("retired video decoder: ${failure.message}"))
                }
        }
        playback?.close()
        // While both lanes are still parked, so no frame of the picture can follow it.
        clearRendererPicture()
        // Released into nothing: each lane finds the session no longer runs it, and ends.
        decodeWorker?.release(decodeWorker.epoch)
        scheduler?.release(scheduler.epoch)
        // A viewer's choice stands for the whole item, so a seek brings back no picture.
        session.pictureTimeline.clear()
        tracks = tracks.withSelection(TrackKind.Video, null)
        publishSnapshot()
        return null
    }

    /**
     * Plays [stream] as the session's picture from its cache, in place (#527): no reopen and no seek,
     * so the sound and the subtitles go on untouched. A session with no picture gets the lanes an
     * open would have built for one. A session with a picture keeps its schedule, and changes its
     * decoder and its queue with both video lanes parked. The picture starts at the position, and a
     * seek back to before it plays the picture that played there; a [byViewer] choice stands for the
     * whole item instead.
     *
     * @return null when the picture plays, or why it does not.
     */
    private suspend fun playPictureInPlace(session: OpenSession, stream: PlayerStreamInfo, byViewer: Boolean): String? {
        val queue = session.pictureQueues[stream.index]
            ?: return "the demux lane does not read picture stream ${stream.index}"
        val before = session.videoStream?.index
        val startUs = currentPosition().micros
        val decodeWorker = session.videoDecodeWorker
        val scheduler = session.videoScheduler
        decodeWorker?.requestQuiesce()
        scheduler?.requestQuiesce()
        try {
            val decodeParked = decodeWorker?.awaitQuiesced(QUIESCE_DEADLINE) ?: true
            val scheduleParked = scheduler?.awaitQuiesced(QUIESCE_DEADLINE) ?: true
            if (!decodeParked || !scheduleParked) return "the video lanes did not stop within $QUIESCE_DEADLINE"
            closeVideoStash(session)
            swapPicture(session, stream, queue, startUs)?.let { return it }
        } finally {
            decodeWorker?.release(decodeWorker.epoch)
            scheduler?.release(scheduler.epoch)
        }
        if (decodeWorker == null) {
            val worker = Worker(VIDEO_DECODE_WORKER)
            session.videoDecodeWorker = worker
            worker.release(requestedEpoch)
            session.jobs += workers.launchWorker(session, worker, dispatchers.videoDecode) { workers.runVideoDecode(session, worker) }
        }
        if (scheduler == null) startVideoSchedule(session)
        val timeline = session.pictureTimeline
        if (byViewer || before == null) {
            timeline.clear()
            timeline += PictureSpan(Long.MIN_VALUE, stream.index)
        } else {
            if (timeline.isEmpty()) timeline += PictureSpan(Long.MIN_VALUE, before)
            recordPicture(timeline, startUs, stream.index)
        }
        pictureChanged(session, stream)
        return null
    }

    /**
     * Records in [timeline] that the picture at [index] plays from [fromUs] on, in order. A span that
     * names the picture of the span before it says nothing new and goes, so a move found again after
     * a seek back leaves one span, wherever in the move's stretch of reads it was found.
     */
    private fun recordPicture(timeline: MutableList<PictureSpan>, fromUs: Long, index: Int) {
        val at = timeline.indexOfFirst { it.fromUs > fromUs }.let { if (it < 0) timeline.size else it }
        timeline.add(at, PictureSpan(fromUs, index))
        var span = 1
        while (span < timeline.size) {
            if (timeline[span].index == timeline[span - 1].index) timeline.removeAt(span) else span++
        }
    }

    /**
     * Brings back the picture that played at [targetUs] before a seek there (#527), with every lane
     * parked by the seek, which then flushes and realigns all of it. A channel that moved its picture
     * to a new stream carries nothing of the new one before the move, so a seek back to before it
     * plays the old one again, and a seek forward past the move, or playing on, plays the new one.
     */
    private suspend fun restorePictureForSeek(session: OpenSession, targetUs: Long) {
        val timeline = session.pictureTimeline
        if (timeline.size < 2) return
        val wanted = timeline.lastOrNull { it.fromUs <= targetUs }?.index ?: return
        if (wanted == session.videoStream?.index) return
        val queue = session.pictureQueues[wanted] ?: return
        val stream = session.streams.firstOrNull { it.index == wanted && it.kind == TrackKind.Video } ?: return
        val refusal = swapPicture(session, stream, queue, startUs = null)
        if (refusal != null) {
            warn(PlaybackWarning.TrackDeselected(TrackId(wanted), refusal))
            return
        }
        pictureChanged(session, stream)
        emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Video, TrackId(wanted)))
    }

    /** What a picture taken in place tells the caller: the selection and the picture's size. */
    private fun pictureChanged(session: OpenSession, stream: PlayerStreamInfo) {
        tracks = tracks.withSelection(TrackKind.Video, TrackId(stream.index))
        // Another stream's frames come next, at a size of their own.
        session.renderer.forgetPresentedSize()
        session.presentedSize = null
        session.changedVideoSize = null
        stream.visibleVideoSize?.let { emitEvent(PlayerEvent.VideoSizeChanged(it)) }
        publishSnapshot()
    }

    /**
     * Makes [stream] the picture, read from [queue], with the video lanes parked or not started
     * (#527). The decoder is made before the old one goes, so a picture no decoder takes leaves the
     * old one playing. The cache starts at the keyframe before the position, and the frames before
     * [startUs] are decoded and not shown, as a precise seek does; null leaves that to a seek.
     *
     * @return null when the picture is in place, or why it is not.
     */
    private suspend fun swapPicture(
        session: OpenSession,
        stream: PlayerStreamInfo,
        queue: PacketQueue,
        startUs: Long?,
    ): String? {
        val selected = createVideoDecoder(
            session = session.backendSession,
            stream = stream,
            sourceSeekable = session.source.seekable,
            itemFilter = session.videoFilter,
            selection = if (forceBackendSoftwareForMedia) {
                VideoDecoderSelection.BackendSoftwareOnly
            } else {
                VideoDecoderSelection.Configured
            },
        ) ?: return deselectionDetail("no decoder accepted this video stream")
        val decoder = selected.decoder
        try {
            withContext(dispatchers.videoDecode) { decoder.flush(requestedEpoch) }
        } catch (failure: Throwable) {
            withContext(NonCancellable + dispatchers.videoDecode) { runCatching { decoder.close() } }
            if (failure is CancellationException) throw failure
            return "the video decoder could not align to the live epoch${causeDetail(failure)}"
        }
        val playback = session.video ?: VideoPlayback(
            renderer = session.renderer,
            clock = clock,
            containerFrameRate = stream.frameRate,
            timestampsMayJump = session.source.timestampsMayJump,
            queueCapacity = config.buffer.videoFrameQueue,
            dropPolicy = config.frameDrop,
        ).also { created ->
            created.vsyncIntervalNanos = pendingRenderer?.vsyncIntervalNanos()
            created.sampleCaptureMoment = ::captureMomentNow
            created.keepsShownStill = stream.isCoverArt || stream.isSparse
            created.speed = effectiveSpeed
        }
        // The lanes are parked, so the frames of the picture before can go, and the schedule starts
        // over from the first frame of this one.
        playback.flush(requestedEpoch)
        val retired = session.videoDecoder
        session.installPicture(stream, queue, playback)
        tellProjection()
        tellFrameRate()
        session.videoDecoder = decoder
        session.videoDecoderOrigin = selected.origin
        session.videoDecoderName = selected.name
        session.videoDecodersPassedOver = selected.passedOver
        session.coupledRenderer = if (selected.origin == VideoDecoderOrigin.Renderer) pendingRenderer else null
        session.rendererDecodersAsked = selected.rendererAsked
        // The cache may start inside a group of pictures, which decodes to nothing usable.
        session.videoWaitingForKeyframe.value = true
        session.pictureSwitchDiscardBeforeUs.value = startUs ?: Long.MIN_VALUE
        if (retired != null) {
            withContext(NonCancellable + dispatchers.videoDecode) { runCatching { retired.close() } }
                .exceptionOrNull()?.let { failure ->
                    warn(PlaybackWarning.ResourcesNotReleased("retired video decoder: ${failure.message}"))
                }
        }
        return null
    }

    /**
     * Starts the sound lanes of a session that opened with no sound, when one appears after the
     * open (#509). A session that opened with one has them already, idle or not.
     */
    private fun startSoundLanes(session: OpenSession) {
        val decode = Worker(AUDIO_DECODE_WORKER)
        session.audioDecodeWorker = decode
        decode.release(requestedEpoch)
        session.jobs += workers.launchWorker(session, decode, dispatchers.audioDecode) { workers.runAudioDecode(session, decode) }
        if (session.audioFeedWorker == null) launchFeeder(session)
    }

    /**
     * Selects the second subtitle track [SubtitleConfig.secondaryLanguages] asks for, at the end of
     * an open (#494), through the command's own path so it is exactly what a caller's selection is.
     * A track whose decoder is refused gives way to the next one; none at all leaves the slot empty,
     * as it was, and says nothing, because a file without the second language is not a fault.
     */
    private suspend fun selectPreferredSecondarySubtitle() {
        if (tracks.selectedSecondarySubtitle != null) return
        val candidates = secondarySubtitleCandidates(
            tracks.all,
            tracks.selectedSubtitle,
            config.subtitles.secondaryLanguages,
        )
        for (candidate in candidates) {
            val reply = CompletableDeferred<TrackChange>()
            applySecondarySubtitle(CoreCommand.SelectSecondarySubtitle(candidate.id, reply))
            val change = if (reply.isCompleted) runCatching { reply.await() }.getOrNull() else null
            if (change is TrackChange.Applied) return
        }
    }

    /**
     * Opens the item again for a fresh address when its reader reports that a server refused one
     * with 401 or 403 after the open (#453), as a signed address that expired is refused: through
     * the same rebuild a live rejoin runs, which resolves the item again through its resolver or
     * its `io` factory and goes back to the position it reached, or to the live edge.
     *
     * Once until [RENEWAL_PROGRESS_NANOS] have played since the last renewal, wherever they lie on
     * the timeline, because a viewer may have gone back in between (#1177). So
     * a resolver that hands out the refused address again is not asked for ever: the refusal then
     * ends the stream as it did before, with the server's answer in the error.
     *
     * @return true when a renewal is on its way, the one asked for here or a rebuild already waiting.
     */
    private fun renewIfRefused(session: OpenSession): Boolean {
        val refusal = session.networkIo?.takeRefusal() ?: return false
        if (reopenPending) return true
        val played = playedSinceRenewalNanos
        if (played != null && played < RENEWAL_PROGRESS_NANOS) {
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "${redactUri(refusal.uri)} was refused with ${refusal.status} again right after a renewal")
            return false
        }
        playedSinceRenewalNanos = 0L
        warn(PlaybackWarning.AddressRenewed(redactUri(refusal.uri), refusal.status))
        pendingRejoin = true
        wakeIn(Duration.ZERO)
        return true
    }

    /**
     * A seek whose reads a server refused for an expired address, as a seek into the segments of
     * a stream whose token ran out is (#546), is cured by a fresh address as a read during playback
     * is (#453): the item opens again through [renewIfRefused], and [request] runs once more in it,
     * so the seek lands where it was going and its callers are answered then. The rebuild runs
     * before the queued seek in a pass, and leaves a queued seek to place the new session. False
     * when nothing was refused, and the seek fails as before.
     */
    private fun renewSeekIfRefused(session: OpenSession, request: SeekRequest): Boolean {
        if (!renewIfRefused(session)) return false
        seekPhase = SeekPhase.Idle
        if (pendingSeek == null) pendingSeek = request
        return true
    }

    /**
     * The wait of [io.github.yuroyami.kiteplayer.NetworkConfig.recovery] (#461): the error that
     * started it, how to open the item again, and when to try next. See
     * `docs/cancellation-and-bounded-waits.md`.
     */
    private class Reconnect(
        val error: PlaybackError,
        val startedNanos: Long,
        /** Where the item opens again, in microseconds of its file, or null to open it at the live edge. */
        var atUs: Long?,
        val duration: Duration?,
        val video: StreamChoice,
        val audio: StreamChoice,
        val subtitle: StreamChoice,
        val secondary: TrackId?,
        /** The ordered edition the item played as a timeline, or null (#501). */
        val timeline: EditionTimeline?,
        /** The run of [timeline] that [atUs] is a time of. */
        var run: Int,
    ) {
        var attempts = 0
        var nextAttemptNanos = 0L
        var watch: AutoCloseable? = null

        /** True until the first attempt of [openVariantBefore], which needs no recovery (#1459). */
        var atOnce = false
    }

    /**
     * Turns [error], which ended [session], into a wait for the network when the recovery asks for
     * one (#461): the item had opened, reads over the network and failed reading. The session is
     * torn down as a failure tears it down, but the player does not fail.
     *
     * @return true when the wait began, and false when the caller fails as before.
     */
    private suspend fun startReconnect(session: OpenSession, error: PlaybackError): Boolean {
        val recovery = config.network.recovery ?: return false
        if (error !is PlaybackError.SourceStalled && error !is PlaybackError.SourceUnavailable) return false
        if (sessionItem()?.uri?.let(::readsOverNetwork) != true) return false
        // An asset of an interstitial is not waited for: it ends as failed, and the wait is for the
        // main content, at the place where it resumes (#1116).
        val asset = detour
        val resumeUs = asset?.takeIf { it.mainSeekable }?.let { playing ->
            val atUs = if (playing.post) (playing.heldItemUs - POST_ROLL_RETURN_US).coerceAtLeast(0L) else resumeItemUs(playing, playing.playedBeforeUs + assetPlayedUs(playing))
            playing.heldFileUs - playing.heldItemUs + openableResumeUs(playing, atUs)
        }
        if (asset != null) {
            emitEvent(
                PlayerEvent.InterstitialEnded(
                    asset.playback.copy(position = assetPlayedUs(asset).microseconds), io.github.yuroyami.kiteplayer.InterstitialEnd.Failed,
                ),
            )
            timedResumeUs = resumeUs?.let { it - (asset.heldFileUs - asset.heldItemUs) } ?: asset.heldItemUs
            endDetourState()
            // The time of the main content again, which the wait's position is one of.
            itemOriginMicros.value = asset.heldFileUs - asset.heldItemUs
        }
        val wait = if (asset == null) {
            playingAgain(session)(error)
        } else {
            Reconnect(
                error = error,
                startedNanos = clock.nanos(),
                atUs = resumeUs,
                duration = asset.mainDuration,
                video = asset.video,
                audio = asset.audio,
                subtitle = asset.subtitle,
                secondary = tracks.selectedSecondarySubtitle,
                timeline = session.timeline?.takeUnless { it.growing },
                run = if (session.timeline?.growing == true) 0 else session.run,
            )
        }
        val waiting = pendingSeek.takeIf { wait.atUs != null }
        // Not after an asset, whose list is the main content's no more than its own.
        teardownSession(rebuilds = asset == null)
        takeSeekInto(wait, waiting)
        // The variants that failed may have failed for the network (#1459).
        variantsLeftOut.clear()
        reconnect = wait
        // The position the wait reports is the one the item opens again at, as after a seek in the
        // wait. The last pass published one from up to a pass earlier.
        wait.atUs?.let { publishedPositionMicros.value = it }
        networkBack.value = false
        networkWasLost.value = false
        wait.watch = watchNetwork(recovery)
        nextReconnectIn(wait)
        warn(PlaybackWarning.Reconnecting(error))
        setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
        publishSnapshot()
        return true
    }

    /**
     * How to open what [session] plays again where it is, for the error it is given. The choices are
     * read now, because a teardown takes them away.
     */
    private fun playingAgain(session: OpenSession): (PlaybackError) -> Reconnect {
        fun choice(index: Int?) = index?.let { StreamChoice.At(it) } ?: StreamChoice.None
        val atUs = if (session.source.seekable) currentPosition().micros else null
        val duration = publishedDuration(session)
        val video = choice(session.videoStream?.index)
        val audio = choice(session.audioStream?.index)
        val subtitle = choice(session.selectedSubtitleStream?.index)
        val secondary = tracks.selectedSecondarySubtitle
        // A live stream in runs opens again at its live edge, with no run asked for (#706).
        val timeline = session.timeline?.takeUnless { it.growing }
        val run = if (session.timeline?.growing == true) 0 else session.run
        return { error -> Reconnect(error, clock.nanos(), atUs, duration, video, audio, subtitle, secondary, timeline, run) }
    }

    /**
     * Ends the seek that waited when the session went away. [waiting] is where the viewer wants to
     * be, so the item opens again there rather than where it stopped (#713), and its callers hear
     * that it applied.
     */
    private fun takeSeekInto(wait: Reconnect, waiting: SeekRequest?) {
        pendingSeek = null
        if (waiting != null) {
            seekWhileReconnecting(wait, waiting, null)
            resolveSeekReplies(SeekResult.Applied(Pts(checkNotNull(wait.atUs))))
        } else {
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        }
        clearSeekMaskUnlessPending()
    }

    /**
     * Opens [item] again as [wait] says, at once, after another variant of it did not open (#1459).
     * When that fails too, it is a wait for the network where the recovery asks for one, and the end
     * of the item where it does not.
     */
    private fun openVariantBefore(wait: Reconnect, item: MediaItem?) {
        media = item
        takeSeekInto(wait, pendingSeek.takeIf { wait.atUs != null })
        wait.atOnce = true
        wait.nextAttemptNanos = clock.nanos()
        reconnect = wait
        wait.atUs?.let { publishedPositionMicros.value = it }
        networkBack.value = false
        networkWasLost.value = false
        wait.watch = config.network.recovery?.let(::watchNetwork)
        wakeIn(1.milliseconds)
        setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
        publishSnapshot()
    }

    /** Watches the network status of [recovery], or the installed one, for the wait (#461). */
    private fun watchNetwork(recovery: io.github.yuroyami.kiteplayer.NetworkRecovery): AutoCloseable? {
        val status = recovery.status ?: io.github.yuroyami.kiteplayer.spi.MediaIoProviders.networkStatus() ?: return null
        return try {
            status.watch { online ->
                if (!online) {
                    networkWasLost.value = true
                } else if (networkWasLost.getAndSet(false)) {
                    networkBack.value = true
                }
            }
        } catch (failure: Exception) {
            // The timer alone tries then, as on a platform with no status.
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the network status could not be watched: ${failure.message}")
            null
        }
    }

    /** Sets when [wait] tries next: 1, 2, 4 and 8 seconds after the attempt before, then every 10. */
    private fun nextReconnectIn(wait: Reconnect) {
        val delay = RECONNECT_DELAYS.getOrElse(wait.attempts) { RECONNECT_DELAY_MAX }
        wait.nextAttemptNanos = clock.nanos() + delay.inWholeNanoseconds
        wakeIn(delay)
    }

    /** Ends the wait and stops watching the network (#461). */
    private fun endReconnect() {
        val wait = reconnect ?: return
        reconnect = null
        val _ = runCatching { wait.watch?.close() }
        snapshotDirty = true
    }

    /**
     * Each pass of a wait for the network (#461): gives up at the limit, and otherwise opens the item
     * again when its time has come or the network status reported a network again.
     */
    private suspend fun handleReconnect() {
        val wait = reconnect ?: return
        val now = clock.nanos()
        val maxWait = config.network.recovery?.maxWait ?: Duration.ZERO
        if (!wait.atOnce && maxWait.isFinite() && now - wait.startedNanos >= maxWait.inWholeNanoseconds) {
            endReconnect()
            fail(wait.error)
            return
        }
        if (!networkBack.getAndSet(false) && now < wait.nextAttemptNanos) {
            wakeIn((wait.nextAttemptNanos - now).nanoseconds)
            return
        }
        val item = media ?: run {
            endReconnect()
            return
        }
        wait.attempts++
        try {
            requestedEpoch = requestedEpoch.next()
            val rebuilt = buildSession(
                wait.timeline?.itemFor(wait.run, item) ?: item,
                wait.video,
                wait.audio,
                wait.subtitle,
                // From where it played, as a rebuild reads, not from byte 0 (#812).
                startUs = wait.atUs ?: 0L,
                run = wait.run,
                timeline = wait.timeline,
                plain = wait.timeline == null,
            )
            session = rebuilt
            // As a rebuild: fresh decoders stamp the first epoch, and the reposition aligns them.
            flushDecoders(rebuilt, requestedEpoch)
            clearBuffers(rebuilt, requestedEpoch)
            rebuilt.videoParked.value = !videoEnabled
            startWorkers(rebuilt)
            when (awaitInitialFill(rebuilt)) {
                FillOutcome.WorkerFinished -> throw workerOutcomeException(rebuilt, "before the item could refill after the network came back")
                FillOutcome.TimedOut -> warn(
                    PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE after the item was opened again"),
                )
                FillOutcome.Ready -> Unit
                // A stop or a close is waiting, and it ends the wait.
                FillOutcome.Preempted -> {
                    teardownSession()
                    return
                }
            }
            wait.atUs?.let { at ->
                if (pendingSeek == null && rebuilt.source.seekable) {
                    pendingSeek = SeekRequest(SeekTarget.Absolute(Pts(at)), SeekMode.Precise)
                }
            }
            endReconnect()
            restoreSubtitleState(wait.secondary)
            refreshTypesetting()
            if (rebuilt.videoStream == null) clearRendererPicture()
            setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
            publishSnapshot()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (preempted: OpenPreempted) {
            teardownSession()
        } catch (failure: Throwable) {
            val error = classify(failure, item)
            teardownSession()
            val waits = !wait.atOnce || config.network.recovery != null && readsOverNetwork(item.uri)
            if (waits && (error is PlaybackError.SourceStalled || error is PlaybackError.SourceUnavailable)) {
                if (wait.atOnce) warn(PlaybackWarning.Reconnecting(error))
                wait.atOnce = false
                nextReconnectIn(wait)
                snapshotDirty = true
            } else {
                endReconnect()
                fail(error)
            }
        }
    }

    /**
     * A seek during a wait for the network (#461): it moves where the item opens again, and is
     * answered at once. Only for an item that could seek, which [seekRejection] checks.
     */
    private fun seekWhileReconnecting(wait: Reconnect, request: SeekRequest, reply: CompletableDeferred<SeekResult>?) {
        val from = wait.atUs ?: 0L
        val origin = itemOriginMicros.value
        wait.timeline?.let { timeline ->
            // The position on the edition's timeline, and the run that plays it (#501).
            val itemUs = timelineTarget(timeline, request, origin, from)
            val run = timeline.runAt(itemUs)
            val at = timeline.runs[run].fileUsAt(itemUs)
            wait.run = run
            wait.atUs = at
            itemOriginMicros.value = timeline.runs[run].originUs
            publishedPositionMicros.value = at
            maskedSeekTargetMicros.value = NO_SEEK_MASK
            progressState.value = progressState.value.copy(position = itemUs.microseconds)
            // In the item's time, as every other seek answers (#798).
            reply?.complete(SeekResult.Applied(Pts(itemUs)))
            return
        }
        val target = when (val to = request.target) {
            is SeekTarget.Absolute -> to.position.micros
            is SeekTarget.Relative -> from + to.offset.inWholeMicroseconds
        }
        val endUs = wait.duration?.let { origin + it.inWholeMicroseconds }
        val at = target.coerceAtLeast(origin).let { if (endUs != null) it.coerceAtMost(endUs) else it }
        wait.atUs = at
        publishedPositionMicros.value = at
        maskedSeekTargetMicros.value = NO_SEEK_MASK
        progressState.value = progressState.value.copy(position = itemTime(at).microseconds)
        // In the item's time, as resolveSeekReplies answers every other seek (#798).
        reply?.complete(SeekResult.Applied(Pts(itemTime(at))))
    }

    /**
     * Whether [session]'s silent stretches are cut (#429): while the setting is on, no picture is
     * shown and the stream is not live. A picture would have to follow each cut, and a live stream
     * cut would only reach its live edge sooner and wait there. Turning a video back on seeks to
     * where the sound is, so the cuts made while it was off need nothing of the picture.
     */
    private fun cutsSilence(session: OpenSession): Boolean {
        if (!skipSilence || session.source.realTime) return false
        val picture = session.videoStream
        return picture == null || picture.isCoverArt || picture.isSparse || session.videoParked.value
    }

    /** Hands [cutsSilence] to [session]'s audio, which applies it from the next buffer. */
    private fun syncSilenceSkip(session: OpenSession) {
        val audio = session.audio ?: return
        val cuts = cutsSilence(session)
        if (audio.skipSilence != cuts) audio.skipSilence = cuts
    }

    /**
     * Shows the tag changes the listener has now heard (#423): each one the demux lane read whose
     * packet the published position has reached, the last of them standing. A change still ahead
     * wakes the actor when it lands.
     */
    private fun showHeardTags(session: OpenSession) {
        val waiting = session.tagChanges.value
        if (waiting.isEmpty()) return
        val heardUs = publishedPositionMicros.value
        val ready = waiting.takeWhile { (atUs, _) -> atUs <= heardUs }
        if (ready.isNotEmpty()) {
            // Only the demux lane appends, so the first ones are still these.
            session.tagChanges.update { it.drop(ready.size) }
            session.shownTags = ready.last().second
            publishSnapshot()
        }
        if (status == PlaybackStatus.Playing) {
            waiting.getOrNull(ready.size)?.let { (atUs, _) ->
                wakeIn(((atUs - heardUs) / workers.wakeRate()).toLong().coerceAtLeast(0L).microseconds)
            }
        }
    }

    /**
     * Replaces the playing item's title, artist and album (#423), in [media] and in the queue, and
     * takes away the song title the stream last sent, so the two replace each other whichever came
     * last. Nothing is opened again.
     */
    private fun applyItemDetails(command: CoreCommand.SetItemDetails) {
        val active = session
        val item = media
        if (active == null || item == null) {
            command.reply.completeExceptionally(IllegalStateException("setItemDetails needs an open media item"))
            return
        }
        val changed = item.copy(title = command.title, artist = command.artist, album = command.album)
        media = changed
        if (queueIndex in queueItems.indices && queueItems[queueIndex] == item) {
            queueItems = queueItems.toMutableList().also { it[queueIndex] = changed }
        }
        active.shownTags = active.shownTags.filterKeys { !it.equals("StreamTitle", ignoreCase = true) }
        publishSnapshot()
        command.reply.complete(Unit)
    }

    private suspend fun applySecondarySubtitle(command: CoreCommand.SelectSecondarySubtitle) {
        val session = this.session
        if (session == null) {
            command.reply.completeExceptionally(IllegalStateException("selectSecondarySubtitle needs an open media item"))
            return
        }
        val track = command.track
        if (track != null && track == tracks.selectedSubtitle) {
            command.reply.completeExceptionally(
                IllegalArgumentException("subtitle track $track is already the primary; one track cannot fill both slots"),
            )
            return
        }
        val targetExternal = track?.takeIf(::isExternalSubtitle)
        val targetStream = track
            ?.takeUnless(::isExternalSubtitle)
            ?.let { id -> session.streams.firstOrNull { it.index == id.value && it.kind == TrackKind.Subtitle } }
        if (track != null && targetExternal == null && targetStream == null) {
            command.reply.completeExceptionally(
                IllegalArgumentException("no subtitle stream has index ${track.value}"),
            )
            return
        }
        // A secondary subtitle is a subtitle selected, and it may be the very track the forced
        // pictures were drawn from, so that lane lets go before this one reads it (#513).
        if (track != null) releaseForcedPictures(session)
        var preparedDecoder: io.github.yuroyami.kiteplayer.spi.SubtitleDecoder? = null
        if (targetStream != null) {
            preparedDecoder = try {
                session.backendSession.subtitleDecoders.firstNotNullOfOrNull { it.create(targetStream) }
            } catch (failure: Throwable) {
                throwIfOwnCancellation(failure)
                command.reply.complete(
                    TrackChange.Discarded("the secondary subtitle decoder could not be created${causeDetail(failure)}"),
                )
                return
            }
            if (preparedDecoder == null) {
                command.reply.complete(
                    TrackChange.Discarded("no decoder accepted subtitle stream ${targetStream.index}"),
                )
                return
            }
            try {
                preparedDecoder.flush(requestedEpoch)
            } catch (cancellation: CancellationException) {
                preparedDecoder.close()
                throw cancellation
            } catch (failure: Throwable) {
                val _ = runCatching { preparedDecoder.close() }
                command.reply.complete(
                    TrackChange.Discarded("the secondary subtitle decoder could not align to the live epoch${causeDetail(failure)}"),
                )
                return
            }
        }

        session.pendingSubtitle2Packet?.close()
        session.pendingSubtitle2Packet = null
        session.subtitle2DecoderMayHaveOutput = false
        session.subtitle2Drained = false
        session.subtitle2DrainRefusals = 0
        session.lastSubtitle2PruneCutoffUs = Long.MIN_VALUE
        val retired = session.subtitle2Decoder
        session.subtitle2Stream = targetStream
        session.subtitle2Decoder = preparedDecoder
        session.subtitle2Queue = targetStream?.let { session.subtitleQueues[it.index] }
        session.subtitle2Queue?.dropBefore(
            currentPosition().micros - CUE_PRUNE_BEHIND_MICROS,
            assumedDurationUs = CUE_PRUNE_BEHIND_MICROS,
        )
        session.subtitle2Cues = when {
            targetStream != null -> session.subtitleCueCaches.getValue(targetStream.index)
            targetExternal != null -> externalSubtitleTracks.firstOrNull { it.id == targetExternal }
                ?.cues?.let { externalCuesIn(session, it) } ?: mutableListOf()
            else -> mutableListOf()
        }
        selectedExternalSubtitle2 = targetExternal
        // Force the combined set to republish on the very next pass, gone cues included.
        session.publishedCueKey = null
        tracks = tracks.copy(selectedSecondarySubtitle = track)
        publishSnapshot()
        command.reply.complete(TrackChange.Applied(TrackKind.Subtitle, track))

        if (retired != null && retired !== preparedDecoder) {
            runCatching { retired.close() }.exceptionOrNull()?.let { failure ->
                warn(PlaybackWarning.ResourcesNotReleased("retired secondary subtitle decoder: ${failure.message}"))
            }
        }
    }

    private suspend fun withdrawSubtitleOverlay(session: OpenSession) {
        val rasterPublished = retireRasterJob(session)
        // The typeset lane's images are withdrawn with the rest: orphan every request first, then
        // wait for a render in flight, so nothing lands after the clear below.
        val typesetPublished = session.typeset?.let { lane ->
            lane.epoch.incrementAndGet()
            val _ = lane.job?.let { job -> job.cancel(); runCatching { job.join() } }
            lane.published.getAndSet(false)
        } ?: false
        if (session.publishedCueKey != null || typesetPublished || rasterPublished) {
            session.renderer.setOverlay(
                SubtitleOverlay(
                    images = emptyList(),
                    viewportWidth = session.publishedCanvas?.first ?: DEFAULT_SUBTITLE_CANVAS_WIDTH,
                    viewportHeight = session.publishedCanvas?.second ?: DEFAULT_SUBTITLE_CANVAS_HEIGHT,
                    contentHash = session.overlayGeneration.incrementAndGet(),
                ),
            )
        }
        session.publishedCueKey = null
        session.publishedCanvas = null
        // The drawn overlay and the published set are withdrawn together. Leaving the flow holding
        // the last cues would tell an application that text is on screen after it has been taken
        // off, which is the same defect the overlay withdrawal itself exists to prevent.
        cuesState.value = emptyList()
    }

    private fun discardSelection(kind: TrackKind, reason: String) {
        val request = pendingSelections.remove(kind) ?: return
        val track = request.track
        // The player's own choice was never a command, so its refusal names the track it gave up
        // on, as an open does for a stream nothing decodes.
        warn(
            if (request.returned) {
                PlaybackWarning.CommandRefused("resume the sound", reason)
            } else if (request.automatic && track != null) {
                PlaybackWarning.TrackDeselected(track, reason)
            } else {
                PlaybackWarning.CommandRefused("selectTrack", reason)
            },
        )
        request.reply.complete(TrackChange.Discarded(reason))
    }

    /**
     * Installs one caller's selection, displacing only a request for the SAME kind.
     *
     * The displaced caller is told `Superseded` and named the request that beat it. Completing it
     * normally, which is what happened before, meant two callers who asked for two different audio
     * tracks were both told they had won.
     */
    private fun queueSelection(kind: TrackKind, track: TrackId?, reply: CompletableDeferred<TrackChange>) {
        pendingSelections.put(kind, SelectionRequest(kind, track, reply))
            ?.reply?.complete(TrackChange.Superseded(kind, track))
    }

    /** Ends every waiting selection without applying it: a stop, a close, or no media left. */
    private fun discardPendingSelections(reason: String) {
        val discarded = pendingSelections.values.toList()
        pendingSelections.clear()
        discarded.forEach { it.reply.complete(TrackChange.Discarded(reason)) }
        pendingVariant?.reply?.completeExceptionally(IllegalStateException("selectVariant did not apply: $reason"))
        pendingVariant = null
        pendingProgram?.reply?.completeExceptionally(IllegalStateException("selectProgram did not apply: $reason"))
        pendingProgram = null
        pendingEdition?.reply?.completeExceptionally(IllegalStateException("selectEdition did not apply: $reason"))
        pendingEdition = null
        // The new settings are in force either way, so their callers have what they asked for.
        pendingReconfigures.forEach { it.complete(Unit) }
        pendingReconfigures.clear()
    }

    /**
     * The choice for one kind: what a waiting request asked for, or what is selected now.
     *
     * Null inside a request means "none" and not "choose for me": a caller that asks for no audio
     * must get no audio, and the automatic choice is what an open does rather than what a change
     * to one track does.
     */
    private fun choiceFor(
        requested: List<SelectionRequest>,
        kind: TrackKind,
        current: Int?,
    ): StreamChoice {
        val request = requested.firstOrNull { it.kind == kind }
            ?: return current?.let { StreamChoice.At(it) } ?: StreamChoice.None
        return request.track?.let { StreamChoice.At(it.value) } ?: StreamChoice.None
    }

    private class PreparedAudioPath(
        val playback: AudioPlayback,
        val sink: AudioSink,
        val negotiated: AudioFormat,
        /** The format the device was opened for. */
        val request: AudioFormat,
    )

    /**
     * The ReplayGain to apply to [stream], from the container's tags and the configured mode.
     *
     * Returns 1 when the feature is off or nothing usable was found, which is also what an
     * unclamped measurement of zero decibels returns; `PlayerSnapshot.appliedReplayGainDb` is what
     * tells those apart. The clamp holds the peak at full scale, whatever volume boost the consumer
     * allowed: the volume stage owns boosting, and the limiter behind it holds the peaks.
     *
     * [containerTags] is a PARAMETER rather than a read of `session`, and that is not a style
     * choice: both callers run while the session is still being assembled, so the field is null
     * there and every container tag was silently missed. The tests caught it because a cancelling
     * preamp came out at twice the level instead of the same one.
     */
    private fun replayGainFor(stream: PlayerStreamInfo?, containerTags: Map<String, String>, itemGainDb: Float?): Float {
        val mode = audioSettings.replayGain
        if (mode == ReplayGainMode.Off) return 1f
        val tags = parseReplayGain(
            container = containerTags,
            stream = stream?.metadata ?: emptyMap(),
        )
        return replayGainLinear(
            tags = tags,
            mode = mode,
            preampDb = audioSettings.replayGainPreampDb,
            fallbackDb = itemGainDb ?: audioSettings.replayGainFallbackDb,
        )
    }

    /** Every audio path is built here, so the open path and a track switch cannot disagree. */
    private fun newAudioPlayback(sink: AudioSink): AudioPlayback = AudioPlayback(
        sink,
        clock,
        onWarning = { warning ->
            // A refusal is reported once for the player, and the factory is not asked again.
            if (warning !is PlaybackWarning.ResamplerUnavailable || resamplerRefused.compareAndSet(false, true)) {
                warn(warning)
            }
        },
        downmix = config.audio.downmix,
        resampler = config.audio.resampler.takeUnless { resamplerRefused.value },
        upmix = config.audio.upmix,
    ).also {
        it.binauralDownmix = audioSettings.binauralDownmix
        it.outputDeviceId = audioSettings.outputDeviceId
    }

    /** Builds a dormant device path; ownership transfers only when the lane transaction commits. */
    private suspend fun prepareAudioPath(decoder: AudioDecoder, stream: PlayerStreamInfo?): PreparedAudioPath {
        val createdSink = createAudioSink(session?.audioContent ?: AudioContent.Music)
        var createdPlayback: AudioPlayback? = null
        try {
            val playback = newAudioPlayback(createdSink)
            createdPlayback = playback
            playback.speed = effectiveSpeed
            playback.preservePitch = preservePitch
            val negotiated = openOutput(playback, createdSink, decoder)
            warnIfOutputModeRefused(createdSink)
            playback.volume = volume
            playback.setDuckLevel(duckLevel)
            playback.muted = muted
            playback.replayGain = replayGainFor(stream, session?.source?.metadata ?: emptyMap(), session?.itemGainDb)
            playback.balance = balance
            playback.stereoMode = stereoMode
            playback.nightMode = nightMode
            playback.dialogueLevelDb = dialogueLevelDb
            playback.pitchSemitones = pitchSemitones
            playback.equalizer = equalizer
            playback.flush(requestedEpoch)
            return PreparedAudioPath(playback, createdSink, negotiated, decoder.outputFormat)
        } catch (cancellation: CancellationException) {
            if (createdPlayback != null) createdPlayback.close() else createdSink.close()
            throw cancellation
        } catch (failure: Throwable) {
            if (createdPlayback != null) createdPlayback.close() else createdSink.close()
            throw failure
        }
    }

    /**
     * Whether the open output is the one that [decoder]'s track would open (#1857). A receiver that takes
     * compressed sound fits that format only. Two layouts differ when both are known.
     */
    private fun outputFits(session: OpenSession, playback: AudioPlayback, decoder: AudioDecoder): Boolean {
        val opened = playback.passthrough?.copy(bitrate = 0L)
        if (opened != decoder.passing?.copy(bitrate = 0L)) return false
        val had = session.deviceRequest ?: return true
        val wants = decoder.outputFormat
        val hadMask = had.channelLayoutMask
        val wantsMask = wants.channelLayoutMask
        return had.sampleRate == wants.sampleRate && had.channels == wants.channels &&
            (hadMask == null || wantsMask == null || hadMask == wantsMask)
    }

    /** The output a new track plays on: [path], or the one that is open, which then stands for [request]. */
    private class OutputChoice(val path: PreparedAudioPath?, val request: AudioFormat?)

    /**
     * The output for [decoder]'s track in place of [old] (#1857). [old] plays on when the device answers
     * the new track with the same format, and when no new output opens. Compressed sound and samples
     * cannot share an output, so there a refusal throws.
     */
    private suspend fun replacementOutput(
        session: OpenSession,
        old: AudioPlayback,
        decoder: AudioDecoder,
        stream: PlayerStreamInfo,
    ): OutputChoice {
        val prepared = try {
            prepareAudioPath(decoder, stream)
        } catch (failure: Throwable) {
            throwIfOwnCancellation(failure)
            if (old.passthrough != null || decoder.passing != null) throw failure
            warn(
                PlaybackWarning.AudioDeviceChanged(
                    "no output opened for the format of the chosen track, which plays through the old one${causeDetail(failure)}",
                ),
            )
            // Still what the device was opened for, so the next change tries again.
            return OutputChoice(null, session.deviceRequest)
        }
        val plain = old.passthrough == null && decoder.passing == null
        val oldState = session.sink?.outputState
        val newState = prepared.sink.outputState
        val alike = prepared.negotiated == session.negotiatedFormat && oldState?.mode == newState?.mode &&
            oldState?.spatialized == newState?.spatialized
        if (!plain || !alike) return OutputChoice(prepared, prepared.request)
        prepared.playback.close()
        return OutputChoice(null, prepared.request)
    }

    /** Stops and closes [old], which another output replaces, with both sound lanes parked. */
    private suspend fun retireOutput(active: OpenSession, old: AudioPlayback) {
        retiredUnderruns += old.underruns
        retiredLimited += old.limitedFrames
        active.audioEventJob?.let { job ->
            job.cancel()
            active.jobs -= job
        }
        active.audioEventJob = null
        withContext(NonCancellable) {
            val _ = runCatching { old.stopDevice() }
            runCatching { old.close() }.exceptionOrNull()?.let { failure ->
                warn(PlaybackWarning.ResourcesNotReleased("retired audio output: ${failure.message}"))
            }
        }
    }

    private fun audioCacheRefusal(queue: PacketQueue, atUs: Long): String? {
        val first = queue.firstTimestampUs
            ?: return if (queue.isEndOfStream) {
                "audio stream ${queue.streamIndex} has no cached packet at the current position"
            } else {
                "audio stream ${queue.streamIndex} has not reached the current position cache yet"
            }
        val last = queue.lastTimestampUs
            ?: return "audio stream ${queue.streamIndex} has no provable timestamp coverage"
        if (first > atUs + AUDIO_SWITCH_MAX_START_GAP_US) {
            return "audio stream ${queue.streamIndex} starts ${first - atUs}us after the current position; " +
                "the live-cache latency bound is ${AUDIO_SWITCH_MAX_START_GAP_US}us"
        }
        val wantedAhead = minOf(
            config.buffer.readyDuration.inWholeMicroseconds,
            config.buffer.softTarget.inWholeMicroseconds,
        )
        if (!queue.isEndOfStream && last < atUs + wantedAhead) {
            return "audio stream ${queue.streamIndex} has only ${last - atUs}us cached ahead; " +
                "${wantedAhead}us is required for an uninterrupted live switch"
        }
        return null
    }

    private suspend fun closePreparedAudioDecoder(decoder: AudioDecoder?) {
        if (decoder == null) return
        withContext(NonCancellable + dispatchers.audioDecode) { runCatching { decoder.close() } }
    }

    private fun drainDecodedAudio(session: OpenSession) {
        while (true) {
            val buffer = session.decodedAudio.tryReceive().getOrNull() ?: break
            buffer.close()
            session.audioInFlight.decrementAndGet()
        }
        check(session.audioInFlight.value == 0) {
            "audio workers parked with ${session.audioInFlight.value} decoded buffers still owned"
        }
    }

    private fun resetAudioAfterTrackChange(session: OpenSession, selected: Boolean) {
        session.firstAudio.clear()
        session.audioEosRequested.value = false
        session.audioTailFlushed.value = false
        session.padSoundToUs.value = Long.MIN_VALUE
        session.soundPaddedToUs.value = Long.MIN_VALUE
        endOfStream.audioDecoderDrained = !selected
        endOfStream.tailRequestedNanos = 0
        endOfStream.tailAbandoned = false
        endOfStream.draining = false
        endOfStream.drainStartedNanos = 0
        endOfStream.sinkDrained = false
        endOfStream.drainFailed = false
        endOfStream.keepOpen = false
        session.audioStatus = if (selected) StreamStatus.Syncing else StreamStatus.Ready
        demuxUnderrunSeen = false
    }

    /** Asks the demux lane for [change] to what the source reads, after any change it has not made yet (#455). */
    private fun askToRead(session: OpenSession, change: ReadChange) {
        session.readChange.update { waiting -> waiting?.then(change) ?: change }
    }

    /**
     * Stops reading the sound at [index], a download of its own that nobody hears any more (#455).
     * The demux lane empties its queue when it makes the change.
     */
    private fun stopReadingSound(session: OpenSession, index: Int) {
        session.unreadSounds.update { it + index }
        askToRead(session, ReadChange(add = emptySet(), remove = setOf(index), readFromUs = null))
    }

    /**
     * Starts reading the sound at [index] for a switch to it (#455), from a little before the
     * position, and gives it [AUDIO_RENDITION_WAIT] to cover the position.
     */
    private fun fetchSound(session: OpenSession, index: Int) {
        session.arrivingSound?.let { other -> if (other.index != index) stopReadingSound(session, other.index) }
        session.unreadSounds.update { it - index }
        session.readChangeFailure.value = null
        val from = (currentPosition().micros - AUDIO_REFETCH_LEAD_US).coerceAtLeast(0L)
        askToRead(session, ReadChange(add = setOf(index), remove = emptySet(), readFromUs = from))
        session.arrivingSound = ArrivingSound(index, clock.nanos() + AUDIO_RENDITION_WAIT.inWholeNanoseconds)
    }

    /** True while the pending audio switch waits for a sound being fetched (#455). */
    private fun soundArriving(session: OpenSession): Boolean {
        val arriving = session.arrivingSound ?: return false
        return pendingSelections[TrackKind.Audio]?.track?.value == arriving.index
    }

    /**
     * The audio transaction. Only audio decode/feed park; demux continues filling every
     * alternate cache and video continues decoding/scheduling on the unchanged epoch.
     *
     * A sound that is a download of its own is fetched first (#455): the switch waits, with the
     * sound heard going on, until the fetched one covers the position, and then commits as any other.
     */
    private suspend fun inPlaceAudioChange(session: OpenSession): Boolean {
        val request = pendingSelections[TrackKind.Audio] ?: return false
        val currentLane = session.audioLane
        val targetStream = request.track?.let { id ->
            session.streams.firstOrNull { it.index == id.value && it.kind == TrackKind.Audio }
        }
        // A sound fetched for a switch that was then asked away from is not read on for nobody.
        session.arrivingSound?.let { arriving ->
            if (arriving.index != targetStream?.index) {
                stopReadingSound(session, arriving.index)
                session.arrivingSound = null
            }
        }

        val same = targetStream?.index == currentLane?.stream?.index || targetStream == null && currentLane == null
        // A sound that gives packets again plays on the same stream, with a decoder that starts over.
        if (same && !request.returned) {
            pendingSelections.remove(TrackKind.Audio)
            request.reply.complete(TrackChange.Applied(TrackKind.Audio, request.track))
            return true
        }

        val preflightAt = currentPosition()

        val targetQueue = targetStream?.let { session.audioQueues[it.index] }
        if (targetStream != null && targetQueue == null) {
            discardSelection(TrackKind.Audio, "audio stream ${targetStream.index} has no live packet cache")
            return true
        }
        if (targetStream != null && targetStream.index in session.unreadSounds.value) {
            fetchSound(session, targetStream.index)
            wakeIn(AUDIO_ARRIVAL_POLL)
            return true
        }
        val arriving = session.arrivingSound?.takeIf { it.index == targetStream?.index }
        if (arriving != null && targetQueue != null) {
            val failure = session.readChangeFailure.value
            val refusal = failure ?: audioCacheRefusal(targetQueue, preflightAt.micros)
            if (refusal != null) {
                if (failure == null && clock.nanos() < arriving.deadlineNanos) {
                    wakeIn(AUDIO_ARRIVAL_POLL)
                    return true
                }
                session.arrivingSound = null
                stopReadingSound(session, arriving.index)
                discardSelection(TrackKind.Audio, "the sound did not arrive within $AUDIO_RENDITION_WAIT: $refusal")
                return true
            }
        }
        if (targetQueue != null) {
            audioCacheRefusal(targetQueue, preflightAt.micros)?.let { reason ->
                discardSelection(TrackKind.Audio, reason)
                return true
            }
        }

        var preparedDecoder: AudioDecoder? = null
        var preparedPath: PreparedAudioPath? = null
        var openedFor = session.deviceRequest
        try {
            if (targetStream != null) {
                preparedDecoder = createAudioDecoder(session.backendSession, targetStream, decodeBecause = session.passthroughBlocked[targetStream.index])
                if (preparedDecoder == null) {
                    discardSelection(TrackKind.Audio, "no decoder accepted audio stream ${targetStream.index}")
                    return true
                }
                withContext(dispatchers.audioDecode) { preparedDecoder.flush(requestedEpoch) }
                val open = session.audio
                if (open == null) {
                    preparedPath = prepareAudioPath(preparedDecoder, targetStream)
                } else if (!outputFits(session, open, preparedDecoder)) {
                    val choice = replacementOutput(session, open, preparedDecoder, targetStream)
                    preparedPath = choice.path
                    openedFor = choice.request
                }
            }
        } catch (cancellation: CancellationException) {
            preparedPath?.playback?.close()
            closePreparedAudioDecoder(preparedDecoder)
            throw cancellation
        } catch (failure: Throwable) {
            preparedPath?.playback?.close()
            closePreparedAudioDecoder(preparedDecoder)
            discardSelection(
                TrackKind.Audio,
                "the target audio path could not be prepared${causeDetail(failure)}",
            )
            return true
        }

        val audioWorkers = listOfNotNull(session.audioDecodeWorker, session.audioFeedWorker)
        val parked = quiesceAll(audioWorkers, QUIESCE_DEADLINE).isEmpty()
        if (!parked) {
            audioWorkers.forEach { it.release(requestedEpoch) }
            preparedPath?.playback?.close()
            closePreparedAudioDecoder(preparedDecoder)
            discardSelection(
                TrackKind.Audio,
                "audio workers did not reach a safe switch boundary within $QUIESCE_DEADLINE",
            )
            return true
        }

        // Decoder construction and cooperative parking can take real wall time while audio A and
        // video continue. The transaction's boundary is therefore NOW, with both audio workers
        // parked, not the optimistic position sampled during preflight. Revalidate because the
        // demux lane may also have pruned the inactive cache while preparation was in flight.
        session.audio?.anchorClock()
        val commitAt = currentPosition()
        if (targetQueue != null) {
            audioCacheRefusal(targetQueue, commitAt.micros)?.let { reason ->
                audioWorkers.forEach { it.release(requestedEpoch) }
                preparedPath?.playback?.close()
                closePreparedAudioDecoder(preparedDecoder)
                discardSelection(TrackKind.Audio, reason)
                return true
            }
        }
        publishedPositionMicros.value = commitAt.micros

        val retired = session.audio?.takeIf { preparedPath != null }
        val playback = preparedPath?.playback ?: session.audio
        try {
            drainDecodedAudio(session)
            playback?.flush(requestedEpoch)
            tapsDiscontinuous()
        } catch (cancellation: CancellationException) {
            audioWorkers.forEach { it.release(requestedEpoch) }
            preparedPath?.playback?.close()
            closePreparedAudioDecoder(preparedDecoder)
            throw cancellation
        } catch (failure: Throwable) {
            audioWorkers.forEach { it.release(requestedEpoch) }
            preparedPath?.playback?.close()
            closePreparedAudioDecoder(preparedDecoder)
            session.audioDeviceNeedsStart = playRequested && currentLane != null
            discardSelection(TrackKind.Audio, "the audio ring refused the live swap${causeDetail(failure)}")
            return true
        }

        if (preparedPath != null) {
            if (retired != null) {
                retireOutput(session, retired)
                // As after a change of output: a paused one has no clock reading until it plays.
                if (!playRequested && session.heldPositionUs == NO_POSITION) session.heldPositionUs = commitAt.micros
            }
            session.audio = preparedPath.playback
            session.sink = preparedPath.sink
            session.negotiatedFormat = preparedPath.negotiated
            session.deviceRequest = preparedPath.request
        } else if (targetStream != null) {
            // A reused path still carries the previous stream's ReplayGain and peak clamp (#288).
            // Set here, after the ring flush succeeded, so a refused switch keeps the old gain.
            session.audio?.replayGain = replayGainFor(targetStream, session.source.metadata, session.itemGainDb)
            session.audio?.expectNewSource()
            session.deviceRequest = openedFor
        }
        targetQueue?.dropBefore(
            commitAt.micros - workers.audioSwitchHistoryUs(),
            assumedDurationUs = AUDIO_PRUNE_ASSUMED_PACKET_DURATION_US,
            untimedEndsByNext = true,
        )
        session.audioSwitchDiscardBeforeUs.value = if (targetStream == null) Long.MIN_VALUE else commitAt.micros
        val targetLane = if (targetStream != null && preparedDecoder != null && targetQueue != null) {
            AudioLane(targetStream, preparedDecoder, targetQueue)
        } else {
            null
        }
        session.installAudioLane(targetLane)
        resetAudioAfterTrackChange(session, targetLane != null)
        session.arrivingSound = null
        // The sound left behind is a download of its own that nobody hears now (#455).
        val leftBehind = currentLane?.stream?.index
        if (session.source.separateAudioRenditions && leftBehind != null && leftBehind != targetStream?.index) {
            stopReadingSound(session, leftBehind)
        }

        val retiredDecoder = currentLane?.decoder
        if (retiredDecoder != null && retiredDecoder !== preparedDecoder) {
            withContext(dispatchers.audioDecode) {
                runCatching { retiredDecoder.close() }.exceptionOrNull()?.let { failure ->
                    warn(PlaybackWarning.ResourcesNotReleased("retired audio decoder: ${failure.message}"))
                }
            }
        }
        audioWorkers.forEach { it.release(requestedEpoch) }
        // A session that opened with no sound has no sound lanes until one appears (#509).
        if (targetLane != null && session.audioDecodeWorker == null) startSoundLanes(session)
        if (preparedPath != null) {
            emitEvent(
                PlayerEvent.AudioFormatChanged(
                    preparedPath.negotiated.sampleRate,
                    preparedPath.negotiated.channels,
                ),
            )
            workers.startAudioEventCollector(session)
        }
        session.audioDeviceNeedsStart = playRequested && targetLane != null
        tracks = tracks.withSelection(TrackKind.Audio, request.track)
        // Before the reply, so a caller that awaited the audio reads the subtitle that goes with it,
        // and while the request is still pending, so a close that cancels this answers it.
        if (!request.returned) chooseSubtitleForAudio(session)
        publishSnapshot()
        pendingSelections.remove(TrackKind.Audio)
        request.reply.complete(TrackChange.Applied(TrackKind.Audio, request.track))
        if (request.automatic) emitEvent(PlayerEvent.TrackChosenByPlayer(TrackKind.Audio, request.track))
        return true
    }

    /**
     * Opens a new audio output after the one that plays said its format no longer fits (#563): the
     * sound moved from a receiver to two speakers, or the other way.
     *
     * The sink is replaced, never changed in place. The new one opens first, so a route that still
     * takes the same format costs nothing, and a refusal leaves the old one playing. Only the two
     * sound lanes park. The decoder, its queue and the picture go on, and the sound the old ring
     * held and nobody heard becomes silence of the same length, so the clock does not jump. mpv
     * and VLC restart their output the same way.
     */
    private suspend fun handleOutputChange() {
        val active = session
        askForReadableSound(active)
        takeDeviceChange(active)
        askForLivingOutput(active)
        val asked = outputChangeAsked.value ?: return
        val old = active?.audio
        val lane = active?.audioLane
        if (active == null || old == null || lane == null || asked.playback !== old) {
            // The output that asked is gone, and whatever replaced it opened on the new route.
            outputChangeAsked.compareAndSet(asked, null)
            return
        }
        // Each of these owns the sound lanes for now. The request waits for a later pass.
        if (seekPhase.isRunning || pendingSeek != null || pendingVideoRecovery != null || reopenPending) return
        if (TrackKind.Audio in pendingSelections || !active.ownsAudio) return
        // The next item takes over once this output has played its first sample. A dead one never
        // does, so the next item gives way and opens again after the change (#1099).
        if ((asked.replace || asked.setting) && pendingNext != null) dropPending(null)
        if (pendingNext != null || active.crossfade.value != null) return
        outputChangeAsked.compareAndSet(asked, null)
        // The last sound of the item is already in the ring, and a new ring would never get it.
        if (active.audioEosRequested.value || endOfStream.draining) return

        fun refused(why: String) =
            warn(
                PlaybackWarning.AudioDeviceChanged(
                    if (asked.setting) "${asked.detail}, $why" else "the device requested a format change: ${asked.detail}, $why",
                ),
            )

        // The decoder that goes with the new output: the one that plays, or another when the sound
        // starts or stops passing through to a receiver (#1148).
        var decoder = lane.decoder
        deviceChange?.let { change -> useDevice(change.id) }
        val prepared = try {
            decoder = decoderForNewOutput(active, lane, asked.replace)
            prepareAudioPath(decoder, lane.stream)
        } catch (cancellation: CancellationException) {
            if (decoder !== lane.decoder) closePreparedAudioDecoder(decoder)
            throw cancellation
        } catch (failure: Throwable) {
            if (decoder !== lane.decoder) closePreparedAudioDecoder(decoder)
            if (deviceChange != null) {
                // The caller hears of it, and the old device plays on (#1182).
                useDevice(old.outputDeviceId)
                endDeviceChange(deviceFailure(deviceChange?.id, failure))
                return
            }
            // One that moves later than its call, as after the end of an item, stays where it is.
            useDevice(old.outputDeviceId)
            refused("and no new output opened${causeDetail(failure)}")
            // Its units cannot be read and no output takes decoded sound, so there is no sound (#1178).
            if ((lane.decoder as? PassthroughDecoder)?.unreadable == true) loseBrokenSound(active, BrokenSound(lane, failure))
            return
        }
        // An output that is dead goes even when the new one is just like it, and so does one that
        // plays in another mode, which the snapshot tells the app (#1099).
        val wasPassing = lane.decoder.passing != null
        val sameMode = prepared.sink.outputState?.mode == active.sink?.outputState?.mode
        if (!asked.replace && !asked.setting && sameMode && prepared.negotiated == active.negotiatedFormat) {
            prepared.playback.close()
            if (decoder !== lane.decoder) closePreparedAudioDecoder(decoder)
            return
        }

        val audioWorkers = listOfNotNull(active.audioDecodeWorker, active.audioFeedWorker)
        if (quiesceAll(audioWorkers, QUIESCE_DEADLINE).isNotEmpty()) {
            audioWorkers.forEach { it.release(requestedEpoch) }
            prepared.playback.close()
            if (decoder !== lane.decoder) closePreparedAudioDecoder(decoder)
            if (deviceChange != null) {
                useDevice(old.outputDeviceId)
                endDeviceChange(deviceFailure(deviceChange?.id, IllegalStateException("the sound did not stop within $QUIESCE_DEADLINE")))
                return
            }
            refused("and the sound did not reach a safe boundary within $QUIESCE_DEADLINE")
            return
        }

        old.anchorClock()
        val commitAt = currentPosition()
        publishedPositionMicros.value = commitAt.micros
        retireOutput(active, old)
        active.audio = prepared.playback
        active.sink = prepared.sink
        active.negotiatedFormat = prepared.negotiated
        active.deviceRequest = prepared.request
        if (decoder !== lane.decoder) {
            active.installAudioLane(AudioLane(lane.stream, decoder, lane.queue))
            closePreparedAudioDecoder(lane.decoder)
        }
        // The feed lane fills from here to its next buffer with silence, as after a track change.
        active.audioSwitchDiscardBeforeUs.value = commitAt.micros
        active.firstAudio.clear()
        active.audioStatus = StreamStatus.Syncing
        demuxUnderrunSeen = false
        // A paused output has no clock reading until it plays, and the position would fall back to
        // the last picture. It stays where the listener paused, and the next play lets go of it.
        if (!playRequested && active.heldPositionUs == NO_POSITION) active.heldPositionUs = commitAt.micros
        audioWorkers.forEach { it.release(requestedEpoch) }
        emitEvent(PlayerEvent.AudioFormatChanged(prepared.negotiated.sampleRate, prepared.negotiated.channels))
        workers.startAudioEventCollector(active)
        active.audioDeviceNeedsStart = playRequested
        // Silence cannot fill the gap in compressed sound, so its first unit moved the clock by what
        // the old output still held. A seek reads the sound again from here (#1267).
        if (decoder.passing != null && !wasPassing && active.source.seekable && pendingSeek == null) {
            queueSeek(SeekRequest(SeekTarget.Absolute(commitAt), SeekMode.Precise), null)
        } else if (outputStood === active) {
            // The picture went on at half speed while the sound stood (#1147).
            rejoinAt(active, commitAt)
        }
        publishSnapshot()
        endDeviceChange()
    }

    /**
     * Takes the device a caller chose (#1182): at once while nothing sounds, and with a new output
     * otherwise. An item in its last buffer keeps its output, and the output moves when it plays on.
     */
    private suspend fun takeDeviceChange(active: OpenSession?) {
        val sounding = active?.audio?.takeIf {
            active.audioLane != null && !active.audioEosRequested.value && !endOfStream.draining
        }
        val wanted = deviceChange.let { if (it != null) it.id else audioSettings.outputDeviceId }
        if (sounding != null && sounding.outputDeviceId != wanted) {
            reopenOutputFor("the app chose another output device")
            return
        }
        if (deviceChange == null) return
        useDevice(wanted)
        publishSnapshot()
        endDeviceChange()
    }

    /** Makes every later sink on the device [id] names. A sink kept for the old one goes. */
    private suspend fun useDevice(id: String?) {
        if (audioSettings.outputDeviceId == id) return
        audioSettings = audioSettings.copy(outputDeviceId = id)
        probedSink?.let { kept -> withContext(NonCancellable) { runCatching { kept.close() } } }
        probedSink = null
    }

    private fun deviceFailure(id: String?, failure: Throwable): PlaybackException {
        val error = (failure as? PlaybackException)?.error as? PlaybackError.AudioDeviceUnavailable
        return PlaybackException(error ?: PlaybackError.AudioDeviceUnavailable(id ?: "default", failure.message ?: "it did not open"))
    }

    /**
     * The decoder for an output that opens now: [lane]'s own, unless the new output passes the
     * compressed sound through and the old one did not, or the other way (#1148).
     */
    private suspend fun decoderForNewOutput(active: OpenSession, lane: AudioLane, outputDied: Boolean): AudioDecoder {
        val passed = lane.decoder.passing != null
        if (audioSettings.outputMode != AudioOutputMode.Passthrough && !passed) return lane.decoder
        // A receiver that says yes and dies each time would be opened for ever.
        if (passed && outputDied && ++active.passthroughDeaths > 1) {
            active.passthroughBlocked[lane.stream.index] = "the output stopped taking the compressed sound"
        }
        val planned = createAudioDecoder(
            active.backendSession, lane.stream, decodeBecause = active.passthroughBlocked[lane.stream.index],
        ) ?: error("no decoder accepted audio stream ${lane.stream.index}")
        if (!passed && planned.passing == null) {
            closePreparedAudioDecoder(planned)
            return lane.decoder
        }
        withContext(dispatchers.audioDecode) { planned.flush(requestedEpoch) }
        return planned
    }

    /** Opens the output again with a setting that the pipeline or the output reads only when it is made (#1267). */
    private fun reopenOutputFor(what: String) {
        val playback = session?.audio ?: return
        outputChangeAsked.update { waiting ->
            OutputChange(playback, what, replace = waiting?.playback === playback && waiting.replace, setting = true)
        }
    }

    /** Watches the output that plays for a stop it says nothing about. Actor only (#1147). */
    private var outputWatch: OutputWatch? = null

    /**
     * Opens the output again once the sound stood still for [OUTPUT_STANDS] with sound waiting (#1147).
     * An output that played and then takes nothing says nothing, and the clock and the picture stop
     * with it. The new output is watched from its first sample on, so a device that never starts is
     * opened once and not for ever. The item does not fail, because a phone call looks the same from
     * here. A page's output waits for its viewer, so nothing is asked there.
     */
    private fun askForLivingOutput(active: OpenSession?) {
        val playback = active?.audio?.takeIf {
            status == PlaybackStatus.Playing && active.audioLane != null && !browserOwnsSockets && it.buffered > Duration.ZERO
        }
        if (playback == null) {
            outputWatch = null
            return
        }
        val watch = outputWatch?.takeIf { it.playback === playback } ?: OutputWatch(playback).also { outputWatch = it }
        val soundUs = playback.position()?.micros ?: return
        if (outputStood === active && watch.moves(soundUs)) {
            // The new output took its time, and the picture went on without it. They go on together
            // from the picture, which is the position the viewer saw meanwhile.
            outputStood = null
            val pictureUs = active?.lastVideoPtsUs?.value ?: NO_POSITION
            if (pictureUs != NO_POSITION && pictureUs - soundUs > STOOD_LEAD_US) rejoinAt(active, Pts(pictureUs))
        }
        if (!watch.standsFor(soundUs, clock.nanos(), OUTPUT_STANDS)) return
        outputStood = active
        outputChangeAsked.value = OutputChange(playback, "the output took no sound for $OUTPUT_STANDS", replace = true)
    }

    /** The session whose output stood still, until the new one plays. Actor only. */
    private var outputStood: OpenSession? = null

    /** Reads the sound and the picture of [active] again from [position], where one of them had run ahead. */
    private fun rejoinAt(active: OpenSession?, position: Pts) {
        if (active?.source?.seekable != true || pendingSeek != null || seekPhase.isRunning) return
        queueSeek(SeekRequest(SeekTarget.Absolute(position), SeekMode.Precise), null)
    }

    /** Asks for an output that decodes when the units of the sound cannot be read for a receiver (#1178). */
    private fun askForReadableSound(active: OpenSession?) {
        val lane = active?.audioLane ?: return
        val passing = lane.decoder as? PassthroughDecoder ?: return
        val playback = active.audio ?: return
        if (!passing.passes || !passing.unreadable || lane.stream.index in active.passthroughBlocked) return
        val why = "the ${passing.format.encoding} units of this track are in a form that does not pass through"
        active.passthroughBlocked[lane.stream.index] = why
        outputChangeAsked.value = OutputChange(playback, why, replace = true)
    }

    /**
     * Plays the sound again when its stream, over for now, gives packets again (#570). The demux
     * lane ended the stream's queue when a full read-ahead found it empty, so its decoder drained
     * and the picture played on. The sound comes back as a change to the same track does: it waits
     * until its packets cover the position, and then a new decoder takes the queue.
     */
    private fun askForReturnedSound(session: OpenSession) {
        val gap = session.soundGap.value ?: return
        val lane = session.audioLane
        if (lane == null || lane.stream.index != gap.index) {
            session.soundGap.compareAndSet(gap, null)
            return
        }
        // The actor looks again by itself while it plays, because the demux lane cannot wake it.
        if (status == PlaybackStatus.Playing) wakeIn(AUDIO_ARRIVAL_POLL)
        if (!gap.returned || pendingSelections.isNotEmpty() || pendingSeek != null) return
        if (audioCacheRefusal(lane.queue, currentPosition().micros) != null) return
        if (!session.soundGap.compareAndSet(gap, null)) return
        pendingSelections[TrackKind.Audio] =
            SelectionRequest(TrackKind.Audio, TrackId(gap.index), CompletableDeferred(), returned = true)
    }

    /** [SOUND_REPAIR_WINDOW] after the time a decoder that hangs is given first (#1275). */
    private fun soundRepairWindow(): Duration =
        SOUND_REPAIR_WINDOW + (config.buffer.decoderTimeout.takeIf { it.isFinite() } ?: Duration.ZERO)

    /**
     * Gives the sound a new decoder after its own threw (#1139). The queue, the output and the picture
     * go on, and the sound skips what the broken decoder held. When the new one throws within
     * [soundRepairWindow] the sound goes, and an item with no picture fails, because sound was all it had.
     */
    private suspend fun replaceBrokenSound(session: OpenSession) {
        val broken = session.brokenSound.value ?: return
        if (session.audioLane !== broken.lane) {
            session.brokenSound.compareAndSet(broken, null)
            return
        }
        if (seekPhase.isRunning || pendingSeek != null) {
            wakeIn(AUDIO_ARRIVAL_POLL)
            return
        }
        session.brokenSound.compareAndSet(broken, null)
        val lane = broken.lane
        val again = session.soundRepairedNanos != Long.MIN_VALUE &&
            clock.nanos() - session.soundRepairedNanos < soundRepairWindow().inWholeNanoseconds
        val fresh = if (again) {
            null
        } else {
            try {
                createAudioDecoder(session.backendSession, lane.stream, decodeBecause = session.passthroughBlocked[lane.stream.index])
                    ?.also { made -> withContext(dispatchers.audioDecode) { made.flush(requestedEpoch) } }
            } catch (failure: Throwable) {
                throwIfOwnCancellation(failure)
                null
            }
        }
        val worker = session.audioDecodeWorker
        if (fresh == null || worker == null || quiesceAll(listOf(worker), QUIESCE_DEADLINE).isNotEmpty()) {
            closePreparedAudioDecoder(fresh)
            loseBrokenSound(session, broken)
            // After the choice is made, so a worker that did park goes on to an ordinary lane change.
            if (fresh != null) worker?.release(requestedEpoch)
            return
        }
        session.installAudioLane(AudioLane(lane.stream, fresh, lane.queue))
        // A seek that ended without its sound leaves packets of before the target in the queue.
        if (session.firstAudio.of(requestedEpoch) == null) {
            session.audioSwitchDiscardBeforeUs.value = currentPosition().micros
        }
        session.soundRepairedNanos = clock.nanos()
        closePreparedAudioDecoder(lane.decoder)
        worker.release(requestedEpoch)
        io.github.yuroyami.kiteplayer.KiteLog.log(
            "kiteplayer", "the ${lane.stream.codec} decoder was made again after it failed${causeDetail(broken.cause)}",
        )
    }

    /** The sound cannot be decoded: the picture goes on without it, and an item with no picture fails. */
    private suspend fun loseBrokenSound(session: OpenSession, broken: BrokenSound) {
        val stream = broken.lane.stream
        val detail = broken.cause.message ?: broken.cause.toString()
        if (session.video == null) {
            teardownSession()
            fail((broken.cause as? PlaybackException)?.error ?: PlaybackError.DecoderFailed(stream.codec, detail, broken.cause))
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
            return
        }
        warn(PlaybackWarning.TrackDeselected(TrackId(stream.index), "its decoder failed again: $detail"))
        // A choice the caller made meanwhile stands.
        if (TrackKind.Audio !in pendingSelections) {
            pendingSelections[TrackKind.Audio] =
                SelectionRequest(TrackKind.Audio, null, CompletableDeferred(), automatic = true)
        }
    }

    /** Audio/subtitle are live transactions; only video selection rebuilds the session. */
    private suspend fun handleTrackChanges() {
        // A seek or another track needs the source, which a failed read already took away (#1144).
        session?.let { active -> active.readFailure?.takeIf { needsSource() }?.let { settleFailedRead(active, it) } }
        // A renderer failure has already torn the old graph down. The recovery reopen folds these
        // choices into its one replacement graph so nothing is lost and no second open happens.
        if (pendingVideoRecovery != null) return
        // An edition change opens the item again on its own, and selections wait for the pass after (#501).
        pendingEdition?.let { request ->
            pendingEdition = null
            changeEdition(request)
            return
        }
        // A linked file of an ordered edition plays under the main file's tracks, whose numbers
        // name none of its own, so every change there rebuilds it with the streams that match (#501).
        val linked = session?.let { it.timeline?.isLinked(it.run) } == true
        if (!reopenPending) session?.let { replaceBrokenSound(it) }
        if (!reopenPending && !linked) session?.let { askForReturnedSound(it) }
        if (pendingSelections.isEmpty() && !reopenPending) return
        // A picture the demux lane reads into a cache plays in place, as a sound does (#527).
        if (!reopenPending && !linked) session?.let { inPlacePictureChange(it) }
        // Owner report 2026-08-26: a subtitle-only change must not ride the full
        // reopen below, which was built for video and audio switches and visibly interrupts
        // playback. Container subtitle tracks get the same in-place treatment external subtitles
        // always had. A refusal (demux would not park, stale id, external target) discards the
        // pending entry instead: the rebuild below runs for the kinds this branch does not take,
        // which is video, and for an audio or subtitle change it never reached.
        if (TrackKind.Video !in pendingSelections && !reopenPending && !linked) {
            val active = session
            if (active != null) {
                if (TrackKind.Subtitle in pendingSelections) inPlaceContainerSubtitleChange(active)
                if (TrackKind.Audio in pendingSelections) inPlaceAudioChange(active)
                if (pendingSelections.isEmpty()) return
                // The switch waits for a sound being fetched, with the one heard going on (#455).
                if (pendingSelections.keys == setOf(TrackKind.Audio) && soundArriving(active)) return
            }
        }
        // A variant change with nothing beside it is first asked of the source, which may make it
        // between two segments, with no new open (#464).
        pendingVariant?.let { request ->
            val active = session
            val alone = pendingSelections.isEmpty() && pendingProgram == null && !pendingRejoin && pendingReconfigures.isEmpty()
            if (active != null && alone && variantReopens !== request) {
                if (variantInPlace !== request) startVariantInPlace(active, request)
                return
            }
        }
        // A source that cannot seek cannot come back to the position after a new open, so a
        // variant it would not take in place is refused.
        pendingVariant?.let { request ->
            if (session?.source?.seekable == false) {
                pendingVariant = null
                request.reply.completeExceptionally(UnsupportedOperationException(VARIANT_NEEDS_SEEK))
                if (pendingSelections.isEmpty() && !reopenPending) {
                    variantReopens = null
                    return
                }
            }
        }
        variantReopens = null
        // Taken and cleared together: everything asked for so far rides ONE rebuild, and a request
        // arriving during it belongs to the next one.
        val requested = pendingSelections.values.toList()
        pendingSelections.clear()
        // A variant or programme change reopens the item on the chosen one, through the same
        // rebuild.
        val variantRequest = pendingVariant
        pendingVariant = null
        val programRequest = pendingProgram
        pendingProgram = null
        // A rejoin keeps every choice as it was: the stream is the same one, opened again.
        pendingRejoin = false
        // Changed settings keep every choice too, and are answered with the programme's caller.
        val others = pendingReconfigures + listOfNotNull(programRequest?.reply)
        pendingReconfigures.clear()
        val reopening = variantRequest != null || programRequest != null
        val current = session
        val item = sessionItem()?.let { open ->
            var demux = open.demux
            if (variantRequest != null) demux = demux.copy(variant = variantRequest.index)
            if (programRequest != null) demux = demux.copy(program = programRequest.number)
            if (demux == open.demux) open else open.copy(demux = demux)
        }
        if (current == null || item == null) {
            requested.forEach {
                it.reply.complete(
                    TrackChange.Discarded("no media is open, so the selection had nothing to apply to"),
                )
            }
            variantRequest?.reply?.completeExceptionally(IllegalStateException("no media is open"))
            others.forEach { it.completeExceptionally(IllegalStateException("no media is open")) }
            return
        }
        val opened = media
        if (detour == null) media = item
        val at = currentPosition()
        val wasPlaying = playRequested
        val secondaryBefore = tracks.selectedSecondarySubtitle
        val audioBefore = current.audioStream?.index
        // What plays now, for a new variant that does not open (#1459).
        val before = if (variantRequest != null && detour == null) playingAgain(current) else null
        // A live sender cannot be sought back, so a programme change joins it where it is now.
        val seekBack = current.source.seekable
        // Another variant numbers its streams its own way, and another programme has tracks of its
        // own, so what was not asked for is chosen again.
        fun keptOrChosen(kind: TrackKind, index: Int?): StreamChoice = when {
            !reopening || requested.any { it.kind == kind } -> choiceFor(requested, kind, index)
            index == null -> StreamChoice.None
            else -> StreamChoice.Auto
        }
        // A request names a track of the main file, which in a linked file of an ordered edition is
        // the stream that matches it; what was not asked for keeps its stream of that file (#501).
        val linkedTimeline = current.timeline?.takeIf { it.isLinked(current.run) }
        fun linkedChoice(kind: TrackKind, kept: Int?): StreamChoice {
            val request = requested.firstOrNull { it.kind == kind } ?: return kept?.let { StreamChoice.At(it) } ?: StreamChoice.None
            val ofKind = linkedTimeline!!.mainStreams.filter { it.kind == kind }
            val stream = request.track?.let { id -> ofKind.firstOrNull { it.index == id.value } } ?: return StreamChoice.None
            return StreamChoice.Like(stream, ofKind.indexOf(stream))
        }
        val video = if (linkedTimeline != null) {
            linkedChoice(TrackKind.Video, current.videoStream?.index)
        } else {
            keptOrChosen(TrackKind.Video, current.videoStream?.index)
        }
        val audio = if (linkedTimeline != null) {
            linkedChoice(TrackKind.Audio, current.audioStream?.index)
        } else {
            keptOrChosen(TrackKind.Audio, current.audioStream?.index)
        }
        // An external subtitle target means NO container stream: the rebuild deselects
        // whatever container track was timing cues, and the external table applies afterwards.
        val subtitleRequest = requested.firstOrNull { it.kind == TrackKind.Subtitle }
        val subtitle = when {
            subtitleRequest != null && isExternalSubtitle(subtitleRequest.track) -> StreamChoice.None
            linkedTimeline != null -> linkedChoice(TrackKind.Subtitle, current.selectedSubtitleStream?.index)
            else -> keptOrChosen(TrackKind.Subtitle, current.selectedSubtitleStream?.index)
        }
        try {
            teardownSession(rebuilds = true)
            requestedEpoch = requestedEpoch.next()
            // A live stream in runs opens again at its live edge, with no run asked for (#706).
            val kept = current.timeline?.takeUnless { it.growing }
            var rebuilt = buildSession(
                kept?.itemFor(current.run, item) ?: item,
                video,
                audio,
                subtitle,
                // The rebuilt session reads from where it plays, rather than from the start of its
                // file: a part of an ordered edition, whose file may be another part's or none of the
                // edition's (#501), and a plain file, which otherwise filled its read-ahead at byte 0,
                // megabytes over the network, before the reposition seek threw it away (#812).
                startUs = if (seekBack) at.micros else 0L,
                run = if (kept != null) current.run else 0,
                timeline = kept,
                plain = kept == null,
            )
            session = rebuilt
            // The main file's tracks name what was asked for (#501).
            if (linkedTimeline != null) requested.forEach { tracks = tracks.withSelection(it.kind, it.track) }
            // Fresh decoders stamp Generation.Initial, and the reposition seek below that would
            // align them runs only above zero. At zero every frame was dropped as stale (#277).
            flushDecoders(rebuilt, requestedEpoch)
            clearBuffers(rebuilt, requestedEpoch)
            rebuilt.videoParked.value = !videoEnabled
            startWorkers(rebuilt)
            var recoveredAndPositioned = false
            when (awaitInitialFill(rebuilt)) {
                FillOutcome.WorkerFinished -> {
                    val observed = recoverObservedVideoFailure(rebuilt, at)
                    if (observed == null) throw workerOutcomeException(rebuilt, "before the track change could refill")
                    val recovered = observed.result ?: run {
                        requested.forEach {
                            it.reply.complete(TrackChange.Discarded(PREEMPTED_SELECTION))
                        }
                        // Taken out of its slot above, so nothing later can answer it (#525).
                        variantRequest?.reply?.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION))
                        others.forEach { it.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION)) }
                        return
                    }
                    rebuilt = recovered.session
                    recoveredAndPositioned = true
                }
                FillOutcome.TimedOut -> warn(
                    PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE after the track change"),
                )
                FillOutcome.Ready -> Unit
                // The same lie an open used to tell: a stop is already queued, so
                // publishing a status and reporting the selection applied would be undone by the
                // very next command.
                FillOutcome.Preempted -> {
                    teardownSession()
                    requested.forEach { it.reply.complete(TrackChange.Discarded(PREEMPTED_SELECTION)) }
                    variantRequest?.reply?.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION))
                    others.forEach { it.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION)) }
                    return
                }
            }
            // A user seek that was already queued outranks the reposition. A successful decoder
            // recovery has already performed the internal precise reposition and must not queue it twice.
            // A paused player repositions at zero too: nothing else hands the rebuilt path a picture,
            // so a renderer that arrived before the first play stayed black (#384).
            if (seekBack && !recoveredAndPositioned && pendingSeek == null && (at > Pts.Zero || !wasPlaying)) {
                pendingSeek = SeekRequest(SeekTarget.Absolute(at), SeekMode.Precise)
            }
            playRequested = wasPlaying
            // The rebuild replaced the track table and started an empty secondary slot. The
            // external rows and both subtitle selections go back on top of it.
            if (subtitleRequest != null) {
                // What was asked for replaces a file that showed until now, or waited to (#1248).
                pendingExternalSubtitle = subtitleRequest.track?.takeIf(::isExternalSubtitle)
                selectedExternalSubtitle = null
            }
            restoreSubtitleState(secondaryBefore)
            refreshTypesetting()
            // An audio change that rode the rebuild, beside a video change or on another variant,
            // takes the subtitle that goes with it as the in-place one does (#506).
            if (linkedTimeline == null && (reopening || rebuilt.audioStream?.index != audioBefore)) chooseSubtitleForAudio(rebuilt)
            // A variant or a programme with no picture, or a picture no decoder took (#530).
            if (rebuilt.videoStream == null) clearRendererPicture()
            setStatus(if (wasPlaying) PlaybackStatus.Buffering else PlaybackStatus.Paused)
            // Published before the replies, as the in-place audio and subtitle changes do. The
            // status write above publishes only when the status moves, and a paused player's
            // stays Paused, so a caller on another thread read the old selection on return.
            publishSnapshot()
            requested.forEach { it.reply.complete(TrackChange.Applied(it.kind, it.track)) }
            variantRequest?.lowered?.let(::warn)
            variantRequest?.reply?.complete(Unit)
            others.forEach { it.complete(Unit) }
        } catch (cancellation: CancellationException) {
            variantRequest?.reply?.completeExceptionally(
                if (closedNow.value) IllegalStateException("the player was closed before selectVariant could finish") else cancellation,
            )
            others.forEach {
                it.completeExceptionally(
                    if (closedNow.value) IllegalStateException("the player was closed before the item could open again") else cancellation,
                )
            }
            requested.forEach {
                it.reply.completeExceptionally(
                    if (closedNow.value) {
                        IllegalStateException("the player was closed before selectTrack could finish")
                    } else {
                        cancellation
                    },
                )
            }
            throw cancellation
        } catch (preempted: OpenPreempted) {
            teardownSession()
            requested.forEach { it.reply.complete(TrackChange.Discarded(PREEMPTED_SELECTION)) }
            variantRequest?.reply?.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION))
            others.forEach { it.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION)) }
        } catch (failure: Throwable) {
            val error = classify(failure, item)
            if (before != null && variantRequest != null) {
                teardownSession(rebuilds = true)
                requested.forEach { it.reply.completeExceptionally(PlaybackException(error)) }
                others.forEach { it.completeExceptionally(PlaybackException(error)) }
                variantFailed(variantRequest, error)
                openVariantBefore(before(error), opened)
                return
            }
            teardownSession()
            fail(error)
            requested.forEach { it.reply.completeExceptionally(PlaybackException(error)) }
            variantRequest?.reply?.completeExceptionally(PlaybackException(error))
            others.forEach { it.completeExceptionally(PlaybackException(error)) }
        }
    }

    /**
     * Asks [session]'s source to move to the variant of [request] while it plays (#464). The source
     * may read a playlist for that, so it is asked off the actor, and the answer comes back as a
     * command. Playback goes on meanwhile.
     */
    private fun startVariantInPlace(session: OpenSession, request: VariantRequest) {
        variantInPlace = request
        scope.launch(looseWork) {
            var unread: Throwable? = null
            val moved = try {
                session.source.switchVariant(request.index)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                unread = failure
                false
            }
            commands.trySend(CoreCommand.VariantMoved { finishVariantInPlace(session, request, moved, unread) })
        }
    }

    /**
     * Takes the source's answer to [startVariantInPlace]. A source that [moved] already reads the
     * new variant, so the track table and the item say so even when a later choice replaced
     * [request]. A source that did not leaves [request] to the rebuild, which opens the item again.
     * A variant that the source could not read, for [unread], is not opened: what plays goes on (#1459).
     */
    private fun finishVariantInPlace(from: OpenSession, request: VariantRequest, moved: Boolean, unread: Throwable?) {
        if (variantInPlace === request) variantInPlace = null
        if (session !== from) return
        if (moved) {
            // The rate so far is that of the old variant (#1168).
            from.readRate.measureAgain()
            tracks = tracks.copy(selectedVariant = from.source.selectedVariant)
            // An asset's variant says nothing of the item it interrupts (#1116).
            if (detour == null) media = media?.let { it.copy(demux = it.demux.copy(variant = request.index)) }
            publishSnapshot()
        }
        if (pendingVariant !== request) return
        val item = sessionItem()
        if (unread != null && item != null) {
            pendingVariant = null
            variantFailed(request, classify(unread, item))
            return
        }
        if (!moved) {
            from.variantMoveRefused = true
            variantReopens = request
            return
        }
        pendingVariant = null
        request.lowered?.let(::warn)
        request.reply.complete(Unit)
    }

    /**
     * Anchors the audio clock once per pass, at one known point.
     *
     * Doing it here rather than wherever the first reader happens to be is what makes the pass's
     * decisions consistent: the position, the drift and the buffering rule all read the same anchoring.
     */
    private fun handleAudioFill() {
        val session = session ?: return
        session.audio?.anchorClock()
        updateStreamStatuses(session)
    }

    /** Keeps the scheduler in the mode the state asks for, and notices the first frame that went out. */
    private fun handleVideoWrite() {
        val session = session ?: return
        val video = session.video ?: return
        if (!firstFrameSeen && session.framesOut(video) > 0) {
            firstFrameSeen = true
            outputSeen = true
            emitEvent(
                PlayerEvent.FirstFrameRendered((clock.nanos() - openedAtNanos).nanoseconds),
            )
        }
        // A renderer can learn only from the pictures it gets that it draws this one flat (#1399).
        val projection = session.videoStream?.projection
        if (projection != null && session.framesOut(video) > 0) {
            pendingRenderer?.let { warnOfFlatProjection(it, projection) }
        }
        notePictureSize(session)
        if (video.queuedFrames > 0 && session.schedulerMode.value == SCHEDULER_RUNNING) {
            wakeIn(FRAME_WAKE)
        }
    }

    /**
     * Reports a picture whose size changed while its stream played (#464): another variant of an
     * HLS stream taken in place, or the next Period of a DASH one. The stream table still holds the
     * size the stream opened with, so the size shown comes from the frames.
     */
    private fun notePictureSize(session: OpenSession) {
        val stored = session.renderer.presentedSize ?: return
        val before = session.presentedSize
        if (stored == before) return
        session.presentedSize = stored
        // The first frame is the size the open reported.
        if (before == null) return
        val shown = session.videoStream?.shownOfFrame(stored, stereo3dMode, session.renderer.drawsAnaglyph)
            ?: stored
        session.changedVideoSize = shown
        emitEvent(PlayerEvent.VideoSizeChanged(shown))
        publishSnapshot()
    }

    /** The size of the picture as it is shown now: the stream's, or the one its frames changed to. */
    private fun shownVideoSize(session: OpenSession): VideoSize? =
        session.changedVideoSize ?: session.videoStream?.shownOfStream(stereo3dMode, session.renderer.drawsAnaglyph)

    private data class VideoRecovery(
        val item: MediaItem,
        val video: StreamChoice,
        val audio: StreamChoice,
        val subtitle: StreamChoice,
        val position: Pts,
        val duration: Pts?,
        /** Where the item starts in its file (#456), which no seek goes before. */
        val start: Pts,
        val codec: String,
        val subtitleSelectionAvailable: Boolean,
        val failure: VideoDecoderRuntimeFailure,
        /** The run of the item's ordered edition that [position] is a time of, or null for media that plays plainly (#501). */
        val run: Int? = null,
        /** The ordered edition the item plays, which [run] is a run of, or null (#501). */
        val timeline: EditionTimeline? = null,
    )

    /**
     * Joins a live stream that cannot seek again at its live edge, in software, when its hardware
     * decoder died and [failure] says so (#1210). [videoRecoveryFor] goes back to a position, which
     * such a stream has no way to do. The same policy and the same single attempt decide.
     */
    private fun joinLiveInSoftware(active: OpenSession, failure: Throwable): Boolean {
        val died = failure as? VideoDecoderRuntimeFailure ?: return false
        val hardware = active.videoDecoder?.hardware ?: return false
        if (hardware == HwdecStatus.Software || config.hardwareDecode != HwdecPolicy.Auto || videoRecoveryAttempted) return false
        if (active.source.seekable || !(active.source.realTime || liveWindowOf(active.source) != null)) return false
        videoRecoveryAttempted = true
        forceBackendSoftwareForMedia = true
        warn(
            PlaybackWarning.HardwareDecodeUnavailable(
                active.videoStream?.codec ?: "video",
                "hardware video ${died.operation} failed${causeDetail(died.cause ?: died)}; joining the live stream again in software",
            ),
        )
        if (status == PlaybackStatus.Playing) setStatus(PlaybackStatus.Buffering)
        pendingRejoin = true
        wakeIn(Duration.ZERO)
        return true
    }

    private data class VideoRecoveryResult(
        val session: OpenSession,
        val landedAt: Pts,
        val epoch: Generation,
    )

    private fun videoRecoveryFor(
        active: OpenSession,
        failure: Throwable,
        position: Pts = currentPosition(),
    ): VideoRecovery? {
        val decoderFailure = failure as? VideoDecoderRuntimeFailure ?: return null
        val decoder = active.videoDecoder ?: return null
        val hardware = decoder.hardware
        when (hardware) {
            is HwdecStatus.HardwareZeroCopy, is HwdecStatus.HardwareWithDownload -> Unit
            HwdecStatus.Software -> return null
        }
        val policyAllowsRecovery = when (config.hardwareDecode) {
            HwdecPolicy.Auto -> true
            HwdecPolicy.Off, HwdecPolicy.Require, is HwdecPolicy.Prefer -> false
        }
        if (!policyAllowsRecovery || videoRecoveryAttempted) return null
        // Origin-agnostic on purpose: a renderer-coupled MediaCodec session and a backend hwaccel
        // (VideoToolbox invalidated the moment iOS backgrounds the app) die the same way, and both
        // recover the same way, by reopening the seekable source with backend software at the
        // current position. Gating this on the renderer origin turned every backend hardware
        // failure into a dead player.
        if (!active.source.seekable) return null
        val opened = sessionItem() ?: return null
        val item = active.timeline?.itemFor(active.run, opened) ?: opened
        val stream = active.videoStream ?: return null
        return VideoRecovery(
            item = item,
            video = StreamChoice.At(stream.index),
            audio = active.audioStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None,
            subtitle = active.selectedSubtitleStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None,
            position = position,
            duration = active.seekCeilingUs?.let(::Pts),
            start = Pts(active.clipStartUs),
            codec = stream.codec,
            subtitleSelectionAvailable = active.backendSession.subtitleDecoders.isNotEmpty(),
            failure = decoderFailure,
            run = active.run.takeIf { active.timeline != null },
            timeline = active.timeline,
        )
    }

    /** Completes a recovery deferred by the worker-outcome handler so queued user seeks win. */
    private suspend fun handlePendingVideoRecovery(recovery: VideoRecovery) {
        // Taken and cleared together, like the ordinary rebuild: the recovery reopen IS the one
        // replacement graph, so every waiting selection rides it and is answered by it.
        val requested = pendingSelections.values.toList()
        pendingSelections.clear()
        val requestedRecovery = if (requested.isEmpty()) {
            recovery
        } else {
            recovery.copy(
                video = choiceFor(requested, TrackKind.Video, recovery.video.selectedIndex()),
                audio = choiceFor(requested, TrackKind.Audio, recovery.audio.selectedIndex()),
                subtitle = choiceFor(requested, TrackKind.Subtitle, recovery.subtitle.selectedIndex()),
            )
        }
        // A seek on an ordered edition's timeline can name another run, so it waits for the
        // recovery and runs after it as any seek does (#501).
        val userSeek = pendingSeek?.takeIf { recovery.run == null }
        val target = userSeek?.resolve(requestedRecovery.position, requestedRecovery.duration, requestedRecovery.duration, requestedRecovery.start)
            ?: requestedRecovery.position
        if (userSeek != null) {
            pendingSeek = null
            seekHeldSinceNanos = 0L
            seekPhase = SeekPhase.Idle
        }
        try {
            val result = reopenWithBackendSoftware(
                recovery = requestedRecovery,
                requestedTarget = target,
                mode = userSeek?.mode ?: SeekMode.Precise,
            ) ?: run {
                // A stop or a close preempted the reopen, so the graph these selections asked for
                // never came to exist. Saying so beats leaving the callers to infer it.
                requested.forEach { it.reply.complete(TrackChange.Discarded(PREEMPTED_SELECTION)) }
                return
            }
            // An audio change that rode the recovery takes the subtitle that goes with it (#506).
            if (result.session.audioStream?.index != recovery.audio.selectedIndex()) chooseSubtitleForAudio(result.session)
            publishSnapshot()
            requested.forEach { it.reply.complete(TrackChange.Applied(it.kind, it.track)) }
            if (userSeek != null) {
                emitEvent(PlayerEvent.SeekCompleted(result.epoch, itemTime(result.landedAt.micros).microseconds))
                resolveSeekReplies(SeekResult.Applied(result.landedAt))
            }
            setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val error = softwareRecoveryFailure(requestedRecovery, failure)
            teardownSession()
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
            requested.forEach { it.reply.completeExceptionally(PlaybackException(error)) }
            fail(error)
        }
    }

    /**
     * Reopens the media rather than replaying packets into another decoder.
     *
     * The failed session has already been torn down. The replacement is backend-only and software-only;
     * its decoders and queues are put directly into the new generation before any worker can touch them.
     */
    private suspend fun reopenWithBackendSoftware(
        recovery: VideoRecovery,
        requestedTarget: Pts,
        mode: SeekMode = SeekMode.Precise,
    ): VideoRecoveryResult? {
        if (preempted()) return null
        endOfStream.reset()
        demuxUnderrunSeen = false
        resetStillImage()
        requestedEpoch = requestedEpoch.next()
        val epoch = requestedEpoch
        val durationUs = recovery.duration?.micros ?: Long.MAX_VALUE
        val target = Pts(requestedTarget.micros.coerceIn(0L, durationUs.coerceAtLeast(0L)))
        // Read before buildSession replaces the table it lives in.
        val secondaryBefore = tracks.selectedSecondarySubtitle
        val rebuilt = try {
            buildSession(
                item = recovery.item,
                videoChoice = recovery.video,
                audioChoice = recovery.audio,
                subtitleChoice = recovery.subtitle,
                videoSelection = VideoDecoderSelection.BackendSoftwareOnly,
                run = recovery.run ?: 0,
                timeline = recovery.timeline,
                plain = recovery.timeline == null,
            )
        } catch (preempted: OpenPreempted) {
            return null
        }
        session = rebuilt
        verifyRecoveredTracks(recovery, rebuilt)
        if (preempted()) {
            teardownSession()
            return null
        }

        var attempt = 0
        var landed: Pts?
        while (true) {
            if (attempt > 0) {
                rebuilt.schedulerMode.value = SCHEDULER_IDLE
                stopAudioDevice(rebuilt)
                if (!quiesceWorkers(rebuilt)) {
                    error("the software recovery workers did not quiesce for precise preroll")
                }
            }
            val backoff = SeekTiming.OVERSHOOT_BACKOFF_US[attempt]
            val aim = Pts((target.micros - backoff).coerceAtLeast(0L))
            flushDecoders(rebuilt, epoch)
            clearBuffers(rebuilt, epoch)
            // Bounded and preemptible as every container seek the actor makes (#591).
            try {
                boundedContainerSeek(rebuilt.source, aim, preemptible = true)
            } catch (_: OpenPreempted) {
                teardownSession()
                return null
            }
            rebuilt.discardBeforeUs.value = when (mode) {
                SeekMode.Keyframe -> Long.MIN_VALUE
                else -> target.micros
            }
            rebuilt.firstVideo.clear()
            rebuilt.firstDecodedVideo.clear()
            rebuilt.firstAudio.clear()
            if (attempt == 0) startWorkers(rebuilt) else releaseWorkers(rebuilt, epoch)
            landed = awaitLanding(rebuilt, epoch, target, givesWay = { false })
            rebuilt.firstWorkerOutcome.value?.cause?.let { throw it }
            if (preempted()) {
                teardownSession()
                return null
            }
            val decoded = rebuilt.firstDecodedVideo.of(epoch) ?: rebuilt.firstAudio.of(epoch)
            val overshot = decoded != null && !soundReachesTarget(rebuilt, epoch, target) &&
                decoded.micros > target.micros + SeekTiming.PRECISE_TOLERANCE_US
            val laddered = attempt < SeekTiming.OVERSHOOT_BACKOFF_US.lastIndex && aim.micros > 0L
            if (!overshot || !laddered) break
            attempt++
        }

        liftDiscard(rebuilt, epoch)
        seekPhase = SeekPhase.Idle
        val endOfStreamLanding = rebuilt.selectedQueues().all { it.isEndOfStream } && rebuilt.decodersDrained()
        if (landed == null && !endOfStreamLanding) {
            error("the software recovery produced no frame at $target, and nothing arrived for $SEEK_DEADLINE")
        }
        val applied = landed ?: target
        publishedPositionMicros.value = applied.micros
        val pictureJoins = joinLatePicture(rebuilt, epoch, target)
        if (!playRequested || !pictureJoins) reportFirstFrame(rebuilt, "decoder recovery")
        rebuilt.firstWorkerOutcome.value?.cause?.let { throw it }
        if (preempted()) {
            teardownSession()
            return null
        }
        // The same subtitle state an ordinary rebuild puts back: external rows, both selections,
        // and the typesetter for the primary track.
        restoreSubtitleState(secondaryBefore)
        refreshTypesetting()
        warn(
            PlaybackWarning.HardwareDecodeUnavailable(
                recovery.codec,
                "hardware video ${recovery.failure.operation} failed${causeDetail(recovery.failure.cause ?: recovery.failure)}; " +
                    "reopened the seekable source with backend software at ${applied.micros} us",
            ),
        )
        return VideoRecoveryResult(rebuilt, applied, epoch)
    }

    private fun verifyRecoveredTracks(recovery: VideoRecovery, rebuilt: OpenSession) {
        fun restored(choice: StreamChoice, index: Int?): Boolean = when (choice) {
            StreamChoice.Auto -> true
            StreamChoice.None -> index == null
            is StreamChoice.At -> choice.index == index
            // A recovery keeps the streams of the file it plays, which a match never names.
            is StreamChoice.Like -> true
        }
        check(restored(recovery.video, rebuilt.videoStream?.index)) { "the software decoder refused the selected video track" }
        check(restored(recovery.audio, rebuilt.audioStream?.index)) { "the recovered session lost the selected audio track" }
        // The caption track inside the picture comes back with the pictures (#236).
        val subtitle = rebuilt.subtitleStream?.index ?: rebuilt.wantedCaptions
        check(restored(recovery.subtitle, subtitle)) { "the recovered session lost the selected subtitle track" }
        if (recovery.video != StreamChoice.None) {
            check(rebuilt.videoDecoderOrigin == VideoDecoderOrigin.Backend) {
                "software recovery selected a renderer-coupled decoder"
            }
            check(rebuilt.videoDecoder?.hardware == HwdecStatus.Software) {
                "the backend ignored HwdecPolicy.Off and did not return a software decoder"
            }
        }
    }

    private fun softwareRecoveryFailure(recovery: VideoRecovery, failure: Throwable): PlaybackError.DecoderFailed =
        PlaybackError.DecoderFailed(
            codec = recovery.codec,
            detail = "hardware video ${recovery.failure.operation} failed" +
                causeDetail(recovery.failure.cause ?: recovery.failure) +
                "; reopening with backend software failed${causeDetail(failure)}",
            cause = failure,
        )

    private data class ObservedVideoRecovery(val result: VideoRecoveryResult?)

    /** Routes a decoder crash noticed by an in-progress open/seek before the actor drains outcomes. */
    private suspend fun recoverObservedVideoFailure(
        active: OpenSession,
        target: Pts,
        mode: SeekMode = SeekMode.Precise,
    ): ObservedVideoRecovery? {
        val outcome = active.firstWorkerOutcome.value ?: return null
        if (outcome.sessionToken != active.token || outcome.name != VIDEO_DECODE_WORKER) return null
        val recovery = videoRecoveryFor(active, outcome.cause ?: return null, target) ?: return null
        videoRecoveryAttempted = true
        forceBackendSoftwareForMedia = true
        setStatus(PlaybackStatus.Buffering)
        teardownSession()
        return try {
            ObservedVideoRecovery(reopenWithBackendSoftware(recovery, target, mode))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            teardownSession()
            throw PlaybackException(softwareRecoveryFailure(recovery, failure))
        }
    }

    /** Routes a decoder call made by the actor itself, such as flush during a seek. */
    private suspend fun recoverDirectVideoFailure(
        active: OpenSession,
        failure: VideoDecoderRuntimeFailure,
        target: Pts,
        mode: SeekMode = SeekMode.Precise,
    ): ObservedVideoRecovery? {
        val recovery = videoRecoveryFor(active, failure, target) ?: return null
        videoRecoveryAttempted = true
        forceBackendSoftwareForMedia = true
        setStatus(PlaybackStatus.Buffering)
        teardownSession()
        return try {
            ObservedVideoRecovery(reopenWithBackendSoftware(recovery, target, mode))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (recoveryFailure: Throwable) {
            teardownSession()
            throw PlaybackException(softwareRecoveryFailure(recovery, recoveryFailure))
        }
    }

    /**
     * The network error behind [failure], a seek's, or null when it is not one: a source that said
     * so itself, or a demux lane that died on its read.
     */
    private fun networkLossOf(session: OpenSession, failure: Throwable): PlaybackError? {
        val error = (failure as? PlaybackException)?.error
            ?: session.firstWorkerOutcome.value?.takeIf { it.name == DEMUX_WORKER }
                ?.let { workerOutcomeException(session, "during the seek").error }
        return error?.takeIf { it is PlaybackError.SourceStalled || it is PlaybackError.SourceUnavailable }
    }

    private fun workerOutcomeException(session: OpenSession, context: String): PlaybackException {
        val outcome = session.firstWorkerOutcome.value
        val cause = outcome?.cause
        val error = when (outcome?.name) {
            VIDEO_DECODE_WORKER -> PlaybackError.DecoderFailed(
                session.videoStream?.codec ?: "video",
                cause?.message ?: "the video decoder stopped $context",
                cause,
            )
            AUDIO_DECODE_WORKER -> PlaybackError.DecoderFailed(
                session.audioStream?.codec ?: "audio",
                cause?.message ?: "the audio decoder stopped $context",
                cause,
            )
            DEMUX_WORKER -> (cause as? PlaybackException)?.error ?: PlaybackError.SourceUnavailable(
                media?.uri ?: "",
                cause ?: IllegalStateException("the demuxer stopped $context"),
                "the demuxer stopped $context${cause?.let(::causeDetail).orEmpty()}",
            )
            AUDIO_FEED_WORKER, AUDIO_DEVICE -> audioFeedError(session, cause) { "a pipeline worker stopped $context" }
            else -> PlaybackError.Internal("a pipeline worker stopped $context", cause)
        }
        return PlaybackException(error)
    }

    /**
     * What a dead audio feed reports. The audio pipeline's refusals are already typed, and they
     * get the stream's codec here, where it is known. Anything else is a bug here.
     */
    private fun audioFeedError(session: OpenSession, cause: Throwable?, detail: () -> String): PlaybackError =
        when (val error = (cause as? PlaybackException)?.error) {
            is PlaybackError.DecoderFailed -> error.copy(codec = session.audioStream?.codec ?: error.codec)
            null -> PlaybackError.Internal(detail(), cause)
            else -> error
        }

    /**
     * The start rendezvous: playback begins only when every selected stream can supply it.
     *
     * Level triggered, so a play() that arrived during an open or a seek is honoured here as soon as the
     * pipeline is ready, and a rebuffer leaves through the same door it came in by.
     */
    private suspend fun handlePlaybackRestart() {
        pendingVideoRecovery?.let { recovery ->
            pendingVideoRecovery = null
            handlePendingVideoRecovery(recovery)
            return
        }
        val session = session ?: return
        if (seekPhase.isRunning) return
        if (status == PlaybackStatus.Ended || status == PlaybackStatus.Failed) return
        if (!playRequested) {
            // A paused player tells the sender of a live stream, from the end of the open on, and the
            // demux lane keeps the session alive meanwhile (#441). Level-triggered like the restart.
            // A source that refused a pause once is read on, and play has nothing to resume (#800).
            if (session.source.realTime && !reopenPending && !session.liveHold.refused.value) {
                session.liveHold.wanted.value = true
            }
            return
        }
        // The interstitial at this position is still learning its assets, so the item waits (#1471).
        if (coldWait != null) {
            if (status == PlaybackStatus.Paused) setStatus(PlaybackStatus.Buffering)
            wakeIn(WORKER_POLL)
            return
        }
        if (session.liveHold.wanted.value) {
            resumeLiveSender(session)
            return
        }
        // After frame steps the picture can be ahead of the paused sound. Started as it stands, the
        // sound would restart where playback paused and the picture would stand still until the
        // sound caught up, so play first seeks to the frame on screen. The seek clears the flag.
        val picture = session.video?.shownPts()
        if (session.pictureHoldsPosition && picture != null && session.source.seekable &&
            soundLagsPicture(session, picture)
        ) {
            if (pendingSeek == null) queueSeek(SeekRequest(SeekTarget.Absolute(picture), SeekMode.Precise), null)
            return
        }
        // A live audio swap intentionally leaves status and video scheduling untouched. Start the
        // emptied device only after the new lane has submitted data, avoiding a burst of synthetic
        // underruns while the picture continues on its own clock.
        var startedAudioThisPass = false
        if (session.audioDeviceNeedsStart) {
            val audio = session.audio
            if (session.audioLane == null) {
                session.audioDeviceNeedsStart = false
            } else if (audio != null && audio.buffered > Duration.ZERO) {
                audio.play()
                startedAudioThisPass = true
                session.audioDeviceNeedsStart = false
            } else {
                wakeIn(WORKER_POLL)
                return
            }
        }
        if (!everySelectedStreamReady(session)) {
            // Owner report 2026-08-25, reversing the older "never declare Buffering
            // here" rule): the wait this branch takes is real, so the status must say so. A play
            // against a pipeline that cannot supply it yet IS Buffering by that state's own
            // definition, and leaving Paused standing made every tap after a seek look dropped on
            // a slow source: the restart honoured the play seconds later and nothing ever said a
            // wait was happening. Entered only from Paused with playRequested true, so the
            // paused-seek rule in runSeek and the open's own states are untouched, and
            // handleBuffering still owns the during-playback entry and its rebuffer count.
            if (status == PlaybackStatus.Paused) setStatus(PlaybackStatus.Buffering)
            wakeIn(WORKER_POLL)
            return
        }
        if (status != PlaybackStatus.Playing) {
            // The device path intentionally survives audio disable/enable cycles, but a dormant
            // path is not a selected output. Restarting it here would resume callbacks against an
            // empty ring every time play() followed an audio-off pause.
            if (!startedAudioThisPass && session.audioLane != null) session.audio?.play()
            setStatus(PlaybackStatus.Playing)
        }
        // The clocks run again, so they carry the position from here.
        session.pictureHoldsPosition = false
        releaseHeldPosition(session)
        session.schedulerMode.value = SCHEDULER_RUNNING
        // A parked schedule polls every WORKER_POLL. Without the nudge the picture started up to
        // 50 ms after the sound, and SyncLaw kept any part of that under 40 ms (#995).
        session.schedulerNudge.trySend(Unit)
    }

    /**
     * Gives the position back to the clocks of a player that plays again. A sound that waits in the
     * ring has no clock until the device takes it, and the picture's would read the frame on screen,
     * so the held position stands until then.
     */
    private fun releaseHeldPosition(session: OpenSession) {
        if (session.heldPositionUs == NO_POSITION) return
        val audio = session.audio?.takeIf { session.audioLane != null && masterClockKind(session) != MasterClock.Video }
        if (audio != null && audio.position() == null && audio.buffered > Duration.ZERO) return
        session.heldPositionUs = NO_POSITION
    }

    /**
     * Plays a held live sender on (#441). The demux lane parks first, so it is between two reads,
     * holds no call on the source, and the hold can be read. A sender that was never told goes on
     * being read with only that lane released: the decode lanes never park, so they lose no frame,
     * packet or sound (#800). Otherwise the other workers park too. A sender that took the pause is
     * asked to play on, and what was buffered before the pause is dropped under a new epoch, as a
     * seek drops it but with no container seek, because the sender plays on at the live edge. A
     * session the sender ended, a resume it refused or that does not return, and workers that will
     * not park while the sender is held, each open the stream again.
     */
    private suspend fun resumeLiveSender(session: OpenSession) {
        val hold = session.liveHold
        val demux = session.demuxWorker
        if ((demux == null || demux.quiesce(QUIESCE_DEADLINE)) && !hold.held) {
            hold.wanted.value = false
            demux?.release(requestedEpoch)
            return
        }
        val unparked = unparkedWorkers(session)
        // Lifted before the release, so the lane reads on rather than holding again.
        hold.wanted.value = false
        // A rejoin leaves the workers parked: released, the lane would read a sender that is paused or
        // gone, and the rebuild that follows tears them down with the session.
        if (unparked.isNotEmpty()) {
            if (hold.held) {
                val workers = if (unparked.size == 1) "the ${unparked[0]} worker" else "the ${unparked.joinToString()} workers"
                rejoinLive(hold, "$workers did not park within $QUIESCE_DEADLINE to play the paused sender on")
            } else {
                releaseWorkers(session, requestedEpoch)
            }
            return
        }
        if (!hold.held) {
            releaseWorkers(session, requestedEpoch)
            return
        }
        hold.lost.value?.let { failure ->
            rejoinLive(hold, "the sender ended the session while the player was paused${causeDetail(failure)}")
            return
        }
        // A blocking call on the source, so it runs on the demux lane and is bounded as a seek is.
        val resume = boundedSourceCall(session.source, preemptible = true, givesWay = null) { session.source.resumeReading() }
        // The stop or the close that ended it runs on the next pass.
        if (resume.end == SourceCallEnd.Stopped) return
        val outcome = resume.outcome
        outcome.exceptionOrNull()?.let { failure ->
            rejoinLive(hold, "the sender would not play on after the pause${causeDetail(failure)}")
            return
        }
        hold.lift()
        // The sender plays on at the live edge, so nothing buffered before the pause is played.
        requestedEpoch = requestedEpoch.next()
        val epoch = requestedEpoch
        flushDecoders(session, epoch)
        clearBuffers(session, epoch)
        releaseWorkers(session, epoch)
        wakeIn(WORKER_POLL)
    }

    /** Opens the live stream again on its next pass, at the live edge, keeping every choice (#441). */
    private fun rejoinLive(hold: LiveHold, reason: String) {
        hold.lift()
        warn(PlaybackWarning.SourceReconnecting(position = 0, attempt = 1, detail = "$reason; opening the stream again"))
        pendingRejoin = true
        wakeIn(WORKER_POLL)
    }

    /**
     * Finds the subtitle line [CoreCommand.SubtitleLine.offset] lines from now (#491). A line is a
     * distinct start among the selected track's cues, at the time it shows with the delay, so two
     * cues that start together, a sign and a line of dialogue, are one line. Now is where a seek on
     * its way is going, when one is, so repeated presses count from where the last one went and
     * skip nothing. The line showing is the last one started at now or up to a millisecond after,
     * which a precise landing on its first frame can be.
     */
    private fun answerSubtitleLine(command: CoreCommand.SubtitleLine) {
        val reply = command.reply
        val active = session ?: return refuseLine(reply, "nothing is open")
        if (active.subtitleStream == null && selectedExternalSubtitle == null) {
            return refuseLine(reply, "no subtitle track is selected")
        }
        val delayUs = subtitleDelay.inWholeMicroseconds
        val remembered = active.subtitleStream?.let { active.subtitleLineStarts[it.index] }.orEmpty()
        val starts = (active.subtitleCues.map { it.startMicros } + remembered).distinct().map { it + delayUs }.sorted()
        val nowUs = maskedSeekTargetMicros.value.takeIf { it != NO_SEEK_MASK } ?: currentPosition().micros
        val showing = starts.indexOfLast { it <= nowUs + LINE_LANDING_SLACK_US }
        val wanted = showing + command.offset
        if (starts.isEmpty() || wanted !in starts.indices || (command.offset == 0 && showing < 0)) {
            return refuseLine(
                reply,
                if (command.offset > 0) "there is no later subtitle line read yet" else "there is no subtitle line there",
            )
        }
        val shownAtUs = starts[wanted]
        if (!command.moveDelay) {
            reply.complete(itemTime(shownAtUs))
            return
        }
        // The delay that shows that line's cue now: its own start, before any delay, moved to now.
        val delay = (nowUs - (shownAtUs - delayUs)).microseconds
        if (delay.absoluteValue > io.github.yuroyami.kiteplayer.KitePlayer.DELAY_MAX) {
            return refuseLine(reply, "starting that line now needs a delay of $delay, more than ${io.github.yuroyami.kiteplayer.KitePlayer.DELAY_MAX}")
        }
        subtitleDelay = delay
        active.publishedCueKey = null
        redrawOnOverlay = status == PlaybackStatus.Paused || status == PlaybackStatus.Ended
        publishSnapshot()
        reply.complete(delay.inWholeMicroseconds)
    }

    private fun refuseLine(reply: CompletableDeferred<Long>, reason: String) {
        reply.completeExceptionally(IllegalStateException(reason))
    }

    /**
     * Decodes the held picture once more and presents it, keeping the position and the status
     * (#438, #463). [forced] is the application's own [KitePlayer.redrawPicture], which every renderer
     * gets; otherwise only one that cannot redraw from a copy is redrawn. Only a paused or ended
     * player needs it, since a playing one's next frame comes by itself, and only a source that can
     * seek can decode a past picture again. A recording would be cut by the seek, so it waits.
     *
     * A request waiting to run draws the newest settings when it runs, so a slider dragged through
     * many values costs one redraw running and one waiting.
     */
    private fun requestRedraw(forced: Boolean) {
        val active = session ?: return
        if (active.videoStream == null || active.videoParked.value) return
        if (!forced && pendingRenderer?.redrawsHeldPicture != false) return
        if (status != PlaybackStatus.Paused && status != PlaybackStatus.Ended) return
        if (playRequested && status != PlaybackStatus.Ended) return
        if (!active.source.seekable) return
        if (isRecording(active)) return
        if (pendingSeek != null) return
        pendingSeek = redrawRequest(active)
        wakeIn(Duration.ZERO)
    }

    /**
     * The seek that decodes the picture on screen once more. Its own time and not the position: the
     * sound of a paused player stands between two pictures, and an exact seek there shows the next
     * one (#1132), and an ended player's position is the end, past every picture. A picture that comes
     * after its sound is read again from where the sound stands (#1830).
     */
    private fun redrawRequest(active: OpenSession): SeekRequest {
        val position = currentPosition()
        val shown = active.video?.shownPts() ?: position
        return SeekRequest(SeekTarget.Absolute(minOf(shown, position)), SeekMode.Precise, redraw = true)
    }

    private fun isRecording(active: OpenSession): Boolean =
        (active.source as? io.github.yuroyami.kiteplayer.spi.RecordingCapable)?.recordingPath != null

    /** The renderer took an overlay; one that a subtitle setting asked for redraws a held picture (#463). */
    private fun overlayReachedRenderer() {
        if (!redrawOnOverlay) return
        redrawOnOverlay = false
        requestRedraw(forced = false)
    }

    /**
     * True when the sound would restart more than the sync law tolerates before [picture].
     *
     * A sound clock with no reading counts as lagging. That is what a seek leaves until the device
     * plays, and a backward step is a seek, so the sound would restart at that step's target and
     * not at a picture that forward steps moved on from there.
     */
    private fun soundLagsPicture(session: OpenSession, picture: Pts): Boolean {
        if (session.audioLane == null) return false
        val sound = session.audio?.position() ?: return true
        return picture.micros - sound.micros > SyncLaw.SYNC_THRESHOLD_MAX_US
    }

    private suspend fun applyPause() {
        val session = session ?: return
        // Parking the scheduler is what freezes the picture. The frame timer is wall time, so a paused
        // interval leaves it far behind, and the schedule's own resync anchors it to now on the first
        // tick after the release rather than presenting a burst to catch up.
        session.schedulerMode.value = SCHEDULER_IDLE
        // The clock is frozen only after the device is quiet, and the device's final anchor is consumed
        // first, so a late callback cannot re-anchor a clock that is already frozen.
        session.audio?.anchorClock()
        session.audio?.pause()
        if (status == PlaybackStatus.Playing || status == PlaybackStatus.Buffering) {
            setStatus(PlaybackStatus.Paused)
        }
        // A capture armed while playing waits for the next presented frame, which a parked schedule
        // never presents, so it moves to the paused path: the frame is presented again by a precise
        // seek, or the next one is taken where the source cannot seek (#797, #1797).
        session.video?.let { video ->
            if (video.captureRequest.value == null) return@let
            if (session.source.seekable && isRecording(session)) {
                video.captureRequest.getAndSet(null)?.completeExceptionally(captureCutsRecording())
            } else if (session.source.seekable) {
                if (pendingSeek == null) pendingSeek = redrawRequest(session)
            } else if (pendingSeek == null) {
                captureNextPicture(session, video)
            }
        }
    }

    /** Withdraws the seek mask, unless an accepted request still owns it. */
    private fun clearSeekMaskUnlessPending() {
        if (pendingSeek == null && seekMasksHandled()) maskedSeekTargetMicros.value = NO_SEEK_MASK
    }

    /**
     * The numbers of the seek masks callers wrote and of those whose requests the actor took. A
     * caller writes the mask on its own thread and then sends, so a request sent while a pass runs
     * has a mask the pass has not seen: cleared there, the position read the old clock until the
     * next pass, which is the jump the mask exists to prevent (#255, #786).
     */
    private val seekMaskWrites = atomic(0L)
    private val seekMaskTaken = atomic(0L)

    /** Writes the mask for [to] and answers its number. */
    private fun writeSeekMask(to: Pts): Long {
        val write = seekMaskWrites.incrementAndGet()
        maskedSeekTargetMicros.value = maskFor(to)
        return write
    }

    /** The request of mask [write] was taken, or refused. */
    private fun seekMaskHandled(write: Long) {
        seekMaskTaken.update { maxOf(it, write) }
    }

    /** True when every mask a caller wrote belongs to a request the actor has taken. */
    private fun seekMasksHandled(): Boolean = seekMaskTaken.value >= seekMaskWrites.value

    /** Empties the item's timed events and re-arms their cursor, for a new item or none (#702). */
    private fun forgetTimedEvents() {
        coldEntryDue = null
        endColdWait()
        assetReads.values.forEach { it.assets.cancel() }
        assetReads.clear()
        timedCursorUs = NO_POSITION
        timedCursorEpoch = null
        if (timedEventsState.value.isNotEmpty()) timedEventsState.value = emptyList()
    }

    /**
     * Sets the cursors of the markers and the timed events for a pass that follows without a gap and
     * starts at [startItemUs] of its item. It already plays when the actor reads its first position,
     * so a cursor seeded from that reading would start behind an event at the very start (#1238).
     * With [startFires], what lies at the start itself is announced, as after an open.
     */
    private fun armCursors(startItemUs: Long, startFires: Boolean) {
        val cursorUs = startItemUs.coerceAtLeast(0L) - if (startFires) 1L else 0L
        markerCursorUs = cursorUs
        markerCursorEpoch = requestedEpoch
        timedCursorUs = cursorUs
        timedCursorEpoch = requestedEpoch
    }

    /** Takes the timed events the demux lane read into the item's list. */
    private fun takeTimedEventsRead(session: OpenSession) {
        val read = session.timedEventsRead.value
        if (read.isNotEmpty()) {
            session.timedEventsRead.update { it.drop(read.size) }
            timedEventsState.value = mergeTimedEvents(
                timedEventsState.value,
                read.map { it.at((it.position.inWholeMicroseconds - session.originUs).microseconds) },
            )
        }
    }

    /**
     * Takes the timed events the demux lane read into the item's list, and announces those that
     * playback crossed since the last pass (#702), by the markers' rules: a seek moves the cursor
     * to its landing without announcing, so a seek back re-arms what lies behind it.
     */
    private fun announceTimedEvents(session: OpenSession, itemPositionUs: Long) {
        takeTimedEventsRead(session)
        val events = timedEventsState.value
        val breaks = plannedBreaks()
        if ((events.isEmpty() && breaks.isEmpty()) || pendingSeek != null) return
        if (timedCursorEpoch != requestedEpoch || timedCursorUs == NO_POSITION) {
            // As for the markers: an open starts the cursor just below the first reading, so an
            // event at the start fires as playback leaves it, and a seek keeps its landing out.
            val opened = timedCursorUs == NO_POSITION && timedCursorEpoch == null
            timedCursorEpoch = requestedEpoch
            timedCursorUs = if (opened) itemPositionUs - 1 else itemPositionUs
            // The main content opened again after an interstitial starts past what played (#1010).
            if (timedResumeUs != NO_POSITION) {
                timedCursorUs = maxOf(timedCursorUs, timedResumeUs)
                timedResumeUs = NO_POSITION
            }
        } else if (status == PlaybackStatus.Playing && itemPositionUs > timedCursorUs) {
            for (event in events) {
                val atUs = event.position.inWholeMicroseconds
                if (atUs > timedCursorUs && atUs <= itemPositionUs) emitEvent(PlayerEvent.TimedEventReached(event))
            }
            for (planned in midRolls()) {
                val atUs = planned.position.inWholeMicroseconds
                if (atUs > timedCursorUs && atUs <= itemPositionUs) crossedInterstitial(session, planned, atUs)
            }
            timedCursorUs = itemPositionUs
        }
        if (status == PlaybackStatus.Playing) {
            // Wake when the next event lands rather than a whole pass later, as for the markers.
            val nextUs = minOf(
                events.firstOrNull { it.position.inWholeMicroseconds > itemPositionUs }?.position?.inWholeMicroseconds ?: Long.MAX_VALUE,
                breaks.firstOrNull { it.position.inWholeMicroseconds > itemPositionUs }?.position?.inWholeMicroseconds ?: Long.MAX_VALUE,
            )
            if (nextUs != Long.MAX_VALUE) wakeIn(((nextUs - itemPositionUs) / workers.wakeRate()).toLong().microseconds)
        }
    }

    private fun handlePlaybackTime() {
        val session = session ?: return
        // The mask lives exactly as long as a request is queued or held. drainCommands runs before
        // this handler, so a newly accepted request re-arms the mask before this pass can clear it,
        // and the clock resumes publishing only once the machine has actually drained.
        if (status == PlaybackStatus.Playing) releaseHeldPosition(session)
        if (pendingSeek == null && seekMasksHandled()) {
            maskedSeekTargetMicros.value = NO_SEEK_MASK
            publishedPositionMicros.value = currentPosition().micros
        }
        showHeardTags(session)
        renewIfRefused(session)
        // Each pass, so a video turned off or on, or a track change that brings a picture, decides
        // the cutting from the next buffer (#429).
        syncSilenceSkip(session)
        // The cover the demux lane copied, published by the actor, so a lane of a session already
        // gone can never show its picture over the next item's (#425).
        session.coverArt.value.let { cover -> if (coverArtState.value != cover) coverArtState.value = cover }
        // Chapter crossings: compared on the published reading, so a seek and ordinary
        // playback announce a boundary the same way. Media with no table emits nothing.
        // In the item's time, as the chapters and the markers are (#456), which on an ordered
        // edition's timeline counts across its runs (#501).
        val itemPositionUs = (publishedPositionMicros.value - session.originUs).coerceAtLeast(0L)
        // An interstitial's asset is not the item: its time crosses none of the item's chapters,
        // markers or timed events (#1010).
        val chapters = if (detour != null) emptyList() else session.chapters
        if (chapters.isNotEmpty()) {
            val positionUs = itemPositionUs
            // The same shared reading the facade uses, so an event and a query can never disagree
            // about which chapter is playing. A position in a gap belongs to no chapter, which is
            // reported as one: null.
            val current = chapters.chapterHolding(positionUs)
            val index = current?.let { chapters.indexOf(it) } ?: -1
            if (index != lastChapterIndex) {
                lastChapterIndex = index
                emitEvent(PlayerEvent.ChapterChanged(current))
            }
        }
        // Markers: announced on CROSSING while playing. The cursor is the published reading of the
        // previous pass; a seek moves it to the landing without announcing anything, which is what
        // lets a backward seek or a loop re-arm the markers behind the new position.
        if (markers.isNotEmpty() && pendingSeek == null && detour == null) {
            val positionUs = itemPositionUs
            if (markerCursorEpoch != requestedEpoch || markerCursorUs == NO_POSITION) {
                // Seeded by an open, the cursor starts just below the first reading, so a marker at
                // the start position fires as playback leaves it, as an intro marker at 0 must
                // (#810). Seeded by a seek, the landing stays excluded.
                val opened = markerCursorUs == NO_POSITION && markerCursorEpoch == null
                markerCursorEpoch = requestedEpoch
                markerCursorUs = if (opened) positionUs - 1 else positionUs
            } else if (status == PlaybackStatus.Playing && positionUs > markerCursorUs) {
                for (marker in markers) {
                    val markerUs = marker.position.inWholeMicroseconds
                    if (markerUs > markerCursorUs && markerUs <= positionUs) {
                        emitEvent(PlayerEvent.MarkerReached(marker))
                    }
                }
                markerCursorUs = positionUs
            }
            if (status == PlaybackStatus.Playing) {
                // Wake when the next marker lands rather than a whole pass later, the way the A-B
                // loop does: media distance over rate is wall distance.
                markers.firstOrNull { it.position.inWholeMicroseconds > positionUs }?.let { next ->
                    wakeIn(((next.position.inWholeMicroseconds - positionUs) / workers.wakeRate()).toLong().microseconds)
                }
            }
        }
        if (detour == null) announceTimedEvents(session, itemPositionUs)
        readAssetListAhead(session, itemPositionUs)
        if (session.isStillImage && session.framesOut(session.video) > 0) {
            if (status == PlaybackStatus.Playing) {
                val now = clock.nanos()
                stillImageCountedAtNanos?.let { stillImageShownNanos += now - it }
                stillImageCountedAtNanos = now
                val shownFor = stillImageShownNanos.nanoseconds
                if (shownFor >= STILL_IMAGE_DURATION) stillImageFinished = true
                else wakeIn(STILL_IMAGE_DURATION - shownFor)
            } else {
                stillImageCountedAtNanos = null
            }
        }
        // The A-B loop's B crossing: compared on the published reading like the chapters,
        // so a wrap is impossible while a seek is in flight and the pass after one starts clean.
        // Playing only: a paused player may be seeked past B and inspected there. The wrap is an
        // ordinary precise seek, so an unseekable source cannot wrap; arming refused the live
        // case, and a loop armed before such an open never fires and was warned at the open.
        // A next pass that follows B in the ring keeps the position short of B, so this wraps
        // only a turn that no pass follows (#467).
        val loopA = abLoopA
        val loopB = abLoopB
        if (loopA != null && loopB != null && pendingSeek == null &&
            status == PlaybackStatus.Playing && session.source.seekable
        ) {
            val positionUs = publishedPositionMicros.value
            // Times of the run that plays, so a B in a later run of an ordered edition is not
            // reached in this one, and an A in another run is found by the seek (#501).
            val bUs = session.originUs + loopB.inWholeMicroseconds
            if (positionUs >= bUs) {
                queueSeek(
                    SeekRequest(
                        SeekTarget.Absolute(Pts(session.originUs + loopA.inWholeMicroseconds), itemUs = loopA.inWholeMicroseconds),
                        SeekMode.Precise,
                    ),
                    null,
                )
            } else {
                // Wake when B lands rather than a whole pass later. Media distance over rate is
                // wall distance, the same division the schedule itself makes.
                wakeIn(((bUs - positionUs) / workers.wakeRate()).toLong().microseconds)
            }
        }
    }

    /**
     * Buffering needs two signals, never one.
     *
     * A momentarily empty queue is normal and says nothing on its own; so does an output that has just
     * been handed its last buffer. The player is buffering when the demuxer has actually run short AND
     * the output is starved right now. The demuxer's signal is sticky until the cache recovers past its
     * soft target, because a cache that refills to one packet and empties again is still not healthy.
     */
    private suspend fun handleBuffering() {
        val session = session ?: return
        if (endStalledSession(session)) return
        stepDownWhenStarved(session)
        stepDownWhenLinkTooSlow(session)
        stepUpWhenFast(session)
        if (demuxerRanShort(session)) demuxUnderrunSeen = true else if (wellBuffered(session)) demuxUnderrunSeen = false
        if (!playRequested || status != PlaybackStatus.Playing) return
        if (endOfStream.demuxerEnded) return
        if (!demuxUnderrunSeen || !outputStarved(session)) return
        rebuffers++
        setStatus(PlaybackStatus.Buffering)
        session.schedulerMode.value = SCHEDULER_IDLE
        session.audio?.pause()
        wakeIn(WORKER_POLL)
    }

    /**
     * Steps an HLS stream down to the next variant with a lower bitrate when playback has waited for
     * data for [VARIANT_STEP_DOWN_AFTER] while playing, long before the stall timeout would end it
     * (#376). Only while the player chooses the variant itself: a variant the caller selected stays.
     * [stepUpWhenFast] waits after this before it tries a higher variant again.
     */
    private fun stepDownWhenStarved(session: OpenSession) {
        val starving = playRequested && status == PlaybackStatus.Buffering && outputSeen &&
            pendingSeek == null && !reopenPending && coldWait == null
        if (!starving) {
            starvedSinceNanos = NO_POSITION
            return
        }
        val now = clock.nanos()
        if (starvedSinceNanos == NO_POSITION) starvedSinceNanos = now
        val waited = (now - starvedSinceNanos).nanoseconds
        if (waited < VARIANT_STEP_DOWN_AFTER) {
            wakeIn(VARIANT_STEP_DOWN_AFTER - waited)
            return
        }
        starvedSinceNanos = NO_POSITION
        val item = sessionItem() ?: return
        if (item.demux.variant != null && !variantChosenByPlayer) return
        if (!mayChangeVariant(session)) return
        val current = tracks.variants.firstOrNull { it.index == tracks.selectedVariant } ?: return
        val lower = lowerVariants(current).maxByOrNull { it.bitrate } ?: return
        lowerVariant(current, lower, "playback waited ${waited.inWholeMilliseconds} ms for data at ${current.bitrate} bits per second")
    }

    /**
     * Steps an HLS stream down when the link cannot carry the variant that plays, before the
     * buffer runs dry (#376). A link a little too slow for its variant makes short pauses that
     * never last the [VARIANT_STEP_DOWN_AFTER] of [stepDownWhenStarved], so this reads the link
     * itself: when it reads less media per second than the playback speed uses, over at least
     * [VARIANT_STEP_DOWN_SAMPLE] of media, the stream moves to the highest lower variant that the
     * link carries with [VARIANT_FIT_HEADROOM] to spare, or else to the lowest.
     */
    private fun stepDownWhenLinkTooSlow(session: OpenSession) {
        if (!playRequested || !outputSeen) return
        if (status != PlaybackStatus.Playing && status != PlaybackStatus.Buffering) return
        if (pendingSeek != null || reopenPending) return
        val item = sessionItem() ?: return
        if (item.demux.variant != null && !variantChosenByPlayer) return
        if (!mayChangeVariant(session)) return
        val current = tracks.variants.firstOrNull { it.index == tracks.selectedVariant } ?: return
        val read = session.readRate.mediaPerReadSecond(VARIANT_STEP_DOWN_SAMPLE.inWholeMicroseconds) ?: return
        if (read >= speed) return
        // At the edge of a low-latency stream a read waits for media that is not made yet, so it
        // takes as long as the media does. Only the measured link tells that from a slow one (#1406).
        val measured = if (askSource { session.source.liveHoldBack } == null) {
            null
        } else {
            (session.networkIo?.networkBitsPerSecond() ?: return).also { if (it >= current.bitrate * speed) return }
        }
        // The bits per second the link delivers, divided by the speed, which plays that much faster.
        val linkBits = (measured?.toDouble() ?: (read * current.bitrate)) / speed
        val lower = lowerVariants(current)
        if (lower.isEmpty()) return
        val target = lower.filter { it.bitrate * VARIANT_FIT_HEADROOM <= linkBits }.maxByOrNull { it.bitrate }
            ?: lower.minBy { it.bitrate }
        lowerVariant(
            current,
            target,
            "the link carried about ${linkBits.toLong()} bits per second of playback, too little for ${current.bitrate}",
        )
    }

    /**
     * True while a step may be tried: the source can seek, so it can open again on another
     * variant, or it has not yet refused to move to one in place (#464).
     */
    private fun mayChangeVariant(session: OpenSession): Boolean = session.source.seekable || !session.variantMoveRefused

    /**
     * The variants the stream may be moved to: those whose codecs this build decodes, or all of
     * them when the source says none does (#625), so a step never lands on a variant that plays
     * with no sound or no picture. A variant that could not be opened is left out for
     * [VARIANT_LEFT_OUT_FOR] (#1459).
     */
    private fun decodableVariants(): List<StreamVariant> {
        val source = session?.source
        val decodable = if (source == null) tracks.variants else tracks.variants.filter { source.decodesVariant(it.index) }.ifEmpty { tracks.variants }
        return decodable.filterNot { isLeftOut(it.index) }
    }

    private fun isLeftOut(variant: Int): Boolean = variantsLeftOut[variant]?.let { clock.nanos() < it } == true

    /**
     * The variant of [request] could not be opened, for [error], and the film goes on with the one
     * before it (#1459). The player does not choose the variant for [VARIANT_LEFT_OUT_FOR].
     */
    private fun variantFailed(request: VariantRequest, error: PlaybackError) {
        request.index?.let { variantsLeftOut[it] = clock.nanos() + VARIANT_LEFT_OUT_FOR.inWholeNanoseconds }
        variantChosenByPlayer = request.chosenBefore
        warn(PlaybackWarning.VariantUnavailable(request.index, error))
        request.reply.completeExceptionally(PlaybackException(error))
    }

    /**
     * The variants a step down from [current] may take: those of lower bitrate in the range that
     * plays, or of any range when that one has none, because a stall outranks the range (#447).
     */
    private fun lowerVariants(current: StreamVariant): List<StreamVariant> {
        val lower = decodableVariants().filter { it.bitrate < current.bitrate }
        return lower.filter { it.hdr == current.hdr }.ifEmpty { lower }
    }

    /** Moves the stream to [target], a lower variant, and makes the next step up wait. */
    private fun lowerVariant(current: StreamVariant, target: StreamVariant, detail: String) {
        variantChosenByPlayer = true
        // A step up that ended in this step down was too early, so the next one waits twice as long.
        if (lastStepWasUp) stepUpWait = (stepUpWait * 2).coerceAtMost(VARIANT_STEP_UP_WAIT_MAX)
        lastStepWasUp = false
        stepUpNotBeforeNanos = clock.nanos() + stepUpWait.inWholeNanoseconds
        // Nobody waits on this reply: the variant change is the player's own.
        pendingVariant = ownVariantRequest(target.index, PlaybackWarning.VariantLowered(current.index, target.index, detail))
    }

    /**
     * Steps an HLS stream up to the next variant with a higher bitrate when the link carries it with
     * room to spare (#376). The link's rate is what the reader measured, `MediaIo.networkBitsPerSecond`,
     * divided by the playback speed. It must reach [VARIANT_STEP_UP_HEADROOM] times the higher
     * bitrate while every selected queue holds its soft target. [ReadRate] cannot answer this: a
     * reader that fetches ahead serves its reads at once, however slow the link.
     *
     * Only while the player chooses the variant itself, and never past the item's
     * `DemuxPolicy.maxBitrate` or `maxVideoHeight`. A variant past those caps, or past the size the
     * renderer draws into now, steps down to the largest one inside them (#600). A change may open the stream again, which holds
     * the picture for a moment: after a step down this waits [VARIANT_STEP_UP_WAIT], and twice as
     * long each time a step up was followed by another step down.
     */
    private fun stepUpWhenFast(session: OpenSession) {
        if (!playRequested || status != PlaybackStatus.Playing) return
        if (pendingSeek != null || reopenPending) return
        val item = sessionItem() ?: return
        if (item.demux.variant != null && !variantChosenByPlayer) return
        if (!mayChangeVariant(session)) return
        val current = tracks.variants.firstOrNull { it.index == tracks.selectedVariant } ?: return
        // Nobody sees the picture, so the cheapest variant carries the sound, often one with no
        // video at all (#595): a parked lane still downloaded the top rung and climbed further.
        if (session.videoParked.value) {
            val cheapest = decodableVariants().minByOrNull { it.bitrate } ?: return
            if (cheapest.bitrate < current.bitrate) {
                if (variantBeforePark == null) variantBeforePark = current.index
                variantChosenByPlayer = true
                lastStepWasUp = false
                pendingVariant = ownVariantRequest(cheapest.index)
            }
            return
        }
        // The picture is back: the variant from before the park, at once, since a variant with
        // no video shows no frame that the climb below would wait for.
        variantBeforePark?.let { before ->
            variantBeforePark = null
            if (before != current.index && !isLeftOut(before) && tracks.variants.any { it.index == before }) {
                variantChosenByPlayer = true
                pendingVariant = ownVariantRequest(before)
                return
            }
        }
        if (!outputSeen) return
        // Past the caps as the renderer draws now, as when the stream opened before its view had a
        // size and took the top rung: down to the largest variant inside them, at once (#600). The
        // network steps only ever looked for more, so the 2160p rung played on a phone for good.
        if (!withinCaps(current, item.demux)) {
            val lower = decodableVariants().filter { it.bitrate < current.bitrate && it.hdr == current.hdr }
            // The lowest one when none is inside, as at an open.
            val inside = lower.filter { withinCaps(it, item.demux) }.maxByOrNull { it.bitrate }
                ?: lower.minByOrNull { it.bitrate } ?: return
            variantChosenByPlayer = true
            lastStepWasUp = false
            pendingVariant = ownVariantRequest(inside.index)
            return
        }
        // The range the display shows now, as when the view described an HDR display after the
        // stream opened and took SDR: the largest variant of that range inside the caps, at once
        // (#600). The steps below keep the range that plays, so nothing else ever changed it.
        val wantsHdr = (item.demux.fit ?: outputFit()).showsHdr
        if (current.hdr != wantsHdr) {
            val other = decodableVariants()
                .filter { it.hdr == wantsHdr && withinCaps(it, item.demux) }
                .maxByOrNull { it.bitrate }
            if (other != null) {
                variantChosenByPlayer = true
                lastStepWasUp = false
                pendingVariant = ownVariantRequest(other.index)
                return
            }
        }
        if (stepUpNotBeforeNanos != NO_POSITION && clock.nanos() < stepUpNotBeforeNanos) return
        // Within the range that plays: a step is a matter of bitrate, never of SDR or HDR (#447).
        val higher = decodableVariants()
            .filter { it.bitrate > current.bitrate && it.hdr == current.hdr && withinCaps(it, item.demux) }
            .minByOrNull { it.bitrate } ?: return
        if (!wellBuffered(session)) return
        val linkBits = session.networkIo?.networkBitsPerSecond() ?: return
        if (linkBits / speed < higher.bitrate * VARIANT_STEP_UP_HEADROOM) return
        variantChosenByPlayer = true
        lastStepWasUp = true
        // Nobody waits on this reply either.
        pendingVariant = ownVariantRequest(higher.index)
    }

    /**
     * True when [variant] stays within the caps the item and the player set on the player's own choice, and within
     * the fit, the item's own or else what the renderer draws into now, so a view that grew lets
     * the step go further (#447).
     */
    private fun withinCaps(variant: StreamVariant, itemDemux: DemuxPolicy): Boolean {
        val demux = limited(itemDemux)
        val maxBitrate = demux.maxBitrate
        val maxHeight = demux.maxVideoHeight
        val height = variant.height
        val pixelCap = (demux.fit ?: outputFit()).pixelCap(tracks.variants.mapNotNull(::sizeOf))
        val pixels = sizeOf(variant)?.let { it.width.toLong() * it.height }
        return (maxBitrate == null || variant.bitrate <= maxBitrate) &&
            (maxHeight == null || height == null || height <= maxHeight) &&
            (pixelCap == null || pixels == null || pixels <= pixelCap)
    }

    private fun sizeOf(variant: StreamVariant): VideoSize? {
        val width = variant.width ?: return null
        val height = variant.height ?: return null
        return if (width > 0 && height > 0) VideoSize(width, height) else null
    }

    /**
     * What the attached renderer draws into, for the variant choice (#447): the size of its surface
     * and whether it shows HDR as HDR, which it does only under [HdrPolicy.Auto]. With no renderer,
     * no cap and no HDR, so an item that only sounds keeps today's choice.
     */
    private fun outputFit(): VariantFit {
        val renderer = pendingRenderer ?: return VariantFit()
        val size = renderer.outputSize
        return VariantFit(
            drawnWidth = size?.width?.takeIf { it > 0 },
            drawnHeight = size?.height?.takeIf { it > 0 },
            showsHdr = hdrPolicy == io.github.yuroyami.kiteplayer.HdrPolicy.Auto && renderer.showsHdr,
        )
    }

    /**
     * Ends the session when the demux lane has waited `BufferPolicy.stallTimeout` for the source
     * without a packet or a byte, and reports [PlaybackError.SourceStalled].
     *
     * The interrupt comes first, because it is what ends the read; the teardown then finds a lane
     * that can stop. A source that cannot interrupt keeps the old wait, as a container seek on such
     * a source does: a teardown around a read that never returns would hang the actor instead.
     *
     * @return true when the session was ended.
     */
    private suspend fun endStalledSession(session: OpenSession): Boolean {
        // A file still being written is waited for as long as its item says, so its reader, not
        // the stall limit, calls its end (#430).
        val limit = config.buffer.stallTimeout.let { timeout ->
            media?.growth?.let { maxOf(timeout, it.endsAfter + GROWTH_STALL_MARGIN) } ?: timeout
        }
        if (limit.isInfinite() || session.stallInterruptRefused || session.readFailure != null) return false
        val stalledFor = session.stallWatch.stalledFor() ?: return false
        if (stalledFor < limit) {
            wakeIn(limit - stalledFor)
            return false
        }
        if (!runCatching { session.source.interrupt() }.getOrDefault(false)) {
            session.stallInterruptRefused = true
            // Said once a session, so the app learns its stall limit does nothing here (#814).
            warn(
                PlaybackWarning.CommandRefused(
                    "BufferPolicy.stallTimeout",
                    "the source of ${redactUri(media?.uri ?: "")} cannot interrupt a read, so the player waits on past " +
                        "its stall limit of $limit; a backend needs PlayerMediaSource.interrupt for it",
                ),
            )
            return false
        }
        val error = PlaybackError.SourceStalled(media?.uri ?: "", stalledFor)
        if (playsOnAfter(session, error)) return false
        // A stall over the network waits for the network instead, when the recovery asks (#461).
        if (startReconnect(session, error)) return true
        teardownSession()
        fail(error)
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        return true
    }

    /**
     * Cue timing. Decode work is actor-confined but explicitly budgeted: a dense ASS stream
     * cannot keep the pass inside this handler while pause, play, seek or a worker failure waits in
     * a mailbox. A hit budget reschedules immediately; a mailbox arrival returns at the next
     * decoder boundary and is drained at the start of the next pass.
     *
     * Subtitles follow the measured rule of publishing on changes, never per frame: cues
     * change about once a second. The raster cost therefore sits on cue edges, and the renderer
     * skips re-uploading an unchanged overlay by contentHash.
     */
    private suspend fun handleSubtitles() {
        val session = this.session ?: return
        followForcedPictures(session)
        val decoder = session.subtitleDecoder
        val queue = session.subtitleQueue

        // The drain half needs a container stream; the timing half below does not: an external
        // cue table times and publishes through the same selector with no decoder at all.
        if (decoder == null || queue == null) {
            if (actorWorkWaiting()) {
                wakeIn(Duration.ZERO)
                return
            }
            // The secondary lane decodes and draws whether or not a primary one runs.
            if (driveSecondarySubtitleDecode(session)) return
            // Nothing to draw and nothing drawn, so a session without subtitles pays no cue work.
            // What is drawn is read from the flow rather than the publish key, because a change
            // that forces a republish clears the key with the last cues still on screen.
            if (session.subtitleCues.isEmpty() && session.subtitle2Cues.isEmpty() && cuesState.value.isEmpty()) return
            timeAndPublishCues(session)
            return
        }

        // A command can arrive after this pass's drainCommands handler returned. Do no subtitle
        // work at all when it is already waiting; the following pass starts with that command.
        if (actorWorkWaiting()) {
            wakeIn(Duration.ZERO)
            return
        }

        var packetAttempts = 0
        var receiveBatches = 0
        var cuesInserted = false
        var interrupted = false

        /** Drains output left by this or the previous pass, within the same explicit budget. */
        suspend fun drainDecoderOutput() {
            while (
                session.subtitleDecoderMayHaveOutput &&
                receiveBatches < SUBTITLE_RECEIVE_BATCHES_PER_PASS
            ) {
                val decoded = decoder.receive()
                if (decoded.isEmpty()) {
                    session.subtitleDecoderMayHaveOutput = false
                    return
                }
                receiveBatches++
                cuesInserted = true
                val shown = withoutNotes(decoded, session.subtitleStream)
                insertCues(session.subtitleCues, newCues(session, session.subtitleStream, session.subtitleCues, shown))
                // A seek re-reads an embedded track from its landing and clears the table, and a
                // line's start stays true after it, so the lines keep a record of their own (#491).
                session.subtitleStream?.let { stream ->
                    val record = session.subtitleLineStarts.getOrPut(stream.index) { HashSet() }
                    if (record.size < MAX_REMEMBERED_LINES) shown.forEach { record += it.startMicros }
                }
                if (actorWorkWaiting()) {
                    interrupted = true
                    return
                }
            }
        }

        // A receive budget can end a pass after an accepted packet. Its remaining output must be
        // drained before another packet is sent, preserving the decoder's back-pressure contract.
        drainDecoderOutput()

        // Text decode is parsing; it runs inline. The send contract is the decoder SPI's: false
        // means full and the caller must drain before retrying the SAME packet. A packet the
        // decoder temporarily refuses is RETAINED for the next pass, exactly like the audio and
        // video paths retain theirs: closing it on refusal silently dropped the cue.
        while (
            !interrupted &&
            !session.subtitleDecoderMayHaveOutput &&
            packetAttempts < SUBTITLE_PACKETS_PER_PASS
        ) {
            val packet = session.pendingSubtitlePacket ?: queue.poll() ?: break
            session.pendingSubtitlePacket = null
            if (session.subtitleDrained) {
                // Captions that ended with their picture and came back with it (#570). A decoder
                // takes its next packet after a drain only after a flush.
                try {
                    decoder.flush(requestedEpoch)
                } catch (failure: Throwable) {
                    packet.close()
                    throw failure
                }
                session.subtitleDrained = false
                session.subtitleDrainRefusals = 0
            }
            val accepted = try {
                decoder.send(packet)
            } catch (failure: Throwable) {
                packet.close()
                throw failure
            }
            packetAttempts++
            subtitlePacketAttempts++
            session.subtitleDecoderMayHaveOutput = true
            if (accepted) {
                // The typesetter reads the event's own bytes; the decoder above read them for the
                // cue table and the cue flow. Same packet, two readers, one copy each.
                session.typeset?.let { lane -> stageTypesetEvent(lane, packet) }
                packet.close()
            } else {
                session.pendingSubtitlePacket = packet
            }

            // A command posted from another thread while send() parsed this packet wins the actor
            // before even its output drain. That output remains marked and is the first work of the
            // following subtitle pass.
            if (actorWorkWaiting()) {
                interrupted = true
                break
            }

            drainDecoderOutput()
            if (!accepted) {
                // A full decoder with output is retried immediately after that output drains. One
                // that exposed no output gets the ordinary bounded poll instead of a busy loop.
                wakeIn(if (session.subtitleDecoderMayHaveOutput) Duration.ZERO else WORKER_POLL)
                break
            }
        }

        // The queue has run dry at the end of the stream, so the decoder is told with the null
        // packet the SPI defines: a decoder may hold its last cue until then, and an empty queue
        // cannot say it holds none (#480).
        if (!interrupted && !session.subtitleDrained && !session.subtitleDecoderMayHaveOutput &&
            session.pendingSubtitlePacket == null && queue.ranDry()
        ) {
            val accepted = decoder.send(null)
            session.subtitleDecoderMayHaveOutput = true
            if (accepted || ++session.subtitleDrainRefusals >= SUBTITLE_DRAIN_REFUSALS) session.subtitleDrained = true
            drainDecoderOutput()
            if (!session.subtitleDrained) wakeIn(if (session.subtitleDecoderMayHaveOutput) Duration.ZERO else WORKER_POLL)
        }

        subtitleMaxPacketAttemptsPerPass = maxOf(subtitleMaxPacketAttemptsPerPass, packetAttempts)

        // Cover arrivals between the last decoder boundary and the bookkeeping below.
        if (!interrupted && actorWorkWaiting()) interrupted = true

        // Pruning used to scan the whole cue table once per decoded packet. Once per actor pass,
        // and at most once per second of media progress inside pruneCueHistory, is the same memory
        // policy without making a 48-packet/s subtitle stream perform 48 table scans per second.
        if (cuesInserted && !interrupted) pruneCueHistory(session)

        val backlog = session.subtitleDecoderMayHaveOutput ||
            session.pendingSubtitlePacket != null ||
            queue.count > 0
        if (interrupted || backlog && packetAttempts >= SUBTITLE_PACKETS_PER_PASS ||
            session.subtitleDecoderMayHaveOutput && receiveBatches >= SUBTITLE_RECEIVE_BATCHES_PER_PASS
        ) {
            wakeIn(Duration.ZERO)
        }

        // The secondary lane's decode, the same budgeted shape, after the primary's so the
        // primary always wins a contended pass.
        if (!interrupted) interrupted = driveSecondarySubtitleDecode(session)

        // The command or failure already captured above should not pay a cue-table scan or a raster
        // launch. The next pass handles it first, then comes back here to publish the resulting state.
        if (!interrupted) timeAndPublishCues(session)
    }

    /**
     * The secondary lane's half of [handleSubtitles]: the same budgets, the same retained
     * packet, the same back-pressure contract, against the lane-2 fields. Returns true when a
     * waiting command interrupted the pass.
     */
    private suspend fun driveSecondarySubtitleDecode(session: OpenSession): Boolean {
        val decoder = session.subtitle2Decoder ?: return false
        val queue = session.subtitle2Queue ?: return false
        var packetAttempts = 0
        var receiveBatches = 0
        var cuesInserted = false
        var interrupted = false

        suspend fun drainDecoderOutput() {
            while (session.subtitle2DecoderMayHaveOutput && receiveBatches < SUBTITLE_RECEIVE_BATCHES_PER_PASS) {
                val decoded = decoder.receive()
                if (decoded.isEmpty()) {
                    session.subtitle2DecoderMayHaveOutput = false
                    return
                }
                receiveBatches++
                cuesInserted = true
                val shown = withoutNotes(decoded, session.subtitle2Stream)
                insertCues(session.subtitle2Cues, newCues(session, session.subtitle2Stream, session.subtitle2Cues, shown))
                if (actorWorkWaiting()) {
                    interrupted = true
                    return
                }
            }
        }

        drainDecoderOutput()
        while (!interrupted && !session.subtitle2DecoderMayHaveOutput && packetAttempts < SUBTITLE_PACKETS_PER_PASS) {
            val packet = session.pendingSubtitle2Packet ?: queue.poll() ?: break
            session.pendingSubtitle2Packet = null
            if (session.subtitle2Drained) {
                // As on the primary lane: the next packet after a drain comes after a flush (#570).
                try {
                    decoder.flush(requestedEpoch)
                } catch (failure: Throwable) {
                    packet.close()
                    throw failure
                }
                session.subtitle2Drained = false
                session.subtitle2DrainRefusals = 0
            }
            val accepted = try {
                decoder.send(packet)
            } catch (failure: Throwable) {
                packet.close()
                throw failure
            }
            packetAttempts++
            session.subtitle2DecoderMayHaveOutput = true
            if (accepted) packet.close() else session.pendingSubtitle2Packet = packet
            if (actorWorkWaiting()) {
                interrupted = true
                break
            }
            drainDecoderOutput()
            if (!accepted) {
                wakeIn(if (session.subtitle2DecoderMayHaveOutput) Duration.ZERO else WORKER_POLL)
                break
            }
        }
        // The secondary lane's end-of-stream drain, as the primary's (#480).
        if (!interrupted && !session.subtitle2Drained && !session.subtitle2DecoderMayHaveOutput &&
            session.pendingSubtitle2Packet == null && queue.ranDry()
        ) {
            val accepted = decoder.send(null)
            session.subtitle2DecoderMayHaveOutput = true
            if (accepted || ++session.subtitle2DrainRefusals >= SUBTITLE_DRAIN_REFUSALS) session.subtitle2Drained = true
            drainDecoderOutput()
            if (!session.subtitle2Drained) wakeIn(if (session.subtitle2DecoderMayHaveOutput) Duration.ZERO else WORKER_POLL)
        }
        if (!interrupted && actorWorkWaiting()) interrupted = true
        if (cuesInserted && !interrupted) pruneSecondaryCueHistory(session)
        val backlog = session.subtitle2DecoderMayHaveOutput ||
            session.pendingSubtitle2Packet != null ||
            queue.count > 0
        if (interrupted || backlog && packetAttempts >= SUBTITLE_PACKETS_PER_PASS ||
            session.subtitle2DecoderMayHaveOutput && receiveBatches >= SUBTITLE_RECEIVE_BATCHES_PER_PASS
        ) {
            wakeIn(Duration.ZERO)
        }
        return interrupted
    }

    /** The lane-2 pruning cursor, the same policy as [pruneCueHistory]. */
    private fun pruneSecondaryCueHistory(session: OpenSession) {
        if (session.subtitle2Decoder == null) return
        val cutoff = currentPosition().micros - subtitleDelay.inWholeMicroseconds - CUE_PRUNE_BEHIND_MICROS
        if (cutoff <= 0) return
        if (
            session.lastSubtitle2PruneCutoffUs != Long.MIN_VALUE &&
            cutoff - session.lastSubtitle2PruneCutoffUs < CUE_PRUNE_STEP_MICROS
        ) return
        session.lastSubtitle2PruneCutoffUs = cutoff
        session.subtitle2Cues.removeAll { it.endMicros < cutoff }
    }

    /**
     * How much longer the last cue still has to run, measured once when every other lane is done.
     *
     * Both lanes, because a second subtitle track can outlast the first. Zero for every file whose
     * subtitles end before its pictures do, which is almost all of them, so this costs one pass
     * over a small list at the very end of a session and nothing at all during playback. A cue with
     * no end of its own lasts until the next one, and none comes after the last, so it ends with
     * the media: as the closed captions inside a picture do, which never say when their last screen
     * ends (#236).
     */
    private fun subtitleTailOverrun(session: OpenSession): Duration {
        val positionUs = currentPosition().micros - subtitleDelay.inWholeMicroseconds
        val stated = { cue: io.github.yuroyami.kiteplayer.subtitle.SubtitleCue ->
            cue.endMicros.takeUnless { it == io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.OPEN_END } ?: Long.MIN_VALUE
        }
        val primary = session.subtitleCues.maxOfOrNull(stated)
        val secondary = session.subtitle2Cues.maxOfOrNull(stated)
        // A cue that runs past the item's clip end is cut there (#456).
        val latestEnd = minOf(maxOf(primary ?: Long.MIN_VALUE, secondary ?: Long.MIN_VALUE), session.clipEndUs)
        if (latestEnd == Long.MIN_VALUE) return Duration.ZERO
        val remainingUs = latestEnd - positionUs
        return if (remainingUs <= 0) Duration.ZERO else remainingUs.microseconds
    }

    /** Whether a selected subtitle lane is at the end of its stream with its drain not yet taken or given (#480). */
    private fun subtitleDrainOwed(session: OpenSession): Boolean {
        val primary = session.subtitleDecoder != null && session.subtitleQueue?.ranDry() == true &&
            (!session.subtitleDrained || session.subtitleDecoderMayHaveOutput)
        val secondary = session.subtitle2Decoder != null && session.subtitle2Queue?.ranDry() == true &&
            (!session.subtitle2Drained || session.subtitle2DecoderMayHaveOutput)
        return primary || secondary
    }

    /** Whether this queue has nothing left and never will: its stream ended and it is empty. */
    private fun PacketQueue.ranDry(): Boolean = count == 0 && isEndOfStream

    /** The timing half of handleSubtitles, shared by container and external cue tables. */
    private suspend fun timeAndPublishCues(session: OpenSession) {
        // Nothing is on screen from the item's clip end on, whatever cue runs past it (#456).
        if (session.clipEndUs != NO_CLIP_END && currentPosition().micros >= session.clipEndUs) {
            if (session.publishedCueKey != null || session.typeset?.published?.value == true) withdrawSubtitleOverlay(session)
            return
        }
        val positionUs = currentPosition().micros - subtitleDelay.inWholeMicroseconds
        // The index is a derived cache over the very same list; it extends on an append and
        // rebuilds after a prune, a merge or a clear. Syncing here rather than at every mutation
        // site keeps the cue table's own code unchanged and costs one size compare per pass.
        session.cueIndex.syncTo(session.subtitleCues)
        // Only the forced pictures, when asked or when the lane only draws those, unless the
        // container says the whole track is forced captions (#513).
        val primaryActive = forcedPicturesOf(
            session.cueIndex.activeAt(positionUs),
            forcedOnly = (forcedPicturesOnly || session.subtitleFallback) && session.subtitleStream?.isForced != true,
        )
        // The secondary lane rides the same clock and the same delay. Its text leaves where its
        // author put it for the place the configuration gives it, so the two tracks can never sit
        // on each other (#494).
        session.cue2Index.syncTo(session.subtitle2Cues)
        // The typesetter draws the primary's text where the rasterizer cannot see it, so nothing
        // can stack beside it, and the secondary keeps to the top.
        val placement = if (session.typeset != null) SecondarySubtitlePlacement.Top else config.subtitles.secondaryPlacement
        val secondaryActive = if (session.subtitle2Cues.isEmpty()) {
            emptyList()
        } else {
            placeSecondaryCues(
                forcedPicturesOf(
                    session.cue2Index.activeAt(positionUs),
                    forcedOnly = forcedPicturesOnly && session.subtitle2Stream?.isForced != true,
                ),
                primaryActive,
                placement,
            )
        }
        val active = when {
            secondaryActive.isEmpty() -> primaryActive
            secondaryFirst(primaryActive, placement) -> secondaryActive + primaryActive
            else -> primaryActive + secondaryActive
        }
        // A typesetter that threw on its lane is abandoned here, on the actor, and the Kotlin tier
        // takes the track over on this very pass.
        var lane = session.typeset
        val laneFailure = lane?.failed?.value
        if (lane != null && laneFailure != null) {
            abandonTypesetting(session, lane, laneFailure)
            lane = null
        }
        // The cues themselves are the identity, not their timestamps: two different texts or
        // styles over the same interval are different overlays, and a (start, end) key republished
        // nothing for them. Structural equality on the data classes is exact.
        // The canvas is now the surface, so a rotation or a resize changes what the text should
        // have been rasterised onto. Cheap to ask, and asked only here, where cue timing already runs.
        val canvasNow = session.renderer.outputSize?.let { it.width to it.height }
        // Only a picture subtitle is laid on the video, so only it follows a new size or scale of it.
        val pictureNow = if (active.any { it is io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Bitmap }) shownPicture(session) else null
        if (active != session.publishedCueKey || canvasNow != session.publishedCanvas || pictureNow != session.publishedPicture) {
            session.publishedCueKey = active.toList()
            session.publishedPicture = pictureNow
            session.publishedCanvas = canvasNow
            // Published from the same branch that decides the overlay, so what an application reads
            // and what the renderer draws can never be two different sets.
            cuesState.value = active
            if (lane == null) publishOverlay(session, active)
        }
        lane?.let { live ->
            // The typesetter owns the primary track's text. Bitmap cues and the secondary lane
            // are still the rasterizer's, drawn beside the typeset images by the same job.
            val others = primaryActive.filterIsInstance<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Bitmap>() +
                secondaryActive
            driveTypesetting(session, live, positionUs, overSystemLook(others))
        }

        // Sleep exactly to the next cue edge instead of polling for it, whichever lane's comes
        // first.
        listOfNotNull(
            session.cueIndex.nextChangeAfter(positionUs),
            session.cue2Index.nextChangeAfter(positionUs),
        ).minOrNull()?.let { nextUs ->
            val untilNext = (nextUs - positionUs).microseconds
            if (untilNext > Duration.ZERO) wakeIn(minOf(untilNext, WORKER_POLL))
        }
    }

    /** [decoded] without the notes of hearing-impaired subtitles, unless [stream] is ASS, whose text is often signs (#493). */
    private fun withoutNotes(
        decoded: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        stream: PlayerStreamInfo?,
    ): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> {
        val mode = config.subtitles.hearingImpairedNotes
        if (mode == HearingImpairedNotes.Keep || stream?.codec?.lowercase() in ASS_CODECS) return decoded
        return hideHearingImpairedNotes(decoded, mode)
    }

    /**
     * [decoded] without the lines that [cues] kept through a seek and that the reads after it brought
     * again (#1387). A decoder of captions or pictures starts empty after a seek and can draw such a
     * line in part, and its cues have no end of their own, so a kept line stands in for all of them.
     */
    private fun newCues(
        session: OpenSession,
        stream: PlayerStreamInfo?,
        cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        decoded: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> {
        val kept = stream?.let { session.keptLineStarts[it.index] } ?: return decoded
        return decoded.filterNot { cue ->
            cue.startMicros in kept && cues.any {
                it.startMicros == cue.startMicros &&
                    (cue.endMicros == io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.OPEN_END || it.sameAs(cue))
            }
        }
    }

    private fun insertCues(
        cues: MutableList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
        decoded: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ) {
        if (decoded.isEmpty()) return
        var decodedIsSorted = true
        for (index in 1 until decoded.size) {
            if (decoded[index - 1].startMicros > decoded[index].startMicros) {
                decodedIsSorted = false
                break
            }
        }
        val incoming = if (decodedIsSorted) {
            decoded
        } else {
            decoded.sortedBy { it.startMicros }
        }
        if (cues.isEmpty() || cues.last().startMicros <= incoming.first().startMicros) {
            // Only the cues sharing the latest start can still be open, so the closing pass starts
            // at that group rather than at the beginning of a table that can hold thousands.
            val openFrom = io.github.yuroyami.kiteplayer.subtitle.lastStartGroup(cues)
            cues.addAll(incoming)
            io.github.yuroyami.kiteplayer.subtitle.closeOpenCues(cues, openFrom)
            subtitleCueAppendBatches++
            return
        }

        // Decoders normally emit timestamp order, so this is deliberately the cold path. A linear
        // stable merge retains correctness for reordered packets without re-sorting the entire cue
        // history on every ordinary packet.
        val merged = ArrayList<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>(cues.size + incoming.size)
        var existingIndex = 0
        var incomingIndex = 0
        while (existingIndex < cues.size && incomingIndex < incoming.size) {
            if (cues[existingIndex].startMicros <= incoming[incomingIndex].startMicros) {
                merged += cues[existingIndex++]
            } else {
                merged += incoming[incomingIndex++]
            }
        }
        while (existingIndex < cues.size) merged += cues[existingIndex++]
        while (incomingIndex < incoming.size) merged += incoming[incomingIndex++]
        cues.clear()
        cues.addAll(merged)
        // The cold path: a cue merged into the middle may be open, so the pass covers the table.
        io.github.yuroyami.kiteplayer.subtitle.closeOpenCues(cues)
        subtitleCueMergeBatches++
    }

    /**
     * The pruning cursor. Container cues far behind the position are dropped: a backward
     * seek flushes and re-decodes them, so keeping the whole history only grew a list forever.
     * External cue tables (no decoder) are NEVER pruned; nothing re-supplies them.
     */
    private fun pruneCueHistory(session: OpenSession) {
        if (session.subtitleDecoder == null) return
        val cutoff = currentPosition().micros - subtitleDelay.inWholeMicroseconds - CUE_PRUNE_BEHIND_MICROS
        if (cutoff <= 0) return
        if (
            session.lastSubtitlePruneCutoffUs != Long.MIN_VALUE &&
            cutoff - session.lastSubtitlePruneCutoffUs < CUE_PRUNE_STEP_MICROS
        ) return
        session.lastSubtitlePruneCutoffUs = cutoff
        subtitlePruneScans++
        session.subtitleCues.removeAll { it.endMicros < cutoff }
    }

    /**
     * Rasterises [active] for the renderer's output, inside the safe area, and hands the overlay to
     * the renderer. With no platform rasterizer the timing still ran; only the drawing is absent,
     * and the OutputBackend KDoc says exactly that.
     */
    private suspend fun publishOverlay(
        session: OpenSession,
        active: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ) {
        if (output.subtitleRasterizer == null) return
        // The canvas is the SURFACE, not the video. Text drawn at the video's size and stretched to
        // the surface is resampled before it is ever seen, which on a phone showing an 800p film is
        // 40 pixel glyphs blown up by 1.4: the soft, ragged lettering the owner reported on
        // 2026-08-23. Rasterising at the size the renderer draws at makes that scale exactly 1, and
        // the apparent size does not move, because every size in the rasteriser is a fraction of the
        // canvas height. A renderer that cannot say falls back to the picture, upright.
        val (width, height) = subtitleCanvas(session)
        // Read here, on the actor, because the raster lane below must not read actor state.
        val safeArea = effectiveSafeArea()
        val picture = shownPicture(session)
        val generation = session.overlayGeneration.incrementAndGet()
        if (active.isEmpty()) {
            // A clear costs no rasterisation; publish it inline so text vanishes on time. The
            // generation already moved, so the wait covers only a raster already past its check.
            val _ = session.rasterJob?.let { job -> job.cancel(); runCatching { job.join() } }
            session.rasterJob = null
            session.renderer.setOverlay(
                SubtitleOverlay(emptyList(), width, height, contentHash = generation),
            )
            return
        }
        // Rasterisation runs on its own serial lane, never on the actor. Only the
        // NEWEST publication may land: a slow raster of superseded text checks the generation
        // after drawing and drops itself. The job rides a SINGLE slot rather than the session's
        // job list: one Job per cue edge appended for a whole film grew that list
        // by thousands of completed coroutines teardown then had to walk. The superseded raster
        // is cancelled outright, and teardown joins the one live slot.
        val cues = matchAssColors(overSystemLook(active.toList()), assColorTargetOf(session))
        session.rasterJob?.cancel()
        session.rasterJob = scope.launch(dispatchers.raster) {
            // A rasterizer that failed publishes the empty overlay, so the text it replaced goes.
            val images = fontedRasterizer?.rasterizeWithinLimits(
                safeArea, applyOverride(cues, subtitleStyle), width, height, subtitleScale, subtitlePosition, picture,
                ::warnUndrawnSubtitles,
            ).orEmpty()
            if (session.overlayGeneration.value != generation) return@launch
            showOverlayFromRasterLane(
                session,
                SubtitleOverlay(
                    images = images,
                    viewportWidth = width,
                    viewportHeight = height,
                    contentHash = generation,
                ),
            )
        }
    }

    /**
     * Hands [overlay] to the renderer from the raster lane. That lane's jobs have no one to fail
     * to, so a renderer that throws costs the subtitles and a warning, not the player.
     */
    private suspend fun showOverlayFromRasterLane(session: OpenSession, overlay: SubtitleOverlay) {
        try {
            session.renderer.setOverlay(overlay)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            warnUndrawnSubtitles(UndrawnSubtitles.Failed, "the renderer refused the subtitle overlay: $failure")
        }
    }

    /**
     * Warns once per opened item that subtitles went past a limit, and once per player that
     * drawing them failed. Called from the raster lane.
     */
    private fun warnUndrawnSubtitles(cause: UndrawnSubtitles, detail: String) {
        val warned = when (cause) {
            UndrawnSubtitles.Limited -> undrawnSubtitlesLimited
            UndrawnSubtitles.Failed -> undrawnSubtitlesFailed
        }
        if (warned.compareAndSet(expect = false, update = true)) warn(PlaybackWarning.SubtitlesNotDrawn(detail))
    }

    /** Set once [warnUndrawnSubtitles] warned for that cause. Each open clears the limit one. */
    private val undrawnSubtitlesLimited = atomic(false)
    private val undrawnSubtitlesFailed = atomic(false)

    /**
     * Orphans the Kotlin tier's raster job and waits for it, the way the typeset lane is retired, so
     * no raster publication lands after the clear that follows (#223). The generation moves first:
     * a job before its check drops itself, and a job past it finishes publishing before the join
     * returns. Cancelling alone cannot stop that second job, because no renderer's publish suspends
     * where a cancellation could reach it.
     *
     * @return true when a raster job existed, so its text may be on screen.
     */
    private suspend fun retireRasterJob(session: OpenSession): Boolean {
        val job = session.rasterJob ?: return false
        session.overlayGeneration.incrementAndGet()
        job.cancel()
        val _ = runCatching { job.join() }
        session.rasterJob = null
        return true
    }

    /**
     * Starts, keeps or stops the typesetting lane to match the selected subtitle track.
     *
     * Idempotent, and called from every path that changes the selection: open, the in-place
     * container switch, an external file coming or going, and a rebuild. The lane is keyed on the
     * track, so a call that changes nothing costs one string compare.
     *
     * Events already decoded before a lane exists are not replayed into it: the raw bytes are gone
     * once the packet is closed. Every caller runs before the first drain of the track it selects,
     * because a switch installs its decoder and the queue's retained history in the same pass.
     */
    private suspend fun refreshTypesetting() {
        val session = session ?: return
        val stream = session.subtitleStream
        val external = selectedExternalSubtitle?.let { id -> externalSubtitleTracks.firstOrNull { it.id == id } }
        val target: Pair<String, TypesetOp>? = when {
            !config.subtitles.typesetting || typesetterRefused -> null
            external != null -> external.script?.let { script ->
                "external:${external.id.value}:${external.revision}" to TypesetOp.Document(script.encodeToByteArray())
            }
            stream != null && isTypesetCodec(stream.codec) ->
                "stream:${stream.index}" to TypesetOp.Header(stream.codecExtradata ?: ByteArray(0))
            else -> null
        }
        if (target == null) {
            stopTypesetting(session)
            return
        }
        val (key, opener) = target
        if (session.typeset?.key == key) return
        if (key in session.typesetRefusedKeys) {
            stopTypesetting(session)
            return
        }
        stopTypesetting(session)
        val provider = io.github.yuroyami.kiteplayer.spi.SubtitleTypesetters.select() ?: return
        val typesetter = try {
            provider.create()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            refuseTypesetting(provider.id, failure.message ?: failure::class.simpleName ?: "failed to start")
            return
        }
        if (typesetter == null) {
            refuseTypesetting(provider.id, "no engine for this platform")
            return
        }
        val lane = TypesetLane(key, provider.id, typesetter)
        // Fonts first, so the header's styles resolve against them: the application's, then the
        // container's own attachments, then the track.
        config.subtitles.fonts.forEach { font -> lane.stage(TypesetOp.Font(font.name, font.data)) }
        session.source.attachments.filter { it.isFont }.forEach { attachment ->
            lane.stage(TypesetOp.Font(attachment.fileName, attachment.data))
        }
        lane.stage(opener)
        session.typeset = lane
        // Whatever the Kotlin tier had on the glass belongs to the old owner of this track.
        session.publishedCueKey = null
        snapshotDirty = true
    }

    /** Once per player: a provider that cannot start is not asked again, and the viewer is told why. */
    private fun refuseTypesetting(provider: String, detail: String) {
        typesetterRefused = true
        warn(PlaybackWarning.TypesetterUnavailable(provider, detail))
    }

    /** The lane threw on its own thread: fall back to the Kotlin tier for the rest of this player. */
    private suspend fun abandonTypesetting(session: OpenSession, lane: TypesetLane, failure: Throwable) {
        if (failure is io.github.yuroyami.kiteplayer.spi.TypesetTrackRefused) {
            // Only this track: the next one may bring what this one lacks (#1363).
            session.typesetRefusedKeys += lane.key
            warn(PlaybackWarning.TypesetterUnavailable(lane.providerId, failure.message.orEmpty()))
            stopTypesetting(session)
            return
        }
        refuseTypesetting(lane.providerId, failure.message ?: failure::class.simpleName ?: "render failed")
        stopTypesetting(session)
    }

    /**
     * Ends the lane: orphans its requests, waits for a render in flight, closes the engine on the
     * lane it always ran on, and clears what it had drawn. The next pass republishes through the
     * Kotlin tier, which is what the cleared published key asks for.
     */
    private suspend fun stopTypesetting(session: OpenSession) {
        val lane = session.typeset ?: return
        session.typeset = null
        lane.epoch.incrementAndGet()
        val _ = lane.job?.let { job -> job.cancel(); runCatching { job.join() } }
        withContext(dispatchers.raster) { runCatching { lane.close() } }
        if (lane.published.getAndSet(false)) {
            val frame = lane.lastRequestFrame
            session.renderer.setOverlay(
                SubtitleOverlay(
                    images = emptyList(),
                    viewportWidth = frame?.width ?: DEFAULT_SUBTITLE_CANVAS_WIDTH,
                    viewportHeight = frame?.height ?: DEFAULT_SUBTITLE_CANVAS_HEIGHT,
                    contentHash = session.overlayGeneration.incrementAndGet(),
                ),
            )
        }
        session.publishedCueKey = null
        session.publishedCanvas = null
        snapshotDirty = true
    }

    /** One container event for the lane: its bytes and its timing in the typesetter's milliseconds. */
    private fun stageTypesetEvent(lane: TypesetLane, packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket) {
        typesetEventOf(packet)?.let(lane::stage)
    }

    /**
     * Adds the lines that began before the landing of the last seek to the tables of their tracks
     * (#1387). Lines of an older seek are dropped, as that seek's packets are.
     */
    private fun adoptLines(session: OpenSession, epoch: Generation, lines: List<FoundLines>) {
        if (session !== this.session || epoch != requestedEpoch) return
        for (found in lines) {
            val cues = session.subtitleCueCaches[found.stream.index] ?: continue
            // A line on the border of the look and of the reads can come twice.
            insertCues(cues, withoutNotes(found.cues, found.stream).filterNot { cue -> cues.any { it.sameAs(cue) } })
            if (found.stream.index != session.subtitleStream?.index) continue
            val record = session.subtitleLineStarts.getOrPut(found.stream.index) { HashSet() }
            if (record.size < MAX_REMEMBERED_LINES) found.cues.forEach { record += it.startMicros }
            session.typeset?.let { lane ->
                found.events.forEach(lane::stage)
                lane.lastRequestMillis = Long.MIN_VALUE
            }
        }
        wakeIn(Duration.ZERO)
    }

    /**
     * Ends a [LineLook] and waits for the reads to come back, because the seek back would end a
     * recording that started in the meantime. Bounded, and in most cases there is nothing to wait for.
     */
    private suspend fun awaitReadsBack(session: OpenSession) {
        session.linesWanted.value = false
        val _ = withTimeoutOrNull(READS_BACK_DEADLINE) {
            while (session.readsAway.value != null) delay(HANDOFF_POLL)
        }
    }

    /**
     * The size subtitles are laid out for, rule 2 of docs/subtitle-placement.md: the renderer's
     * output when it reports one, else the picture's display size. The picture is turned upright
     * when the stream carries a quarter turn, because the renderer shows it that way.
     */
    private fun subtitleCanvas(session: OpenSession): Pair<Int, Int> {
        session.renderer.outputSize?.let { output ->
            if (output.width > 0 && output.height > 0) return output.width to output.height
        }
        val size = shownVideoSize(session)
        val width = size?.displayWidth?.takeIf { it > 0 }
        val height = size?.height?.takeIf { it > 0 }
        if (width == null || height == null) return DEFAULT_SUBTITLE_CANVAS_WIDTH to DEFAULT_SUBTITLE_CANVAS_HEIGHT
        return if (shownQuarterTurn(session)) height to width else width to height
    }

    /** Where the video lies on the canvas, which picture subtitles are laid on (#1491), or null with no video. */
    private fun shownPicture(session: OpenSession): io.github.yuroyami.kiteplayer.spi.PictureArea? =
        if (shownVideoSize(session) == null) null else pictureOf(typesetFrame(session))

    private fun pictureOf(frame: io.github.yuroyami.kiteplayer.spi.TypesetFrame) = io.github.yuroyami.kiteplayer.spi.PictureArea(
        frame.marginLeft,
        frame.marginTop,
        frame.width - frame.marginLeft - frame.marginRight,
        frame.height - frame.marginTop - frame.marginBottom,
    )

    /** The geometry the typesetter draws into, from the same canvas rule [publishOverlay] uses. */
    private fun typesetFrame(session: OpenSession): io.github.yuroyami.kiteplayer.spi.TypesetFrame {
        val (width, height) = subtitleCanvas(session)
        val size = shownVideoSize(session)
        var videoWidth = size?.displayWidth?.takeIf { it > 0 } ?: width
        var videoHeight = size?.height?.takeIf { it > 0 } ?: height
        var storageWidth = size?.width?.takeIf { it > 0 } ?: videoWidth
        var storageHeight = videoHeight
        // The renderer turns a sideways recording upright, so the fitted picture is the turned one.
        if (size != null && shownQuarterTurn(session)) {
            val turned = videoWidth
            videoWidth = videoHeight
            videoHeight = turned
            storageHeight = storageWidth.also { storageWidth = storageHeight }
        }
        val margins = fittedMargins(width, height, videoWidth, videoHeight, videoScale)
        return io.github.yuroyami.kiteplayer.spi.TypesetFrame(
            width = width,
            height = height,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            marginTop = margins[0],
            marginBottom = margins[1],
            marginLeft = margins[2],
            marginRight = margins[3],
            fontScale = subtitleScale,
            linePosition = subtitlePosition,
            videoColor = assColorTargetOf(session, fallback = size),
            storageWidth = storageWidth,
            storageHeight = storageHeight,
        )
    }

    /**
     * The colour the ASS colours drawn over [session]'s picture are matched to (#499), or null to
     * keep them as authored: with [SubtitleConfig.assColorMatching][io.github.yuroyami.kiteplayer.SubtitleConfig.assColorMatching]
     * off, with no picture, and wherever [assColorTarget] says there is nothing to match to. A
     * stream with no size guesses an unstated matrix from [fallback], the picture as shown.
     */
    private fun assColorTargetOf(session: OpenSession?, fallback: VideoSize? = null): io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo? {
        if (!config.subtitles.assColorMatching) return null
        val stream = session?.videoStream ?: return null
        val picture = stream.visibleVideoSize ?: fallback
        return assColorTarget(stream, picture?.width ?: 0, picture?.height ?: 0)
    }

    /** One video frame of media time, bounded so a broken frame rate cannot spin or stall the lane. */
    private fun typesetFrameIntervalUs(session: OpenSession): Long {
        val rate = session.videoStream?.frameRate?.takeIf { it.isFinite() && it >= 1.0 } ?: return 40_000L
        return (1_000_000.0 / rate).toLong().coerceIn(TYPESET_MIN_INTERVAL_MICROS, WORKER_POLL.inWholeMicroseconds)
    }

    /**
     * The per-pass half of typesetting: decides whether this pass asks for a render, and keeps the
     * actor waking at frame cadence while the picture moves.
     *
     * Renders are asked for when the engine has staged input, when the geometry or the other cues
     * changed, and otherwise once per video frame while playing. Paused, a position change alone
     * (a seek) asks once. The typesetter answers "unchanged" for a static line, so the cadence
     * costs one cheap call per frame and publishes nothing.
     */
    private fun driveTypesetting(
        session: OpenSession,
        lane: TypesetLane,
        positionUs: Long,
        others: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    ) {
        val frame = typesetFrame(session)
        val timeMillis = positionUs.coerceAtLeast(0L) / 1000
        val playing = status == PlaybackStatus.Playing
        val intervalUs = typesetFrameIntervalUs(session)
        val first = lane.lastRequestMillis == Long.MIN_VALUE
        val moved = timeMillis != lane.lastRequestMillis
        val frameElapsed = first || timeMillis < lane.lastRequestMillis ||
            (timeMillis - lane.lastRequestMillis) * 1000 >= intervalUs
        val wanted = lane.hasStaged() || frame != lane.lastRequestFrame || others != lane.lastRequestOthers ||
            effectiveSafeArea() != lane.lastRequestSafeArea || subtitleStyle != lane.lastRequestStyle || (moved && (frameElapsed || !playing))
        if (wanted) {
            lane.lastRequestMillis = timeMillis
            lane.lastRequestFrame = frame
            lane.lastRequestOthers = others
            lane.lastRequestSafeArea = effectiveSafeArea()
            lane.lastRequestStyle = subtitleStyle
            requestTypesetRender(
                session,
                lane,
                TypesetRequest(timeMillis, frame, others, subtitleStyle, effectiveSafeArea(), lane.epoch.value),
            )
        }
        if (playing) wakeIn(intervalUs.microseconds)
    }

    /** Posts the newest request and makes sure exactly one render job owns the lane. */
    private fun requestTypesetRender(session: OpenSession, lane: TypesetLane, request: TypesetRequest) {
        if (lane.failed.value != null) return
        lane.requested.value = request
        if (lane.running.compareAndSet(expect = false, update = true)) {
            // ATOMIC, so the body runs even when a withdrawal cancels the job before it starts, and
            // the loop hands the lane back. A job cancelled unstarted left running set for ever,
            // and no later request started a render (#884).
            lane.job = scope.launch(dispatchers.raster, start = CoroutineStart.ATOMIC) { typesetLoop(session, lane) }
        }
    }

    /**
     * The render job. It drains coalesced requests until none is left, then hands the lane back.
     *
     * The handover is the delicate part: a request posted after this job saw an empty slot but
     * before it released the lane would otherwise wait for a render nobody schedules. Releasing
     * first and then re-checking, with the same CAS the actor uses to launch, closes that window
     * from both sides: either this job reclaims the lane and renders, or the actor's CAS won and a
     * new job does.
     */
    private suspend fun typesetLoop(session: OpenSession, lane: TypesetLane) {
        try {
            typesetPasses(session, lane)
        } catch (cancellation: CancellationException) {
            // A withdrawal cancelled this job. Its requests are orphaned by the epoch it bumped, so
            // the lane goes back to the actor, whose next request starts a new job (#884).
            lane.running.value = false
            throw cancellation
        }
    }

    private suspend fun typesetPasses(session: OpenSession, lane: TypesetLane) {
        while (true) {
            val request = lane.requested.getAndSet(null)
            if (request == null) {
                lane.running.value = false
                if (lane.requested.value == null || !lane.running.compareAndSet(expect = false, update = true)) return
                continue
            }
            if (request.epoch != lane.epoch.value) continue
            val images = try {
                lane.renderNow(request)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                lane.failed.value = failure
                lane.running.value = false
                return
            }
            // "Unchanged" means the picture on the glass still stands, which holds only while this
            // lane has one there: after a withdrawal it republishes the last images (#884).
            if (
                images == null && lane.published.value && request.otherCues == lane.publishedOthers &&
                request.otherSafeArea == lane.publishedSafeArea && request.style == lane.publishedStyle
            ) continue
            if (images != null) lane.lastImages = images
            lane.publishedOthers = request.otherCues
            lane.publishedSafeArea = request.otherSafeArea
            lane.publishedStyle = request.style
            val frame = request.frame
            val rasterized = if (request.otherCues.isEmpty()) {
                emptyList()
            } else {
                // The typeset images keep the author's placement; the cues beside them keep to the
                // safe area, rule 3 of docs/subtitle-placement.md.
                fontedRasterizer?.rasterizeWithinLimits(
                    request.otherSafeArea,
                    applyOverride(matchAssColors(request.otherCues, frame.videoColor), request.style),
                    frame.width,
                    frame.height,
                    frame.fontScale,
                    frame.linePosition,
                    pictureOf(frame),
                    ::warnUndrawnSubtitles,
                ).orEmpty()
            }
            // Re-checked after the render, because a withdrawal may have happened during it.
            if (request.epoch != lane.epoch.value) continue
            lane.published.value = true
            showOverlayFromRasterLane(
                session,
                SubtitleOverlay(
                    images = lane.lastImages + rasterized,
                    viewportWidth = frame.width,
                    viewportHeight = frame.height,
                    contentHash = session.overlayGeneration.incrementAndGet(),
                ),
            )
        }
    }

    /**
     * End of stream, which is six conditions and not one flag.
     *
     * They are separate because each can be true without the others and each has its own recovery. The
     * demuxer can be done while decoders still hold frames. A decoder can be drained while the device
     * still has half a second of sound to play. The device's own drain can never finish, because the
     * device went away, and that has to complete as failed rather than be polled forever. And the last
     * frame stays on the screen either way, so a finished file looks finished instead of black.
     */
    private suspend fun handleEof() {
        val session = session ?: return
        if (status == PlaybackStatus.Failed || status == PlaybackStatus.Opening) return

        // With nothing selected nothing has ended: a silent video with its picture off stands still (#1155).
        // The sound of a file that could no longer be read ends nothing either (#1262).
        val lostSound = session.audioQueue?.takeIf { queue ->
            (session.source as? ExternalAudioSource)?.isLost(queue.streamIndex) == true
        }
        endOfStream.demuxerEnded = session.selectedQueues().filter { it !== lostSound }
            .let { queues -> queues.isNotEmpty() && queues.all { it.isEndOfStream } }
        endOfStream.audioDecoderDrained = session.audioDecoder?.isDrained ?: true
        endOfStream.videoDecoderDrained = session.videoDecoder?.isDrained ?: true

        // A preload owns this item's end: the next item's sound follows its last sample, and a
        // fallback hands the end back to the lines below. See handleQueueHandoff.
        if (pendingNext?.coldOnly == false) {
            wakeIn(WORKER_POLL)
            return
        }
        // A queued seek moves the position before this pass ends. Declaring the end first let the
        // queue advance and drop the seek it had been asked for.
        if (pendingSeek != null) return

        // Told as soon as the audio side is finished, which is what the sink's own contract asks for and
        // is earlier than the moment every condition below is met: the video frame queue holds frames
        // ahead of the screen and empties last, and the ring runs dry while it drains. The silence in
        // between is the end of the media, not a failure to keep up, and counting it as underruns makes
        // the counter useless for spotting the real thing. Measured on a ten second clip: two underruns
        // reported without this line, none with it. Idempotent, and undone by a flush.
        val audioQueue = session.audioQueue
        if (endOfStream.audioDecoderDrained && audioQueue != null &&
            audioQueue.isEndOfStream && audioQueue.count == 0 &&
            // AND nothing still between the decoder and the device. Without this the ring was told
            // the stream had ended while up to five decoded buffers were still on their way into
            // it, so the marker meant "demux finished", not "no more audio".
            session.audioInFlight.value == 0
        ) {
            session.audio?.endOfStream()
        }

        // A still image runs out of packets on its first frame, which is not a reason to end anything.
        // Album art is meant to be looked at, so the media lasts as long as the image is shown for.
        if (session.isStillImage && !stillImageFinished) {
            wakeIn(WORKER_POLL)
            return
        }

        if (!endOfStream.demuxerEnded) return
        if (!endOfStream.audioDecoderDrained || !endOfStream.videoDecoderDrained) return
        if (session.selectedQueues().any { it.count > 0 }) return
        if ((session.video?.queuedFrames ?: 0) > 0 && !stillImageFinished) return

        // Paused, the device takes nothing, so the tail cannot reach it and the ring cannot drain,
        // and the waits below counted the pause against their deadlines: after one the item was
        // marked drained and the next play ended it with its last audio unheard (#801). They wait
        // for play, and their deadlines start again from it.
        if (!playRequested) {
            endOfStream.tailRequestedNanos = 0
            if (endOfStream.draining) endOfStream.drainStartedNanos = clock.nanos()
            return
        }

        // The audio lane's own end, which the four conditions above cannot see. A drained decoder
        // and an empty packet queue say demuxing and decoding finished; the decoded samples then
        // travel through a handoff channel, a conversion and the DSP stages before any device hears
        // them. Ending here used to cut all of that off, which is silent media loss and is worst
        // exactly where it is most audible: short clips, and any non-1x speed.
        if (session.audioLane != null && !endOfStream.tailAbandoned) {
            // Bounded like the sink drain below it and for the same reason: a feeder that
            // cannot place the tail must not park the player one poll short of Ended for ever. The
            // deadline starts at the first of these two waits, so a stalled handoff and a stalled
            // flush share one budget rather than each getting a fresh one.
            if (endOfStream.tailRequestedNanos == 0L) endOfStream.tailRequestedNanos = clock.nanos()
            val tailPending = session.audioInFlight.value > 0 || !session.audioTailFlushed.value
            val tailTimedOut =
                clock.nanos() - endOfStream.tailRequestedNanos >= DRAIN_DEADLINE.inWholeNanoseconds
            if (tailPending && tailTimedOut) {
                endOfStream.tailAbandoned = true
                warn(
                    PlaybackWarning.AudioDrainIncomplete(
                        "the decoded audio still in flight did not reach the device within " +
                            "$DRAIN_DEADLINE, so the end of the media was declared without it",
                    ),
                )
            } else if (session.audioInFlight.value > 0) {
                wakeIn(WORKER_POLL)
                return
            } else if (!session.audioTailFlushed.value) {
                // Everything decoded has been handed over. What is left is what the tempo stage is
                // holding, and only the feeder may push that out, so ask and wait for its answer.
                session.audioEosRequested.value = true
                wakeIn(WORKER_POLL)
                return
            }
        }

        if (!endOfStream.draining) {
            endOfStream.draining = true
            endOfStream.drainStartedNanos = clock.nanos()
            // Said as soon as the decoder is done, not when the ring empties: the silence between those
            // two moments is the end of the media and must not be counted as a failure to keep up.
            session.audio?.endOfStream()
        }

        if (!endOfStream.sinkDrained) {
            val audio = session.audio.takeIf { session.audioLane != null }
            // Bounded: a device that stopped pulling freezes the ring's fill, and
            // an unconditional wait here parked the player one poll before Ended for ever. The
            // grace is the buffered tail itself plus the same deadline the drain call gets; past
            // it, the drain below runs and completes as failed rather than being polled again.
            val drainGraceNanos = audio?.buffered?.inWholeNanoseconds?.plus(DRAIN_DEADLINE.inWholeNanoseconds)
            if (audio != null && audio.buffered > Duration.ZERO && !endOfStream.drainFailed &&
                clock.nanos() - endOfStream.drainStartedNanos < (drainGraceNanos ?: 0L)
            ) {
                wakeIn(WORKER_POLL)
                return
            }
            if (audio != null) {
                // drain bounds its own wait now and throws when the device stopped taking audio (#831).
                val finished = try {
                    withTimeoutOrNull(DRAIN_DEADLINE + audio.deviceHolds) { audio.drain() } != null
                } catch (stopped: IllegalStateException) {
                    false
                }
                if (!finished) {
                    endOfStream.drainFailed = true
                    warn(
                        PlaybackWarning.AudioDrainIncomplete(
                            "the device did not report its buffer empty within $DRAIN_DEADLINE, so the " +
                                "drain completed as failed rather than being polled for ever",
                        ),
                    )
                }
            }
            endOfStream.sinkDrained = true
        }

        // Everything in memory has played, and what ended the reads is what the item ends with (#1144).
        session.readFailure?.let { error ->
            settleFailedRead(session, error)
            return
        }
        // The clear part has played, and the protected one does not (#1522).
        protectedEnd(session)?.let { part ->
            settleFailedRead(session, part.error)
            return
        }

        // The picture stays. The renderer holds its own last image, so nothing here has to keep a frame
        // alive to make that true.
        endOfStream.keepOpen = true

        // Never while paused with a frame on screen: reaching the end of the buffers is not the end of
        // the media for a viewer who asked for a still picture.
        if (!playRequested) return
        if (status == PlaybackStatus.Ended) return
        // The end of a run of an ordered edition that another follows is not the item's (#501).
        if (continueTimeline(session)) return

        // The subtitle lane's own end. Every other lane has said "no more data"; this one finishes
        // when its last cue stops being shown, which is later than the last frame whenever a
        // closing line outlives the picture it belongs to. Ending here is how the last line of
        // dialogue in a film used to vanish a moment early.
        if (!endOfStream.subtitleTailDone) {
            // A lane whose decoder is still owed its drain, or still has output to give, may hold
            // the last cue, which the tail below has to count (#480).
            if (endOfStream.subtitleTailUntilNanos == 0L && subtitleDrainOwed(session)) {
                wakeIn(Duration.ZERO)
                return
            }
            if (endOfStream.subtitleTailUntilNanos == 0L) {
                // The overrun is media time; at 2x it passes in half the wall time (#802).
                val rate = workers.wakeRate()
                val overrun = subtitleTailOverrun(session).let { if (rate > 0.0) it / rate else it }
                endOfStream.subtitleTailUntilNanos = if (overrun <= Duration.ZERO) {
                    -1L
                } else {
                    clock.nanos() + minOf(overrun, SUBTITLE_TAIL_MAX).inWholeNanoseconds
                }
            }
            if (endOfStream.subtitleTailUntilNanos > 0 && clock.nanos() < endOfStream.subtitleTailUntilNanos) {
                wakeIn(WORKER_POLL)
                return
            }
            endOfStream.subtitleTailDone = true
        }

        session.schedulerMode.value = SCHEDULER_IDLE
        // The timeline stops where the media does. A clock left running reads on from wall time, so a
        // player sitting on its last frame would report a position further past the duration the longer
        // it was left there. The final device anchor is consumed first, so the clock stops on the last
        // sound; once frozen, an anchor can only move it back to what was heard, never ahead (#646).
        session.audio?.anchorClock()
        session.audio?.pause()
        session.furthestPositionUs = maxOf(session.furthestPositionUs, currentPosition().micros)
        session.video?.captureRequest?.getAndSet(null)?.completeExceptionally(
            IllegalStateException("the media ended before another picture came to capture; seek first"),
        )
        // An asset's end is not the item's, and the item's own waits for its post-roll (#1010).
        if (detour == null && !postRollAhead()) emitEvent(PlayerEvent.Ended)
        setStatus(PlaybackStatus.Ended)
    }

    private fun handleLoop() {
        if (status != PlaybackStatus.Ended) return
        // The end of an interstitial's asset is not the item's: handleQueueAdvance resumes it (#1010).
        if (detour != null) return
        // "Finish this one and stop" outranks every repeat. handleQueueAdvance, later in the same
        // pass, sees Ended, disarms the timer and withdraws play, and a stopped end is not repeated
        // on the passes after it (#216).
        if (sleepTimer == SleepTimer.EndOfItem || !playRequested) return
        // The armed A-B loop owns the end of the media: with no B, or a B past the end,
        // the wrap point IS the end, and the jump back to A restarts playback like a repeat,
        // regardless of LoopMode. An A at or past the duration would land straight back on the
        // end and restart every pass for ever, so such an A is treated as unarmed rather than
        // spun on; an unseekable source cannot make the jump at all.
        val loopA = abLoopA
        // Where the item starts in its file, which A and a repeat count from (#456). For an ordered
        // edition, where its timeline's time starts in the last run, so A and the start are found
        // in whichever run holds them (#501).
        val originUs = session?.originUs ?: 0L
        // The item just ended, so how far it played is its real length, whatever it declared.
        val endUs = session?.let { endedAtUs(it) }
        if (loopA != null && session?.source?.seekable == true &&
            endUs != null && originUs + loopA.inWholeMicroseconds < endUs
        ) {
            restartFrom(Pts(originUs + loopA.inWholeMicroseconds))
            return
        }
        // One media item repeating is a seek to zero and nothing else. LoopMode.All with a queue
        // of one or none means the same thing: the whole queue IS the current item. This is the
        // old path: a repeat normally never ends the item, because its next pass was preloaded
        // and follows it in the ring (#467).
        val repeatsCurrent = loop == LoopMode.One || (loop == LoopMode.All && queueItems.size <= 1)
        if (!repeatsCurrent) return
        // The same guard the A-B branch above has: the repeat is a precise seek,
        // and this was the one seek path that never asked. Seeking an unseekable source killed
        // the session with an Internal error; staying Ended with a typed warning is the truth.
        if (session?.source?.seekable != true) {
            if (!loopRefusalWarned) {
                loopRefusalWarned = true
                warn(
                    PlaybackWarning.CommandRefused(
                        "setLoop",
                        "the repeat seeks back to the start, and this source is not seekable",
                    ),
                )
            }
            return
        }
        restartFrom(Pts(originUs))
    }

    /** The Ended-to-Buffering turnover both loop kinds share: reset EOF, keep intent, seek to [target]. */
    private fun restartFrom(target: Pts) {
        endOfStream.reset()
        resetStillImage()
        playRequested = true
        setStatus(PlaybackStatus.Buffering)
        // A seek already waiting wins: the viewer asked for it, and it leaves Ended when it lands.
        // Overwriting the one slot threw it away and answered its caller as applied at the start
        // (#793).
        pendingSeek = pendingSeek ?: SeekRequest(SeekTarget.Absolute(target), SeekMode.Precise)
    }

    /**
     * Follows the external clock, one question at a time (#91). See [io.github.yuroyami.kiteplayer.ExternalClock]
     * for what each answer does. Only while playing, with no seek in hand: a pause, a seek or a
     * reopen starts the following again from a trim of 1.
     */
    private fun handleExternalClock() {
        val external = externalClock
        val active = session
        if (active == null || status != PlaybackStatus.Playing || pendingSeek != null) {
            if (externalTrim != 1.0) applyExternalTrim(1.0)
            externalAskedAtNanos = NO_POSITION
            return
        }
        val now = clock.nanos()
        if (externalSeekInFlight) {
            // The first pass that plays again after the seek: what the seek cost, which the next
            // seek adds to its target so that it lands where the clock will be.
            externalSeekInFlight = false
            externalSeekLatencyNanos = (now - externalSeekAtNanos).coerceIn(0L, EXTERNAL_SEEK_LATENCY_CAP_NANOS)
        }
        if (external == null) {
            if (config.syncMode == SyncMode.ExternalMaster) {
                noteExternalSilence(now, "no external clock is set, although the sync mode is ExternalMaster")
            }
            return
        }
        val askedAt = externalAskedAtNanos
        if (askedAt != NO_POSITION && now - askedAt < EXTERNAL_ASK_INTERVAL_NANOS) {
            wakeIn((EXTERNAL_ASK_INTERVAL_NANOS - (now - askedAt)).nanoseconds)
            return
        }
        externalAskedAtNanos = now
        wakeIn(EXTERNAL_ASK_INTERVAL_NANOS.nanoseconds)
        val answer = try {
            external.positionAt(now)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            null
        }
        // The clock answers in the item's time, which starts at its clip's start (#456).
        val answerUs = answer?.inWholeMicroseconds?.let { it + active.originUs }
        // Only an answer that moved since the last question is followed. A clock that stopped
        // would otherwise pull playback back with a seek before anything could tell it stopped.
        val moved = answerUs != null && externalLastAnswerUs != NO_POSITION &&
            abs(answerUs - externalLastAnswerUs) > EXTERNAL_MOVED_US
        externalLastAnswerUs = answerUs ?: NO_POSITION
        // The item has not begun for a clock that answers before its start, so there is nothing to
        // follow yet: a seek to the start for each answer repeated the first second (#1248).
        if (answer != null && answer < Duration.ZERO) {
            if (externalTrim != 1.0) applyExternalTrim(1.0)
            externalSilentSinceNanos = NO_POSITION
            return
        }
        if (answerUs == null || !moved) {
            // No answer to follow, so the player runs on its own audio clock. A stopped clock is
            // never read as a pause: play and pause belong to the caller's commands.
            if (externalTrim != 1.0) applyExternalTrim(1.0)
            noteExternalSilence(
                now,
                if (answerUs == null) "the external clock gave no answer" else "the external clock stopped moving",
            )
            return
        }
        externalSilentSinceNanos = NO_POSITION
        externalSilentWarned = false

        val errorUs = answerUs - currentPosition().micros
        val maxTrim = config.externalClock.maxTrim
        when {
            abs(errorUs) >= EXTERNAL_SEEK_US && active.source.seekable && active.seekCeilingUs?.let { answerUs <= it } != false -> {
                val askedRecently = externalSeekAtNanos != NO_POSITION && now - externalSeekAtNanos < EXTERNAL_SEEK_COOLDOWN_NANOS
                if (askedRecently) {
                    // A second jump this soon is likely the last seek's own delay: lean on the trim.
                    applyExternalTrim(1.0 + sign(errorUs.toDouble()) * maxTrim)
                } else {
                    externalSeekAtNanos = now
                    externalSeekInFlight = true
                    applyExternalTrim(1.0)
                    val targetUs = (answerUs + externalSeekLatencyNanos / 1_000L).coerceAtLeast(active.originUs)
                    queueSeek(SeekRequest(SeekTarget.Absolute(Pts(targetUs)), SeekMode.Precise), null)
                }
            }
            abs(errorUs) < EXTERNAL_DEADBAND_US -> applyExternalTrim(1.0)
            else -> {
                // Close the difference over about a second, within the cap, in steps of 0.05
                // percent so the tempo stage is not retuned on every question.
                val wanted = (errorUs / 1_000_000.0).coerceIn(-maxTrim, maxTrim)
                applyExternalTrim(1.0 + round(wanted / EXTERNAL_TRIM_STEP) * EXTERNAL_TRIM_STEP)
            }
        }
    }

    /** Warns once that nothing is followed, after the silence has lasted [EXTERNAL_SILENT_NANOS]. */
    private fun noteExternalSilence(now: Long, detail: String) {
        if (externalSilentSinceNanos == NO_POSITION) externalSilentSinceNanos = now
        if (!externalSilentWarned && now - externalSilentSinceNanos >= EXTERNAL_SILENT_NANOS) {
            externalSilentWarned = true
            warn(PlaybackWarning.ExternalClockSilent(detail))
        }
    }

    /** Sets the trim and hands the new effective speed to both pipelines. */
    private fun applyExternalTrim(trim: Double) {
        if (trim == externalTrim) return
        externalTrim = trim
        session?.audio?.speed = feedSpeed
        session?.video?.speed = effectiveSpeed
    }

    /**
     * Holds the delay behind a sender that pushes in real time (#395). What has arrived and not been
     * heard is that delay, less the network's own transit. A stall that the network later makes good
     * grows it by as long as the player waited, because the sender went on sending and its media
     * arrives late but whole. While the delay is more than [LIVE_CATCH_UP_ABOVE_US] over the live
     * delay ([readyUs]: the buffer policy's `liveDelay`, else its ready duration, #809), the player plays [LIVE_CATCH_UP_SPEED] times faster through the tempo
     * stage, which keeps the pitch, until it is back within [LIVE_CATCH_UP_UNTIL_US] of it. A
     * second of excess clears in ten seconds, and the ready duration that every resume waits for is
     * the delay the player keeps.
     *
     * Only while playing at the caller's speed of 1, with no seek in hand and no external clock,
     * which owns the speed when there is one, and only while speed keeps the pitch: played as on a
     * turntable, catching up would raise every voice by a tenth. A pause, a stall or a new item
     * starts from a trim of 1. A delay below zero, or above twice the read-ahead budget, is a jump in the timestamps and not
     * a delay, so it is not followed.
     *
     * A live playlist whose source asks for a [PlayerMediaSource.liveHoldBack] is held the same way
     * (#458), with the distance from the edge of its live window in place of what has arrived and not
     * been heard, and the hold back in place of the live delay. Its segments arrive faster than they
     * play, so what has arrived says nothing there. A seek back in the window chooses a distance of
     * its own, which is kept until a seek to the edge ([LiveDistance]).
     */
    private fun handleLiveDelay() {
        val active = session
        // A live playlist that asks for a distance from its edge is held there the same way (#458).
        val holdBack = active?.source?.takeUnless { it.realTime }?.let { source -> askSource { source.liveHoldBack } }
        if (active == null || (!active.source.realTime && holdBack == null) || status != PlaybackStatus.Playing || pendingSeek != null ||
            externalClock != null || speed != 1.0 || !preservePitch
        ) {
            if (liveTrim != 1.0) applyLiveTrim(1.0)
            liveCheckedAtNanos = NO_POSITION
            return
        }
        val now = clock.nanos()
        val checkedAt = liveCheckedAtNanos
        if (checkedAt != NO_POSITION && now - checkedAt < LIVE_DELAY_CHECK_NANOS) {
            wakeIn((LIVE_DELAY_CHECK_NANOS - (now - checkedAt)).nanoseconds)
            return
        }
        liveCheckedAtNanos = now
        wakeIn(LIVE_DELAY_CHECK_NANOS.nanoseconds)
        val delayUs: Long
        val readyUs: Long
        if (holdBack != null) {
            val edgeUs = liveWindowOf(active.source)?.edge?.inWholeMicroseconds ?: return
            delayUs = edgeUs - currentPosition().micros
            val chosen = liveDistance?.let { sought -> sought.us ?: delayUs.also { sought.us = it } }
            readyUs = maxOf(holdBack.inWholeMicroseconds, chosen ?: 0L)
        } else {
            val newestUs = active.readRate.newestUs() ?: return
            delayUs = newestUs - currentPosition().micros
            readyUs = readyUs(active)
        }
        when {
            // Saturating: an infinite totalDuration is Long.MAX_VALUE microseconds, and doubling it
            // wrapped negative, which took this branch on every pass and switched the catch-up off
            // for good (#808).
            delayUs < 0 || delayUs > saturatingDouble(config.buffer.totalDuration.inWholeMicroseconds) -> applyLiveTrim(1.0)
            delayUs > readyUs + LIVE_CATCH_UP_ABOVE_US -> applyLiveTrim(LIVE_CATCH_UP_SPEED)
            delayUs <= readyUs + LIVE_CATCH_UP_UNTIL_US -> applyLiveTrim(1.0)
        }
    }

    /**
     * The distance behind the edge of a live window that a seek back chose (#1184), known once the
     * seek has landed and plays. A replay ten seconds back stays ten seconds back, and only a stall
     * after it is caught up with.
     */
    private class LiveDistance {
        var us: Long? = null
    }

    private var liveDistance: LiveDistance? = null

    /** Sets the live trim and hands the new effective speed to both pipelines. */
    private fun applyLiveTrim(trim: Double) {
        if (trim == liveTrim) return
        liveTrim = trim
        session?.audio?.speed = feedSpeed
        session?.video?.speed = effectiveSpeed
    }

    /** A new clock, or none: the following starts from the beginning. */
    private fun resetExternalFollowing() {
        applyExternalTrim(1.0)
        externalAskedAtNanos = NO_POSITION
        externalLastAnswerUs = NO_POSITION
        externalSilentSinceNanos = NO_POSITION
        externalSilentWarned = false
        externalSeekAtNanos = NO_POSITION
        externalSeekInFlight = false
    }

    /**
     * The sleep timer, one pass at a time.
     *
     * Runs only while playback is advancing, so a paused player does not sleep through its own
     * timer and a timer set during a pause waits for play. The fade is computed from how much of
     * it is left rather than stepped, so a pass the actor was late for cannot leave the level
     * stranded, and a fade longer than the time remaining simply starts already part way down.
     */
    private suspend fun handleSleepTimer() {
        val timer = sleepTimer ?: return
        val audio = session?.audio
        if (!status.isActive) {
            sleepCountedAtNanos = NO_POSITION
            return
        }
        if (timer is SleepTimer.After) {
            val now = clock.nanos()
            if (sleepCountedAtNanos != NO_POSITION) sleepRemainingNanos -= now - sleepCountedAtNanos
            sleepCountedAtNanos = now
        }

        val remaining: Duration = when (timer) {
            is SleepTimer.After -> sleepRemainingNanos.nanoseconds
            // An interstitial's asset holds the item where it stopped (#1010), and with it the timer.
            is SleepTimer.At -> {
                val held = heldPositionMicros.value
                val itemUs = if (held != NO_POSITION) held else itemTime(currentPosition().micros)
                timer.position - itemUs.microseconds
            }
            // Handled by the end-of-stream path, which knows when an item is genuinely over.
            SleepTimer.EndOfItem -> return
        }

        if (remaining <= Duration.ZERO) {
            fireSleepTimer()
            return
        }
        // On every pass, the full level included: a seek back, a move to the next item or an ad
        // leaves the fade without the timer changing (#1237).
        val inFade = sleepFade > Duration.ZERO && remaining < sleepFade
        audio?.setFadeLevel(if (inFade) (remaining / sleepFade).toFloat().coerceIn(0f, 1f) else 1f)
    }

    /** Pauses, disarms, and gives the level back so the next play is not silent. */
    private suspend fun fireSleepTimer() {
        sleepTimer = null
        playRequested = false
        applyPause()
        // The level goes back BEFORE anything else can play: a timer that left the fade in place
        // would make the next play silent, which is the bug every hand-written sleep timer has.
        session?.audio?.setFadeLevel(1f)
        snapshotDirty = true
    }

    /** True after the engine told the renderer to clear its picture, until an item shows one again (#598). */
    private var rendererPictureCleared = false

    /** True once the renderer heard that playback ended, until the status leaves Ended and Failed. */
    private var playbackEndedTold = false

    /**
     * Tells the renderer that playback ended (#598): once the pass settles at Ended, or at Failed
     * while the last picture stays. It runs after the queue and the repeat had their turn, so a
     * queue that moves on to its next item never settles at Ended and nothing is told between
     * items. A stop is not told, because it clears the picture. A renderer that throws is warned
     * about and kept, as for [clearRendererPicture].
     */
    private fun handlePlaybackEnded() {
        if (status != PlaybackStatus.Ended && status != PlaybackStatus.Failed) {
            playbackEndedTold = false
            return
        }
        // A post-roll that still learns its assets comes before the end (#1471).
        if (playbackEndedTold || coldWait != null) return
        if (status == PlaybackStatus.Failed && rendererPictureCleared) return
        playbackEndedTold = true
        val renderer = pendingRenderer ?: return
        try {
            renderer.playbackEnded()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            warn(PlaybackWarning.RendererFailed("playbackEnded threw ${failure::class.simpleName}: ${failure.message}"))
        }
    }

    /**
     * The queue's own advance. At Ended with a queue behind it, the next item opens and
     * playback continues; LoopMode.All wraps past the last item. Runs after handleLoop, which
     * owns the repeat-current cases, and the Ended-to-Opening transition makes re-entry
     * impossible: by the time this pass ends the status has left Ended.
     */
    private suspend fun handleQueueAdvance() {
        if (handleDetourEnd()) return
        if (handleColdEntry()) return
        if (status != PlaybackStatus.Ended) return
        // An end-of-item timer stops here rather than letting the queue move on, which is what
        // "finish this one and stop" means.
        if (sleepTimer == SleepTimer.EndOfItem) {
            sleepTimer = null
            playRequested = false
            session?.audio?.setFadeLevel(1f)
            snapshotDirty = true
            return
        }
        if (loop == LoopMode.One) return
        if (queueItems.size <= 1) return
        val next = neighbourInOrder(1) ?: return
        val from = queueIndex
        queueIndex = next
        queueMoved(from)
        openCarriesPlay = true
        try {
            openQueueItem(CompletableDeferred(), step = 1)
        } finally {
            openCarriesPlay = false
        }
        // An open ends paused by contract; a queue that was playing keeps playing through it.
        playRequested = true
    }

    // ---------------------------------------------------------------------------------------------
    // The gapless queue: preload, handoff and swap. See docs/gapless-queue.md.
    // ---------------------------------------------------------------------------------------------

    /**
     * What keeps the output claimed between two sinks, from the first sound to the end of the queue
     * (#1134). The close takes it from another thread, so it is atomic.
     */
    private val outputHold = atomic<AutoCloseable?>(null)

    /** The session that asked for [outputHold] last, so an output with nothing to hold is asked once. */
    private var outputHoldAskedFor = -1L

    /**
     * Claims the output while an item plays with sound, and gives it back once nothing is left to
     * play. This runs after the queue moved on, so the end of an item in the middle keeps the claim.
     */
    private fun settleOutputHold() {
        when (status) {
            PlaybackStatus.Playing -> {
                val active = session ?: return
                if (active.audio == null || outputHoldAskedFor == active.token || outputHold.value != null) return
                outputHoldAskedFor = active.token
                outputHold.value = runCatching { output.audioSink.holdOutput() }.getOrNull()
            }
            PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> {
                val held = outputHold.value ?: return
                outputHoldAskedFor = -1L
                // The system can take a while to give the output to another application, and the actor
                // does not wait for it. A close before this runs gives the hold back itself.
                val _ = scope.launch(dispatchers.audioDecode) { giveBack(held) }
            }
            else -> Unit
        }
    }

    private fun giveBack(held: AutoCloseable) {
        if (outputHold.compareAndSet(held, null)) { val _ = runCatching { held.close() } }
    }

    /**
     * The next queue item, open in the background so that its sound follows the last sample of
     * the current item on the same device. Actor only.
     */
    private var pendingNext: PendingNext? = null

    /** The current session and next position whose handoff fell back, so the pair is not tried again. */
    private var gaplessRefused: Pair<Long, Int>? = null

    /** Cancelled preload builds that may still be releasing what they opened. Close waits for them. */
    private val retiringBuilds = mutableListOf<Job>()

    private class PendingNext(
        val index: Int,
        val item: MediaItem,
        /** The token of the session this item follows. */
        val follows: Long,
        val build: PendingBuild,
        val job: Deferred<Result<PreparedNext>>,
        /**
         * True when this is the next pass of the current item, under a repeat, rather than the next
         * queue item (#467). [index] is then the current item's own queue position, -1 outside queue
         * playback.
         */
        val repeat: Boolean = false,
        /** Where the pass starts: A for an A-B loop, else zero. */
        val startUs: Long = 0L,
        /**
         * Where the current pass stops for this one, and where this one stops in its turn: B for
         * an A-B loop whose B is inside the item, or null when the pass follows the item's end.
         */
        val wrapUs: Long? = null,
        /**
         * True when this pass is the next run of the ordered edition the item plays (#501), which
         * follows the run before on the timeline and is no turn of a repeat or a loop. [repeat] is
         * true with it, because the item stays.
         */
        val nextRun: Boolean = false,
        /** Set when this pass goes into an interstitial's asset or back out of it (#1010). */
        val detour: DetourStep? = null,
    ) {
        /** Set once the build has finished; the item's workers then run. */
        var prepared: PreparedNext? = null

        /** True once the item's feeder writes into the current item's ring. */
        var handedOff: Boolean = false

        /**
         * True once a crossfade into this item was armed (#434). The fade takes the item's first
         * sound, so `next` opens it afresh rather than from here.
         */
        var fading: Boolean = false

        /**
         * True when this item cannot take the current item's ring, so it follows the old way: the
         * current item ends and stops its device, and this item opens from the preload with a
         * device of its own (#306).
         */
        var coldOnly: Boolean = false
    }

    private class PreparedNext(
        val session: OpenSession,
        val externals: List<ExternalSubtitleTrack>,
    )

    /**
     * Selects the external file a prepared [item] opens with, as an open does: one flagged to show
     * at once, or else one the build preferred over the container's own (#514). The subtitle is the
     * player's own choice unless a file asked to be shown (#506).
     */
    private suspend fun applyPreparedSubtitle(item: MediaItem, prepared: PreparedNext) {
        val immediate = prepared.externals
            .firstOrNull { track -> item.externalSubtitles.getOrNull(-track.id.value - 1)?.selectImmediately == true }
            ?.id
        (immediate ?: prepared.session.preferredExternalSubtitle)?.let { applyExternalSubtitle(it) }
        subtitleChosenByPlayer = immediate == null
    }

    /**
     * What a background build for the preload does differently from an open: it writes no player
     * state, holds its warnings and events for the swap, opens no audio device, and never takes a
     * renderer's own video decoder. See [buildSession].
     */
    private inner class PendingBuild(val token: Long) {
        val warnings = HeldWarnings()
        val report: (PlaybackWarning) -> Unit = warnings::deliver

        /** Why each decoder candidate refused, for this build's deselection warnings. */
        val failures = mutableListOf<String>()

        /** Events an open would emit, emitted at the swap instead. */
        val events = mutableListOf<PlayerEvent>()
        var tracks: Tracks = Tracks.Empty

        /** Where the live stream's time started, when this build goes back to it after an interstitial (#1111). */
        var liveOriginUs: Long? = null
    }

    /** Warnings of a preloaded item, held until it becomes the current one. Safe from any thread. */
    private inner class HeldWarnings {
        /** Null once released: later warnings then pass straight through. */
        private val held = atomic<List<PlaybackWarning>?>(emptyList())
        private val discarded = atomic(false)

        fun deliver(warning: PlaybackWarning) {
            while (true) {
                if (discarded.value) return
                val current = held.value
                if (current == null) {
                    warn(warning)
                    return
                }
                if (held.compareAndSet(current, current + warning)) return
            }
        }

        /** Delivers what is held, and everything after it directly. */
        fun release() {
            held.getAndSet(null)?.forEach(::warn)
        }

        /** The item was dropped, so nothing it says reaches the caller. */
        fun discard() {
            discarded.value = true
        }
    }

    /**
     * The gapless handoff, one pass at a time. It starts the preload when the current item nears
     * its end, starts the preloaded item's workers when its build finishes, gives it the ring when
     * the current item's last sample is written, and swaps the items when the device plays the
     * next item's first sample.
     */
    private suspend fun handleQueueHandoff() {
        session?.let { resumeAfterTakeBack(it) }
        val next = pendingNext
        if (next != null) session?.let { stepHandoff(it, next) }
        // Straight after the step, so that a pass it dropped lets the sound held for it go on at
        // once, and the item a swap made current gets its own turn and preload (#467).
        val active = session ?: return
        if (pendingNext != null) return
        // After a failed read nothing follows, except an item whose sound is in the queue already (#1144).
        if ((active.readFailure != null || protectedEnd(active) != null) && active.joinState.value != JOIN_COMMITTED) return
        if (stepJoin(active)) return
        settleTurn(active)
        // A next item that joins on these reads needs no preload.
        if (active.join != null) return
        maybeStartPreload(active)
    }

    /**
     * The join of a next queue item that is the next part of the current item's file (#456), as the
     * tracks of an album in one file are. Its sound and pictures follow on the same reads, through
     * the same decoders, so nothing opens again and nothing restarts decoding: a lossy file joins
     * without the seam a second open leaves, as foobar2000 plays a cue sheet's tracks. Armed as soon
     * as the next item is known, and withdrawn whenever it stops being the one that follows, so a
     * queue edit, a shuffle, a loop, an A-B loop or the end-of-item sleep timer each puts the end of
     * the item back. The items move once the sound heard, or the picture shown for an item with no
     * sound, crosses into the next one.
     *
     * @return true when the items moved.
     */
    private suspend fun stepJoin(active: OpenSession): Boolean {
        if (pendingSeek != null || seekPhase.isRunning || pendingVideoRecovery != null) return false
        val armed = active.join
        if (armed != null && active.joinState.value == JOIN_COMMITTED) {
            val aheadUs = active.joinAtUs.value - currentPosition().micros
            if (aheadUs <= 0L) {
                moveToJoined(active, armed)
                return true
            }
            // The pass after the crossing moves the items, so the next item counts from its start.
            if (status == PlaybackStatus.Playing) wakeIn((aheadUs / effectiveSpeed.coerceAtLeast(0.01)).toLong().microseconds)
        }
        if (armed == null) {
            armJoin(active)
            return false
        }
        val wanted = joinTarget(active)
        // Reads that ended at the end before the join was armed cannot carry it.
        val stranded = active.joinState.value == JOIN_ARMED && active.readsEndedAtUs.value <= active.joinAtUs.value
        if (stranded || wanted == null || wanted.index != armed.index || wanted.item != armed.item) {
            withdrawJoin(active)
            return false
        }
        // A queue edit further on moves only where the reads go to.
        if (wanted.chainEndUs != armed.chainEndUs) {
            active.join = wanted
            active.lanesEndUs.value = wanted.chainEndUs
        }
        return false
    }

    /**
     * Arms the join of the next part of the file, when there is one (#456). Before the lanes read
     * the item's end: at the start of the workers, after a seek's flush and on every pass, so the
     * reads, which run seconds ahead, go on past the end rather than stop at it.
     */
    private fun armJoin(active: OpenSession) {
        if (active !== session || pendingNext != null) return
        if (active.joinState.value != JOIN_NONE || active.readsEndedAtUs.value <= active.clipEndUs) return
        val wanted = joinTarget(active) ?: return
        active.join = wanted
        active.joinState.value = JOIN_ARMED
        active.joinAtUs.value = active.clipEndUs
        active.lanesEndUs.value = wanted.chainEndUs
        snapshotDirty = true
    }

    /**
     * The next item that joins the current one on its reads, or null (#456): the next in play order,
     * when it is the same file with a clip that starts where the current one ends and asks to start
     * nowhere else, and nothing ends the queue at the current item first. The gapless switches
     * govern it as they govern a preload.
     */
    private fun joinTarget(active: OpenSession): Join? {
        if (!config.queue.gapless || config.queue.preloadNext <= Duration.ZERO) return null
        if (sleepTimer == SleepTimer.EndOfItem || abLoopA != null || loop == LoopMode.One) return null
        if (queueItems.size <= 1 || active.preloading.value || active.clipEndUs == NO_CLIP_END) return null
        val current = media ?: return null
        val index = neighbourInOrder(1) ?: return null
        val next = queueItems.getOrNull(index) ?: return null
        if (!continuesInFile(current, next)) return null
        // The parts after it in the play order that go on from it, within this lap.
        var last = next
        val at = queueOrder.indexOf(index)
        if (at >= 0 && queueOrder.indexOf(queueIndex) < at) {
            for (following in queueOrder.drop(at + 1)) {
                val item = queueItems.getOrNull(following) ?: break
                if (!continuesInFile(last, item)) break
                last = item
            }
        }
        return Join(index, next, last.clip?.end?.inWholeMicroseconds ?: NO_CLIP_END)
    }

    /**
     * Puts the current item's end back (#456). A join not yet committed simply ends there, because
     * no lane has let anything of the next item through. A committed one has the next item's sound
     * in the ring already, so the player goes back to the sound heard by a precise seek, and the
     * lanes then stop at the end, exactly.
     */
    private fun withdrawJoin(active: OpenSession) {
        active.join = null
        snapshotDirty = true
        if (active.joinState.compareAndSet(JOIN_ARMED, JOIN_WITHDRAWN)) {
            active.lanesEndUs.value = active.clipEndUs
            return
        }
        active.joinState.value = JOIN_WITHDRAWN
        active.lanesEndUs.value = active.clipEndUs
        queueSeek(SeekRequest(SeekTarget.Absolute(currentPosition()), SeekMode.Precise), null)
    }

    /**
     * Makes the joined item the current one, as [swapToNext] does for a preload, except that the
     * session, the device, the tracks and every choice the viewer made carry on, because the file is
     * the same (#456). [PlayerEvent.Ended] fires for the item that ended and [PlayerEvent.Opened]
     * for the one that starts, and the position counts from its start.
     */
    private fun moveToJoined(active: OpenSession, joined: Join) {
        emitEvent(PlayerEvent.Ended)
        active.join = null
        active.joinState.value = JOIN_NONE
        active.joinAtUs.value = NO_CLIP_END
        // The reads stay where they go to until the next join is armed or the item's own end is
        // given, so the demux lane never sees an end below what it has read for the run.
        media = joined.item
        val from = queueIndex
        queueIndex = joined.index
        queueMoved(from)
        lastChapterIndex = Int.MIN_VALUE
        if (joined.index != from) forgetInterstitialRecord()
        forgetTimedEvents()
        loopRefusalWarned = false
        active.clipStartUs = joined.item.clip.startUs
        active.clipEndUs = joined.item.clip.endUs
        active.startUs = active.clipStartUs
        armCursors(startItemUs = active.startUs - active.originUs, startFires = true)
        armJoin(active)
        if (active.join == null) active.lanesEndUs.value = active.clipEndUs
        active.furthestPositionUs = maxOf(active.furthestPositionUs, active.clipStartUs)
        progressState.value = Progress(position = itemTime(currentPosition().micros).microseconds, bufferedAhead = Duration.ZERO)
        emitEvent(PlayerEvent.Opened(joined.item, tracks))
        readItemThumbnails()
        snapshotDirty = true
    }

    /**
     * Where the feeder cuts the sound it writes up to [untilUs] (#456): the item's end, or, for a
     * next item that joins, past it once the join commits. A withdrawn join cuts at the end.
     */
    private fun soundEndUs(session: OpenSession, untilUs: Long): Long {
        val joinAt = session.joinAtUs.value
        if (joinAt != NO_CLIP_END && untilUs > joinAt && !session.commitJoin()) return joinAt
        return session.lanesEndUs.value
    }

    /**
     * Where the video lane stops showing pictures, for the one at [ptsUs] (#456). With no sound, the
     * picture is what commits a join; with sound, the feeder commits it, and the pictures stop at
     * the end only once the join is withdrawn.
     */
    private fun pictureEndUs(session: OpenSession, ptsUs: Long): Long {
        val joinAt = session.joinAtUs.value
        if (joinAt == NO_CLIP_END || ptsUs < joinAt) return session.lanesEndUs.value
        if (session.audioLane == null) return if (session.commitJoin()) session.lanesEndUs.value else joinAt
        return if (session.joinState.value == JOIN_WITHDRAWN) joinAt else session.lanesEndUs.value
    }

    /** One step of the handoff to [next]: adopt it, give it the ring, or swap the items. */
    private suspend fun stepHandoff(active: OpenSession, next: PendingNext) {
        // Defensive: every path that replaces the session drops the preload first.
        if (next.follows != active.token) {
            dropPending(null)
            return
        }
        val soundEnded = active.audioLane != null && currentAudioFinished(active)
        val padded = !soundEnded || soundCoversPicture(active)
        val prepared = next.prepared ?: adoptPreload(next, active) ?: return
        // The old path owns the end of the current item; handleQueueAdvance opens this one.
        if (next.coldOnly) return
        if (active.audioLane == null) {
            stepSilentHandoff(active, next, prepared)
            return
        }
        if (!next.handedOff) {
            armCrossfade(active, next, prepared)
            if (!currentAudioFinished(active)) {
                // With every packet decoded, the last sample is at most a ring depth and a few
                // buffers away, and the next item's feeder must start well before the ring runs dry.
                val allDecoded = active.audioQueue?.let { it.isEndOfStream && it.count == 0 } == true
                wakeIn(if (allDecoded) HANDOFF_POLL else WORKER_POLL)
                return
            }
            if (!padded) return wakeIn(HANDOFF_POLL)
            // A fade has been taking the next item's sound for seconds, so its queues are not full;
            // its lanes run, and the ring covers what they owe.
            if (!next.fading && !pendingPrimed(prepared.session)) {
                // Waited for only while the ring still covers the wait.
                if (soundIsOver(prepared.session)) {
                    dropPending("the next item has no sound to follow the current one with")
                } else if (ringRunsDry(active)) {
                    dropPending("the next item was not ready when the current one ran out of sound")
                } else {
                    wakeIn(HANDOFF_POLL)
                }
                return
            }
            if (!handOffRing(active, next, prepared)) return
        }
        if (active.audio?.joinCrossed == true) {
            swapTo(next, prepared)
        } else if (soundIsOver(prepared.session) && ringRunsDry(active)) {
            // It has the device, and none of its sound will ever reach it: what it had is held by a
            // tempo stage that wants more, or went into the fade. The current item ends here, and
            // the next one opens on its own (#1107).
            dropPending("the next item's sound ended before any of it could play")
        } else {
            wakeIn(HANDOFF_POLL)
        }
    }

    /**
     * Has the feeder follow the sound of [active], which came to its end, with silence up to where
     * the picture ends (#1162), so the join plays a silent end in full on the same clock. True once
     * the sound reaches there, and for an item with no moving picture.
     */
    private fun soundCoversPicture(active: OpenSession): Boolean {
        val picture = active.videoStream
        if (active.video == null || picture == null || picture.isCoverArt || picture.isSparse || active.videoParked.value) return true
        val pass = active.passEnd.value
        if (pass?.reached?.value == true) return true
        val queue = active.videoQueue ?: return true
        val picturesEnd = minOf(queue.newestEndUs ?: return true, active.lanesEndUs.value, pass?.us ?: Long.MAX_VALUE)
        active.padSoundToUs.value = picturesEnd
        return queue.isEndOfStream && active.soundPaddedToUs.value >= picturesEnd
    }

    /**
     * The handoff between two silent items (#524). There is no ring to give, so the picture times
     * the join: once the current item has shown its last picture, or its last before B, the next
     * one becomes current, and its first picture takes the slot after that last one, one frame
     * period on, as the pictures of one item follow each other. Only while playing, because a
     * paused schedule has no slot that ends.
     */
    private suspend fun stepSilentHandoff(active: OpenSession, next: PendingNext, prepared: PreparedNext) {
        if (active.videoParked.value) {
            dropPending("the current item has no selected audio track, and its picture was turned off")
            return
        }
        val runsOutAt = pictureRunsOutAt(active)
        if (runsOutAt == null) {
            val near = active.passEnd.value?.reached?.value == true || active.videoQueue?.isEndOfStream == true
            wakeIn(if (near) HANDOFF_POLL else WORKER_POLL)
            return
        }
        if (status != PlaybackStatus.Playing) return
        if (!pendingPrimed(prepared.session)) {
            if (clock.nanos() >= runsOutAt) {
                dropPending("the next item was not ready when the current one ran out of pictures")
            } else {
                wakeIn(HANDOFF_POLL)
            }
            return
        }
        // Before the swap starts its schedule, which reads it on its first step.
        prepared.session.video?.startAt(runsOutAt)
        swapTo(next, prepared)
    }

    /** The swap that suits [next]: into or out of an interstitial, a pass of the item, or the next item. */
    private suspend fun swapTo(next: PendingNext, prepared: PreparedNext) {
        when (val step = next.detour) {
            is DetourStep.Into -> swapIntoInterstitial(next, prepared, step)
            is DetourStep.Out -> swapOutOfInterstitial(next, prepared, step)
            null -> if (next.repeat) swapToRepeat(next, prepared) else swapToNext(next, prepared)
        }
    }

    /**
     * When the slot of a silent item's last picture ends, once every picture of its pass is shown,
     * or null while one is still to come (#524). The last is the last before B for a pass that stops
     * there, which the video lane marks by holding the first picture at B, or the last of the item.
     * The slot counts only when the scheduler published it for the picture on screen, so a slot of
     * the picture before is never read as the last one's.
     */
    private fun pictureRunsOutAt(active: OpenSession): Long? {
        val video = active.video ?: return null
        if (video.queuedFrames > 0) return null
        val atB = active.passEnd.value?.reached?.value == true
        val queue = active.videoQueue ?: return null
        val atEnd = queue.isEndOfStream && queue.count == 0 && (active.videoDecoder?.isDrained ?: true) &&
            active.videoInFlight.value == 0
        if (!atB && !atEnd) return null
        val slot = active.shownSlot.value ?: return null
        if (slot.ptsUs != video.shownPts()?.micros) return null
        return slot.untilNanos
    }

    /**
     * Seeks to where the sound was once the ring was taken back from an A-B loop's next pass
     * (#467), which cleared the sound before B along with it. A seek that the drop made way for
     * owns the position already.
     */
    private fun resumeAfterTakeBack(active: OpenSession) {
        val resumeUs = active.resumeAfterTakeBackUs
        if (resumeUs == NO_POSITION) return
        active.resumeAfterTakeBackUs = NO_POSITION
        if (pendingSeek != null || seekPhase.isRunning) return
        queueSeek(SeekRequest(SeekTarget.Absolute(Pts(resumeUs)), SeekMode.Precise), null)
    }

    /**
     * The B that a turn of the armed A-B loop stops at for its next pass to follow (#467), or null
     * when no pass can follow it: no B inside the item, or no pass the preload may open for it.
     */
    private fun loopEndFor(active: OpenSession): Long? =
        loopWrapUs(active)?.takeIf { passMayFollow(active, queueIndex) }

    /**
     * The B of the armed A-B loop when it is inside [active], where the loop's next pass follows
     * the turn that plays, or null when it follows the end of the item or no loop is armed.
     */
    private fun loopWrapUs(active: OpenSession): Long? {
        val aUs = active.originUs + (abLoopA?.inWholeMicroseconds ?: return null)
        val bUs = active.originUs + (abLoopB?.inWholeMicroseconds ?: return null)
        val durationUs = active.itemEndUs ?: return null
        // On an ordered edition's timeline, a pass from A follows B only when both are in the run
        // that plays; otherwise the crossing of B seeks to A (#501).
        if (active.timeline != null && (aUs < active.clipStartUs || bUs <= active.clipStartUs)) return null
        return bUs.takeIf { it < durationUs }
    }

    /**
     * Whether the preload may open what follows [active], the queue item at [index] or the item's
     * own next pass, as far as nothing but a setting or a fallback changes while the item plays.
     * The turns of an A-B loop ask it too, so that none waits at B for a pass that never opens.
     */
    private fun passMayFollow(active: OpenSession, index: Int): Boolean {
        val policy = config.queue
        if (!policy.gapless || policy.preloadNext <= Duration.ZERO) return false
        if (sleepTimer == SleepTimer.EndOfItem) return false
        if (gaplessRefused == (active.token to index)) return false
        if (active.itemEndUs == null) return false
        return active.source.seekable && !active.isStillImage
    }

    /**
     * Starts a turn of the A-B loop from [fromUs] (#467). Its sound stops at B for the next pass,
     * unless the turn starts too near B for a pass to open in time: less than [MIN_PASS_LEAD]
     * before it, or less than the whole section when that is shorter. Such a turn plays on past B
     * to the seek back to A, as every turn did before passes, and the turns after it start at A.
     * Given before the feeder writes a sample of the turn, so a section shorter than the ring
     * stops at B too.
     */
    private fun startTurn(active: OpenSession, fromUs: Long) {
        val loopB = loopEndFor(active)
        // An interstitial ahead stops the turn at its start, for the asset to follow (#1010).
        val interstitialB = interstitialEndFor(active, fromUs)
        // An asset stops at its playout limit for what follows it.
        val bUs = if (detour != null) {
            playoutEndFor(active)?.takeIf { passMayFollow(active, queueIndex) }
        } else {
            listOfNotNull(loopB, interstitialB).minOrNull()
        }
        active.turnDecided = true
        active.turnEndUs = bUs
        val aUs = active.originUs + (abLoopA?.inWholeMicroseconds ?: 0L)
        val late = when {
            bUs == null -> false
            bUs == loopB -> bUs - fromUs < minOf(MIN_PASS_LEAD.inWholeMicroseconds, bUs - aUs)
            // A playout limit is known from the asset's first sample, so its cut is late only when
            // less than half of what plays before it is left.
            detour != null -> bUs - fromUs < minOf(MIN_PASS_LEAD.inWholeMicroseconds, (bUs - active.clipStartUs) / 2)
            else -> bUs - fromUs < MIN_PASS_LEAD.inWholeMicroseconds
        }
        active.passEnd.value = if (bUs != null && !late) PassEnd(bUs) else null
    }

    /**
     * Starts the turn again from where the sound is when what follows B changed: the loop armed,
     * moved or cleared, or no pass possible any more, which lifts the end, so the feeder goes on
     * past B with the sound it held. Not while a seek is due: the seek starts a turn of its own,
     * and until it lands nothing past B may be written or shown.
     */
    private fun settleTurn(active: OpenSession) {
        if (pendingSeek != null || seekPhase.isRunning) return
        if (active.turnDecided && turnEndFor(active, publishedPositionMicros.value) == active.turnEndUs) return
        startTurn(active, publishedPositionMicros.value)
    }

    /** Where a turn of [active] from [fromUs] stops, as [startTurn] decides it. */
    private fun turnEndFor(active: OpenSession, fromUs: Long): Long? {
        if (detour != null) return playoutEndFor(active)?.takeIf { passMayFollow(active, queueIndex) }
        return listOfNotNull(loopEndFor(active), interstitialEndFor(active, fromUs)).minOrNull()
    }

    // ---------------------------------------------------------------------------------------------
    // Ordered editions: the runs of a timeline (#501). See docs/matroska-editions.md.
    // ---------------------------------------------------------------------------------------------

    /**
     * The session and the run whose pass fell back, so that run follows by a seek without the pass
     * being tried again (#501).
     */
    private var runPassRefused: Pair<Long, Int>? = null

    /**
     * The timeline of the ordered edition [edition] of [item], with the parts in other files found
     * among the item's linked files and the files beside it (#501), or null when it plays plainly.
     * It runs inside the open, on its lane and under its bounds and its cancellation. Each candidate
     * opens with the shallowest probe, and every one closes again once the timeline is made.
     */
    private suspend fun editionTimelineWithLinks(
        item: MediaItem,
        source: PlayerMediaSource,
        edition: Int?,
        report: (PlaybackWarning) -> Unit,
        preemptible: Boolean,
    ): EditionTimeline? {
        val parts = edition?.let { source.editions.getOrNull(it) }?.takeIf { it.isOrdered }?.parts
        if (parts?.any { it.segmentUid != null && it.segmentUid != source.segmentUid } != true) {
            return editionTimelineOf(item, source, edition)
        }
        val readers = HashMap<BackendSession, MediaIo>()
        val search = LinkedFileSearch(
            candidates = linkedCandidates(item),
            open = { candidate ->
                val probing = candidate.copy(demux = DemuxPolicy(probe = ProbeDepth.Fast))
                val reader = resolveReader(probing, preemptible)
                val opened = try {
                    openBackendSession(
                        if (reader == null) probing else probing.copy(io = { reader }),
                        StallWatch(clock),
                        if (reader != null) config.buffer.stallTimeout else Duration.INFINITE,
                        report = {},
                        ownReader = probing.io,
                        preemptible = preemptible,
                    )
                } catch (failure: Throwable) {
                    val _ = reader?.let { runCatching { it.close() } }
                    throw failure
                }
                reader?.let { readers[opened] = it }
                opened
            },
            closeSession = { opened ->
                withContext(NonCancellable + dispatchers.demux) { runCatching { opened.close() } }
                readers.remove(opened)?.let { val _ = runCatching { it.close() } }
            },
            ends = { it is OpenPreempted },
        )
        try {
            return editionTimelineOf(
                item = item,
                source = source,
                edition = edition,
                find = search::find,
                leftOut = report,
                missingDetail = {
                    val unread = search.unreadable
                    "no file the player could read holds this segment" +
                        if (unread > 0) ", and $unread ${if (unread == 1) "file" else "files"} could not be opened" else ""
                },
            )
        } finally {
            withContext(NonCancellable) { search.close() }
        }
    }

    /**
     * What a session of run [run] of [timeline] plays of [kind] (#501): the main file's stream that
     * [selection] names, which in a linked file is the stream that matches it. A kind the main file
     * has none of takes the linked file's own choice, as a file that only links can.
     */
    private fun runChoice(timeline: EditionTimeline, run: Int, kind: TrackKind, selection: Tracks): StreamChoice {
        // A stream run numbers its tracks afresh: the viewer's choice comes back by likeness (#706).
        if (timeline.runs[run].key != null) return wantedStreams[kind] ?: StreamChoice.Auto
        val selected = when (kind) {
            TrackKind.Video -> selection.selectedVideo
            TrackKind.Audio -> selection.selectedAudio
            else -> selection.selectedSubtitle
        }
        val ofKind = timeline.mainStreams.filter { it.kind == kind }
        val stream = selected?.let { id -> ofKind.firstOrNull { it.index == id.value } }
        if (!timeline.isLinked(run)) return stream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None
        return when {
            stream != null -> StreamChoice.Like(stream, ofKind.indexOf(stream))
            ofKind.isEmpty() -> StreamChoice.Auto
            else -> StreamChoice.None
        }
    }

    /**
     * The item that opens run [run] of [timeline] after an open whose stream run was [fromKey]:
     * [EditionTimeline.itemFor]'s. Another stream run has a ladder of its own (#706), so a variant
     * the player chose by itself is dropped, and one an app pinned becomes a cap on the bitrate.
     */
    private fun runItem(timeline: EditionTimeline, run: Int, main: MediaItem, fromKey: String?): MediaItem {
        val item = timeline.itemFor(run, main)
        val key = timeline.runs[run].key
        if (key == null || key == fromKey) return item
        val pinned = item.demux.variant?.takeIf { !variantChosenByPlayer }
        pinned?.let { index -> tracks.variants.firstOrNull { it.index == index } }?.let { variant ->
            runVariantCap = minOf(runVariantCap ?: variant.bitrate, variant.bitrate)
        }
        val cap = listOfNotNull(item.demux.maxBitrate, runVariantCap).minOrNull()
        return item.copy(demux = item.demux.copy(variant = null, maxBitrate = cap))
    }

    /**
     * Forgets the variant of the stream run before [entered] when [entered] plays another stream
     * run (#706): its index named a rendition of the old run's ladder.
     */
    private fun enterRun(previousKey: String?, entered: OpenSession) {
        if (entered.openedKey == null || entered.openedKey == previousKey) return
        media?.let { item -> if (item.demux.variant != null) media = item.copy(demux = item.demux.copy(variant = null)) }
        variantChosenByPlayer = false
    }

    /**
     * True when run [run] needs an open of its own rather than the one whose stream run is
     * [openedKey]: it is in a linked file (#501), or it is another stream run (#706).
     */
    private fun EditionTimeline.playsApart(run: Int, openedKey: String?): Boolean =
        isLinked(run) || runs[run].key.let { it != null && it != openedKey }

    /**
     * Keeps the viewer's choice of [kind] for the stream runs to come (#706): the stream [track]
     * names, as a likeness, or None when the viewer turned the kind off. An external subtitle file
     * is not a stream of the media, so it is not kept.
     */
    private fun rememberWantedStream(kind: TrackKind, track: TrackId?) {
        if (track == null) {
            wantedStreams[kind] = StreamChoice.None
            return
        }
        val streams = session?.source?.streams ?: return
        val stream = streams.firstOrNull { it.index == track.value && it.kind == kind } ?: return
        val ofKind = streams.filter { it.kind == kind }
        wantedStreams[kind] = StreamChoice.Like(stream, ofKind.indexOf(stream), sameLanguageOnly = kind == TrackKind.Subtitle)
    }

    /**
     * Why an open of a stream in runs plays its first run only, as a warning, or null when it
     * plays them all or the media is not in runs (#706): a clip that reaches past the first run,
     * or a run before the last whose length the stream does not state, or a clip or external audio
     * over a live stream in runs (#1019).
     */
    private fun streamRunsLeftOut(item: MediaItem, source: PlayerMediaSource): PlaybackWarning? {
        val listed = source.streamRuns ?: return null
        if (listed.live) {
            // A live stream's runs grow from the one its open plays, which a clip or external audio,
            // both timed on the whole item, cannot follow (#1019). Said once a run after it is listed.
            if (listed.playing == listed.runs.lastIndex) return null
            val what = when {
                item.clip != null -> "a clip"
                item.externalAudio.isNotEmpty() -> "external audio"
                else -> return null
            }
            return PlaybackWarning.StreamRunSkipped(
                item.uri,
                (listed.endsAt?.micros ?: 0L).microseconds,
                PlaybackError.ConfigurationInvalid("$what plays only in the run a live stream whose codec changes opens at"),
            )
        }
        val firstEndUs = listed.runs[listed.playing].duration?.micros ?: source.duration?.micros ?: return null
        val error = when {
            item.clip != null -> PlaybackError.ConfigurationInvalid("a clip plays inside the first run of a stream whose codec changes")
                .takeIf { item.clip.endUs > firstEndUs }
            listed.runs.dropLast(1).any { it.duration == null } ->
                PlaybackError.NotMedia(item.uri, "the stream does not state the length of each run before its last")
            else -> null
        } ?: return null
        return PlaybackWarning.StreamRunSkipped(item.uri, firstEndUs.microseconds, error)
    }

    /**
     * How long the media a clip of [item] lies in is, from [source]'s open, or null when that is
     * not known: the open's own length, or for a finished stream in runs the length of every run
     * together (#1019), unknown while its last run states none. An open of one stream run is a part
     * of a longer item, so its own length says nothing about a clip.
     */
    private fun clipCeilingUs(item: MediaItem, source: PlayerMediaSource): Long? {
        val listed = source.streamRuns?.takeIf { !it.live } ?: return source.duration?.micros
        if (item.demux.streamRun != null) return null
        val lengths = listed.runs.map { it.duration?.micros ?: return null }
        return lengths.sum()
    }

    /** Moves [target] to run [run] of its timeline, and the item's time with it when [target] plays (#501). */
    private fun moveToRun(target: OpenSession, run: Int) {
        target.applyRun(run)
        if (target === session) itemOriginMicros.value = target.originUs
    }

    /**
     * Follows the stream runs that [active]'s live source lists now (#706). A session with no
     * timeline takes one once its source lists a run after the one it plays: the timeline starts
     * at that run, so the position does not move. A session with a growing timeline places each run
     * listed now, and plays the run its open reports. When the timeline cannot place that run, the
     * session drops it and plays on as one open, as a fresh open of the stream does.
     */
    private fun followRuns(active: OpenSession) {
        val listed = active.source.streamRuns?.takeIf { it.live } ?: return
        val playingKey = listed.runs[listed.playing].key
        val timeline = active.timeline
        if (timeline == null) {
            val item = media ?: return
            val adopted = streamTimelineOf(item, listed)
            if (adopted == null) {
                // A clip or external audio cannot follow a live stream's runs, which is said once (#1019).
                if (!active.liveRunsLeftOutTold) {
                    streamRunsLeftOut(item, active.source)?.let { warning ->
                        active.liveRunsLeftOutTold = true
                        warn(warning)
                    }
                }
                return
            }
            active.timeline = adopted
            active.openedKey = playingKey
            moveToRun(active, 0)
            return
        }
        if (!timeline.growing) return
        val grown = timeline.withRuns(listed)
        if (grown == null) {
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the live stream's run $playingKey is not on its timeline, so it plays on as one open")
            active.timeline = null
            active.run = 0
            media?.let(active::applyClip)
            if (active === session) itemOriginMicros.value = active.originUs
            return
        }
        active.openedKey = playingKey
        if (grown === timeline) return
        active.timeline = grown
        moveToRun(active, grown.runs.indexOfFirst { it.key == playingKey })
    }

    /**
     * The position on [timeline] that [request] names, cut to the timeline (#501): an absolute
     * target's own position when the caller gave one, or else its time less [originUs], which is
     * where the timeline's time starts in the run that plays; a relative one from [basisUs], a time
     * of that run; and a fraction of the timeline's length.
     */
    private fun timelineTarget(timeline: EditionTimeline, request: SeekRequest, originUs: Long, basisUs: Long): Long {
        val itemUs = when (val target = request.target) {
            is SeekTarget.Absolute -> target.itemUs ?: (target.position.micros - originUs)
            is SeekTarget.Relative -> basisUs - originUs + target.offset.inWholeMicroseconds
            // A timeline whose length is not known yet (#1019) stays where it is, as plain media does.
        }
        return itemUs.coerceIn(0L, timeline.lengthUs)
    }

    /**
     * Where [request] lands for [active], resolved against [basis], and the run of its ordered
     * edition that plays there, or null for media that plays plainly (#501). The time is one of
     * that run.
     */
    private fun seekTargetOf(active: OpenSession, request: SeekRequest, basis: Pts): Pair<Pts, Int?> {
        val timeline = active.timeline ?: return request.resolve(
            basis,
            active.itemEndUs?.let(::Pts),
            active.seekCeilingUs?.let(::Pts),
            Pts(active.clipStartUs),
        ) to null
        val itemUs = timelineTarget(timeline, request, active.originUs, basis.micros)
        val run = timeline.runAt(itemUs)
        return Pts(timeline.runs[run].fileUsAt(itemUs)) to run
    }

    /**
     * Moves on to the next run of the ordered edition [active] plays, at the end of a run that no
     * pass joined (#501): by a precise seek to where that run starts, as a repeat went back before
     * passes, or, in another file, by opening that file there, with the short silence either brings.
     * False when no run follows, and the item ends.
     */
    private suspend fun continueTimeline(active: OpenSession): Boolean {
        followRuns(active)
        val timeline = active.timeline ?: return false
        val run = active.run + 1
        val next = timeline.runs.getOrNull(run) ?: return false
        if (!timeline.sameOpen(active.run, run)) {
            reopenOnRun(run, next.atUs, SeekMode.Precise)
        } else {
            pendingSeek = SeekRequest(SeekTarget.Absolute(Pts(next.startUs), itemUs = next.atUs), SeekMode.Precise)
        }
        return true
    }

    /**
     * Opens the item again on the edition [request] names (#501), which [DemuxPolicy.edition] keeps
     * on the item, through the same steps as a rebuild. The new edition starts at the moment of the
     * main file that plays now when it plays that moment too, so a switch between two cuts of a
     * film keeps the scene, and otherwise from its beginning. The streams that play stay the main
     * file's same ones, and the play intent carries on.
     */
    private suspend fun changeEdition(request: EditionRequest) {
        val current = session
        val main = media
        if (current == null || main == null) {
            request.reply.completeExceptionally(IllegalStateException("selectEdition needs an open media item"))
            return
        }
        val old = current.timeline
        // The moment of the main file the viewer is at, or none while a part of another file plays.
        // The published reading, which is the picture on screen while paused.
        val mainFileUs = if (old != null && old.isLinked(current.run)) null else publishedPositionMicros.value
        val streams = old?.mainStreams ?: current.source.streams
        fun choice(selected: TrackId?): StreamChoice =
            selected?.let { id -> streams.firstOrNull { it.index == id.value } }?.let { StreamChoice.At(it.index) } ?: StreamChoice.None
        val video = choice(tracks.selectedVideo)
        val audio = choice(tracks.selectedAudio)
        val subtitle = choice(tracks.selectedSubtitle)
        val item = main.copy(demux = main.demux.copy(edition = request.index))
        val wasPlaying = playRequested
        val secondaryBefore = tracks.selectedSecondarySubtitle
        media = item
        try {
            teardownSession(rebuilds = true)
            requestedEpoch = requestedEpoch.next()
            var rebuilt = buildSession(item, video, audio, subtitle)
            session = rebuilt
            val timeline = rebuilt.timeline
            val itemUs = when {
                mainFileUs == null -> 0L
                timeline == null -> (mainFileUs - rebuilt.originUs).coerceAtLeast(0L)
                else -> timeline.parts
                    .firstOrNull { it.segmentUid == null && mainFileUs >= it.startUs && mainFileUs < it.endUs }
                    ?.let { it.atUs + (mainFileUs - it.startUs) }
                    ?: 0L
            }
            var fileUs = itemUs + rebuilt.originUs
            if (timeline != null) {
                val run = timeline.runAt(itemUs)
                fileUs = timeline.runs[run].fileUsAt(itemUs)
                if (timeline.isLinked(run)) {
                    rebuilt = sessionOfRun(rebuilt, timeline, run, fileUs, item, tracks, null)
                    session = rebuilt
                } else if (run != rebuilt.run) {
                    moveToRun(rebuilt, run)
                }
            }
            publishedPositionMicros.value = fileUs
            flushDecoders(rebuilt, requestedEpoch)
            clearBuffers(rebuilt, requestedEpoch)
            rebuilt.videoParked.value = !videoEnabled
            startWorkers(rebuilt)
            when (awaitInitialFill(rebuilt)) {
                FillOutcome.WorkerFinished -> throw workerOutcomeException(rebuilt, "before the new edition could fill")
                FillOutcome.TimedOut -> warn(
                    PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE after the edition changed"),
                )
                FillOutcome.Ready -> Unit
                FillOutcome.Preempted -> {
                    teardownSession()
                    request.reply.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION))
                    return
                }
            }
            // A paused player lands too, so the new edition's picture is the one on screen.
            if (pendingSeek == null) pendingSeek = SeekRequest(SeekTarget.Absolute(Pts(fileUs), itemUs = itemUs), SeekMode.Precise)
            playRequested = wasPlaying
            restoreSubtitleState(secondaryBefore)
            refreshTypesetting()
            if (rebuilt.videoStream == null) clearRendererPicture()
            setStatus(if (wasPlaying) PlaybackStatus.Buffering else PlaybackStatus.Paused)
            publishSnapshot()
            request.reply.complete(Unit)
        } catch (cancellation: CancellationException) {
            request.reply.completeExceptionally(
                if (closedNow.value) IllegalStateException("the player was closed before selectEdition could finish") else cancellation,
            )
            throw cancellation
        } catch (preempted: OpenPreempted) {
            teardownSession()
            request.reply.completeExceptionally(IllegalStateException(PREEMPTED_SELECTION))
        } catch (failure: Throwable) {
            val error = classify(failure, item)
            teardownSession()
            fail(error)
            request.reply.completeExceptionally(PlaybackException(error))
        }
    }

    /**
     * A session of run [run] of [timeline] in place of [main], a session of the main file that no
     * worker reads yet, for an item whose first part is in another file (#501): [main] closes, and
     * the run's file opens at [fileUs] with the streams that match the ones [selection] names. For
     * a preload, [pending] is its build.
     */
    private suspend fun sessionOfRun(
        main: OpenSession,
        timeline: EditionTimeline,
        run: Int,
        fileUs: Long,
        item: MediaItem,
        selection: Tracks,
        pending: PendingBuild?,
    ): OpenSession {
        // A preload runs on the actor's one thread, so its release takes the deadline too: a
        // backend close that never returns costs that session, not the player (#1037).
        if (pending == null) teardownSession() else releaseWithinDeadline(main)
        return buildSession(
            item = runItem(timeline, run, item, main.openedKey),
            videoChoice = runChoice(timeline, run, TrackKind.Video, selection),
            audioChoice = runChoice(timeline, run, TrackKind.Audio, selection),
            subtitleChoice = runChoice(timeline, run, TrackKind.Subtitle, selection),
            pending = pending,
            startUs = fileUs,
            run = run,
            timeline = timeline,
        )
    }

    /**
     * Plays run [run] of the ordered edition the session plays from [itemUs], when that run is in
     * another file than the session's (#501), as `next` opens an item at a start position: the
     * session closes, the run's file opens with the streams that match the selected ones, and a
     * seek in [mode] lands on [itemUs]. The picture holds meanwhile, the play intent carries on, and
     * a seek that waits is answered by the landing.
     */
    private suspend fun reopenOnRun(
        run: Int,
        itemUs: Long,
        mode: SeekMode,
        landing: SeekLanding = SeekLanding.AtOrAfter,
    ) {
        val current = session ?: return
        val timeline = current.timeline ?: return
        val main = media ?: return
        openRun(timeline, main, current.openedKey, run, itemUs, mode, landing)
    }

    /**
     * The body of [reopenOnRun] for run [run] of [timeline], after a session whose open played
     * stream run [fromKey]. A later stream run that fails to open with a content error is left
     * out with a warning, and the run after it opens in its place (#706).
     */
    private suspend fun openRun(
        timeline: EditionTimeline,
        main: MediaItem,
        fromKey: String?,
        run: Int,
        itemUs: Long,
        mode: SeekMode,
        landing: SeekLanding = SeekLanding.AtOrAfter,
    ) {
        val fileUs = timeline.runs[run].fileUsAt(itemUs)
        val wasPlaying = playRequested
        val secondaryBefore = tracks.selectedSecondarySubtitle
        try {
            teardownSession(rebuilds = true)
            requestedEpoch = requestedEpoch.next()
            val rebuilt = buildSession(
                item = runItem(timeline, run, main, fromKey),
                videoChoice = runChoice(timeline, run, TrackKind.Video, tracks),
                audioChoice = runChoice(timeline, run, TrackKind.Audio, tracks),
                subtitleChoice = runChoice(timeline, run, TrackKind.Subtitle, tracks),
                startUs = fileUs,
                run = run,
                timeline = timeline,
            )
            session = rebuilt
            enterRun(fromKey, rebuilt)
            // Where the position is from now on, in the time of the run's file.
            publishedPositionMicros.value = fileUs
            if (maskedSeekTargetMicros.value != NO_SEEK_MASK) maskedSeekTargetMicros.value = fileUs
            flushDecoders(rebuilt, requestedEpoch)
            clearBuffers(rebuilt, requestedEpoch)
            rebuilt.videoParked.value = !videoEnabled
            startWorkers(rebuilt)
            when (awaitInitialFill(rebuilt)) {
                FillOutcome.WorkerFinished -> throw workerOutcomeException(rebuilt, "before the next part of the edition could fill")
                FillOutcome.TimedOut -> warn(
                    PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE after the edition moved to another file"),
                )
                FillOutcome.Ready -> Unit
                FillOutcome.Preempted -> {
                    teardownSession()
                    return
                }
            }
            // A live stream run cannot seek, and its open starts where the run starts (#706).
            if (pendingSeek == null && rebuilt.source.seekable) {
                pendingSeek = SeekRequest(SeekTarget.Absolute(Pts(fileUs), itemUs = itemUs), mode, landing)
            }
            playRequested = wasPlaying
            restoreSubtitleState(secondaryBefore)
            refreshTypesetting()
            if (rebuilt.videoStream == null) clearRendererPicture()
            setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
            snapshotDirty = true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (preempted: OpenPreempted) {
            teardownSession()
        } catch (failure: Throwable) {
            val error = classify(failure, timeline.itemFor(run, main))
            teardownSession()
            // A stream run whose content cannot play is left out when a later one may (#706). A
            // network failure is not: the reconnect path owns it.
            val next = run + 1
            if (timeline.runs[run].key != null && next < timeline.runs.size && error.leavesStreamRunOut()) {
                warn(PlaybackWarning.StreamRunSkipped(main.uri, timeline.runs[run].atUs.microseconds, error))
                openRun(timeline, main, fromKey, next, timeline.runs[next].atUs, SeekMode.Precise)
                return
            }
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
            fail(error)
        }
    }

    /**
     * Opens [active]'s live stream again at [targetUs], a time of its stream's own clock, for a seek
     * inside its live window (#677). A target before the window goes to its start, and one at or
     * past its edge to the live edge, where a fresh open starts. The open starts at the segment that
     * holds the target, the lanes drop what comes before it, and the item's time runs on, because
     * the source dates every open on the stream's clock. The play intent carries on, and the seek's
     * callers are answered once the stream has filled.
     */
    private suspend fun reopenInLiveWindow(active: OpenSession, targetUs: Long) {
        val main = media ?: return
        val window = liveWindowOf(active.source) ?: return
        val startUs = window.start.inWholeMicroseconds
        val edgeUs = window.edge.inWholeMicroseconds
        val atUs = targetUs.takeIf { it < edgeUs }?.coerceAtLeast(startUs)
        // Where the seek lands is the distance to keep, and the edge itself has none of its own (#1184).
        liveDistance = atUs?.let { LiveDistance() }
        val behind = atUs?.let { (edgeUs - it).coerceAtLeast(0L).microseconds }
        fun choice(index: Int?) = index?.let { StreamChoice.At(it) } ?: StreamChoice.None
        val video = choice(active.videoStream?.index)
        val audio = choice(active.audioStream?.index)
        val subtitle = choice(active.selectedSubtitleStream?.index)
        val wasPlaying = playRequested
        val secondaryBefore = tracks.selectedSecondarySubtitle
        seekPhase = SeekPhase.Flushing
        if (wasPlaying && status != PlaybackStatus.Ended) setStatus(PlaybackStatus.Buffering)
        try {
            teardownSession(rebuilds = true)
            requestedEpoch = requestedEpoch.next()
            val epoch = requestedEpoch
            val rebuilt = buildSession(main.copy(demux = main.demux.copy(liveStart = behind)), video, audio, subtitle, plain = true)
            session = rebuilt
            if (atUs != null) {
                rebuilt.discardBeforeUs.value = atUs
                publishedPositionMicros.value = atUs
            }
            flushDecoders(rebuilt, requestedEpoch)
            clearBuffers(rebuilt, requestedEpoch)
            rebuilt.videoParked.value = !videoEnabled
            startWorkers(rebuilt)
            when (awaitInitialFill(rebuilt)) {
                FillOutcome.WorkerFinished -> throw workerOutcomeException(rebuilt, "before the live stream could fill at the seek's target")
                FillOutcome.TimedOut -> warn(
                    PlaybackWarning.StartupIncomplete("no stream reached readiness within $OPEN_FILL_DEADLINE after the live stream opened again"),
                )
                FillOutcome.Ready -> Unit
                FillOutcome.Preempted -> {
                    teardownSession()
                    seekPhase = SeekPhase.Idle
                    resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
                    return
                }
            }
            // At the edge, the open's first moment is where it landed.
            val landedUs = atUs ?: listOfNotNull(rebuilt.videoStream?.startTime, rebuilt.audioStream?.startTime)
                .maxOfOrNull { it.micros } ?: publishedPositionMicros.value
            publishedPositionMicros.value = landedUs
            playRequested = wasPlaying
            restoreSubtitleState(secondaryBefore)
            refreshTypesetting()
            if (rebuilt.videoStream == null) clearRendererPicture()
            seekPhase = SeekPhase.Idle
            setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
            emitEvent(PlayerEvent.SeekCompleted(epoch, itemTime(landedUs).microseconds))
            resolveSeekReplies(SeekResult.Applied(Pts(landedUs)))
            clearSeekMaskUnlessPending()
            snapshotDirty = true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (preempted: OpenPreempted) {
            teardownSession()
            seekPhase = SeekPhase.Idle
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        } catch (failure: Throwable) {
            val error = classify(failure, main)
            teardownSession()
            seekPhase = SeekPhase.Idle
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
            fail(error)
        }
    }

    /** True for an error of a stream run's own content, after which a later run may still play (#706). */
    private fun PlaybackError.leavesStreamRunOut(): Boolean =
        this is PlaybackError.NoPlayableStream || this is PlaybackError.DecoderFailed || this is PlaybackError.NotMedia ||
            this is PlaybackError.DrmUnsupported || this is PlaybackError.DrmKeyMissing || this is PlaybackError.SchemeUnsupported

    /**
     * Opens the next run of the ordered edition [active] plays as a pass of the item, once the run
     * that plays is within `QueueConfig.preloadNext` of its end, or [RUN_PASS_LEAD] when the queue
     * preloads nothing (#501). A live stream's next run opens this way once the stream lists it (#706). The pass joins the run before through the handoff, whatever the
     * queue's gapless switch says, because the runs are one item. An A-B loop inside the run owns
     * its end instead.
     *
     * @return true while a run follows the one that plays, so that nothing after the item opens yet.
     */
    private fun maybeStartRunPass(active: OpenSession): Boolean {
        // A live stream lists its next run while the run before it plays (#706).
        followRuns(active)
        val timeline = active.timeline ?: return false
        val run = active.run + 1
        val next = timeline.runs.getOrNull(run) ?: return false
        if (loopWrapUs(active) != null) return false
        if (runPassRefused == (active.token to run) || active.isStillImage) return true
        // A live run has no length, so its open's stated end times the lead.
        val endUs = active.itemEndUs ?: active.source.streamRuns?.takeIf { it.live }?.endsAt?.micros ?: return true
        val leadUs = config.queue.preloadNext.takeIf { it > Duration.ZERO }?.inWholeMicroseconds
            ?: RUN_PASS_LEAD.inWholeMicroseconds
        if (!passAtEndDue(active, endUs, leadUs)) return true
        val refusal = when {
            active.audioLane == null && (active.video == null || active.videoParked.value) ->
                "the item has no selected audio track and no picture"
            active.audioLane != null && active.audio == null -> "the item has no audio device open"
            else -> null
        }
        if (refusal != null) {
            runPassRefused = active.token to run
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the edition's next part follows by a seek: $refusal")
            return true
        }
        val item = runItem(timeline, run, media ?: return true, active.openedKey)
        val build = PendingBuild(nextSessionToken++)
        val job = startRepeatBuild(active, item, build, next.startUs, wrapUs = null, run = run)
        pendingNext = PendingNext(
            queueIndex, item, active.token, build, job,
            repeat = true, startUs = next.startUs, nextRun = true,
        )
        wakeIn(WORKER_POLL)
        return true
    }

    /**
     * Starts the preload once the current item is within `QueueConfig.preloadNext` of its end: of
     * the next queue item, or under a repeat of the current item's next pass (#467). An armed A-B
     * loop owns the end as [handleLoop] has it: its next pass starts at A, and follows B when B is
     * inside the item, or else the item's end.
     */
    private fun maybeStartPreload(active: OpenSession) {
        if (status != PlaybackStatus.Playing && status != PlaybackStatus.Paused) return
        if (pendingSeek != null || seekPhase.isRunning || pendingVideoRecovery != null) return
        if (pendingSelections.isNotEmpty()) return
        // A new output opens only while no next item waits, and a pass shorter than the preload
        // leaves no such moment unless its preload gives way (#1103).
        if (outputChangeAsked.value?.let { it.playback === active.audio } == true) return
        // The next run of an ordered edition comes before anything that follows the item (#501).
        if (maybeStartRunPass(active)) return
        // An interstitial's asset, or the main content after one, comes before the item's end (#1010).
        if (maybeStartDetourPass(active)) return
        val loopA = abLoopA?.inWholeMicroseconds
        // The cases handleLoop repeats: the whole queue is the current item under LoopMode.All.
        val repeat = loopA != null || loop == LoopMode.One || (loop == LoopMode.All && queueItems.size <= 1)
        if (!repeat && queueItems.size <= 1) return
        // The next item waits for the item's post-roll, which plays at its end (#1010).
        if (!repeat && postRollAhead()) return
        val index = if (repeat) queueIndex else neighbourInOrder(1) ?: return
        if (!passMayFollow(active, index)) return
        val durationUs = active.itemEndUs ?: return
        val wrapUs = loopWrapUs(active)
        // A crossfade starts that long before the end, so the next item opens earlier, with time to prime (#434).
        val leadUs = maxOf(
            config.queue.preloadNext.inWholeMicroseconds,
            crossfadeOutUs(active, repeat)?.let { it + CROSSFADE_PRIME_US } ?: 0L,
        )
        if (wrapUs != null) {
            if (!passBeforeBDue(active, wrapUs, leadUs)) return
        } else if (!passAtEndDue(active, durationUs, leadUs)) {
            return
        }
        // An A at or past the end would start the pass on the end itself, which handleLoop treats
        // as an A that is not armed.
        if (wrapUs == null && loopA != null && active.originUs + loopA >= durationUs) return
        val item = if (repeat) media ?: return else queueItems[index]
        // A repeat starts in whichever file of an ordered edition plays the start or A (#501).
        val passItem = active.timeline?.let { it.itemFor(it.runAt(loopA ?: 0L), item) } ?: item
        val refusal = when {
            // A silent item's join is timed by its picture (#524), so it needs one.
            active.audioLane == null && (active.video == null || active.videoParked.value) ->
                "the current item has no selected audio track and no picture"
            active.audioLane != null && active.audio == null -> "the current item has no audio device open"
            else -> null
        }
        if (refusal != null) {
            gaplessRefused = active.token to index
            warn(PlaybackWarning.GaplessFallback(index, refusal))
            return
        }
        val build = PendingBuild(nextSessionToken++)
        if (repeat) {
            // A repeat starts again from the item's start, as the seek it replaces does, and an A-B
            // loop's pass from A, in whichever run of an ordered edition holds it (#501).
            val timeline = active.timeline
            val run = timeline?.runAt(loopA ?: 0L) ?: 0
            val startUs = timeline?.runs?.get(run)?.fileUsAt(loopA ?: 0L) ?: (active.clipStartUs + (loopA ?: 0L))
            val job = startRepeatBuild(active, passItem, build, startUs, wrapUs, run)
            pendingNext = PendingNext(index, item, active.token, build, job, repeat = true, startUs = startUs, wrapUs = wrapUs)
            wakeIn(WORKER_POLL)
            return
        }
        // On the session lane, so it reads the player where the actor does. It writes nothing of
        // the player's: see PendingBuild.
        val job = scope.async(dispatchers.session) {
            try {
                val externals = parseExternalSubtitles(item, build.report)
                val immediate = externals.any { track ->
                    item.externalSubtitles.getOrNull(-track.id.value - 1)?.selectImmediately == true
                }
                var built = buildSession(
                    item = item,
                    videoChoice = StreamChoice.Auto,
                    audioChoice = StreamChoice.Auto,
                    subtitleChoice = if (immediate) StreamChoice.None else StreamChoice.Auto,
                    videoSelection = VideoDecoderSelection.Configured,
                    pending = build,
                    externalSubtitles = externals.map { it.info },
                    startAtItem = true,
                )
                // An item whose first part is in another file opens that file for it (#501).
                val timeline = built.timeline
                if (timeline != null && timeline.playsApart(built.run, built.openedKey)) {
                    built = sessionOfRun(built, timeline, built.run, built.startUs, item, build.tracks, build)
                }
                // Where the item asks to start, as a pass starts at A: the lanes drop what comes
                // before it, so its first sample and picture are the ones there (#456).
                if (built.startUs > 0L) built.discardBeforeUs.value = built.startUs
                Result.success(PreparedNext(built, externals))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
        }
        pendingNext = PendingNext(index, item, active.token, build, job)
        wakeIn(WORKER_POLL)
    }

    /**
     * Whether the next pass of an A-B loop whose B is inside the item should start opening now
     * (#467): once the turn that plays has an end for it to follow, which [startTurn] gave it,
     * and is within the lead of B. A turn with no end opens none, because the seek back to A that
     * ends it drops every pass.
     */
    private fun passBeforeBDue(active: OpenSession, wrapUs: Long, leadUs: Long): Boolean {
        if (active.passEnd.value == null) return false
        val leftUs = wrapUs - publishedPositionMicros.value
        if (leftUs > leadUs) {
            // Woken when the lead begins rather than a whole pass later. Media distance over rate
            // is wall distance.
            if (status == PlaybackStatus.Playing) wakeIn(((leftUs - leadUs) / workers.wakeRate()).toLong().microseconds)
            return false
        }
        return true
    }

    /** Whether the next item, or the next pass, should start opening before the current item's end. */
    private fun passAtEndDue(active: OpenSession, durationUs: Long, leadUs: Long): Boolean {
        // Too late: the current item's sound is all in the ring, or its last picture is on
        // screen, and the old path is closer.
        if (currentAudioFinished(active)) return false
        if (active.audioLane == null && pictureRunsOutAt(active) != null) return false
        val leftUs = if (active.itemEndIsEstimate) {
            // An estimated length cannot time the lead, so the demuxer reaching the end of the input
            // does: what is left is then the queues and the ring, a few seconds at most (#422).
            if (!demuxReachedEnd(active)) {
                if (status == PlaybackStatus.Playing) wakeIn(WORKER_POLL)
                return false
            }
            0L
        } else {
            durationUs - publishedPositionMicros.value
        }
        if (leftUs > leadUs) {
            // Woken when the lead begins rather than a whole pass later. Media distance over rate
            // is wall distance.
            if (status == PlaybackStatus.Playing) wakeIn(((leftUs - leadUs) / workers.wakeRate()).toLong().microseconds)
            return false
        }
        return true
    }

    /**
     * The background build of the current item's next pass (#467). It opens the streams that play
     * now, with the decoder selection the item has come to, and reads no external subtitle file:
     * the player keeps the ones it read, and the swap puts them back on the new pass. A pass of an
     * A-B loop starts at A as a precise seek lands there, from the keyframe before it with the
     * lanes dropping what comes before A, and stops at [wrapUs] in its turn. On an ordered
     * edition's timeline, the pass plays [run], which [startUs] is a time of (#501).
     */
    private fun startRepeatBuild(
        active: OpenSession,
        item: MediaItem,
        build: PendingBuild,
        startUs: Long,
        wrapUs: Long?,
        run: Int = 0,
    ): Deferred<Result<PreparedNext>> {
        // A pass that plays another file of an ordered edition, or follows one, plays the streams
        // that match the main file's selected ones (#501).
        val timeline = active.timeline
        // A stream run is an open of its own, whose streams are numbered afresh (#706).
        val acrossFiles = timeline != null && (timeline.isLinked(active.run) || timeline.isLinked(run) || timeline.runs[run].key != null)
        val videoChoice = if (acrossFiles) {
            runChoice(timeline, run, TrackKind.Video, tracks)
        } else {
            active.videoStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None
        }
        val audioChoice = if (acrossFiles) {
            runChoice(timeline, run, TrackKind.Audio, tracks)
        } else {
            active.audioStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None
        }
        // An external file timing the cues means no container stream, as in a rebuild.
        val subtitleChoice = if (acrossFiles) {
            runChoice(timeline, run, TrackKind.Subtitle, tracks)
        } else {
            active.selectedSubtitleStream
                ?.takeIf { selectedExternalSubtitle == null }
                ?.let { StreamChoice.At(it.index) }
                ?: StreamChoice.None
        }
        val videoSelection = if (forceBackendSoftwareForMedia) {
            VideoDecoderSelection.BackendSoftwareOnly
        } else {
            VideoDecoderSelection.Configured
        }
        return scope.async(dispatchers.session) {
            try {
                val built = buildSession(
                    item = item,
                    videoChoice = videoChoice,
                    audioChoice = audioChoice,
                    subtitleChoice = subtitleChoice,
                    videoSelection = videoSelection,
                    pending = build,
                    startUs = startUs,
                    run = run,
                    timeline = timeline,
                    plain = timeline == null,
                )
                // Left in place for the whole pass, where it drops nothing: a video decoder made at
                // the swap still has the frames between the keyframe and A to throw away.
                if (startUs > 0L) built.discardBeforeUs.value = startUs
                // The pass's own turn, given before its feeder starts, so a section shorter than the
                // ring stops at B too. It starts at A, so it is never too near B.
                wrapUs?.let {
                    built.turnDecided = true
                    built.turnEndUs = it
                    built.passEnd.value = PassEnd(it)
                }
                Result.success(PreparedNext(built, emptyList()))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
        }
    }

    /**
     * Takes the finished build, answers what only the opened item can answer, aligns the item to
     * the epoch the player is at, and starts its demux and decode workers. Null while the build
     * still runs, and when the preload was dropped.
     */
    private suspend fun adoptPreload(next: PendingNext, active: OpenSession): PreparedNext? {
        if (!next.job.isCompleted) {
            if (active.audioLane == null) {
                val runsOutAt = pictureRunsOutAt(active)
                if (runsOutAt != null && status == PlaybackStatus.Playing && clock.nanos() >= runsOutAt) {
                    dropPending("the next item was still opening when the current one ran out of pictures")
                } else {
                    wakeIn(WORKER_POLL)
                }
            } else if (currentAudioFinished(active) && ringRunsDry(active)) {
                dropPending("the next item was still opening when the current one ran out of sound")
            } else {
                wakeIn(WORKER_POLL)
            }
            return null
        }
        val prepared = next.job.await().getOrElse { failure ->
            // An empty asset list is no failure: the break is passed over when playback reaches it (#1481).
            dropPending("the next item did not open${causeDetail(failure)}", broken = failure !is NothingToPlay)
            return null
        }
        // Set first, so that every drop from here on releases the opened item.
        next.prepared = prepared
        val incoming = prepared.session
        handoffRefusal(active, incoming)?.let { refusal ->
            // A repeat's old path seeks back rather than opening anything, so the pass goes.
            if (next.repeat) {
                dropPending(refusal)
                return null
            }
            // The item is fine and only the ring does not fit it, so the old path plays it from
            // here rather than opening it again (#306).
            gaplessRefused = active.token to next.index
            warn(PlaybackWarning.GaplessFallback(next.index, refusal))
            next.coldOnly = true
        }
        // Aligned to the epoch the player is at, as a rebuild is: fresh decoders stamp the first
        // epoch, and the workers would drop everything they produced.
        incoming.videoParked.value = !videoEnabled
        try {
            flushDecoders(incoming, requestedEpoch)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            dropPending("the next item's decoders did not start${causeDetail(failure)}", broken = true)
            return null
        }
        incoming.video?.flush(requestedEpoch)
        incoming.subtitleDecoder?.flush(requestedEpoch)
        startPendingWorkers(incoming)
        snapshotDirty = true
        return prepared
    }

    /** Why the preloaded item cannot take the current item's ring, or null when it can. */
    private fun handoffRefusal(active: OpenSession, incoming: OpenSession): String? {
        // Two silent items join by their pictures, and one silent item cannot join one with sound,
        // whose ring has nothing before it to follow or nothing after it to time the swap (#524).
        if (active.audioLane == null) {
            return if (incoming.audioLane == null) null else "the current item has no selected audio track"
        }
        val format = incoming.audioDecoder?.outputFormat ?: return "the next item has no selected audio track"
        // A receiver opened for one compressed format takes no other, and PCM cannot follow it (#180).
        // Another bit rate of the same format goes through the same output.
        val ourPass = active.audioLane?.decoder.passing?.copy(bitrate = 0L)
        val theirPass = incoming.audioDecoder.passing?.copy(bitrate = 0L)
        if (ourPass != theirPass) return "the next item does not pass through as ${ourPass?.encoding ?: "PCM"}"
        val device = active.deviceRequest ?: return "the current item has no audio device open"
        if (format.sampleRate != device.sampleRate || format.channels != device.channels) {
            return "the next item has ${format.sampleRate} Hz and ${format.channels} channels, and the " +
                "device was opened for ${device.sampleRate} Hz and ${device.channels} channels"
        }
        return null
    }

    /**
     * The demux and decode workers of a preloaded item, which fill its queues. Its feeder starts at
     * the handoff and its video schedule at the swap.
     */
    private fun startPendingWorkers(incoming: OpenSession) {
        val epoch = requestedEpoch
        incoming.preloading.value = true
        if (incoming.videoQueue != null && incoming.videoDecoder != null && incoming.video != null) {
            incoming.videoDecodeWorker = Worker(VIDEO_DECODE_WORKER)
        }
        if (incoming.audioQueues.isNotEmpty()) incoming.audioDecodeWorker = Worker(AUDIO_DECODE_WORKER)
        incoming.demuxWorker = Worker(DEMUX_WORKER)
        incoming.workers.forEach { it.release(epoch) }
        incoming.demuxWorker?.let { worker ->
            incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.demux) { workers.runDemux(incoming, worker) }
        }
        incoming.videoDecodeWorker?.let { worker ->
            incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.videoDecode) { workers.runVideoDecode(incoming, worker) }
        }
        incoming.audioDecodeWorker?.let { worker ->
            incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.audioDecode) { workers.runAudioDecode(incoming, worker) }
        }
    }

    /** True when the preloaded item can start at once: its queues are ready and decoded sound waits. */
    private fun pendingPrimed(incoming: OpenSession): Boolean {
        if (!queuesReady(incoming)) return false
        val video = incoming.video
        val videoReady = video == null || video.queuedFrames > 0 ||
            incoming.videoQueue?.isEndOfStream == true || !incoming.pictureComes ||
            incoming.videoDecoderDeferred
        // A queue that ended counts for nothing by itself: a track can end with no sound in it, and
        // the join would wait for ever for its first sample to play (#1107).
        val audioReady = incoming.audioLane == null || incoming.audioInFlight.value > 0
        return videoReady && audioReady
    }

    /** True when the preloaded item's sound came to its end and no decoded buffer of it waits (#1107). */
    private fun soundIsOver(incoming: OpenSession): Boolean {
        val queue = incoming.audioQueue ?: return false
        return incoming.audioLane != null && queue.isEndOfStream && queue.count == 0 &&
            incoming.audioDecoder?.isDrained != false && incoming.audioInFlight.value == 0
    }

    /**
     * Moves [active]'s furthest position on, and republishes the snapshot when its length is an
     * estimate that playback has now passed by a second or more, so the seek bar and the lock screen
     * follow what really plays without a new snapshot every tick (#422).
     */
    private fun noteFurthestPosition(active: OpenSession) {
        if (seekPhase.isRunning || pendingSeek != null) return
        val here = currentPosition().micros
        if (here > active.furthestPositionUs) active.furthestPositionUs = here
        if (!active.itemEndIsEstimate) return
        val shownUs = snapshotState.value.duration?.inWholeMicroseconds ?: return
        // Ahead of playback too: the estimate of a file still being written grows with it (#430).
        val lengthUs = publishedDuration(active)?.inWholeMicroseconds ?: return
        if (kotlin.math.abs(lengthUs - shownUs) >= DURATION_FOLLOW_STEP_US) publishSnapshot()
    }

    /** True once the demuxer has read to the end of the input for every selected stream it feeds. */
    private fun demuxReachedEnd(active: OpenSession): Boolean {
        val queues = listOfNotNull(active.audioQueue, active.videoQueue)
        return queues.isNotEmpty() && queues.all { it.isEndOfStream }
    }

    /**
     * The length a snapshot reports for [active] (#422). A stated length as it is. An estimate until
     * playback passes it, then the furthest position played, and once the item ends, the position it
     * ended at, which is the real length however wrong the estimate was.
     */
    private fun publishedDuration(active: OpenSession): Duration? {
        // An ordered edition is as long as its parts (#501). A live stream in runs states no length (#706).
        active.timeline?.takeUnless { it.growing }?.let { timeline ->
            if (timeline.lengthUs != NO_RUN_END) return timeline.lengthUs.microseconds
            // A last stream run of no stated length is as long as its open says, once it plays (#1019).
            if (active.run != timeline.runs.lastIndex) return null
            val endUs = active.itemEndUs ?: return null
            return (timeline.runs[active.run].atUs + endUs - active.clipStartUs).coerceAtLeast(0L).microseconds
        }
        val endUs = active.itemEndUs ?: return null
        val lengthEndUs = when {
            !active.itemEndIsEstimate -> endUs
            status == PlaybackStatus.Ended -> active.furthestPositionUs
            else -> maxOf(endUs, active.furthestPositionUs)
        }
        // Counted from the item's start, which is its clip's (#456).
        return (lengthEndUs - active.clipStartUs).coerceAtLeast(0L).microseconds
    }

    /** The protected part that ends [active], or null when the item ends before it or another run follows (#1522). */
    private fun protectedEnd(active: OpenSession): ProtectedPart? {
        val part = active.source.protectedPart ?: return null
        if (active.timeline?.let { active.run != it.runs.lastIndex } == true) return null
        val startUs = part.start?.inWholeMicroseconds
        return part.takeUnless { startUs != null && media?.clip.endUs <= startUs }
    }

    /** Where [protectedEnd] of [active] starts, in the item's time, or null. */
    private fun publishedProtectedFrom(active: OpenSession): Duration? {
        val startUs = protectedEnd(active)?.start?.inWholeMicroseconds ?: return null
        val runUs = active.timeline?.let { it.runs[active.run].atUs } ?: 0L
        return (runUs + startUs - active.clipStartUs).coerceAtLeast(0L).microseconds
    }

    /** Whether [publishedDuration] is still FFmpeg's guess rather than the length really played. */
    private fun durationStillEstimated(active: OpenSession): Boolean {
        if (!active.itemEndIsEstimate || active.timeline != null) return false
        if (status == PlaybackStatus.Ended) return false
        return active.furthestPositionUs <= (active.itemEndUs ?: 0L)
    }

    /**
     * Where [active] really ends in its file once it has ended (#422): its stated end, or how far
     * it played.
     */
    private fun endedAtUs(active: OpenSession): Long? =
        if (active.itemEndIsEstimate) active.furthestPositionUs.takeIf { it > active.clipStartUs } else active.itemEndUs

    /** True once every decoded sample of the current item is in the ring. */
    private fun currentAudioFinished(active: OpenSession): Boolean {
        // An A-B loop's pass is finished at B, with the sound after it held back (#467).
        if (active.passEnd.value?.reached?.value == true) return true
        val queue = active.audioQueue ?: return false
        return (active.audioDecoder?.isDrained ?: true) && queue.isEndOfStream && queue.count == 0 &&
            active.audioInFlight.value == 0
    }

    /**
     * How long a crossfade out of [active] may last, in microseconds, or null when none may (#434):
     * the configured length, cut to half the item. Only the current item's side of the rules in
     * `docs/gapless-queue.md`; [crossfadeIntoUs] adds the next item's.
     */
    private fun crossfadeOutUs(active: OpenSession, repeat: Boolean): Long? {
        val wanted = config.queue.crossfade.inWholeMicroseconds
        if (wanted <= 0L || repeat || !config.queue.gapless || config.queue.preloadNext <= Duration.ZERO) return null
        if (media?.runsIntoNext == true || active.audioLane == null || showsPicture(active)) return null
        if (active.itemEndIsEstimate) return null
        val endUs = active.itemEndUs ?: return null
        return minOf(wanted, (endUs - active.clipStartUs) / 2).takeIf { it > 0L }
    }

    /** [crossfadeOutUs] with the next item's side: no picture, the same rate and channels, and half its length. */
    private fun crossfadeIntoUs(active: OpenSession, next: PendingNext, incoming: OpenSession): Long? {
        if (next.wrapUs != null) return null
        val outUs = crossfadeOutUs(active, next.repeat) ?: return null
        if (incoming.audioLane == null || showsPicture(incoming)) return null
        // A stream passing through to a receiver has no samples to mix (#180).
        if (active.audioLane?.decoder.passing != null || incoming.audioLane?.decoder.passing != null) return null
        val ours = active.audioLane?.decoder?.outputFormat ?: return null
        val theirs = incoming.audioLane?.decoder?.outputFormat ?: return null
        if (ours.sampleRate != theirs.sampleRate || ours.channels != theirs.channels) return null
        val theirLengthUs = incoming.itemEndUs?.let { it - incoming.clipStartUs }
        return (if (theirLengthUs != null) minOf(outUs, theirLengthUs / 2) else outUs).takeIf { it > 0L }
    }

    /** True when [target] shows a picture, which a crossfade does not mix (#434). Cover art is no picture here. */
    private fun showsPicture(target: OpenSession): Boolean = target.videoStream?.let { !it.isCoverArt } == true

    /**
     * Arms the crossfade into [next] once one applies and the next item is primed (#434). Once an
     * epoch: a fade armed too late for its start, or taken back, leaves the join gapless.
     */
    private fun armCrossfade(active: OpenSession, next: PendingNext, prepared: PreparedNext) {
        if (next.fading || active.crossfadeEpoch == requestedEpoch) return
        if (pendingSeek != null || seekPhase.isRunning) return
        val incoming = prepared.session
        val fadeUs = crossfadeIntoUs(active, next, incoming) ?: return
        val endUs = active.itemEndUs ?: return
        val audio = active.audio ?: return
        if (!pendingPrimed(incoming)) return
        val startUs = endUs - fadeUs
        // Heard past the start already: the item ends gapless rather than with a fade cut short.
        if (currentPosition().micros >= startUs) {
            active.crossfadeEpoch = requestedEpoch
            return
        }
        val ratio = replayGainFor(incoming.audioStream, incoming.source.metadata, incoming.itemGainDb) / audio.replayGain
        active.crossfadeEpoch = requestedEpoch
        next.fading = true
        active.crossfade.value = Crossfade(requestedEpoch, startUs, endUs, ratio, incoming)
        snapshotDirty = true
    }

    /**
     * Gives the next item's sound back from a fade whose preload is being dropped (#434). The
     * feeder lets go of it under the fade's lock, and goes on fading the current item out alone.
     */
    private fun withdrawCrossfade(active: OpenSession, incoming: OpenSession) {
        val fade = active.crossfade.value ?: return
        synchronized(fade.lock) {
            if (fade.incoming !== incoming) return
            fade.dropBuffer()
            fade.incoming = null
        }
    }

    /**
     * What the next item's feeder picks up from [fade] at the handoff (#434), with the current
     * item's feeder parked: the buffer the mix was in, past the frames already heard, and the rest
     * of the fade-in. Null when the fade had not started, which leaves an ordinary gapless join.
     */
    private fun takeFadeInRest(fade: Crossfade, incoming: OpenSession): FadeInRest? = synchronized(fade.lock) {
        if (fade.incoming !== incoming || fade.done == 0L) {
            fade.dropBuffer()
            return@synchronized null
        }
        val buffer = fade.buffer?.takeIf { fade.used < it.frameCount }
        if (buffer == null) fade.dropBuffer()
        fade.buffer = null
        FadeInRest(buffer, fade.used, fade.done, fade.frames)
    }

    /** True when the ring holds too little of the current item to wait for the next one any longer. */
    private fun ringRunsDry(active: OpenSession): Boolean =
        (active.audio?.buffered ?: Duration.ZERO) <= HANDOFF_MARGIN

    /**
     * Gives the ring to the preloaded item: the current item's feeder parks, and the next item's
     * feeder starts right after the last sample in the ring. The device keeps running.
     *
     * @return false when the current feeder did not park; the preload was dropped then.
     */
    private suspend fun handOffRing(active: OpenSession, next: PendingNext, prepared: PreparedNext): Boolean {
        val audio = active.audio ?: run {
            dropPending("the current item has no audio device open")
            return false
        }
        val incoming = prepared.session
        // The ring has one producer, so the current feeder stops before the next one starts.
        val feeder = active.audioFeedWorker
        if (feeder != null && !feeder.quiesce(QUIESCE_DEADLINE)) {
            feeder.release(requestedEpoch)
            dropPending("the current item's audio feeder did not stop within $QUIESCE_DEADLINE")
            return false
        }
        // The fade's share of the next item goes on from where the mix left it (#434).
        active.crossfade.getAndSet(null)?.let { fade -> incoming.fadeInRest = takeFadeInRest(fade, incoming) }
        // ReplayGain is applied on the way in, so the next item's own value holds from its first sample.
        audio.replayGain = replayGainFor(incoming.audioStream, incoming.source.metadata, incoming.itemGainDb)
        audio.beginJoin()
        when (val step = next.detour) {
            is DetourStep.Into -> audio.speed = pipelineSpeed(speed, step.planned)
            is DetourStep.Out -> audio.speed = pipelineSpeed(speed, null)
            null -> Unit
        }
        active.ownsAudio = false
        incoming.audio = audio
        // Before the next item's first buffer, so an item with a picture is never cut (#429).
        syncSilenceSkip(incoming)
        incoming.sink = active.sink
        incoming.negotiatedFormat = active.negotiatedFormat
        incoming.deviceRequest = active.deviceRequest
        // The taps have every block of the current item, since blocks reach them as they are
        // written. What follows comes from somewhere else, so they hear that first, and the next
        // item's blocks arrive under a generation of their own. The ring still plays the current
        // item, so nothing they hold is stale and the published clock stays as it is (#1113).
        tapsDiscontinuous(active = incoming, stillHeard = true, sameItem = next.repeat || next.item == snapshotState.value.media)
        launchFeeder(incoming)
        next.handedOff = true
        return true
    }

    /** Starts a preloaded item's audio feeder, which the preload left for the handoff or the open. */
    private fun launchFeeder(incoming: OpenSession) {
        val worker = Worker(AUDIO_FEED_WORKER)
        incoming.audioFeedWorker = worker
        worker.release(requestedEpoch)
        incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.audioFeed) { workers.runAudioFeed(incoming, worker) }
    }

    /**
     * The preload of queue position [index] when its workers run and no handoff has started, or
     * null. A repeat's next pass is never one, because it carries none of the item's external
     * subtitle files, so `next` opens the item afresh.
     */
    private fun primedFor(index: Int?): PendingNext? =
        pendingNext?.takeIf { index != null && it.index == index && it.prepared != null && !it.handedOff && !it.repeat && !it.fading }

    /**
     * Opens a primed preload as the current item without opening it again (#306). The item before
     * it closes as an open closes it, and the preload gets an audio device of its own, opened for
     * its format. Like [runOpen], it ends paused on the item's first frame.
     */
    private suspend fun runOpenPrepared(
        next: PendingNext,
        reply: CompletableDeferred<Unit>,
        absorb: ((PlaybackError) -> Boolean)? = null,
    ) {
        traceUntilReplied(reply, "session", "open") { mapOf("uri" to redactUri(next.item.uri)) }
        sessionOwner = reply
        val prepared = next.prepared ?: error("runOpenPrepared needs a primed preload")
        val incoming = prepared.session
        // Adopted, not dropped: the teardown below must leave it alone.
        pendingNext = null
        if (session != null) teardownSession()
        // The preload's queues and decoders carry the epoch the player is at, so the open keeps it.
        resetForOpen(next.item, requestedEpoch)
        try {
            session = incoming
            incoming.preloading.value = false
            incoming.videoParked.value = !videoEnabled
            tracks = next.build.tracks
            openStage = OpenStage.Output
            openAudioPathFor(incoming)
            openStage = OpenStage.Assembly
            tapsDiscontinuous(active = incoming)
            workers.startAudioEventCollector(incoming)
            if (incoming.audioQueues.isNotEmpty()) launchFeeder(incoming)
            if (incoming.videoDecoderDeferred) startDeferredVideo(incoming)
            startVideoSchedule(incoming, SCHEDULER_IDLE)
            next.build.warnings.release()
            next.build.events.forEach(::emitEvent)
            reportFirstFrame(incoming, "open")
            if (preempted()) {
                teardownSession()
                reply.completeExceptionally(preemptedByTeardown("open"))
                return
            }
            adoptExternalSubtitles(next.item, prepared.externals)
            applyPreparedSubtitle(next.item, prepared)
            selectTagLyricsIfNoneShows()
            selectPreferredSecondarySubtitle()
            refreshTypesetting()
            if (incoming.videoStream == null) clearRendererPicture()
            setStatus(PlaybackStatus.Paused)
            emitEvent(PlayerEvent.Opened(next.item, tracks))
            readItemThumbnails()
            reply.complete(Unit)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val error = classify(failure, next.item)
            teardownSession()
            if (absorb?.invoke(error) == true) return
            fail(error)
            clearRendererPicture()
            reply.completeExceptionally(PlaybackException(error))
        }
    }

    /**
     * A fresh sink for [content], asked for the configured output mode (#1008). Bit-perfect output
     * is asked for only at speed 1, because the tempo stage changes every sample (#432); at any
     * other speed the sink is asked for PCM and [speedRefusal] says why.
     */
    private suspend fun createAudioSink(content: AudioContent): AudioSink {
        val created = probedSink?.also { probedSink = null } ?: audioSinks.create()
        created.setContent(content)
        val wanted = audioSettings.outputMode
        speedRefusal = if (wanted == AudioOutputMode.BitPerfect && speed != 1.0) {
            "bit-perfect output plays only at speed 1, and the speed is $speed"
        } else {
            null
        }
        created.setOutputMode(if (speedRefusal != null) AudioOutputMode.Pcm else wanted)
        return created
    }

    /** Why the last sink was asked for PCM in place of the configured mode, or null (#432). */
    private var speedRefusal: String? = null

    /**
     * Warns once when an opened sink plays PCM in place of the mode the config asked for (#1008),
     * with the reason the engine or the sink gives (#432).
     */
    private fun warnIfOutputModeRefused(opened: AudioSink) {
        val requested = audioSettings.outputMode
        if (requested == AudioOutputMode.Pcm || outputModeRefusalWarned) return
        val got = opened.outputState?.mode ?: AudioOutputMode.Pcm
        if (got == requested) return
        outputModeRefusalWarned = true
        val detail = speedRefusal
            ?: passthroughRefusal
            ?: runCatching { opened.outputModeRefusal }.getOrNull()
            ?: "the ${opened::class.simpleName} output opened $got"
        warn(PlaybackWarning.AudioOutputModeRefused(requested, detail))
    }

    private var outputModeRefusalWarned = false

    /**
     * Opens [playback] on [sink] for what [decoder] gives. When a receiver that said yes refuses the
     * compressed sound after all, the track is decoded and the same sink opens for PCM, so a refusal
     * never fails the media (#1148).
     */
    private suspend fun openOutput(playback: AudioPlayback, sink: AudioSink, decoder: AudioDecoder): AudioFormat {
        val passing = decoder.passing ?: return playback.open(decoder.outputFormat)
        playback.passthrough = passing
        try {
            return playback.open(decoder.outputFormat)
        } catch (failure: Throwable) {
            throwIfOwnCancellation(failure)
            val decodes = withContext(dispatchers.audioDecode) { (decoder as PassthroughDecoder).decodeInstead() }
            if (!decodes) throw failure
            passthroughRefusal = "the output refused to open for ${passing.encoding}${causeDetail(failure)}"
            playback.passthrough = null
            sink.setOutputMode(AudioOutputMode.Pcm)
            return playback.open(decoder.outputFormat)
        }
    }

    /** Opens an audio device for the selected audio lane of [target], as an open's output stage does. */
    private suspend fun openAudioPathFor(target: OpenSession) {
        val lane = target.audioLane ?: return
        val createdSink = createAudioSink(target.audioContent)
        val playback = newAudioPlayback(createdSink)
        try {
            // Before open, which captures the wanted rate as the fresh path's epoch.
            playback.speed = effectiveSpeed
            playback.preservePitch = preservePitch
            val negotiated = openOutput(playback, createdSink, lane.decoder)
            warnIfOutputModeRefused(createdSink)
            playback.volume = volume
            playback.setDuckLevel(duckLevel)
            playback.muted = muted
            playback.replayGain = replayGainFor(lane.stream, target.source.metadata, target.itemGainDb)
            playback.balance = balance
            playback.stereoMode = stereoMode
            playback.nightMode = nightMode
            playback.dialogueLevelDb = dialogueLevelDb
            playback.pitchSemitones = pitchSemitones
            playback.equalizer = equalizer
            target.audio = playback
            target.sink = createdSink
            target.negotiatedFormat = negotiated
            target.deviceRequest = lane.decoder.outputFormat
            target.ownsAudio = true
            emitEvent(PlayerEvent.AudioFormatChanged(negotiated.sampleRate, negotiated.channels))
        } catch (failure: Throwable) {
            // The playback owns the sink it was given, so its close covers both.
            playback.close()
            throw failure
        }
    }

    /**
     * Makes the preloaded item the current one, once the device has played its first sample. The
     * old item's lanes, decoders and source close, and the device and the ring carry on. The
     * status and the play intent do not change.
     */
    private suspend fun swapToNext(next: PendingNext, prepared: PreparedNext) {
        val incoming = prepared.session
        pendingNext = null
        emitEvent(PlayerEvent.Ended)
        // Under the close deadline, as every other teardown: a decoder close that never returns at
        // the join used to hold the actor, so the next item never became current and close hung (#992).
        detachSession(forHandoff = true)?.let { releaseWithinDeadline(it) }
        // What an open resets for a new item, except the play intent, the status and the epoch,
        // which carry on with the device.
        media = next.item
        forgetItemChoices()
        // A choice that still waits names a track or variant of the item that ended (#1467).
        discardPendingSelections("the queue moved to the next item before the selection could be applied")
        val from = queueIndex
        queueIndex = next.index
        queueMoved(from)
        lastChapterIndex = Int.MIN_VALUE
        // An item that follows itself is a repeat of one open, whose pre-roll played (#1199).
        if (next.index != from) forgetInterstitialRecord()
        forgetTimedEvents()
        armCursors(startItemUs = incoming.startUs - incoming.originUs, startFires = true)
        externalSubtitleTracks = emptyList()
        selectedExternalSubtitle = null
        selectedExternalSubtitle2 = null
        pendingExternalSubtitle = null
        loopRefusalWarned = false
        toneMapWarned = false
        videoDynamicRange = io.github.yuroyami.kiteplayer.VideoDynamicRange.Standard
        colorLimitsWarned.clear()
        flashGuardLossesWarned.clear()
        frameFailuresWarned.clear()
        projectionWarned.clear()
        stereo3dWarned.clear()
        videoRecoveryAttempted = false
        forceBackendSoftwareForMedia = false
        firstFrameSeen = false
        damageTold.value = false
        divergencesReported = false
        undrawnSubtitlesLimited.value = false
        endOfStream.reset()
        demuxUnderrunSeen = false
        resetStillImage()
        openedAtNanos = clock.nanos()
        tracks = next.build.tracks
        session = incoming
        incoming.preloading.value = false
        incoming.videoParked.value = !videoEnabled
        incoming.audio?.commitJoin()
        // A silent item reads no position until its first picture is shown, and starts where its
        // pass starts (#524).
        publishedPositionMicros.value = if (incoming.audioLane == null) incoming.startUs else currentPosition().micros
        progressState.value = Progress(position = itemTime(publishedPositionMicros.value).microseconds, bufferedAhead = Duration.ZERO)
        next.build.warnings.release()
        next.build.events.forEach(::emitEvent)
        adoptExternalSubtitles(next.item, prepared.externals)
        applyPreparedSubtitle(next.item, prepared)
        selectTagLyricsIfNoneShows()
        selectPreferredSecondarySubtitle()
        refreshTypesetting()
        workers.startAudioEventCollector(incoming)
        if (incoming.videoDecoderDeferred) startDeferredVideo(incoming)
        // The preload built its schedule at the speed of that moment; the speed may have changed
        // since, and the schedule has not started, so the current one applies at once.
        incoming.video?.speed = effectiveSpeed
        startVideoSchedule(incoming)
        reportContainerDivergences(incoming)
        // The item before has closed with its lanes, so its last picture is the one on screen.
        if (incoming.videoStream == null) clearRendererPicture()
        emitEvent(PlayerEvent.Opened(next.item, tracks))
        readItemThumbnails()
        snapshotDirty = true
    }

    /**
     * Makes the next pass of the current item the current session, once the device has played its
     * first sample (#467). As [swapToNext], except that the item stays: its queue position, its
     * external subtitle files, both subtitle selections and everything reported once per item carry
     * on, and only [PlayerEvent.Ended] fires, as at each turn of a repeat that seeks back. A turn of
     * an A-B loop at a B inside the item fires nothing, as the seek back to A fired nothing.
     */
    private suspend fun swapToRepeat(next: PendingNext, prepared: PreparedNext) {
        val incoming = prepared.session
        pendingNext = null
        // The next run of an ordered edition goes on with the item, so nothing ended (#501).
        if (next.wrapUs == null && !next.nextRun) emitEvent(PlayerEvent.Ended)
        // Read before the new pass's table replaces the one they live in.
        val secondaryBefore = tracks.selectedSecondarySubtitle
        // The real length of an item whose length was a guess is how far it played, which a new
        // pass would otherwise forget until it got there again (#422).
        session?.let { ending ->
            incoming.furthestPositionUs = maxOf(incoming.furthestPositionUs, ending.furthestPositionUs)
            // A recording ends where the media jumps back, as it did at the seek a repeat used to be.
            if (ending.recordingEnd != null) {
                ending.recordingEnd = when {
                    next.nextRun && incoming.openedKey != null -> "the stream went on to a stretch in another codec"
                    next.nextRun -> "the edition went on to a part in another place of the file"
                    next.wrapUs != null || next.startUs > incoming.clipStartUs -> "the A-B loop went back to A"
                    else -> "the item repeated from its start"
                }
            }
        }
        // The pass plays another file of an ordered edition, or another stream run, than the one
        // before it (#501, #706).
        fun openOf(played: OpenSession?): Pair<String?, String?> =
            played?.timeline?.runs?.getOrNull(played.run)?.let { it.segmentUid to it.key } ?: (null to null)
        val fileChanged = openOf(session) != openOf(incoming)
        // Under the close deadline, as at the join to the next item (#992).
        detachSession(forHandoff = true)?.let { releaseWithinDeadline(it) }
        // The markers behind the start are armed again, as the seek back to it armed them. The
        // next run of an ordered edition goes on along the timeline, so its markers are crossed
        // as the position reaches them (#501).
        if (!next.nextRun) {
            // A turn of an A-B loop keeps A out, as the seek back to it would.
            val wholeItem = next.wrapUs == null && next.startUs <= incoming.clipStartUs
            armCursors(startItemUs = incoming.startUs - incoming.originUs, startFires = wholeItem)
        }
        endOfStream.reset()
        demuxUnderrunSeen = false
        // A pass of a linked file of an ordered edition plays under the main file's tracks (#501).
        if (incoming.timeline?.isLinked(incoming.run) != true) tracks = next.build.tracks
        val previousKey = session?.openedKey
        session = incoming
        if (next.nextRun) enterRun(previousKey, incoming)
        incoming.preloading.value = false
        incoming.videoParked.value = !videoEnabled
        incoming.audio?.commitJoin()
        // A silent item reads no position until its first picture is shown, and starts where its
        // pass starts (#524).
        publishedPositionMicros.value = if (incoming.audioLane == null) incoming.startUs else currentPosition().micros
        progressState.value = Progress(position = itemTime(publishedPositionMicros.value).microseconds, bufferedAhead = Duration.ZERO)
        // The pass's own warnings are news; its events, the picture size, are what the item said,
        // unless the pass plays another file of an ordered edition (#501).
        next.build.warnings.release()
        if (fileChanged) next.build.events.forEach(::emitEvent)
        restoreSubtitleState(secondaryBefore)
        refreshTypesetting()
        workers.startAudioEventCollector(incoming)
        if (incoming.videoDecoderDeferred) startDeferredVideo(incoming)
        incoming.video?.speed = effectiveSpeed
        startVideoSchedule(incoming)
        snapshotDirty = true
    }

    // ---------------------------------------------------------------------------------------------
    // Interstitials (#1010): an asset that plays in place of the main content, through the
    // gapless handoff in and out. See docs/interstitials.md.
    // ---------------------------------------------------------------------------------------------

    /**
     * One asset of an interstitial: its address, resolved, the item it opens as, and the length its
     * list states (#1010).
     */
    private class InterstitialAsset(val uri: String, val item: MediaItem, val durationUs: Long?)

    /** An interstitial whose asset list names nothing to play, found while its pass was built (#1481). */
    private class NothingToPlay : IllegalStateException("its asset list is empty")

    /** Which way a preloaded pass crosses an interstitial (#1010). */
    private sealed interface DetourStep {
        /**
         * Into the asset at [index] of [planned]'s assets: the first, which the main content's turn
         * stops for at the range's start, or the next one, after the asset that plays.
         */
        class Into(
            val planned: PlannedBreak,
            val index: Int,
        ) : DetourStep {
            /** The assets, which the build waits for before the first asset; read once it completed. */
            var assets: List<InterstitialAsset> = emptyList()
        }

        /** Back to the main content, at [resumeFileUs] of its file. */
        class Out(val resumeFileUs: Long) : DetourStep
    }

    /**
     * The interstitial whose assets play now, and what the main content needs to come back (#1010).
     * Actor only.
     */
    private class Detour(
        val planned: PlannedBreak,
        val mainItem: MediaItem,
        val choices: ItemChoices,
        /** Where the main content stopped, in its item's time, which [position] answers meanwhile. */
        val heldItemUs: Long,
        /** The same place in the main content's file. */
        val heldFileUs: Long,
        val mainDuration: Duration?,
        val mainProtectedFrom: Duration?,
        val mainSeekable: Boolean,
        /** True for a live stream that seeks inside its window by opening again there (#677). */
        val mainHasWindow: Boolean,
        val video: StreamChoice,
        val audio: StreamChoice,
        val subtitle: StreamChoice,
        val assets: List<InterstitialAsset>,
        /** The `X-PLAYOUT-LIMIT`, in microseconds, or null. */
        val limitUs: Long?,
        /** Where the main content resumes, in its item's time, when no resume offset decides it. */
        val resumeAtItemUs: Long?,
        /** True for a `CUE` of `POST`, after which the main content ends. */
        val post: Boolean,
        var index: Int,
        var playback: io.github.yuroyami.kiteplayer.InterstitialPlayback,
    ) {
        /** True once the pass back to the main content fell back, so the asset's end reopens it. */
        var passRefused: Boolean = false

        /** How long the assets before the one that plays played, in all. */
        var playedBeforeUs: Long = 0L

        fun limitReached(playedUs: Long): Boolean = limitUs != null && playedUs >= limitUs
    }

    private var detour: Detour? = null

    /** Where the main content stays while an asset plays, in its item's time, or [NO_POSITION]. */
    private val heldPositionMicros = atomic(NO_POSITION)

    /** Where the timed events' cursor starts once the main content opened again after an asset. */
    private var timedResumeUs = NO_POSITION

    /** The interstitials of the item that failed, by id, so none is tried again on this item. */
    private var failedInterstitials: Set<String> = emptySet()

    /** The `CUE=ONCE` interstitials of the item that played, by id. */
    private var playedInterstitials: Set<String> = emptySet()

    /**
     * The interstitials of the item whose asset cannot follow through the handoff, by id: they play
     * by a new open when playback reaches them.
     */
    private var coldInterstitials: Set<String> = emptySet()

    /** True once the item's `CUE=PRE` interstitial played, and its `CUE=POST` one. */
    private var preRollDone = false
    private var postRollDone = false

    /** An interstitial that a new open plays, at the next pass. Actor only. */
    private class ColdEntry(
        val planned: PlannedBreak,
        val heldItemUs: Long,
        val resumeAtItemUs: Long?,
        val post: Boolean,
    )

    private var coldEntryDue: ColdEntry? = null

    /**
     * An interstitial that playback reached and whose assets are still being read (#1471). The main
     * content waits at its place, and every command applies meanwhile. [request] and [reply] are
     * those of the seek that jumped over the interstitial, or null. Actor only.
     */
    private class ColdWait(
        val entry: ColdEntry,
        val read: AssetRead,
        val request: SeekRequest?,
        val reply: CompletableDeferred<SeekResult>?,
    )

    private var coldWait: ColdWait? = null

    /** The interstitial whose asset a new open is opening, before [detour] holds it. Actor only. */
    private var openingInterstitial: PlannedBreak? = null

    /** The assets of one interstitial, found in the background from [startedNanos] on (#1471). */
    private class AssetRead(val assets: Deferred<Result<List<InterstitialAsset>>>, val startedNanos: Long)

    /** The reads of the item's interstitials that have not been played yet, by id. Actor only. */
    private val assetReads = mutableMapOf<String, AssetRead>()

    /** The `_HLS_primary_id` of the item's requests for interstitials, new for each open (#1481). */
    private var interstitialSession: String? = null

    /** What the open of an interstitial's own record keeps across a new open of the item. */
    private inline fun <T> keepingInterstitialRecord(block: () -> T): T {
        val failed = failedInterstitials
        val played = playedInterstitials
        val cold = coldInterstitials
        val pre = preRollDone
        val post = postRollDone
        val primary = interstitialSession
        try {
            return block()
        } finally {
            interstitialSession = primary
            failedInterstitials = failed
            playedInterstitials = played
            coldInterstitials = cold
            preRollDone = pre
            postRollDone = post
        }
    }

    private fun forgetInterstitialRecord() {
        failedInterstitials = emptySet()
        playedInterstitials = emptySet()
        coldInterstitials = emptySet()
        preRollDone = false
        postRollDone = false
        interstitialSession = null
    }

    /** What [plannedBreaks] was made of, and what it made. Actor only. */
    private var breaksEvents: List<io.github.yuroyami.kiteplayer.TimedEvent>? = null
    private var breaksAsked: List<io.github.yuroyami.kiteplayer.Interstitial>? = null
    private var breaksMade: List<PlannedBreak> = emptyList()

    /**
     * The places of the item where assets play in place of it, in order: those the application gave
     * the item (#1296), and the interstitials the stream announced so far (#1010).
     */
    private fun plannedBreaks(): List<PlannedBreak> {
        if (!config.interstitials) return emptyList()
        val events = timedEventsState.value
        val asked = media?.interstitials.orEmpty()
        if (events !== breaksEvents || asked !== breaksAsked) {
            breaksEvents = events
            breaksAsked = asked
            val announced = events.mapNotNull { (it as? io.github.yuroyami.kiteplayer.HlsDateRange)?.toPlannedBreak() }
            breaksMade = (media?.plannedBreaks().orEmpty() + announced).sortedBy { it.position }
        }
        return breaksMade
    }

    /** True for a break that still plays, at whichever time it plays. */
    private fun stillPlays(planned: PlannedBreak): Boolean =
        planned.id !in failedInterstitials && !(planned.once && planned.id in playedInterstitials)

    /** The breaks that play somewhere in the item, not before or after it. */
    private fun midRolls(): List<PlannedBreak> {
        val breaks = plannedBreaks()
        if (breaks.isEmpty()) return breaks
        val duration = session?.let(::publishedDuration)
        return breaks.filter { it.isMidRoll(duration) && stillPlays(it) }
    }

    /**
     * The interstitial the main content's turn from [fromItemUs] stops for: the first after it that
     * plays at its start and can follow through the handoff.
     */
    private fun upcomingInterstitial(fromItemUs: Long): PlannedBreak? {
        if (detour != null) return null
        return midRolls().firstOrNull { it.id !in coldInterstitials && it.position.inWholeMicroseconds > fromItemUs }
    }

    /** The item's break that plays before it, or null. */
    private fun preRoll(): PlannedBreak? = plannedBreaks().firstOrNull { it.pre && stillPlays(it) }

    /** The item's break that plays after it, or null. */
    private fun postRoll(): PlannedBreak? {
        val breaks = plannedBreaks()
        if (breaks.isEmpty()) return null
        val duration = session?.let(::publishedDuration)
        return breaks.firstOrNull { it.isPostRoll(duration) && stillPlays(it) }
    }

    /**
     * The assets of [planned]: those it names, each address resolved against the item's, or else the
     * ones its list names, each against the list's address. Empty when the list says that there is
     * nothing to play. The requests an HLS stream asked for carry [primary], the id of the item's
     * playback, and the one for the list says that the interstitial plays from its start. An asset of
     * the application opens as the application wrote it.
     *
     * @throws IllegalStateException when the list cannot be read or is no asset list.
     */
    private suspend fun assetsOf(planned: PlannedBreak, main: MediaItem, primary: String): List<InterstitialAsset> {
        planned.assets?.let { named ->
            return named.map { asset ->
                if (planned.interstitial != null) {
                    InterstitialAsset(asset.uri, asset, null)
                } else {
                    announcedAsset(resolveUriReference(main.uri, asset.uri), null, primary, main)
                }
            }
        }
        val listUri = resolveUriReference(main.uri, planned.assetList ?: error("no asset"))
        val asked = listUri.withQuery("_HLS_primary_id", primary).withQuery("_HLS_start_offset", "0")
        val bytes = when (val read = readSubtitleBytes(io.github.yuroyami.kiteplayer.SubtitleSource(asked), main)) {
            is SubtitleBytes.Read -> read.bytes
            is SubtitleBytes.Refused -> throw IllegalStateException("its asset list $listUri could not be read: ${read.reason}")
        }
        val listed = parseInterstitialAssetList(bytes.decodeToString())
            ?: throw IllegalStateException("its asset list $listUri names no asset")
        return listed.map { announcedAsset(resolveUriReference(listUri, it.uri), it.durationUs, primary, main) }
    }

    /** An asset an HLS stream named, which opens with the main content's headers. */
    private fun announcedAsset(uri: String, durationUs: Long?, primary: String, main: MediaItem) =
        InterstitialAsset(uri, MediaItem(uri.withQuery("_HLS_primary_id", primary), headers = main.headers), durationUs)

    /**
     * The read of [planned]'s assets, started now unless it already runs or ended less than
     * [ASSET_LIST_AGE] ago. It gives up after [ASSET_LIST_LIMIT], and no command waits for it (#1471).
     */
    private fun assetReadOf(planned: PlannedBreak, main: MediaItem): AssetRead {
        val now = clock.nanos()
        assetReads[planned.id]?.let { read ->
            if (!read.assets.isCompleted || (now - read.startedNanos).nanoseconds < ASSET_LIST_AGE) return read
        }
        val primary = interstitialSession ?: newInterstitialSession().also { interstitialSession = it }
        val read = scope.async(dispatchers.session) {
            try {
                val assets = withTimeoutOrNull(ASSET_LIST_LIMIT) { assetsOf(planned, main, primary) }
                if (assets != null) Result.success(assets) else Result.failure(IllegalStateException("its asset list did not come within $ASSET_LIST_LIMIT"))
            } catch (failure: Throwable) {
                throwIfOwnCancellation(failure)
                Result.failure(failure)
            }
        }
        return AssetRead(read, now).also { assetReads[planned.id] = it }
    }

    /**
     * Reads the asset list of the interstitial that plays next, before playback reaches it: a
     * pre-roll's as soon as the item is open, and any other's [ASSET_LIST_LEAD] ahead (#1471).
     */
    private fun readAssetListAhead(session: OpenSession, itemPositionUs: Long) {
        val main = media ?: return
        if (detour != null || coldWait != null || plannedBreaks().isEmpty()) return
        val untilUs = itemPositionUs + ASSET_LIST_LEAD.inWholeMicroseconds
        val next = (if (preRollDone) null else preRoll())
            ?: midRolls().firstOrNull { it.position.inWholeMicroseconds in (itemPositionUs + 1)..untilUs }
            ?: postRoll()?.takeIf { postRollAhead() && (publishedDuration(session)?.inWholeMicroseconds ?: Long.MAX_VALUE) <= untilUs }
            ?: return
        if (next.assetList != null && next.id !in assetReads) assetReadOf(next, main)
    }

    /**
     * The item [session] was opened from. [media] is what the caller opened, which while an asset of
     * an interstitial plays is another one, so whatever opens the session again asks here (#1116).
     */
    private fun sessionItem(): MediaItem? = detour?.let { it.assets[it.index].item } ?: media

    /**
     * Where the main content's turn from [fromUs] stops for an interstitial, in its file, or null:
     * none ahead, or no pass can follow it.
     */
    private fun interstitialEndFor(active: OpenSession, fromUs: Long): Long? {
        if (active.audioLane == null || !passMayFollow(active, queueIndex)) return null
        val planned = upcomingInterstitial(fromUs - active.originUs) ?: return null
        val atUs = active.originUs + planned.position.inWholeMicroseconds
        val endUs = active.itemEndUs ?: return null
        return atUs.takeIf { it < endUs }
    }

    /**
     * Where the asset that plays stops for its `X-PLAYOUT-LIMIT`, in its file, or null: no limit,
     * or the limit falls at or past its end.
     */
    private fun playoutEndFor(active: OpenSession): Long? {
        val playing = detour ?: return null
        val limitUs = playing.limitUs ?: return null
        val endUs = (active.clipStartUs + (limitUs - playing.playedBeforeUs).coerceAtLeast(0L))
        return endUs.takeIf { end -> active.itemEndUs?.let { end < it } ?: true }
    }

    /** The interstitial whose start is [fileUs] of [active]'s file. */
    private fun interstitialAt(active: OpenSession, fileUs: Long): PlannedBreak? =
        upcomingInterstitial(fileUs - active.originUs - 1)?.takeIf { active.originUs + it.position.inWholeMicroseconds == fileUs }

    /**
     * Where the main content opens again for a resume at [atItemUs] of its item: a moment before its
     * end when the resume lies at the end or past it, since an open refuses a start there and would
     * play the film again from its start (#1114). It then ends at once.
     */
    private fun openableResumeUs(playing: Detour, atItemUs: Long): Long {
        val endUs = playing.mainDuration?.inWholeMicroseconds ?: return atItemUs
        return if (atItemUs < endUs) atItemUs else (endUs - POST_ROLL_RETURN_US).coerceAtLeast(0L)
    }

    /** The main content's resume point, in its file, after assets that played [playedUs] in all. */
    private fun resumeFileUs(playing: Detour, playedUs: Long): Long =
        playing.heldFileUs - playing.heldItemUs + resumeItemUs(playing, playedUs)

    /** The main content's resume point, in its item's time, after assets that played [playedUs] in all. */
    private fun resumeItemUs(playing: Detour, playedUs: Long): Long =
        playing.resumeAtItemUs ?: (playing.heldItemUs + (playing.planned.resumeOffsetUs ?: playedUs))

    /**
     * Starts the pass that an interstitial needs, and returns true when the preload belongs to the
     * interstitial: the first asset, when the main content's turn stops for one, and while an asset
     * plays, the next asset or the main content again.
     */
    private fun maybeStartDetourPass(active: OpenSession): Boolean {
        val playing = detour
        if (playing != null) {
            if (playing.passRefused) return true
            val durationUs = active.itemEndUs ?: return true
            if (!passMayFollow(active, queueIndex)) return true
            val cutUs = active.passEnd.value?.us
            val leadUs = config.queue.preloadNext.inWholeMicroseconds
            val due = if (cutUs != null) passBeforeBDue(active, cutUs, leadUs) else passAtEndDue(active, durationUs, leadUs)
            if (!due) return true
            val playedUs = playing.playedBeforeUs + ((cutUs ?: durationUs) - active.clipStartUs).coerceAtLeast(0L)
            val nextIndex = playing.index + 1
            if (nextIndex < playing.assets.size && !playing.limitReached(playedUs)) {
                val step = DetourStep.Into(playing.planned, nextIndex).also { it.assets = playing.assets }
                val asset = playing.assets[nextIndex].item
                pendingNext = assetPass(active, asset, step, cutUs) { pending -> buildAsset(asset, pending) }
                wakeIn(WORKER_POLL)
                return true
            }
            // After a post-roll the main content ends, which no pass plays.
            if (playing.post) return true
            // Nor for a resume past the end, where no sound is left to join: the asset's end opens the
            // main content a moment before its end instead (#1114).
            val resumeItemUs = resumeItemUs(playing, playedUs)
            if (openableResumeUs(playing, resumeItemUs) != resumeItemUs) return true
            val resumeFileUs = resumeFileUs(playing, playedUs)
            val build = PendingBuild(nextSessionToken++)
            build.liveOriginUs = liveOriginUs
            val job = scope.async(dispatchers.session) {
                try {
                    val built = buildSession(
                        item = playing.mainItem,
                        videoChoice = playing.video,
                        audioChoice = playing.audio,
                        subtitleChoice = playing.subtitle,
                        pending = build,
                        startUs = resumeFileUs,
                        plain = true,
                    )
                    if (resumeFileUs > 0L) built.discardBeforeUs.value = resumeFileUs
                    Result.success(PreparedNext(built, emptyList()))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Throwable) {
                    Result.failure(failure)
                }
            }
            pendingNext = PendingNext(
                queueIndex, playing.mainItem, active.token, build, job,
                repeat = true, startUs = resumeFileUs, wrapUs = cutUs, detour = DetourStep.Out(resumeFileUs),
            )
            wakeIn(WORKER_POLL)
            return true
        }
        val end = active.passEnd.value ?: return false
        val planned = interstitialAt(active, end.us) ?: return false
        if (!passBeforeBDue(active, end.us, config.queue.preloadNext.inWholeMicroseconds)) return true
        val main = media ?: return true
        val step = DetourStep.Into(planned, 0)
        val read = assetReadOf(planned, main)
        pendingNext = assetPass(active, MediaItem(resolveUriReference(main.uri, planned.assetSource)), step, end.us) { pending ->
            val assets = read.assets.await().getOrThrow()
            if (assets.isEmpty()) throw NothingToPlay()
            step.assets = assets
            buildAsset(assets[0].item, pending)
        }
        wakeIn(WORKER_POLL)
        return true
    }

    /** The pass of an asset that follows [active], cut at [wrapUs] or at its end, built by [build]. */
    private fun assetPass(
        active: OpenSession,
        item: MediaItem,
        step: DetourStep.Into,
        wrapUs: Long?,
        build: suspend (PendingBuild) -> OpenSession,
    ): PendingNext {
        val pending = PendingBuild(nextSessionToken++)
        val job = scope.async(dispatchers.session) {
            try {
                Result.success(PreparedNext(build(pending), emptyList()))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
        }
        return PendingNext(queueIndex, item, active.token, pending, job, repeat = true, wrapUs = wrapUs, detour = step)
    }

    private suspend fun buildAsset(item: MediaItem, pending: PendingBuild): OpenSession = buildSession(
        item = item,
        videoChoice = StreamChoice.Auto,
        audioChoice = StreamChoice.Auto,
        subtitleChoice = StreamChoice.Auto,
        pending = pending,
        startAtItem = true,
    )

    /** The playback record of asset [index] of [playing], before it has played. */
    private fun assetPlayback(playing: Detour, index: Int, durationUs: Long?) = io.github.yuroyami.kiteplayer.InterstitialPlayback(
        dateRange = playing.planned.dateRange,
        assetUri = playing.assets[index].uri,
        assetIndex = index,
        assetCount = playing.assets.size,
        duration = (durationUs ?: playing.assets[index].durationUs)?.microseconds,
        position = Duration.ZERO,
        skippable = playing.planned.skippable,
        interstitial = playing.planned.interstitial,
    )

    /** The interstitial could not play at all: it is reported as started and failed, and never tried again. */
    private fun interstitialFailed(planned: PlannedBreak, why: String) {
        assetReads.remove(planned.id)
        failedInterstitials = failedInterstitials + planned.id
        io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the interstitial ${planned.id} did not play: $why")
        val playback = io.github.yuroyami.kiteplayer.InterstitialPlayback(
            planned.dateRange, planned.assetSource, 0, 1, null, Duration.ZERO, planned.skippable, planned.interstitial,
        )
        emitEvent(PlayerEvent.InterstitialStarted(playback))
        emitEvent(PlayerEvent.InterstitialEnded(playback, io.github.yuroyami.kiteplayer.InterstitialEnd.Failed))
    }

    /** The main content's state that an interstitial taking it over keeps for its return. */
    private fun detourFrom(
        main: OpenSession,
        mainItem: MediaItem,
        planned: PlannedBreak,
        assets: List<InterstitialAsset>,
        heldItemUs: Long,
        resumeAtItemUs: Long?,
        post: Boolean,
    ): Detour {
        val placeholder = io.github.yuroyami.kiteplayer.InterstitialPlayback(
            planned.dateRange, assets.firstOrNull()?.uri ?: "", 0, assets.size, null, Duration.ZERO, planned.skippable, planned.interstitial,
        )
        return Detour(
            planned = planned,
            mainItem = mainItem,
            choices = itemChoices(),
            heldItemUs = heldItemUs,
            heldFileUs = main.originUs + heldItemUs,
            mainDuration = publishedDuration(main),
            mainProtectedFrom = publishedProtectedFrom(main),
            mainSeekable = main.source.seekable,
            mainHasWindow = liveWindowOf(main.source) != null,
            video = main.videoStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None,
            audio = main.audioStream?.let { StreamChoice.At(it.index) } ?: StreamChoice.None,
            subtitle = main.selectedSubtitleStream
                ?.takeIf { selectedExternalSubtitle == null }
                ?.let { StreamChoice.At(it.index) }
                ?: StreamChoice.None,
            assets = assets,
            limitUs = planned.limitUs,
            resumeAtItemUs = resumeAtItemUs,
            post = post,
            index = 0,
            playback = placeholder,
        )
    }

    /** Makes the asset the current session, once the device plays its first sample (#1010). */
    private suspend fun swapIntoInterstitial(next: PendingNext, prepared: PreparedNext, step: DetourStep.Into) {
        val incoming = prepared.session
        pendingNext = null
        val outgoing = session ?: return
        val previous = detour
        val playing: Detour
        if (previous == null) {
            val mainItem = media ?: return
            val heldFileUs = next.wrapUs ?: outgoing.turnEndUs ?: return
            val heldItemUs = (heldFileUs - outgoing.originUs).coerceAtLeast(0L)
            // The main content stopped at the range's start, so the range is reached even though the
            // position never read past it.
            if (timedCursorEpoch == requestedEpoch && timedCursorUs != NO_POSITION && timedCursorUs < heldItemUs &&
                status == PlaybackStatus.Playing
            ) {
                step.planned.dateRange?.let { emitEvent(PlayerEvent.TimedEventReached(it)) }
            }
            timedCursorUs = heldItemUs
            playing = detourFrom(outgoing, mainItem, step.planned, step.assets, heldItemUs, null, post = false)
            assetReads.remove(step.planned.id)
            if (step.planned.once) playedInterstitials = playedInterstitials + step.planned.id
        } else {
            // The asset before ends where its pass stopped: at its end, or at the playout limit.
            val playedUs = ((next.wrapUs ?: outgoing.itemEndUs ?: publishedPositionMicros.value) - outgoing.clipStartUs).coerceAtLeast(0L)
            emitEvent(PlayerEvent.InterstitialEnded(previous.playback.copy(position = playedUs.microseconds), io.github.yuroyami.kiteplayer.InterstitialEnd.Finished))
            previous.playedBeforeUs += playedUs
            playing = previous
        }
        playing.index = step.index
        playing.playback = assetPlayback(playing, step.index, incoming.itemEndUs?.let { (it - incoming.clipStartUs).coerceAtLeast(0L) })
        detour = playing
        heldPositionMicros.value = playing.heldItemUs
        // Under the close deadline, as at every join (#992).
        detachSession(forHandoff = true)?.let { releaseWithinDeadline(it) }
        endOfStream.reset()
        demuxUnderrunSeen = false
        tracks = next.build.tracks
        session = incoming
        incoming.preloading.value = false
        incoming.videoParked.value = !videoEnabled
        incoming.audio?.commitJoin()
        publishedPositionMicros.value = currentPosition().micros
        progressState.value = Progress(position = playing.heldItemUs.microseconds, bufferedAhead = Duration.ZERO)
        next.build.warnings.release()
        refreshTypesetting()
        workers.startAudioEventCollector(incoming)
        if (incoming.videoDecoderDeferred) startDeferredVideo(incoming)
        incoming.video?.speed = effectiveSpeed
        startVideoSchedule(incoming)
        if (incoming.videoStream == null) clearRendererPicture()
        interstitialState.value = playing.playback
        emitEvent(PlayerEvent.InterstitialStarted(playing.playback))
        snapshotDirty = true
    }

    /** Makes the main content the current session again, after the last asset (#1010). */
    private suspend fun swapOutOfInterstitial(next: PendingNext, prepared: PreparedNext, step: DetourStep.Out) {
        val incoming = prepared.session
        pendingNext = null
        val playing = detour ?: return
        val outgoing = session
        val playedUs = outgoing?.let { ((next.wrapUs ?: it.itemEndUs ?: publishedPositionMicros.value) - it.clipStartUs).coerceAtLeast(0L) }
        val ended = playing.playback.copy(position = playedUs?.microseconds ?: playing.playback.duration ?: playing.playback.position)
        detachSession(forHandoff = true)?.let { releaseWithinDeadline(it) }
        endDetourState()
        endOfStream.reset()
        demuxUnderrunSeen = false
        tracks = next.build.tracks
        session = incoming
        incoming.preloading.value = false
        incoming.videoParked.value = !videoEnabled
        incoming.audio?.commitJoin()
        publishedPositionMicros.value = currentPosition().micros
        // The markers and the timed events go on from where the main content resumes, so nothing
        // between the range's start and there fires, and nothing at the resume point fires again.
        val resumeItemUs = (step.resumeFileUs - incoming.originUs).coerceAtLeast(0L)
        markerCursorUs = resumeItemUs
        markerCursorEpoch = requestedEpoch
        timedCursorUs = resumeItemUs
        timedCursorEpoch = requestedEpoch
        progressState.value = Progress(position = itemTime(publishedPositionMicros.value).microseconds, bufferedAhead = Duration.ZERO)
        next.build.warnings.release()
        // An asset that opened on its own made the player forget them (#1194).
        restoreItemChoices(playing.choices)
        restoreSubtitleState(playing.choices.secondary)
        refreshTypesetting()
        workers.startAudioEventCollector(incoming)
        if (incoming.videoDecoderDeferred) startDeferredVideo(incoming)
        incoming.video?.speed = effectiveSpeed
        startVideoSchedule(incoming)
        if (incoming.videoStream == null) clearRendererPicture()
        emitEvent(PlayerEvent.InterstitialEnded(ended, io.github.yuroyami.kiteplayer.InterstitialEnd.Finished))
        snapshotDirty = true
    }

    /** Forgets the asset that played: the position and the snapshot read the main content again. */
    private fun endDetourState() {
        detour = null
        keptLiveOrigin = null
        heldPositionMicros.value = NO_POSITION
        interstitialState.value = null
        snapshotDirty = true
    }

    /**
     * Plays [entry]'s interstitial by a new open (#1010): the main content's session closes where
     * it stands, and the first asset opens in its place. For an interstitial the handoff cannot
     * reach: a pre-roll or a post-roll, a seek that jumps over a restricted one, a turn that started
     * too near it, and an asset whose sound does not fit the ring. While its asset list is still on
     * its way the main content waits, and [settleColdWait] goes on from there (#1471). [request] and
     * [reply] are those of the seek that jumped over it. False when it plays nothing, because its
     * assets could not be found, which reports it as failed, or because its list is empty.
     */
    private suspend fun enterInterstitialCold(
        entry: ColdEntry,
        request: SeekRequest? = null,
        reply: CompletableDeferred<SeekResult>? = null,
    ): Boolean {
        val main = session ?: return false
        val mainItem = media ?: return false
        val read = if (entry.planned.assetList == null) {
            // Nothing to wait for: the assets are known.
            val primary = interstitialSession ?: newInterstitialSession().also { interstitialSession = it }
            AssetRead(CompletableDeferred(Result.success(assetsOf(entry.planned, mainItem, primary))), 0L)
        } else {
            assetReadOf(entry.planned, mainItem)
        }
        if (read.assets.isCompleted) return playInterstitialCold(entry, read, request, reply)
        coldWait = ColdWait(entry, read, request, reply)
        if (status == PlaybackStatus.Playing) {
            setStatus(PlaybackStatus.Buffering)
            main.schedulerMode.value = SCHEDULER_IDLE
            main.audio?.pause()
        }
        wakeIn(WORKER_POLL)
        return true
    }

    /** [enterInterstitialCold], once [read] has ended. */
    private suspend fun playInterstitialCold(
        entry: ColdEntry,
        read: AssetRead,
        request: SeekRequest?,
        reply: CompletableDeferred<SeekResult>?,
    ): Boolean {
        val main = session ?: return false
        val mainItem = media ?: return false
        val assets = read.assets.await().getOrElse { failure ->
            interstitialFailed(entry.planned, failure.message ?: "its assets could not be found")
            return false
        }
        assetReads.remove(entry.planned.id)
        if (entry.planned.once) playedInterstitials = playedInterstitials + entry.planned.id
        if (assets.isEmpty()) {
            passOverInterstitial(main, entry, request)
            return false
        }
        dropPending(null)
        val playing = detourFrom(main, mainItem, entry.planned, assets, entry.heldItemUs, entry.resumeAtItemUs, entry.post)
        openAssetCold(playing, 0)
        reply?.complete(SeekResult.Applied(Pts(entry.resumeAtItemUs ?: entry.heldItemUs)))
        return true
    }

    /**
     * The break has nothing to play, so only its resume offset applies: the main content goes on
     * from there, or simply on when the tag states none (#1481).
     */
    private fun passOverInterstitial(main: OpenSession, entry: ColdEntry, request: SeekRequest?) {
        io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the interstitial ${entry.planned.id} has nothing to play")
        if (request != null || entry.resumeAtItemUs != null || pendingSeek != null || !main.source.seekable) return
        val resumeUs = entry.heldItemUs + (entry.planned.resumeOffsetUs ?: return)
        if (resumeUs <= publishedPositionMicros.value - main.originUs) return
        val endUs = publishedDuration(main)?.inWholeMicroseconds
        val targetUs = if (endUs != null && resumeUs >= endUs) (endUs - POST_ROLL_RETURN_US).coerceAtLeast(0L) else resumeUs
        queueSeek(SeekRequest(SeekTarget.Absolute(Pts(main.originUs + targetUs)), SeekMode.Precise), null)
    }

    /** Goes on once the asset list that the main content waits for has come or failed. True while it waits. */
    private suspend fun settleColdWait(): Boolean {
        val wait = coldWait ?: return false
        if (session == null) {
            // A wait for the network keeps the break for when the item is back.
            if (reconnect == null) endColdWait()
            return coldWait != null
        }
        if (!wait.read.assets.isCompleted) {
            // Late by its own limit and a reader that does not let itself be ended: go on without it.
            val limit = ASSET_LIST_LIMIT + WORKER_POLL * 4
            if ((clock.nanos() - wait.read.startedNanos).nanoseconds < limit) {
                wakeIn(WORKER_POLL)
                return true
            }
            wait.read.assets.cancel()
        }
        coldWait = null
        // Play or a repeat took the item back from its end meanwhile, so the end comes again.
        if (wait.entry.post && status != PlaybackStatus.Ended) {
            postRollDone = false
            return false
        }
        val plays = if (wait.read.assets.isCancelled) {
            interstitialFailed(wait.entry.planned, "its asset list did not come within $ASSET_LIST_LIMIT")
            false
        } else {
            playInterstitialCold(wait.entry, wait.read, wait.request, wait.reply)
        }
        if (plays) return true
        if (wait.request != null) queueSeek(wait.request, wait.reply)
        // The main content's end, held back for the post-roll, is reported now.
        if (wait.entry.post) emitEvent(PlayerEvent.Ended)
        wakeIn(Duration.ZERO)
        return false
    }

    /** Ends the wait for an asset list, with the seek that caused it superseded. */
    private fun endColdWait() {
        val wait = coldWait ?: return
        coldWait = null
        val _ = wait.reply?.complete(SeekResult.Superseded(requestedEpoch))
    }

    /**
     * A seek while the main content waits for an asset list ends the wait, and the interstitial
     * with it, as a seek during the asset does. False when the interstitial cannot be
     * skipped, which refuses the seek in the same way.
     */
    private fun leaveColdWait(reply: CompletableDeferred<SeekResult>?): Boolean {
        val wait = coldWait ?: return true
        if (!wait.entry.planned.skippable) {
            clearSeekMaskUnlessPending()
            val _ = reply?.completeExceptionally(
                IllegalStateException("the interstitial ${wait.entry.planned.id} that is about to play cannot be sought out of or skipped"),
            )
            return false
        }
        endColdWait()
        return true
    }

    /** Opens asset [index] of [playing] in place of what plays, or goes on past it when it cannot open. */
    private suspend fun openAssetCold(playing: Detour, index: Int) {
        val asset = playing.assets[index]
        // The open would end the asset before as stopped; this one ends it as the list goes on.
        detour = null
        liveOriginUs?.takeIf { media?.uri == playing.mainItem.uri }?.let { keptLiveOrigin = playing.mainItem.uri to it }
        // A player paused in the break stays paused through the assets that follow (#1232).
        val wasPlaying = playRequested
        var refused: PlaybackError? = null
        // An open starts at zero, and the main content stays where it stopped meanwhile.
        heldPositionMicros.value = playing.heldItemUs
        keepingInterstitialRecord {
            openQuietly = true
            openCarriesPlay = wasPlaying
            openingInterstitial = playing.planned
            try {
                runOpen(CoreCommand.Open(asset.item, CompletableDeferred())) { error ->
                    refused = error
                    true
                }
            } finally {
                openQuietly = false
                openCarriesPlay = false
                openingInterstitial = null
            }
        }
        playRequested = wasPlaying
        // The item stays the one the caller opened.
        media = playing.mainItem
        val opened = session
        playing.index = index
        playing.playback = assetPlayback(playing, index, opened?.itemEndUs?.let { (it - opened.clipStartUs).coerceAtLeast(0L) })
        detour = playing
        heldPositionMicros.value = playing.heldItemUs
        snapshotDirty = true
        emitEvent(PlayerEvent.InterstitialStarted(playing.playback))
        if (refused == null && opened == null) {
            // Nothing refused the asset: a stop or a close came first, and it is next in the
            // mailbox. The break ends here once, and nothing more opens (#1232).
            interstitialStopped()
            return
        }
        if (refused != null || opened == null) {
            io.github.yuroyami.kiteplayer.KiteLog.log(
                "kiteplayer",
                "the interstitial asset ${asset.uri} did not open: ${refused?.message ?: "nothing opened"}",
            )
            afterAsset(io.github.yuroyami.kiteplayer.InterstitialEnd.Failed, playedUs = 0L)
            return
        }
        interstitialState.value = playing.playback
    }

    /** How long the asset that plays has played, as far as the playout limit lets it count. */
    private fun assetPlayedUs(playing: Detour): Long {
        // A read that failed closed the session already, and the last position it published stands (#1206).
        val playedUs = session?.let { (publishedPositionMicros.value - it.clipStartUs).coerceAtLeast(0L) }
            ?: playing.playback.position.inWholeMicroseconds
        return playing.limitUs?.let { minOf(playedUs, (it - playing.playedBeforeUs).coerceAtLeast(0L)) } ?: playedUs
    }

    /**
     * Ends the asset that plays with [reason], after it played [playedUs], and opens what comes
     * next: the next asset of the list, or the main content by the resume rule (#1010).
     */
    private suspend fun afterAsset(reason: io.github.yuroyami.kiteplayer.InterstitialEnd, playedUs: Long) {
        val playing = detour ?: return
        dropPending(null)
        emitEvent(PlayerEvent.InterstitialEnded(playing.playback.copy(position = playedUs.microseconds), reason))
        interstitialState.value = null
        playing.playedBeforeUs += playedUs
        val nextIndex = playing.index + 1
        if (nextIndex < playing.assets.size && !playing.limitReached(playing.playedBeforeUs)) {
            openAssetCold(playing, nextIndex)
            return
        }
        reopenMain(playing, resumeItemUs(playing, playing.playedBeforeUs))
    }

    /**
     * Ends the interstitial and opens the main content afresh at [atItemUs] of its item: for an
     * asset that ended with no pass ready, a skip, a seek, or a failure (#1010).
     */
    private suspend fun reopenMain(playing: Detour, atItemUs: Long) {
        // The live stream goes on counting from where it did before the break (#1111).
        val origin = keptLiveOrigin
        endDetourState()
        keptLiveOrigin = origin
        // A post-roll leaves the main content at its end, which it reaches again at once.
        val targetUs = if (playing.post) (playing.heldItemUs - POST_ROLL_RETURN_US).coerceAtLeast(0L) else openableResumeUs(playing, atItemUs)
        timedResumeUs = targetUs
        val wasPlaying = playRequested
        // The position is the one it resumes at until it has opened, and not zero.
        heldPositionMicros.value = if (playing.mainSeekable) targetUs else playing.heldItemUs
        keepingInterstitialRecord {
            openCarriesPlay = wasPlaying
            try {
                // A live stream that cannot seek comes back at its live edge, with no start to refuse (#1111).
                val item = if (playing.mainSeekable) playing.mainItem.copy(startPosition = targetUs.microseconds) else playing.mainItem
                runOpen(CoreCommand.Open(item, CompletableDeferred()), returning = playing)
            } finally {
                heldPositionMicros.value = NO_POSITION
                openCarriesPlay = false
                keptLiveOrigin = null
            }
        }
        playRequested = wasPlaying
        // The item stays the one the caller opened, without the start the resume gave it.
        media = playing.mainItem
        snapshotDirty = true
    }

    /**
     * At the end of an asset with no pass ready, at its playout limit, or when it failed, what
     * comes next opens afresh. True when an asset plays, so the queue and the repeat leave its
     * end alone.
     */
    private suspend fun handleDetourEnd(): Boolean {
        val playing = detour ?: return false
        when (status) {
            PlaybackStatus.Ended -> afterAsset(io.github.yuroyami.kiteplayer.InterstitialEnd.Finished, assetPlayedUs(playing))
            PlaybackStatus.Failed -> afterAsset(io.github.yuroyami.kiteplayer.InterstitialEnd.Failed, assetPlayedUs(playing))
            PlaybackStatus.Playing -> {
                // A playout limit that no pass cut at ends the asset by a new open.
                val active = session
                val limitUs = playing.limitUs
                // A pass handed the ring at the cut follows by itself; a pass for the asset's end does not.
                val cutFollows = pendingNext?.let { it.handedOff && it.wrapUs != null } == true
                if (active != null && limitUs != null && !cutFollows) {
                    val playedUs = (publishedPositionMicros.value - active.clipStartUs).coerceAtLeast(0L)
                    if (playing.playedBeforeUs + playedUs >= limitUs + PLAYOUT_LIMIT_SLACK_US) {
                        afterAsset(io.github.yuroyami.kiteplayer.InterstitialEnd.Finished, assetPlayedUs(playing))
                    }
                }
            }
            else -> Unit
        }
        return true
    }

    /** Plays the interstitial that playback reached and the handoff could not, or the post-roll. */
    private suspend fun handleColdEntry(): Boolean {
        if (settleColdWait()) return true
        val entry = coldEntryDue
        coldEntryDue = null
        if (detour != null || session == null) return false
        if (entry != null) return enterInterstitialCold(entry)
        if (status == PlaybackStatus.Playing && !preRollDone) return startPreRoll()
        if (status != PlaybackStatus.Ended || !postRollAhead()) return false
        val post = postRoll() ?: return false
        postRollDone = true
        val main = session ?: return false
        // The last sample can end a little past the length the item states, which an open refuses.
        val lengthUs = publishedDuration(main)?.inWholeMicroseconds ?: Long.MAX_VALUE
        val endUs = (publishedPositionMicros.value - main.originUs).coerceIn(0L, lengthUs)
        if (enterInterstitialCold(ColdEntry(post, endUs, endUs, post = true))) return true
        // The main content's end, held back for the post-roll, is reported now.
        emitEvent(PlayerEvent.Ended)
        return false
    }

    /** True when the item's end waits for a post-roll before it is reported. */
    private fun postRollAhead(): Boolean = detour == null && !postRollDone && !itemRepeats() && postRoll() != null

    /** True when the item's end starts it again rather than ending it, which plays no post-roll. */
    private fun itemRepeats(): Boolean =
        abLoopA != null || loop == LoopMode.One || (loop == LoopMode.All && queueItems.size <= 1)

    /**
     * The item's pre-roll, before its first sample plays: true when it opened in place of the main
     * content, which then starts where it would have.
     */
    private suspend fun startPreRoll(): Boolean {
        if (detour != null || preRollDone) return false
        val main = session ?: return false
        takeTimedEventsRead(main)
        val pre = preRoll() ?: return false
        preRollDone = true
        val atUs = (publishedPositionMicros.value - main.originUs).coerceAtLeast(0L)
        return enterInterstitialCold(ColdEntry(pre, atUs, atUs, post = false))
    }

    /**
     * Playback crossed [planned] at [atItemUs] with no handoff waiting at its start, as after a seek
     * less than [MIN_PASS_LEAD] before it: it plays by a new open at the next pass.
     */
    private fun crossedInterstitial(active: OpenSession, planned: PlannedBreak, atItemUs: Long) {
        if (coldEntryDue != null || coldWait != null || detour != null) return
        if (active.passEnd.value?.us == active.originUs + atItemUs && planned.id !in coldInterstitials) return
        coldEntryDue = ColdEntry(planned, atItemUs, null, post = false)
    }

    /**
     * A seek of the main content that jumps over interstitials that stop seeks
     * plays the last of them first, and the main content then resumes at the seek's target. True
     * when it did.
     */
    private suspend fun jumpThroughInterstitial(request: SeekRequest, reply: CompletableDeferred<SeekResult>?): Boolean {
        val active = session ?: return false
        if (pendingSeek != null || seekPhase.isRunning) return false
        val fromUs = (publishedPositionMicros.value - active.originUs).coerceAtLeast(0L)
        val targetUs = when (val target = request.target) {
            is SeekTarget.Absolute -> target.itemUs ?: (target.position.micros - itemOriginMicros.value)
            is SeekTarget.Relative -> fromUs + target.offset.inWholeMicroseconds
        }
        if (targetUs <= fromUs) return false
        val jumped = midRolls().lastOrNull { it.stopsSeeks && it.position.inWholeMicroseconds in (fromUs + 1)..targetUs } ?: return false
        val atUs = jumped.position.inWholeMicroseconds
        return enterInterstitialCold(ColdEntry(jumped, atUs, targetUs, post = false), request, reply)
    }

    /** The answer to [CoreCommand.SkipInterstitial]. */
    private suspend fun skipInterstitialNow(): Boolean {
        val playing = detour ?: return false
        if (!playing.playback.skippable) return false
        afterAsset(io.github.yuroyami.kiteplayer.InterstitialEnd.Skipped, assetPlayedUs(playing))
        return true
    }

    /**
     * A seek while an asset plays, which addresses the main content: refused when the
     * interstitial cannot be skipped, or else the assets end and the main content opens at the target.
     */
    private suspend fun seekOutOfInterstitial(request: SeekRequest, reply: CompletableDeferred<SeekResult>?) {
        val playing = detour ?: return
        if (!playing.playback.skippable) {
            clearSeekMaskUnlessPending()
            reply?.completeExceptionally(
                IllegalStateException("the interstitial ${playing.planned.id} that plays cannot be sought out of or skipped"),
            )
            return
        }
        val targetUs = when (val target = request.target) {
            is SeekTarget.Absolute -> target.itemUs ?: (target.position.micros - itemOriginMicros.value)
            is SeekTarget.Relative -> playing.heldItemUs + target.offset.inWholeMicroseconds
        }.coerceAtLeast(0L)
        dropPending(null)
        emitEvent(PlayerEvent.InterstitialEnded(playing.playback.copy(position = assetPlayedUs(playing).microseconds), io.github.yuroyami.kiteplayer.InterstitialEnd.Sought))
        // A seek back to before a post-roll's end lets it play again at the end.
        if (playing.post) postRollDone = false
        reopenMain(playing, targetUs)
        // A live stream came back at its edge, and seeks inside its window from there (#1481).
        val active = session
        if (!playing.mainSeekable && active != null && liveWindowOf(active.source) != null &&
            (request.target as? SeekTarget.Absolute)?.position != Pts(LIVE_EDGE_US)
        ) {
            queueSeek(SeekRequest(SeekTarget.Absolute(Pts(active.originUs + targetUs), targetUs), request.mode), reply)
            return
        }
        reply?.complete(SeekResult.Applied(if (playing.mainSeekable) Pts(targetUs) else Pts(publishedPositionMicros.value)))
    }

    /** A stop, an open or a queue move ends the asset with the main content. */
    private fun interstitialStopped(quiet: Boolean = false) {
        val playing = detour ?: return
        endDetourState()
        if (!quiet) emitEvent(PlayerEvent.InterstitialEnded(playing.playback, io.github.yuroyami.kiteplayer.InterstitialEnd.Stopped))
    }

    /** Moves the asset's position on, at the progress interval. */
    private fun publishInterstitialPosition(active: OpenSession?) {
        val playing = detour ?: return
        if (interstitialState.value == null || active == null) return
        val playback = playing.playback.copy(position = assetPlayedUs(playing).microseconds)
        if (playback != playing.playback) {
            playing.playback = playback
            interstitialState.value = playback
        }
    }

    /**
     * Creates the video decoder that a preload left for the swap, now that the item before it has
     * closed its own and freed the renderer's surface, and starts the video decode lane. A stream
     * that no decoder accepts is dropped through the ordinary track change, as an open drops it.
     */
    private suspend fun startDeferredVideo(incoming: OpenSession) {
        incoming.videoDecoderDeferred = false
        val stream = incoming.videoStream ?: return
        val selected = createVideoDecoder(
            session = incoming.backendSession,
            stream = stream,
            sourceSeekable = incoming.source.seekable,
            selection = VideoDecoderSelection.Configured,
            itemFilter = incoming.videoFilter,
        )
        val decoder = selected?.decoder
        val aligned = decoder != null && try {
            withContext(dispatchers.videoDecode) { decoder.flush(requestedEpoch) }
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            decoderCandidateFailures = listOf("${stream.codec}: the flush failed${causeDetail(failure)}")
            withContext(NonCancellable + dispatchers.videoDecode) { runCatching { decoder.close() } }
            false
        }
        if (selected == null || !aligned) {
            warn(
                PlaybackWarning.TrackDeselected(
                    TrackId(stream.index),
                    deselectionDetail("no decoder accepted this video stream"),
                ),
            )
            queueSelection(TrackKind.Video, null, CompletableDeferred())
            return
        }
        incoming.videoDecoder = selected.decoder
        incoming.videoDecoderOrigin = selected.origin
        incoming.videoDecoderName = selected.name
        incoming.videoDecodersPassedOver = selected.passedOver
        incoming.coupledRenderer = if (selected.origin == VideoDecoderOrigin.Renderer) pendingRenderer else null
        incoming.rendererDecodersAsked = selected.rendererAsked
        val worker = Worker(VIDEO_DECODE_WORKER)
        incoming.videoDecodeWorker = worker
        worker.release(requestedEpoch)
        incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.videoDecode) { workers.runVideoDecode(incoming, worker) }
    }

    /**
     * The preloaded item's video schedule. At the swap a playing player runs it and a paused one
     * gets one frame; an open passes [mode] idle and presents its first frame itself.
     */
    private fun startVideoSchedule(
        incoming: OpenSession,
        mode: Int = if (status == PlaybackStatus.Playing) SCHEDULER_RUNNING else SCHEDULER_ONE_FRAME,
    ) {
        if (incoming.videoQueue == null || incoming.videoDecoder == null || incoming.video == null) return
        val worker = Worker(VIDEO_SCHEDULE_WORKER)
        incoming.videoScheduler = worker
        incoming.schedulerMode.value = mode
        worker.release(requestedEpoch)
        incoming.jobs += workers.launchWorker(incoming, worker, dispatchers.videoSchedule) { workers.runVideoSchedule(incoming, worker) }
    }

    /**
     * Drops the preload and releases everything it opened. [reason] is a fallback reason, which is
     * warned, or null when the caller's own action dropped it. A handoff under way is taken back
     * first. After a fallback the same pair of items is not tried again.
     */
    private suspend fun dropPending(reason: String?, broken: Boolean = false) {
        val next = pendingNext ?: return
        pendingNext = null
        snapshotDirty = true
        next.build.warnings.discard()
        val active = session
        val step = next.detour
        // The sound goes back to what plays, at the speed that allows (#1481).
        if (next.handedOff && step != null) active?.audio?.speed = feedSpeed
        if (reason != null && step is DetourStep.Into && detour != null) {
            // The asset that plays goes on to its end, and the next one then opens afresh.
            detour?.passRefused = true
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the next interstitial asset follows by a new open: $reason")
        } else if (reason != null && step is DetourStep.Into && broken) {
            // The main content's turn goes on past the range's start, with the sound it held.
            interstitialFailed(step.planned, reason)
        } else if (reason != null && step is DetourStep.Into) {
            // The asset is fine and only the handoff cannot take it: it plays by a new open once
            // playback reaches its start, or at once when it already has.
            coldInterstitials = coldInterstitials + step.planned.id
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the interstitial ${step.planned.id} plays by a new open: $reason")
            val atItemUs = step.planned.position.inWholeMicroseconds
            if (timedCursorEpoch == requestedEpoch && timedCursorUs != NO_POSITION && timedCursorUs >= atItemUs) {
                coldEntryDue = ColdEntry(step.planned, atItemUs, null, post = false)
            }
        } else if (reason != null && step is DetourStep.Out) {
            // The asset plays to its end, and the main content then opens afresh.
            detour?.passRefused = true
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the main content follows the interstitial by a new open: $reason")
        } else if (reason != null && next.nextRun) {
            // A run of an ordered edition is no queue item for the warning to name, so the run
            // after it follows by a seek, and the log says why (#501).
            if (active != null) runPassRefused = active.token to active.run + 1
            val follows = if (active?.openedKey != null) "the stream's next run follows by a new open" else "the edition's next part follows by a seek"
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "$follows: $reason")
        } else if (reason != null) {
            if (active != null) gaplessRefused = active.token to next.index
            warn(PlaybackWarning.GaplessFallback(next.index, reason))
        }
        val prepared = next.prepared
        when {
            // A build the player's own cancellation stopped released what it opened, and awaiting
            // it would throw into the teardown that is running now.
            prepared == null && next.job.isCompleted -> if (!next.job.isCancelled) {
                next.job.await().getOrNull()?.session?.let { releaseWithinDeadline(it) }
            }
            prepared == null -> {
                // Still opening: its own rollback releases what it opened.
                next.job.cancel()
                retiringBuilds.removeAll { it.isCompleted }
                retiringBuilds += next.job
            }
            next.handedOff && active != null -> takeRingBack(active, prepared.session, midItem = next.wrapUs != null)
            else -> {
                // A fade that took the next item's sound gives it back first, and the current item
                // fades out on its own to its end (#434).
                if (next.fading && active != null) withdrawCrossfade(active, prepared.session)
                // Off the actor and inside the close deadline, as the current item's release is,
                // so a preload whose source or decoder never returns cannot hold the mailbox (#707).
                releaseWithinDeadline(prepared.session)
            }
        }
    }

    /**
     * Takes the ring back from a next item whose feeder already writes into it. That feeder parks,
     * the device stops and the ring is cleared, which loses at most one ring depth of the current
     * item's end, and the next item is released. The current item then sits at its end with
     * nothing left to drain, unless the next pass was an A-B loop's and the current one stopped at
     * a B [midItem] the item: the pass then carries on from where the sound was heard, by a seek
     * that brings back what the clearing lost, and its end stands until that seek lands, so
     * nothing from past B is heard or shown before it (#467).
     */
    private suspend fun takeRingBack(active: OpenSession, incoming: OpenSession, midItem: Boolean = false) {
        val audio = active.audio
        val parked = incoming.audioFeedWorker?.quiesce(QUIESCE_DEADLINE) ?: true
        // Both producers are parked, so the flush may clear the ring.
        if (parked) audio?.flush(requestedEpoch)
        incoming.audio = null
        incoming.sink = null
        releaseWithinDeadline(incoming)
        // Its feeder is joined by now, whatever the park answered, unless the release overran its
        // deadline: the runtime is then marked wedged and the flush below clears what it can.
        if (!parked) audio?.flush(requestedEpoch)
        active.ownsAudio = true
        if (midItem) {
            active.resumeAfterTakeBackUs = publishedPositionMicros.value
        } else {
            active.audioTailFlushed.value = true
            endOfStream.draining = true
            endOfStream.sinkDrained = true
        }
        // The taps heard the next item's first blocks, which will never play.
        tapsDiscontinuous(active = active)
        active.audioFeedWorker?.release(requestedEpoch)
    }

    /** The actions that change what follows the current item, or where it plays. See docs/gapless-queue.md. */
    private fun dropsPreload(command: CoreCommand): Boolean = when (command) {
        is CoreCommand.QueueNext -> primedFor(neighbourInOrder(1)) == null
        is CoreCommand.Open, is CoreCommand.OpenQueue, is CoreCommand.QueuePrevious, is CoreCommand.Reconfigure,
        is CoreCommand.EditQueue, is CoreCommand.SetShuffle, is CoreCommand.RestoreQueueOrder,
        // Not Close: it takes the preload itself, so that its release runs inside the close
        // deadline (#707).
        is CoreCommand.Seek, is CoreCommand.SeekLater,
        is CoreCommand.SelectTrack, is CoreCommand.SelectSecondarySubtitle,
        is CoreCommand.AttachRenderer, is CoreCommand.DetachRenderer, is CoreCommand.StepFrame,
        is CoreCommand.StepIntoPartBefore,
        is CoreCommand.SetSleepTimer, is CoreCommand.SetAbLoop,
        -> true
        is CoreCommand.Stop -> stopApplies(command)
        is CoreCommand.SetLoop -> command.mode != loop
        is CoreCommand.SetSpeed -> command.value != speed
        is CoreCommand.SetPreservePitch -> command.value != preservePitch
        is CoreCommand.SetVideoEnabled -> command.value != videoEnabled && picturesAffected()
        else -> false
    }

    /**
     * Whether the picture switch reaches the current item or the next one, which it cannot when
     * neither has a picture. Cover art is no picture here (#1024). A preload still being built
     * counts as one that may (#834).
     */
    private fun picturesAffected(): Boolean {
        if (session?.let(::showsPicture) == true) return true
        val next = pendingNext ?: return false
        val prepared = next.prepared ?: return true
        return showsPicture(prepared.session)
    }

    /**
     * Steps a PAUSED player forward by exactly one decoded frame.
     *
     * This used to be a precise seek to the current position plus one NOMINAL frame period taken
     * from the container's declared rate. Every assumption in that sentence fails on real media:
     * variable frame rate has no nominal period, B-frames and repeated or non-monotonic timestamps
     * make "one period later" land on the wrong frame, and a container whose declared rate is
     * simply wrong skips or repeats. It also treated a superseded seek as a successful step, and it
     * refused to work at all on a source that could not seek.
     *
     * What it does now is what stepping is: the decoder has already filled the frame queue ahead of
     * the paused picture, so the schedule is asked to release exactly one of them. The frame that
     * comes out is the next frame of the media, whatever its timestamp, on any source, seekable or
     * not, and no decoding is repeated to get it.
     */
    private suspend fun stepOneFrame(reply: CompletableDeferred<Unit>) {
        val active = session
        when {
            active == null ->
                reply.completeExceptionally(IllegalStateException("stepFrame needs an open media item"))
            playRequested ->
                reply.completeExceptionally(IllegalStateException("stepFrame steps a PAUSED player; pause first"))
            active.videoStream == null || active.video == null ->
                reply.completeExceptionally(UnsupportedOperationException("stepFrame needs a selected video track"))
            else -> {
                when (presentFirstFrame(active, STEP_DEADLINE)) {
                    FirstFrame.Submitted, FirstFrame.Headless, FirstFrame.Refused -> {
                        standOnPicture(active)
                        reply.complete(Unit)
                    }
                    FirstFrame.None -> reply.completeExceptionally(
                        IllegalStateException(
                            "no frame reached the screen within $STEP_DEADLINE; the media may have ended",
                        ),
                    )
                    FirstFrame.NoVideo -> reply.completeExceptionally(
                        UnsupportedOperationException("stepFrame needs a selected video track"),
                    )
                }
            }
        }
    }

    /**
     * The picture IS the position while paused, so a step publishes the timestamp of the frame it just
     * put on screen. Not the video clock: that reads a little past the frame, and the scheduler records
     * it only after this pass can already have seen the frame go out.
     */
    private fun standOnPicture(active: OpenSession) {
        active.pictureHoldsPosition = true
        active.video?.shownPts()?.let { publishedPositionMicros.value = it.micros }
        publishSnapshot()
    }

    /**
     * Steps a PAUSED player back to the last frame before the one on screen.
     *
     * The decoder has thrown that frame away, so this is a precise seek with the other landing: the
     * container seek aims just under the picture, and the video lane keeps the newest frame below it
     * until the picture's own frame arrives. The step answers when that seek does. A landing that is
     * not before the picture means the picture is the first frame, and the step says so.
     *
     * A seek still waiting to run is the timeline the caller asked for, so the step goes back from
     * that seek's target instead of from the picture the seek is about to replace.
     */
    private fun stepOneFrameBack(reply: CompletableDeferred<Unit>) {
        val active = session
        val waitingTargetUs = maskedSeekTargetMicros.value.takeIf { pendingSeek != null && it != NO_SEEK_MASK }
        val onScreenUs = waitingTargetUs ?: active?.video?.shownPts()?.micros ?: NO_POSITION
        when {
            active == null ->
                reply.completeExceptionally(IllegalStateException("stepFrame needs an open media item"))
            playRequested ->
                reply.completeExceptionally(IllegalStateException("stepFrame steps a PAUSED player; pause first"))
            active.videoStream == null || active.video == null ->
                reply.completeExceptionally(UnsupportedOperationException("stepFrame needs a selected video track"))
            !active.source.seekable ->
                reply.completeExceptionally(
                    UnsupportedOperationException(
                        "a backward step seeks to the keyframe before the picture, and this source is not seekable",
                    ),
                )
            onScreenUs == NO_POSITION ->
                reply.completeExceptionally(IllegalStateException("no frame is on screen yet, so there is nothing to step back from"))
            else -> stepBackTo(SeekTarget.Absolute(Pts(onScreenUs)), onScreenUs, reply)
        }
    }

    /**
     * Seeks to the last picture before [target], for a step back from the picture at [onScreenUs].
     * When the part of an ordered edition that plays has none, the step goes on into the part
     * before it, whose last picture is the one a viewer saw before this one (#1248).
     */
    private fun stepBackTo(target: SeekTarget.Absolute, onScreenUs: Long, reply: CompletableDeferred<Unit>) {
        val fromItemUs = itemTime(onScreenUs)
        val before = session?.let { active ->
            active.timeline?.runs?.getOrNull(active.run)?.takeIf { active.run > 0 }?.atUs?.minus(1)
        }
        val landing = CompletableDeferred<SeekResult>()
        queueSeek(SeekRequest(target, SeekMode.Precise, SeekLanding.Before), landing)
        // Every seek reply completes exactly once, so this answers the step exactly once too.
        landing.invokeOnCompletion { cause ->
            if (cause != null) {
                reply.completeExceptionally(cause)
                return@invokeOnCompletion
            }
            when (val result = landing.getCompleted()) {
                // The reply counts in the item's time and the picture on screen in the file's (#456).
                is SeekResult.Applied -> if (result.landedAt.micros < fromItemUs) {
                    reply.complete(Unit)
                } else if (before != null && target.itemUs == null) {
                    post(CoreCommand.StepIntoPartBefore(before, onScreenUs, reply))
                } else {
                    reply.completeExceptionally(
                        IllegalStateException(
                            "no frame comes before the one at ${onScreenUs}us; it is the first frame of the media",
                        ),
                    )
                }
                // Like seek(): a request that a newer one replaced is not a failure.
                is SeekResult.Superseded -> reply.complete(Unit)
                is SeekResult.Rejected -> reply.completeExceptionally(IllegalStateException(result.reason))
            }
        }
    }

    /**
     * Arms the schedule's one-shot capture. Playing, the very next presented frame
     * fulfils it; paused, a precise seek to the current position pushes one frame through the
     * same gate, so the copy is always taken at the presentation boundary, before ownership
     * moves to the renderer. A source that cannot seek gives its next picture instead (#1797).
     */
    private suspend fun requestCapture(reply: CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>) {
        val active = session
        val video = active?.video
        when {
            active == null || video == null ->
                reply.completeExceptionally(IllegalStateException("captureFrame needs an open media item with video"))
            active.videoStream == null ->
                reply.completeExceptionally(UnsupportedOperationException("captureFrame needs a selected video track"))
            // A parked video lane throws every packet away, so no frame would ever come (#797).
            !videoEnabled ->
                reply.completeExceptionally(
                    IllegalStateException("the picture is turned off with setVideoEnabled(false), so no frame is drawn to capture"),
                )
            // The one picture of a cover or a picture file is kept, so it answers at any time (#1192, #1797).
            pendingSeek == null && video.shownStill != null -> {
                val shown = checkNotNull(video.shownStill).again()
                shown.moment = captureMomentNow()
                reply.complete(shown)
            }
            // Neither branch below can present a frame here: a precise seek to the end lands past
            // the last frame, and a playing schedule has nothing left to present (#197).
            status == PlaybackStatus.Ended ->
                reply.completeExceptionally(
                    IllegalStateException("the media has ended, so no frame is left to capture; seek first"),
                )
            !playRequested && pendingSeek == null && !active.source.seekable -> {
                armCapture(video, reply)
                captureNextPicture(active, video)
            }
            // The seek below would end the recording, which nobody asked for (#1132).
            !playRequested && pendingSeek == null && isRecording(active) -> reply.completeExceptionally(captureCutsRecording())
            else -> {
                armCapture(video, reply)
                // A seek the viewer asked for and that waits presents its own landing through the
                // capture gate; a seek to where the clock stands would replace it, and the merge
                // keeps the newer target (#794).
                if (!playRequested && pendingSeek == null) pendingSeek = redrawRequest(active)
            }
        }
    }

    private fun armCapture(video: VideoPlayback, reply: CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>) {
        captureArmedNanos = clock.nanos()
        video.captureRequest.getAndSet(reply)?.completeExceptionally(
            IllegalStateException("superseded by a newer captureFrame"),
        )
    }

    /**
     * Answers the armed capture of a paused player whose source cannot seek (#1797). The picture on
     * screen cannot be read again there, so the player moves on by one picture, as a frame step does.
     */
    private suspend fun captureNextPicture(active: OpenSession, video: VideoPlayback) {
        // Answered here and not by the schedule, so that the caller finds the position on the picture.
        val taken = CompletableDeferred<io.github.yuroyami.kiteplayer.CapturedFrame>()
        val reply = video.captureRequest.getAndSet(taken) ?: return
        presentFirstFrame(active, STEP_DEADLINE)
        if (video.captureRequest.compareAndSet(taken, null)) {
            reply.completeExceptionally(
                UnsupportedOperationException(
                    "this source cannot seek, so a paused capture takes the next picture, and none is waiting",
                ),
            )
            return
        }
        standOnPicture(active)
        try {
            reply.complete(taken.await())
        } catch (failure: Throwable) {
            reply.completeExceptionally(failure)
            if (failure is CancellationException) throw failure
        }
    }

    /** When the capture that waits was asked for. */
    private var captureArmedNanos = 0L

    /**
     * Refuses a capture that waits for a picture when none is on its way (#1192): the picture of the
     * item is over while its sound goes on. A picture that is only late has its packets here already.
     */
    private fun handleCapture() {
        val active = session ?: return
        val video = active.video ?: return
        if (video.captureRequest.value == null || pendingSeek != null || seekPhase != SeekPhase.Idle) return
        if (status != PlaybackStatus.Playing) return
        val waited = clock.nanos() - captureArmedNanos
        if (waited < CAPTURE_GRACE.inWholeNanoseconds) return wakeIn((CAPTURE_GRACE.inWholeNanoseconds - waited).nanoseconds)
        if ((active.videoQueue?.count ?: 0) > 0 || active.videoInFlight.value > 0 || video.queuedFrames > 0) return wakeIn(WORKER_POLL)
        video.captureRequest.getAndSet(null)?.completeExceptionally(
            IllegalStateException("no further picture comes at this position, so there is none to capture; seek first"),
        )
    }

    private fun captureCutsRecording() = IllegalStateException(
        "a paused capture reads the picture on screen again, which would end the recording that runs; stop it or play first",
    )

    /**
     * The queue index one step away in PLAY order, or null when there is no such item.
     *
     * Play order and list order are the same thing until shuffle is on, so this is the only place
     * that has to know which is which.
     */
    private fun neighbourInOrder(delta: Int): Int? {
        if (queueOrder.isEmpty()) return null
        val at = queueOrder.indexOf(queueIndex)
        if (at < 0) return null
        val target = at + delta
        return when {
            target in queueOrder.indices -> queueOrder[target]
            loop == LoopMode.All && delta == 1 && shuffleEnabled && config.queue.reshuffleEachLap && queueOrder.size > 1 ->
                nextLap().first()
            loop == LoopMode.All ->
                queueOrder[((target % queueOrder.size) + queueOrder.size) % queueOrder.size]
            else -> null
        }
    }

    /** The next lap's order, drawn now if it was not yet: never starting with the item ending this lap. */
    private fun nextLap(): List<Int> {
        nextLapOrder?.takeIf { lapEndIndex == queueIndex }?.let { return it }
        val drawn = queueItems.indices.shuffled(shuffleRandom).toMutableList()
        if (drawn.size > 1 && drawn[0] == queueIndex) {
            val swap = shuffleRandom.nextInt(1, drawn.size)
            drawn[0] = drawn[swap].also { drawn[swap] = drawn[0] }
        }
        lapEndIndex = queueIndex
        nextLapOrder = drawn
        return drawn
    }

    /**
     * Called when the queue moved from [from] to [queueIndex]: a move forward off the end of the
     * lap onto the first item of the drawn next lap takes that lap up, and any other drops it.
     */
    private fun queueMoved(from: Int) {
        val lap = nextLapOrder ?: return
        nextLapOrder = null
        if (from == lapEndIndex && queueIndex == lap.first() && lap.size == queueItems.size) queueOrder = lap
    }

    /**
     * Opens the queue item at [queueIndex], from its preload when one is primed. With
     * [QueueItemFailure.Skip], an item that cannot be opened is reported and passed over, [step]
     * places along the play order, until one opens; the player fails with the last error when the
     * order runs out or when every item in the queue has failed in a row (#487).
     */
    private suspend fun openQueueItem(reply: CompletableDeferred<Unit>, step: Int, startAt: Duration? = null) {
        val skip = config.queue.onItemFailure == QueueItemFailure.Skip
        var failedInARow = 0
        while (true) {
            val target = queueIndex
            var failure: PlaybackError? = null
            val absorb: ((PlaybackError) -> Boolean)? = if (skip) { error -> failure = error; true } else null
            val primed = primedFor(target)
            if (primed != null) {
                runOpenPrepared(primed, reply, absorb)
            } else {
                runOpen(CoreCommand.Open(queueItems[target], reply, startAt.takeIf { failedInARow == 0 }), absorb = absorb)
            }
            val error = failure
            if (error == null) {
                if (target in failedQueueIndices && session != null) {
                    failedQueueIndices = failedQueueIndices - target
                    publishSnapshot()
                }
                return
            }
            failedQueueIndices = failedQueueIndices + target
            failedInARow++
            warn(PlaybackWarning.QueueItemSkipped(target, queueItems[target].uri, error))
            val following = if (failedInARow < queueItems.size) neighbourInOrder(step) else null
            if (following == null) {
                fail(error)
                reply.completeExceptionally(PlaybackException(error))
                return
            }
            val from = queueIndex
            queueIndex = following
            queueMoved(from)
        }
    }

    /**
     * True when the item that plays, or played last, states a length. A failed item has no session left
     * to ask, and a live stream is opened again at its live edge.
     */
    private var itemHadLength = false

    /**
     * Opens [failed], the item the player failed on, again at the position it reached, and plays it
     * (#1375). It stays the queue's item, and a second failure fails the player again.
     */
    private suspend fun openFailedAgain(failed: MediaItem) {
        val at = position().takeIf { it > Duration.ZERO && itemHadLength }
        openCarriesPlay = true
        try {
            runOpen(CoreCommand.Open(failed, CompletableDeferred(), at))
        } finally {
            openCarriesPlay = false
        }
        playRequested = true
    }

    /** Explicit queue movement, refused typed when there is nowhere to go. */
    private suspend fun jumpQueue(target: Int?, reply: CompletableDeferred<Unit>, direction: String) {
        if (queueItems.isEmpty()) {
            reply.completeExceptionally(IllegalStateException("no queue is open; openQueue first"))
            return
        }
        if (target == null) {
            // The position quoted is the one in PLAY order, which is the order the person is
            // hearing; quoting the list position under shuffle would name a different item.
            val playPosition = queueOrder.indexOf(queueIndex) + 1
            reply.completeExceptionally(
                IllegalStateException(
                    "the queue has no $direction item from $playPosition of ${queueItems.size}; " +
                        "LoopMode.All is what makes the ends meet",
                ),
            )
            return
        }
        val wasPlaying = playRequested
        val from = queueIndex
        queueIndex = target
        queueMoved(from)
        openCarriesPlay = wasPlaying
        try {
            openQueueItem(reply, step = if (direction == "previous") -1 else 1)
        } finally {
            openCarriesPlay = false
        }
        playRequested = wasPlaying
    }

    /**
     * Builds the play order from nothing.
     *
     * Shuffled, the item already playing comes first, because a shuffle that started somewhere
     * else would interrupt what is on screen to obey a setting.
     */
    private fun rebuildQueueOrder() {
        nextLapOrder = null
        queueOrder = when {
            queueItems.isEmpty() -> emptyList()
            !shuffleEnabled || queueIndex !in queueItems.indices -> queueItems.indices.toList()
            else -> listOf(queueIndex) +
                queueItems.indices.filter { it != queueIndex }.shuffled(shuffleRandom)
        }
    }

    /**
     * Carries the play order across an edit that renumbers the list.
     *
     * Rebuilding instead would reshuffle what the listener has not heard yet, so adding one track
     * would change the order of every track after it.
     */
    private fun remapQueueOrder(renumber: (Int) -> Int) {
        nextLapOrder = null
        queueOrder = queueOrder.map(renumber)
        failedQueueIndices = failedQueueIndices.map(renumber).toSet()
    }

    /**
     * The queue as an edit sees it.
     *
     * A plain [open] is a queue of one that has not been written down, so an edit counts it as
     * one. Refusing an edit there would make an application call `openQueue` with the item it is
     * already playing just to add a second one, which reopens what is on screen for nothing.
     */
    private fun editableQueueSize(): Int =
        if (queueItems.isNotEmpty()) queueItems.size else if (media != null) 1 else 0

    private fun queueEditRejection(edit: QueueEdit): Throwable? {
        val size = editableQueueSize()
        if (size == 0) {
            return IllegalStateException("${edit.name} needs an open item or queue; open or openQueue first")
        }
        fun outside(index: Int, limit: Int): Throwable? =
            if (index in 0..limit) null else IllegalArgumentException(
                "index $index is outside the queue of $size",
            )
        return when (edit) {
            is QueueEdit.Add -> when {
                edit.items.isEmpty() -> IllegalArgumentException("addToQueue needs at least one item")
                // One past the end is legal, and only here: that position IS an append.
                else -> outside(edit.index ?: size, size)
            }
            is QueueEdit.Remove -> outside(edit.index, size - 1)
            is QueueEdit.Move -> outside(edit.from, size - 1) ?: outside(edit.to, size - 1)
            QueueEdit.Clear -> null
        }
    }

    /**
     * Applies one edit.
     *
     * The law all four follow: the item that was playing keeps playing, and the cursor goes
     * wherever that item went. Removing the playing item is the only edit that opens anything,
     * because that item is gone and something has to take its place.
     */
    private suspend fun applyQueueEdit(edit: QueueEdit, reply: CompletableDeferred<Unit>) {
        // A lap drawn before the edit names positions the edit may move (#488).
        nextLapOrder = null
        // The unwritten queue of one becomes a written one on its first edit.
        if (queueItems.isEmpty()) {
            queueItems = listOfNotNull(media)
            queueIndex = 0
            rebuildQueueOrder()
        }
        when (edit) {
            is QueueEdit.Add -> {
                val at = edit.index ?: queueItems.size
                queueItems = queueItems.toMutableList().apply { addAll(at, edit.items) }
                if (at <= queueIndex) queueIndex += edit.items.size
                remapQueueOrder { if (it >= at) it + edit.items.size else it }
                queueOrder = queueOrder.toMutableList().apply {
                    // Shuffled, each new item lands at a random position AFTER the one playing:
                    // last every time would make an add predictable, and anywhere at all would let
                    // it jump ahead of tracks that were already queued to play.
                    val after = indexOf(queueIndex) + 1
                    (at until at + edit.items.size).forEach { added ->
                        add(if (shuffleEnabled) shuffleRandom.nextInt(after, size + 1) else added, added)
                    }
                }
                publishSnapshot()
                reply.complete(Unit)
            }
            is QueueEdit.Move -> {
                queueItems = queueItems.toMutableList().apply { add(edit.to, removeAt(edit.from)) }
                remapQueueOrder { position ->
                    when {
                        position == edit.from -> edit.to
                        edit.from < position && position <= edit.to -> position - 1
                        edit.to <= position && position < edit.from -> position + 1
                        else -> position
                    }
                }
                queueIndex = if (queueIndex == edit.from) {
                    edit.to
                } else {
                    // Where the playing item ends up: the removal pulls it back when it sat
                    // behind the moved one, and the insert pushes it along when the moved one
                    // lands at or in front of it.
                    val afterRemoval = if (edit.from < queueIndex) queueIndex - 1 else queueIndex
                    if (edit.to <= afterRemoval) afterRemoval + 1 else afterRemoval
                }
                // Unshuffled, the play order IS the list, so it follows the move. Carried over as
                // above, it kept the old sequence, and a track dragged to play next did not (#688).
                if (!shuffleEnabled) queueOrder = queueItems.indices.toList()
                publishSnapshot()
                reply.complete(Unit)
            }
            QueueEdit.Clear -> {
                queueItems = listOf(queueItems[queueIndex])
                failedQueueIndices = if (queueIndex in failedQueueIndices) setOf(0) else emptySet()
                queueIndex = 0
                queueOrder = listOf(0)
                publishSnapshot()
                reply.complete(Unit)
            }
            is QueueEdit.Remove -> removeQueueItem(edit.index, reply)
        }
    }

    private suspend fun removeQueueItem(index: Int, reply: CompletableDeferred<Unit>) {
        val removedPlaying = index == queueIndex
        // What followed it in PLAY order, chosen before the order loses it. Taken from the list
        // instead, a shuffled queue opened the item after it on screen rather than the one due
        // next, and stopped at the end of the list with tracks still to play (#688). LoopMode.All
        // is what makes the ends meet, here as everywhere else in the queue.
        val successor = if (!removedPlaying) null else {
            val at = queueOrder.indexOf(index)
            queueOrder.getOrNull(at + 1)
                ?: if (loop == LoopMode.All) queueOrder.firstOrNull { it != index } else null
        }
        queueItems = queueItems.toMutableList().apply { removeAt(index) }
        queueOrder = queueOrder.filter { it != index }.map { if (it > index) it - 1 else it }
        failedQueueIndices = failedQueueIndices.filter { it != index }.map { if (it > index) it - 1 else it }.toSet()
        if (!removedPlaying) {
            if (index < queueIndex) queueIndex -= 1
            publishSnapshot()
            reply.complete(Unit)
            return
        }
        // What followed it takes its place, numbered for the list without it.
        val next = successor?.let { if (it > index) it - 1 else it }
        if (next == null) {
            // Nothing followed it, so the player stops rather than holding a picture of media the
            // queue no longer contains. The cursor rests on the last item still there in play
            // order, so previous() has somewhere to go; an emptied queue puts it back to -1.
            queueIndex = queueOrder.lastOrNull() ?: -1
            runStop()
            reply.complete(Unit)
            return
        }
        val wasPlaying = playRequested
        queueIndex = next
        openCarriesPlay = wasPlaying
        try {
            openQueueItem(reply, step = 1)
        } finally {
            openCarriesPlay = false
        }
        playRequested = wasPlaying
    }

    /**
     * At most one seek per pass, and the two waiting rules.
     *
     * Inside the coalescing window a new request waits for a frame from the previous seek to have
     * reached the screen. Without that, holding an arrow key freezes the picture completely: every seek
     * is superseded before it can present anything. A precise request additionally waits for the
     * previous restart, because otherwise a seek past the end has its end-of-stream result overwritten
     * and playback never terminates. Both waits are bounded: a rule that can hold for ever is a wedge.
     */
    private suspend fun handleQueuedSeek() {
        // A seek cut short left the source waiting for one, so with no newer request it gets the one
        // it is owed (#1152).
        if (pendingSeek == null) session?.owedSeek?.let { pendingSeek = SeekRequest(it.at, SeekMode.Precise) }
        val request = pendingSeek ?: run {
            seekHeldSinceNanos = 0
            return
        }
        if (session == null) {
            pendingSeek = null
            // handlePlaybackTime cannot clear the mask with no session, so the request that
            // cannot run clears it here. The media closed under it, by a failure in the same pass
            // or a teardown, so it is refused: answering that it landed at zero told the caller of
            // a failed player that the seek worked (#787).
            maskedSeekTargetMicros.value = NO_SEEK_MASK
            resolveSeekReplies(SeekResult.Rejected("the media closed before the seek could run"))
            return
        }
        val now = clock.nanos()
        val heldFor = if (seekHeldSinceNanos == 0L) Duration.ZERO else (now - seekHeldSinceNanos).nanoseconds
        if (heldFor < COALESCE_WINDOW && shouldHold(request, now)) {
            if (seekHeldSinceNanos == 0L) seekHeldSinceNanos = now
            seekPhase = SeekPhase.Pending
            wakeIn(WORKER_POLL)
            return
        }
        seekHeldSinceNanos = 0
        seekPhase = SeekPhase.Idle
        pendingSeek = null
        val activeBeforeSeek = session
        val requestedTarget = activeBeforeSeek?.let { seekTargetOf(it, request, currentPosition()).first }
        try {
            runSeek(request)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val failed = session
            if (failed != null && requestedTarget != null) {
                try {
                    val observed = if (failure is VideoDecoderRuntimeFailure) {
                        recoverDirectVideoFailure(failed, failure, requestedTarget, request.mode)
                    } else {
                        recoverObservedVideoFailure(failed, requestedTarget, request.mode)
                    }
                    if (observed != null) {
                        val recovered = observed.result ?: return
                        emitEvent(
                            PlayerEvent.SeekCompleted(recovered.epoch, itemTime(recovered.landedAt.micros).microseconds),
                        )
                        resolveSeekReplies(SeekResult.Applied(recovered.landedAt))
                        setStatus(if (playRequested) PlaybackStatus.Buffering else PlaybackStatus.Paused)
                        return
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (recoveryFailure: Throwable) {
                    val error = (recoveryFailure as? PlaybackException)?.error
                        ?: PlaybackError.Internal("the decoder recovery during seek failed", recoveryFailure)
                    seekPhase = SeekPhase.Idle
                    resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
                    teardownSession()
                    fail(error)
                    return
                }
            }
            if (failed != null && renewSeekIfRefused(failed, request)) return
            // A seek whose reads the network failed waits for the network as a read in playback
            // does (#461), and the item opens again where the seek was going (#713). It failed the
            // player outright before.
            val lost = failed?.let { networkLossOf(it, failure) }
            if (failed != null && lost != null) {
                seekPhase = SeekPhase.Idle
                if (pendingSeek == null) pendingSeek = request
                if (startReconnect(failed, lost)) return
            }
            // A source that throws mid-seek leaves the pipeline flushed and the cursor nowhere useful, so
            // the session is torn down rather than left in a position nothing knows.
            val error = PlaybackError.Internal("the seek failed", failure)
            seekPhase = SeekPhase.Idle
            resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
            teardownSession()
            fail(error)
        }
    }

    /**
     * The keyframe a seek to [targetUs] takes in the direction the viewer moves (#496). While
     * requests follow each other, as in a drag, that is measured from the last target and not from
     * [originUs], the position: a drag forward lands ahead of the finger, so the next target lay
     * behind the position and the picture jumped back (#1248).
     */
    private fun directionOfSeek(targetUs: Long, originUs: Long): KeyframeChoice {
        val follows = lastSeekAtNanos != 0L && (clock.nanos() - lastSeekAtNanos).nanoseconds < SEEK_FOLLOWS_WITHIN
        if (follows && targetUs == lastSeekTargetUs) return lastSeekChoice
        return if (targetUs > (if (follows) lastSeekTargetUs else originUs)) KeyframeChoice.After else KeyframeChoice.Before
    }

    /**
     * What a seek that was cut short leaves behind, or false for one that has to fail (#1152). The
     * lanes stay parked and the queues empty, and the source answers no read until its next seek, so
     * that seek is owed: the newer one that waits, or, at the limit, the way [back] to where playback
     * was, which then goes on. A way back that is too slow as well, [returning], fails the item.
     */
    private fun seekGaveWay(
        session: OpenSession,
        end: SourceCallEnd,
        target: SeekTarget,
        back: SeekTarget,
        epoch: Generation,
        returning: Boolean,
    ): Boolean {
        val newer = end == SourceCallEnd.Cut && seekSuperseded()
        if (end == SourceCallEnd.Cut && !newer && returning) return false
        seekPhase = SeekPhase.Idle
        session.discardBeforeUs.value = Long.MIN_VALUE
        session.landsBeforeTarget.value = false
        when {
            end == SourceCallEnd.Stopped ->
                resolveSeekReplies(SeekResult.Rejected("stop() or close() arrived before the seek landed"))
            newer -> {
                session.owedSeek = OwedSeek(target, returning = false)
                resolveSeekReplies(SeekResult.Superseded(epoch))
            }
            else -> {
                val reason = "the container did not find the seek target within $SEEK_NATIVE_DEADLINE"
                warn(PlaybackWarning.CommandRefused("seek", reason))
                session.owedSeek = OwedSeek(back, returning = true)
                resolveSeekReplies(SeekResult.Rejected(reason))
                wakeIn(Duration.ZERO)
            }
        }
        return true
    }

    private fun shouldHold(request: SeekRequest, nowNanos: Long): Boolean {
        val session = session ?: return false
        // Nothing plays until the source has its seek, so there is nothing to wait for (#1152).
        if (session.owedSeek != null) return false
        val sinceLastSeekUs = (nowNanos - lastSeekAtNanos) / 1_000
        // A seek that gave way has no picture to wait for (#1854).
        if (lastSeekAtNanos != 0L && !lastSeekGaveWay && sinceLastSeekUs < SeekTiming.COALESCE_WINDOW_US) {
            // Released, so that a refusing renderer does not freeze scrubbing: the previous seek
            // did produce its frame, the output simply would not draw it.
            val shown = session.framesReleased(session.video)
            if (session.video != null && shown <= framesShownAtLastSeek) return true
        }
        if (request.mode == SeekMode.Precise && status == PlaybackStatus.Buffering && playRequested) {
            return !everySelectedStreamReady(session)
        }
        return false
    }

    private fun queueSeek(request: SeekRequest, reply: CompletableDeferred<SeekResult>?) {
        if (pendingSeek != null) {
            // Everything waiting on the request this one absorbs is answered now, once, as superseded.
            // Leaving those callers to infer it from a position that is no longer theirs is how a
            // scrubbing interface ends up with seeks that never complete.
            val by = requestedEpoch.next()
            resolveSeekReplies(SeekResult.Superseded(by))
        }
        pendingSeek = pendingSeek?.merge(request) ?: request
        reply?.let { pendingSeekReplies += it }

        // The accepted request IS the timeline now. Refreshing the mask with the merged request's
        // resolution covers the targets the entry points cannot name (relative and factor need a
        // position and a duration). Resolving against the masked position rather than the cursor
        // makes a relative request issued during a held seek stack on the timeline the user
        // already asked for, exactly like the merge rules do.
        val active = session
        val accepted = pendingSeek
        if (active != null && accepted != null) {
            val basis = maskedSeekTargetMicros.value.takeIf { it != NO_SEEK_MASK }
                ?: publishedPositionMicros.value
            // On an ordered edition's timeline, the position masked is the one the request names
            // in whichever run, as a time of the run that plays now, which is how the position is
            // read back (#501).
            maskedSeekTargetMicros.value = active.timeline
                ?.let { active.originUs + timelineTarget(it, accepted, active.originUs, basis) }
                ?: accepted.resolve(Pts(basis), active.itemEndUs?.let(::Pts), active.seekCeilingUs?.let(::Pts), Pts(active.clipStartUs)).micros
        }
        // The seek runs on the loop that samples the position, so without this a seek bar goes back to
        // the old place until the landing (#1498).
        progressState.value = progressState.value.copy(position = position())
    }

    private fun resolveSeekReplies(result: SeekResult) {
        // A seek that did not land leaves no mask behind, unless another one is waiting: a failed
        // seek tears the session down, and the usual clear needs a session, so position() kept
        // answering a place the player never reached (#785).
        if (result is SeekResult.Rejected && pendingSeek == null) maskedSeekTargetMicros.value = NO_SEEK_MASK
        // Where the seek landed, in the item's time like the position the caller asked for (#456).
        val reported = if (result is SeekResult.Applied) SeekResult.Applied(Pts(itemTime(result.landedAt.micros))) else result
        pendingSeekReplies.forEach { it.complete(reported) }
        pendingSeekReplies.clear()
    }

    // ---------------------------------------------------------------------------------------------
    // The seek machine.
    // ---------------------------------------------------------------------------------------------

    /**
     * One seek, quiesce first. This order is the contract, not an implementation detail.
     *
     * 1. Coalesce, bump the requested epoch, publish Buffering.
     * 2. Stop the sink, so the device callback is provably out before anything it reads is touched, then
     *    ask every worker to quiesce and await the acknowledgements.
     * 3. Fence the renderer: with the scheduler parked, nothing can submit for the old epoch.
     * 4. Flush each decoder on its owning worker's dispatcher, with the new generation.
     * 5. Clear the packet queues, the frame queue and the audio ring, now that every consumer is quiet.
     * 6. Seek the source on its owner.
     * 7. Restart the workers under the acknowledged epoch and preroll, discarding frames before the
     *    target for the precise modes and backing off along the overshoot ladder when the first frame
     *    proves the seek landed late.
     * 8. Anchor from the first frame of the new epoch, present it, restore the play state, and complete
     *    every waiting caller exactly once.
     */
    private suspend fun runSeek(request: SeekRequest) {
        // Ends a look for a line, which holds the lane that this seek needs (#1387).
        session?.linesWanted?.value = false
        // A seek takes the ring back from a next item that already writes into it, before the
        // flush below clears it. Commands drop the preload earlier; this is for the engine's own seeks.
        dropPending(null)
        val session = session ?: return
        val tracing = KiteTrace.enabled
        var phaseBegin = if (tracing) clock.nanos() else 0L
        val origin = currentPosition()
        val returning = session.owedSeek?.returning == true
        val back = SeekTarget.Absolute(origin, itemUs = session.timeline?.let { origin.micros - session.originUs })
        if (picksPlaceOfPicture(session, request)) {
            seekInPicture(session, request, origin)
            return
        }
        val runBefore = session.run
        val (asked, targetRun) = seekTargetOf(session, request, origin)
        // Where this seek goes: [asked], and [origin] again once the media refused that (#1796).
        var target = asked
        var refusal: Throwable? = null
        // A live stream reaches a moment of its window by opening again there (#677).
        if (session.timeline == null && liveWindowOf(session.source) != null) {
            reopenInLiveWindow(session, target.micros)
            return
        }
        // A target in a run of another file of the ordered edition opens that file there (#501).
        val timeline = session.timeline
        if (timeline != null && targetRun != null && !timeline.sameOpen(targetRun, session.run)) {
            reopenOnRun(targetRun, target.micros - timeline.runs[targetRun].originUs, request.mode, request.landing)
            return
        }
        var landsBefore = request.landing == SeekLanding.Before
        // Only a plain keyframe seek takes the choice (#496). The precise modes decode forward from
        // the keyframe before the target, and a backward landing needs the frame before the one on
        // screen, so both keep the keyframe before.
        var keyframe = when {
            request.mode != SeekMode.Keyframe || landsBefore -> KeyframeChoice.Before
            request.keyframe == KeyframeChoice.InSeekDirection -> directionOfSeek(target.micros, origin.micros)
            else -> request.keyframe
        }
        // A keyframe after the target or nearest to it is a picture on purpose, so no sound stands for it.
        var soundTarget = target.takeIf { keyframe == KeyframeChoice.Before }
        // 1
        val previousEpoch = requestedEpoch
        requestedEpoch = requestedEpoch.next()
        val epoch = requestedEpoch
        val beganNanos = clock.nanos()
        newerSeeks = 0
        // A refinement has its picture on the screen, and a redraw brings the one that is there already,
        // so both end at once for a newer seek (#1854).
        var picturesOut = request.redraw
        val givesWay = { if (picturesOut) seekSuperseded() else seekGivesWay(beganNanos) }
        seekPhase = SeekPhase.Flushing
        // Status follows intent, not machinery. Buffering means "the user asked for playback and
        // the engine cannot supply it", so a paused seek must not visit it: every state mirror
        // read the old unconditional Buffering as a momentary unpause. A seek that starts at
        // Ended keeps Ended until the landing below proves the position moved.
        if (playRequested && status != PlaybackStatus.Ended) setStatus(PlaybackStatus.Buffering)

        // 2
        session.schedulerMode.value = SCHEDULER_IDLE
        // A playing device fades out before it stops, so the seek does not cut the wave (#486).
        stopAudioDevice(session)
        // A seek that aborts releases into the same epoch with the same decoders, so the video lane
        // may keep the frame and the packet the park took from it (#1009).
        val unparked = unparkedWorkers(session, cutSlowRead = true, keep = true)
        if (unparked.isNotEmpty()) {
            // Quiescence is the precondition of every mutation below. Without it, flushing a
            // decoder or clearing a queue mutates state a still-running worker may be using, so
            // the seek aborts as a transaction instead of continuing on best effort. The workers
            // are released so playback continues at the old position, and every waiting caller
            // gets an explicit rejection rather than a fabricated success.
            val workers = if (unparked.size == 1) "the ${unparked[0]} worker" else "the ${unparked.joinToString()} workers"
            val reason = "$workers did not park within $QUIESCE_DEADLINE; the seek was aborted"
            warn(PlaybackWarning.CommandRefused("seek", reason))
            seekPhase = SeekPhase.Idle
            session.discardBeforeUs.value = Long.MIN_VALUE
            session.landsBeforeTarget.value = false
            // Nothing was flushed to the new epoch, so the queues and decoders still carry the old
            // one. Released into the new epoch, every packet and frame was refused for ever (#200).
            requestedEpoch = previousEpoch
            releaseWorkers(session, previousEpoch)
            resolveSeekReplies(SeekResult.Rejected(reason))
            if (!playRequested && status != PlaybackStatus.Ended) setStatus(PlaybackStatus.Paused)
            return
        }
        // The seek goes on, so what the video lane kept belongs to an epoch about to be flushed. It
        // closes first, while its decoder is alive and on the decoder's own lane (#1009).
        closeVideoStash(session)
        // Only once every worker parked, so a seek refused above changed none of this, as Rejected
        // promises: the frame-step hold, the end of stream and the still image all stood (#788).
        if (request.redraw) {
            // The position the viewer sees stays where it is while the picture is decoded again.
            if (session.heldPositionUs == NO_POSITION) session.heldPositionUs = publishedPositionMicros.value
        } else {
            session.pictureHoldsPosition = false
            session.heldPositionUs = NO_POSITION
        }
        endOfStream.reset()
        resetStillImage()
        // A target in another run of the ordered edition: the session plays that run from here on,
        // with every lane parked, and the reads stop at its end (#501).
        if (targetRun != null && targetRun != session.run) moveToRun(session, targetRun)
        // After the quiesce, so an aborted seek keeps the recording, and before the container seek,
        // so no packet from the new position reaches the file.
        endRecording(session, reason = "a seek moved the playback position")
        // Every lane is parked, and the flush below aligns whatever picture plays (#527).
        restorePictureForSeek(session, target.micros)

        var attempt = 0
        var landed: Pts? = null
        // KeyframeThenRefine runs this loop in two phases: the first
        // lands and PRESENTS the keyframe at or before the target, which is the immediate
        // picture a seek-bar drag wants, and the second is an ordinary precise landing on the
        // exact frame. Every other mode has exactly one phase.
        var refining = false
        // True once the media refused the way back too, so playback goes on from where the reads stand.
        var staysPut = false
        while (true) {
            val phaseMode = when {
                refusal != null -> if (staysPut) SeekMode.Keyframe else SeekMode.Precise
                request.mode != SeekMode.KeyframeThenRefine -> request.mode
                refining -> SeekMode.Precise
                else -> SeekMode.Keyframe
            }
            // 3 is implicit and is the point of step 2: the scheduler is parked, so no frame of the old
            // epoch can reach the renderer from here on.
            val backoff = SeekTiming.OVERSHOOT_BACKOFF_US[attempt]
            // A backward landing aims one microsecond under the frame on screen, so the container
            // seek resolves to the keyframe before it even when that frame is itself a keyframe.
            val under = if (landsBefore) 1L else 0L
            val aim = Pts((target.micros - backoff - under).coerceAtLeast(0L))

            // 4
            flushDecoders(session, epoch)
            // 5
            clearBuffers(session, epoch, keepLinesAroundUs = target.micros - subtitleDelay.inWholeMicroseconds)
            // A blocking native call, so it is bounded, and it gives way to a stop, a close and a
            // newer seek. A source that was cut is not a broken one: it reads again after its next
            // seek (#1152).
            val seek = boundedSourceCall(session.source, preemptible = true, givesWay) {
                if (!staysPut) session.source.seekToKeyframe(aim, keyframe)
            }
            if (seek.end == SourceCallEnd.Stopped || seek.end == SourceCallEnd.Cut) {
                val ahead = SeekTarget.Absolute(
                    target,
                    itemUs = session.timeline?.runs?.get(session.run)?.let { it.atUs + target.micros - it.startUs },
                )
                if (seekGaveWay(session, seek.end, ahead, back, epoch, returning)) return
            }
            val seekOutcome = seek.outcome
            val refused = seekOutcome.exceptionOrNull() as? UnsupportedOperationException
            if (refused != null) {
                if (session.isPictureFile) {
                    // Nothing more can be read of it, and its picture is on the screen (#1796).
                    session.video?.moveClock(target)
                    releaseWorkers(session, epoch)
                    keepPicture(session, request, target)
                    return
                }
                if (refusal == null) {
                    refusal = refused
                    target = origin
                    soundTarget = target
                    keyframe = KeyframeChoice.Before
                    landsBefore = false
                    refining = false
                    attempt = 0
                    if (session.run != runBefore) moveToRun(session, runBefore)
                } else {
                    staysPut = true
                }
                continue
            }
            seekOutcome.exceptionOrNull()?.let { failure ->
                // The source is poisoned mid-seek; nothing on it can be trusted again. Fail the
                // session typed instead of freezing the player, and answer every waiting caller.
                val reason = "the container seek did not complete: ${failure.message}"
                seekPhase = SeekPhase.Idle
                session.discardBeforeUs.value = Long.MIN_VALUE
                session.landsBeforeTarget.value = false
                if (renewSeekIfRefused(session, request)) return
                val error = networkLossOf(session, failure) ?: PlaybackError.SourceUnavailable(media?.uri ?: "", failure, reason)
                // A container that reads to seek fails here when the network is away, so this waits as a
                // failed read does, and the item opens again where the seek was going (#1121).
                val waiting = pendingSeek
                if (waiting == null) pendingSeek = request
                if (startReconnect(session, error)) return
                pendingSeek = waiting
                // Fail first, answer last: a caller resumed by the rejection must observe the
                // final Failed state, not a session halfway through its teardown.
                teardownSession()
                fail(error)
                resolveSeekReplies(SeekResult.Rejected(reason))
                return
            }

            session.owedSeek = null
            session.readsAway.value = null

            // 7
            seekPhase = if (phaseMode == SeekMode.Keyframe) SeekPhase.Filling else SeekPhase.Discarding
            // The exact target, not target minus tolerance: the public promise is "the first
            // frame at or after the target", and a 5 ms allowance under it showed pre-target
            // pictures and audio the promise says cannot appear. The tolerance
            // still exists where it belongs, in the overshoot judgment below.
            session.discardBeforeUs.value = when (phaseMode) {
                // A keyframe landing shows the keyframe, but never one from before the item (#456).
                SeekMode.Keyframe -> itemFloorUs(session)
                else -> target.micros
            }
            session.landsBeforeTarget.value = landsBefore && phaseMode != SeekMode.Keyframe
            // The sound of a redraw goes on from the position that stands, which can be seconds after
            // the picture that is read again (#1825).
            val soundFromUs = if (request.redraw) maxOf(session.heldPositionUs, target.micros) else target.micros
            if (request.redraw) session.audioSwitchDiscardBeforeUs.value = soundFromUs
            session.firstVideo.clear()
            session.firstDecodedVideo.clear()
            session.firstAudio.clear()
            // A ping from the flushed epoch must not satisfy this landing's first wait.
            do {
                val stale = session.landingArrived.tryReceive()
            } while (stale.isSuccess)
            // Before the feeder writes a sample of the new position (#467).
            startTurn(session, soundFromUs)
            releaseWorkers(session, epoch)
            landed = awaitLanding(session, epoch, soundTarget.takeUnless { staysPut }, givesWay)
            if (staysPut) break

            // A keyframe seek is documented to land at or before the target, and a container without an
            // index resolves it by byte position and can land after it. The first frame the decoder
            // produced is the evidence, so that is what is judged here.
            val decoded = session.firstDecodedVideo.of(epoch) ?: session.firstAudio.of(epoch)
            // A backward landing has overshot as soon as the first frame is not before the
            // target, because then there is no earlier frame to show. A keyframe chosen after the
            // target or nearest to it lands past the target on purpose, so it has no overshoot.
            val overshot = decoded != null && keyframe == KeyframeChoice.Before && if (landsBefore) {
                decoded.micros >= target.micros
            } else if (soundReachesTarget(session, epoch, soundTarget)) {
                false
            } else {
                decoded.micros > target.micros + SeekTiming.PRECISE_TOLERANCE_US
            }
            val laddered = attempt < SeekTiming.OVERSHOOT_BACKOFF_US.lastIndex && aim.micros > 0L
            if (!overshot || !laddered || preempted() || seekSuperseded()) {
                val keyframeShort = landed != null && landed.micros < target.micros
                // No refine when a newer request waits; the keyframe that already
                // presented is this seek's whole answer, and the newer target takes the pipeline.
                if (request.mode == SeekMode.KeyframeThenRefine && !refining && keyframeShort &&
                    !preempted() && !seekSuperseded()
                ) {
                    // The immediate picture: the keyframe presents NOW, before the refine pass
                    // pays its decode-forward. The mask keeps reporting the exact target
                    // throughout, so no observer mistakes the keyframe for the answer.
                    presentFirstFrame(session)
                    if (tracing) {
                        val now = clock.nanos()
                        KiteTrace.span("seek", "keyframe", phaseBegin, now, seekTraceArgs(target, landed))
                        phaseBegin = now
                    }
                    refining = true
                    picturesOut = true
                    attempt = 0
                    session.schedulerMode.value = SCHEDULER_IDLE
                    // The refine repeats the flush-clear-seek pass, so it needs the same
                    // quiescence; a refusal keeps the keyframe landing as the honest result.
                    if (!quiesceWorkers(session)) {
                        releaseWorkers(session, epoch)
                        break
                    }
                    continue
                }
                break
            }
            attempt++
            session.schedulerMode.value = SCHEDULER_IDLE
            // Same precondition as step 2: another flush pass may only run against parked
            // workers. If they cannot be parked, this attempt's landing stands as the result,
            // and the workers are released again so none stays parked behind the break.
            if (!quiesceWorkers(session)) {
                releaseWorkers(session, epoch)
                break
            }
        }

        // 8
        if (tracing) {
            val phase = when {
                refining -> "refine"
                request.mode == SeekMode.Precise -> "precise"
                else -> "keyframe"
            }
            KiteTrace.span("seek", phase, phaseBegin, clock.nanos(), seekTraceArgs(target, landed))
        }
        seekPhase = SeekPhase.Idle
        liftDiscard(session, epoch)
        session.linesWanted.value = true
        session.landsBeforeTarget.value = false
        lastSeekAtNanos = clock.nanos()
        lastSeekGaveWay = landed == null && seekSuperseded()
        if (landed != null && (lastSeekAtNanos - beganNanos).nanoseconds < COALESCE_WINDOW) seekTurnIsLong = false
        lastSeekTargetUs = target.micros
        lastSeekChoice = keyframe
        framesShownAtLastSeek = session.framesReleased(session.video)
        refusal?.let { failure ->
            if (landed == null && status != PlaybackStatus.Ended && !preempted() && !seekSuperseded()) {
                // The refusal cost the reader the rest of the file, so nothing is left to play.
                val reason = "the container seek did not complete: ${failure.message}"
                teardownSession()
                fail(PlaybackError.SourceUnavailable(media?.uri ?: "", failure, reason))
                resolveSeekReplies(SeekResult.Rejected(reason))
                return
            }
            goOnAfterRefusal(session, epoch, landed, target, soundTarget.takeUnless { staysPut }, failure)
            return
        }
        // No landing frame is a real answer, not a formality to paper over. It is legitimate in
        // exactly two shapes: the seek ran off the end of the stream (nothing left to decode), or
        // a later request preempted this one. Anything else means the pipeline produced nothing
        // within the deadline, and reporting SeekCompleted there was the fabricated success the
        // audit named. The caller gets a rejection and the completion event is not emitted.
        val endOfStreamLanding = session.selectedQueues().all { it.isEndOfStream } && session.decodersDrained()
        // A landing abandoned for a newer request is superseded, not rejected. The
        // newer seek runs on the next pass and its own landing is the position the caller wants.
        if (landed == null && seekSuperseded() && !preempted()) {
            if (request.mode == SeekMode.Precise && !landsBefore && !request.redraw) showNewestPicture(session, epoch)
            resolveSeekReplies(SeekResult.Superseded(epoch))
            return
        }
        // A backward step cut short by stop or close has no picture to report, and the target it
        // would report instead is the frame it was stepping away from.
        if (landed == null && landsBefore && preempted()) {
            resolveSeekReplies(SeekResult.Rejected("stop() or close() arrived before the backward step landed"))
            return
        }
        if (landed == null && !endOfStreamLanding && !preempted()) {
            resolveSeekReplies(
                SeekResult.Rejected("the source gave nothing for the seek target for $SEEK_DEADLINE"),
            )
            if (!playRequested && status != PlaybackStatus.Ended) setStatus(PlaybackStatus.Paused)
            return
        }
        if (request.redraw) {
            // The picture is back. Nothing about the position or the status moved, so nothing is
            // published, answered or announced (#438).
            if (landed != null) presentFirstFrame(session)
            joinLatePicture(session, epoch, soundTarget)
            // Whatever came of it, a capture that waited for this picture has its answer (#1132).
            session.video?.captureRequest?.getAndSet(null)?.completeExceptionally(
                IllegalStateException("the picture on screen could not be read again, so there is nothing to capture"),
            )
            return
        }
        publishedPositionMicros.value = (landed ?: target).micros
        val pictureJoins = joinLatePicture(session, epoch, soundTarget)
        // A backward step lands on a frame the clocks never reached, so the picture holds the
        // position there as it does after a forward step.
        session.pictureHoldsPosition = landsBefore && landed != null
        // The landing is the position now. Left set, the mask answers the target until the next
        // pass, and a caller reads the position as soon as the reply below completes.
        if (pendingSeek == null && seekMasksHandled()) maskedSeekTargetMicros.value = NO_SEEK_MASK
        // A landing that ran off the end of the stream has no frame to show by definition, so it
        // takes the silent form: warning there would fire on every seek to the end of a file.
        when {
            landed == null -> presentFirstFrame(session)
            // The sound plays on from the target, and the picture joins it when the decoder gets there,
            // so nothing holds the player until then (#1101).
            playRequested && (session.firstVideo.of(epoch) == null || pictureJoins) -> Unit
            else -> reportFirstFrame(session, "seek")
        }
        emitEvent(PlayerEvent.SeekCompleted(epoch, itemTime((landed ?: target).micros).microseconds))
        resolveSeekReplies(SeekResult.Applied(landed ?: target))
        // An applied seek is the one legal exit from Ended besides open and stop: the position
        // moved, so "playback reached the end" is no longer true. A landing that itself ran off
        // the end keeps Ended out of the play route, and the failure returns above keep Ended
        // untouched because a seek that moved nothing proved nothing.
        if (!playRequested) {
            setStatus(PlaybackStatus.Paused)
        } else if (status == PlaybackStatus.Ended && landed != null) {
            setStatus(PlaybackStatus.Buffering)
        }
    }

    /**
     * Ends a seek that the media refused (#1796): playback goes on from [landed], and the callers hear of
     * the refusal. An item that had ended, with nothing left after its [origin], stays ended.
     */
    private suspend fun goOnAfterRefusal(
        session: OpenSession,
        epoch: Generation,
        landed: Pts?,
        origin: Pts,
        soundTarget: Pts?,
        failure: Throwable,
    ) {
        val reason = failure.message ?: "the media refused the seek"
        warn(PlaybackWarning.CommandRefused("seek", reason))
        publishedPositionMicros.value = (landed ?: origin).micros
        val pictureJoins = joinLatePicture(session, epoch, soundTarget)
        if (pendingSeek == null && seekMasksHandled()) maskedSeekTargetMicros.value = NO_SEEK_MASK
        if (landed != null && (!playRequested || session.firstVideo.of(epoch) != null && !pictureJoins)) presentFirstFrame(session)
        val refused = UnsupportedOperationException(reason, failure)
        pendingSeekReplies.forEach { it.completeExceptionally(refused) }
        pendingSeekReplies.clear()
        if (landed == null && status == PlaybackStatus.Ended) return
        if (!playRequested) setStatus(PlaybackStatus.Paused) else if (status == PlaybackStatus.Ended) setStatus(PlaybackStatus.Buffering)
    }

    /**
     * Whether [request] only moves the time of a picture file whose picture is on the screen (#1796).
     * A picture that is turned on again, or that is drawn again for a new look, is read again.
     */
    private fun picksPlaceOfPicture(session: OpenSession, request: SeekRequest): Boolean =
        session.isPictureFile && !request.redraw && !session.videoParked.value && !session.videoWaitingForKeyframe.value &&
            session.framesOut(session.video) > 0

    /** A seek in a picture file: the picture and its decoder stay, and the five seconds count from the target. */
    private suspend fun seekInPicture(session: OpenSession, request: SeekRequest, origin: Pts) {
        val target = if (request.landing == SeekLanding.Before) origin else seekTargetOf(session, request, origin).first
        val unparked = unparkedWorkers(session, keep = true)
        if (unparked.isEmpty()) session.video?.moveClock(target)
        releaseWorkers(session, requestedEpoch)
        if (unparked.isEmpty()) {
            keepPicture(session, request, target)
        } else {
            val reason = "the ${unparked.joinToString()} did not park within $QUIESCE_DEADLINE; the seek was aborted"
            warn(PlaybackWarning.CommandRefused("seek", reason))
            resolveSeekReplies(SeekResult.Rejected(reason))
        }
    }

    /** Puts the item at [target] with the picture that is on the screen, for a seek that reads nothing. */
    private fun keepPicture(session: OpenSession, request: SeekRequest, target: Pts) {
        seekPhase = SeekPhase.Idle
        session.owedSeek = null
        session.discardBeforeUs.value = Long.MIN_VALUE
        session.landsBeforeTarget.value = false
        if (request.redraw) {
            session.video?.captureRequest?.getAndSet(null)?.completeExceptionally(
                IllegalStateException("the picture on screen could not be read again, so there is nothing to capture"),
            )
            return
        }
        endOfStream.reset()
        resetStillImage()
        stillImageShownNanos = (target.micros - session.originUs).coerceAtLeast(0L) * 1_000L
        session.pictureHoldsPosition = false
        session.heldPositionUs = NO_POSITION
        session.lastVideoPtsUs.value = target.micros
        publishedPositionMicros.value = target.micros
        // The markers and the timed events count from the target, as after any other seek.
        markerCursorUs = NO_POSITION
        timedCursorUs = NO_POSITION
        if (pendingSeek == null && seekMasksHandled()) maskedSeekTargetMicros.value = NO_SEEK_MASK
        emitEvent(PlayerEvent.SeekCompleted(requestedEpoch, itemTime(target.micros).microseconds))
        resolveSeekReplies(SeekResult.Applied(target))
        if (!playRequested) setStatus(PlaybackStatus.Paused) else if (status == PlaybackStatus.Ended) setStatus(PlaybackStatus.Buffering)
    }

    private suspend fun quiesceWorkers(session: OpenSession): Boolean = unparkedWorkers(session).isEmpty()

    /**
     * Parks every worker and returns the names of those that missed the deadline. With
     * [cutSlowRead], a demux read still waiting after [SEEK_READ_CUT_AFTER] is cut short, so a seek
     * does not wait for a slow network read (#713). With [keep], the video lane keeps the frame and
     * the packet it gave up, for a release into the same epoch. Without it, what the lane kept closes
     * here once the lane parked (#1009).
     */
    private suspend fun unparkedWorkers(
        session: OpenSession,
        cutSlowRead: Boolean = false,
        keep: Boolean = false,
    ): List<String> {
        // Every flag first, then every acknowledgement: the workers park in parallel, so the whole
        // pipeline costs one worker's residual nap rather than the sum of all of them.
        // One deadline for all of them, not one each (#712).
        // The two waits share the one deadline, and the cut comes between them.
        val first = quiesceAll(session.workers, if (cutSlowRead) SEEK_READ_CUT_AFTER else QUIESCE_DEADLINE, keep)
        val unparked = if (cutSlowRead && first.isNotEmpty()) {
            cutDemuxRead(session)
            quiesceAll(first, QUIESCE_DEADLINE - SEEK_READ_CUT_AFTER, keep)
        } else {
            first
        }.map { it.name }
        // A park without keep closes what the video lane kept, once that lane parked and before
        // anything changes. The lane may have parked again without running since a seek let it keep
        // that work (#1009).
        if (!keep && session.videoDecodeWorker?.name !in unparked) closeVideoStash(session)
        seekFlushCycles++
        return unparked
    }

    /**
     * Cuts the demux read in flight short, when the source can read again after a seek. The demux
     * lane then parks, and the seek moves the reads. A source that cannot recover is left alone,
     * because its cut would end the session.
     */
    private fun cutDemuxRead(session: OpenSession) {
        val demux = session.demuxWorker ?: return
        if (demux.isParked || demux.isFinished || session.stallWatch.stalledFor() == null) return
        if (!session.source.recoversFromCancel) return
        val _ = runCatching { session.source.cancelRead() }
    }

    /**
     * Flushes every decoder on the dispatcher that owns it.
     *
     * A decoding context belongs to one thread. The worker that owns it is parked, so nothing is using
     * it, and the flush runs on that worker's own dispatcher rather than on the actor's, which is what
     * keeps the confinement true.
     */
    private suspend fun flushDecoders(session: OpenSession, epoch: Generation) {
        session.videoDecoder?.let { decoder ->
            withContext(dispatchers.videoDecode) {
                try {
                    decoder.flush(epoch)
                } catch (failure: Throwable) {
                    // A cancellation the decoder threw while its lane runs is its failure (#589).
                    throwIfOwnCancellation(failure)
                    throw VideoDecoderRuntimeFailure("flush", failure)
                }
            }
        }
        session.audioDecoder?.let { decoder ->
            withContext(dispatchers.audioDecode) { decoder.flush(epoch) }
        }
    }

    /**
     * Closes the frame and the packet the video lane kept across a park, on the dispatcher that owns
     * its decoder (#1009). Call it only while the lane is parked, so nothing else touches the stash.
     */
    private suspend fun closeVideoStash(session: OpenSession) {
        if (session.videoStash.isEmpty) return
        withContext(dispatchers.videoDecode) { session.videoStash.close(session) }
    }

    /**
     * Empties everything read ahead of the position. With [keepLinesAroundUs], the target of a seek on
     * the cue timeline, the lines read around it stay: a container stores a line once, at its start,
     * so a line that began before the keyframe the reads go on from is not read again (#1387).
     */
    private suspend fun clearBuffers(session: OpenSession, epoch: Generation, keepLinesAroundUs: Long? = null) {
        session.allPacketQueues.forEach { it.flushTo(epoch) }
        // The ring and the queues no longer hold anything of a joined item, and the reads start
        // over, so a committed join commits again and a withdrawn one may be armed again (#456).
        if (!session.joinState.compareAndSet(JOIN_COMMITTED, JOIN_ARMED) &&
            session.joinState.compareAndSet(JOIN_WITHDRAWN, JOIN_NONE)
        ) {
            session.joinAtUs.value = NO_CLIP_END
        }
        session.readsEndedAtUs.value = NO_CLIP_END
        armJoin(session)
        session.lastSwitchCachePrunePositionUs = Long.MIN_VALUE
        // A retained subtitle packet belongs to the flushed position and is owned here alone.
        session.pendingSubtitlePacket?.close()
        session.pendingSubtitlePacket = null
        session.subtitleDecoderMayHaveOutput = false
        session.subtitleDrained = false
        session.subtitleDrainRefusals = 0
        session.lastSubtitlePruneCutoffUs = Long.MIN_VALUE
        // The pure selector makes seek reconstruction trivial: clear, re-decode from the landing
        // point, and the next pass's activeAt IS the rebuilt state, in either direction.
        session.keptLineStarts.clear()
        if (keepLinesAroundUs == null) {
            session.linesReadFromUs = NO_POSITION
        } else if (session.linesReadFromUs != NO_POSITION) {
            val droppedToUs = maxOf(session.linesDroppedToUs, currentPosition().micros - CUE_PRUNE_BEHIND_MICROS, keepLinesAroundUs - CUE_PRUNE_BEHIND_MICROS)
            session.linesDroppedToUs = droppedToUs
            session.linesReadFromUs = maxOf(session.linesReadFromUs, droppedToUs)
            session.linesReadToUs = minOf(session.linesReadToUs, keepLinesAroundUs + LINES_KEPT_AHEAD_MICROS)
        }
        for ((index, cache) in session.subtitleCueCaches) {
            if (keepLinesAroundUs == null) {
                cache.clear()
                continue
            }
            cache.retainAll { cue ->
                // A line with no end yet ends at the next one, which these reads may never meet.
                cue.endMicros != io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.OPEN_END &&
                    cue.endMicros >= keepLinesAroundUs - CUE_PRUNE_BEHIND_MICROS &&
                    cue.startMicros <= keepLinesAroundUs + LINES_KEPT_AHEAD_MICROS
            }
            if (cache.isNotEmpty()) session.keptLineStarts[index] = cache.mapTo(HashSet()) { it.startMicros }
        }
        session.subtitleCues = session.subtitleStream
            ?.let { stream -> session.subtitleCueCaches.getValue(stream.index) }
            ?: mutableListOf()
        // External cues are position-independent facts about the file beside the media: a flush
        // that empties the table must put them back, or every seek silences them.
        selectedExternalSubtitle
            ?.let { id -> externalSubtitleTracks.firstOrNull { it.id == id } }
            ?.cues
            ?.let { session.subtitleCues.addAll(externalCuesIn(session, it)) }
        session.publishedCueKey = null
        session.subtitleDecoder?.flush(epoch)
        // The typesetter keeps its events through a seek as well: it drops one that arrives again, by
        // its ReadOrder (#1387).
        session.typeset?.let { lane ->
            if (keepLinesAroundUs == null) lane.stage(TypesetOp.Clear)
            lane.lastRequestMillis = Long.MIN_VALUE
        }
        // The secondary lane's mirror of everything above.
        session.pendingSubtitle2Packet?.close()
        session.pendingSubtitle2Packet = null
        session.subtitle2DecoderMayHaveOutput = false
        session.subtitle2Drained = false
        session.subtitle2DrainRefusals = 0
        session.lastSubtitle2PruneCutoffUs = Long.MIN_VALUE
        session.subtitle2Cues = when {
            session.subtitle2Stream != null ->
                session.subtitleCueCaches.getValue(session.subtitle2Stream!!.index)
            selectedExternalSubtitle2 != null ->
                externalSubtitleTracks.firstOrNull { it.id == selectedExternalSubtitle2 }
                    ?.cues?.let { externalCuesIn(session, it) } ?: mutableListOf()
            else -> mutableListOf()
        }
        session.subtitle2Decoder?.flush(epoch)
        while (true) {
            val buffer = session.decodedAudio.tryReceive().getOrNull() ?: break
            buffer.close()
            session.audioInFlight.decrementAndGet()
        }
        // A seek away from the end makes the stream un-ended, so the token and the feeder's answer
        // both go back. Left set, the next arrival at the end would read a stale "already flushed"
        // and skip the tail it was supposed to push.
        session.audioEosRequested.value = false
        session.audioTailFlushed.value = false
        session.padSoundToUs.value = Long.MIN_VALUE
        session.soundPaddedToUs.value = Long.MIN_VALUE
        session.audioSwitchDiscardBeforeUs.value = Long.MIN_VALUE
        session.pictureSwitchDiscardBeforeUs.value = Long.MIN_VALUE
        session.latePictureTargetUs.value = Long.MIN_VALUE
        session.pictureJoinsLate.value = false
        // A seek owns the position, so a take-back's resume gives way to it (#467).
        session.resumeAfterTakeBackUs = NO_POSITION
        endOfStream.tailRequestedNanos = 0
        endOfStream.tailAbandoned = false
        session.video?.flush(epoch)
        // The scheduler is the only writer of this reading, and it is parked, so clearing it here is the
        // same discipline as flushing a decoder on its owning worker. It has to be cleared: a position
        // measured at the place the viewer just left must not be reported as the place they arrived at.
        session.lastVideoPtsUs.value = NO_POSITION
        // Stops the device again, harmlessly, and then clears the ring: the callback is already out, and
        // the ring's own contract requires exactly that before its counters are written.
        session.audio?.flush(epoch)
        tapsDiscontinuous()
    }

    private fun releaseWorkers(session: OpenSession, epoch: Generation) {
        session.workers.forEach { it.release(epoch) }
    }

    /**
     * Ends the discard of a landed seek. When the sound answered it, the decoder may still be
     * between the keyframe and the target, so the pictures keep the limit until one reaches it (#1101).
     * When the picture answered it, the sound keeps the limit in the same way (#1275).
     */
    private fun liftDiscard(session: OpenSession, epoch: Generation) {
        val limitUs = session.discardBeforeUs.value
        if (session.firstVideo.of(epoch) == null && session.pictureComes) session.latePictureTargetUs.value = limitUs
        if (session.firstAudio.of(epoch) == null && session.audioLane != null && limitUs != Long.MIN_VALUE) {
            session.audioSwitchDiscardBeforeUs.value = maxOf(session.audioSwitchDiscardBeforeUs.value, limitUs)
        }
        session.discardBeforeUs.value = Long.MIN_VALUE
    }

    /**
     * Shows the next picture the decoder gives on its way to the target of a precise seek that gave way
     * (#1854), so a drag through a film with far keyframes does not stand still.
     */
    private suspend fun showNewestPicture(session: OpenSession, epoch: Generation) {
        if (session.firstDecodedVideo.of(epoch) == null) return
        session.latePictureTargetUs.value = itemFloorUs(session)
        presentFirstFrame(session, NEWEST_PICTURE_WAIT)
    }

    /**
     * Waits for the first timestamp of the new epoch, which is where the seek actually landed.
     *
     * libavformat does not report it, so it is discovered from the pipeline: the worker that delivers
     * the first frame or buffer of the epoch records its timestamp. Bounded, and preemptible.
     */
    private suspend fun awaitLanding(session: OpenSession, epoch: Generation, target: Pts?, givesWay: () -> Boolean): Pts? {
        val startedAt = clock.nanos()
        // Counted from the last packet read or picture decoded: a slow link needs a long time for the
        // run-up of a far keyframe, and a seek that still receives data goes on (#1128).
        var deadline = startedAt + SEEK_DEADLINE.inWholeNanoseconds
        var progress = -1L
        // A decoder that works its way to the target gives pictures all along, and each of them starts
        // the grace again; only one that gives nothing leaves the answer to the sound (#1101).
        var videoGrace = startedAt + LANDING_GRACE.inWholeNanoseconds
        var decoded = session.decodedVideoFrames.value
        // A backward landing is a picture before the target, and the sound only starts at the
        // target, so the sound can never answer one, however long the decoder takes.
        val pictureOnly = session.landsBeforeTarget.value
        fun answer(video: Pts?, audio: Pts?): Pts? =
            if (pictureOnly) video else soundBeforePicture(session, epoch, target) ?: video ?: audio
        // Set once a picture has come that is late enough for sound to play before it (#1830).
        var soundGrace: Long? = null
        while (clock.nanos() < deadline) {
            session.firstWorkerOutcome.value?.cause?.let { throw it }
            val video = session.firstVideo.of(epoch)
            val audio = session.firstAudio.of(epoch)
            if (video != null) {
                val decodedFirst = session.firstDecodedVideo.of(epoch)
                val late = !pictureOnly && target != null && audio == null && session.audioLane != null &&
                    decodedFirst != null && decodedFirst.micros - target.micros > LATE_PICTURE_US
                val until = soundGrace ?: (clock.nanos() + LANDING_GRACE.inWholeNanoseconds).also { soundGrace = it }
                if (!late || clock.nanos() > until) return answer(video, audio)
            }
            // Video is the better answer when there is video, because it is the only side the precise
            // discard filters, so its first frame is the position that was asked for. Waiting for ever on
            // it is not: a stream whose pictures stopped arriving still has a position, and the sound
            // knows it.
            val progressNow = session.packetsRead.value + session.decodedVideoFrames.value
            if (progressNow != progress) {
                progress = progressNow
                deadline = clock.nanos() + SEEK_DEADLINE.inWholeNanoseconds
            }
            if (session.decodedVideoFrames.value != decoded) {
                decoded = session.decodedVideoFrames.value
                videoGrace = clock.nanos() + LANDING_GRACE.inWholeNanoseconds
            }
            if (!pictureOnly && audio != null &&
                (!session.pictureComes || session.pictureIsOver() || clock.nanos() > videoGrace)
            ) {
                return audio
            }
            if (session.selectedQueues().all { it.isEndOfStream } && session.decodersDrained()) return answer(video, audio)
            // No sound comes before the actor has replaced the decoder, which waits for this seek (#1139).
            if (session.videoStream == null && session.brokenSound.value != null) return answer(video, audio)
            if (preempted()) return answer(video, audio)
            // A newer request ends this wait too. Sound without its picture is no landing then: the
            // caller would wait on for the picture (#1854).
            if (givesWay()) return if (video == null && session.pictureComes) null else answer(video, audio)
            // Woken by the worker that records the landing; the poll stays only as the bound for
            // every condition above that has no ping of its own.
            withTimeoutOrNull(SEEK_POLL) { session.landingArrived.receive() }
        }
        return answer(session.firstVideo.of(epoch), session.firstAudio.of(epoch))
    }

    /**
     * Where the sound starts when it plays well before the first picture there is at or after
     * [target] (#1830). A usual film's first picture stands a few milliseconds after its sound, and
     * the picture is the landing there. Null then, for no [target], and where the picture leads.
     */
    private fun soundBeforePicture(session: OpenSession, epoch: Generation, target: Pts?): Pts? {
        if (target == null || masterClockKind(session) != MasterClock.Audio) return null
        val picture = session.firstDecodedVideo.of(epoch) ?: return null
        val sound = session.firstAudio.of(epoch) ?: return null
        if (picture.micros - maxOf(sound.micros, target.micros) <= LATE_PICTURE_US) return null
        // Sound cut at the target starts on a whole sample, a few microseconds before it.
        return if (target.micros - sound.micros in 0 until 1_000) target else sound
    }

    private fun soundReachesTarget(session: OpenSession, epoch: Generation, target: Pts?): Boolean {
        val sound = soundBeforePicture(session, epoch, target) ?: return false
        return target != null && sound.micros <= target.micros + LATE_PICTURE_US
    }

    /**
     * After a landing whose sound plays before the first picture: the position is where the sound
     * starts, and the picture waits for its own time (#1830). False for every other landing.
     */
    private fun joinLatePicture(session: OpenSession, epoch: Generation, target: Pts?): Boolean {
        val sound = soundBeforePicture(session, epoch, target) ?: return false
        session.heldPositionUs = sound.micros
        session.pictureJoinsLate.value = true
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // Stop, close and failure.
    // ---------------------------------------------------------------------------------------------

    private suspend fun runStop() {
        interstitialStopped()
        sessionOwner = null
        endReconnect()
        cancelAudioAcquisitions { IllegalStateException("stop() ended the audio file's open before it finished") }
        listedSubtitleReads?.cancel()
        cancelSubtitleAcquisitions { IllegalStateException("stop() ended the subtitle file's load before it finished") }
        playRequested = false
        pendingVideoRecovery = null
        pendingSeek = null
        discardPendingSelections("stop() tore the session down before the selection could be applied")
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        // The caller's own end, so it warns nothing. The teardown below would warn.
        session?.let { endRecording(it, reason = null) }
        teardownSession()
        media = null
        tracks = Tracks.Empty
        externalSubtitleTracks = emptyList()
        selectedExternalSubtitle = null
        pendingExternalSubtitle = null
        endOfStream.reset()
        seekPhase = SeekPhase.Idle
        // Idle publishes Idle's numbers: a position and progress left over from the stopped
        // session would describe media that no longer exists.
        maskedSeekTargetMicros.value = NO_SEEK_MASK
        publishedPositionMicros.value = 0L
        progressState.value = Progress(position = Duration.ZERO, bufferedAhead = Duration.ZERO)
        setStatus(PlaybackStatus.Idle)
        publishSnapshot()
        clearRendererPicture()
        // The stats too, and off the interval: the totals stay (they belong to the player, and the
        // stopped session was retired into them), while every gauge falls to its empty value
        // because there is no session to measure. Waiting for the next interval left a stopped
        // player reporting the queue depths of media it no longer holds.
        publishProgressAndStats(force = true)
    }

    private suspend fun runClose(reply: CompletableDeferred<Unit>) {
        if (closed) {
            return
        }
        closed = true
        interstitialStopped(quiet = true)
        playRequested = false
        pendingVideoRecovery = null
        pendingSeek = null
        endReconnect()
        cancelAudioAcquisitions { IllegalStateException("close() ended the audio file's open before it finished") }
        joiningAudio.forEach { it.reply.completeExceptionally(IllegalStateException("close() ended the player before the audio file was added")) }
        joiningAudio.clear()
        listedSubtitleReads?.cancel()
        cancelSubtitleAcquisitions { IllegalStateException("close() ended the subtitle file's load before it finished") }
        // Nothing here may block before the release below starts, because the close deadline is
        // the release's: finishing a recording, releasing the preload and waiting for preload
        // builds still unwinding all run inside it. Each used to run on the actor first, outside
        // any deadline, and the builds each had a deadline of their own (#473).
        val preload = takePreloadForClose()
        // The sessions come off the actor FIRST, so that everything below is about a graph nothing
        // else can reach, and the release can then run somewhere this coroutine is able to stop
        // waiting for. The close is the caller's own end of a recording, so it warns nothing.
        val detached = detachSession(quietRecordingEnd = true)
        forgetItemMedia()
        // What close promises: the renderer's events stop reaching this player, which a renderer
        // that outlives it, as a Compose screen's does, otherwise kept reachable with everything
        // the closed player held, its parsed subtitles among them (#602).
        looseWork.cancel()
        rendererEventsJob?.cancel()
        rendererEventsJob = null
        val screen = pendingRenderer
        pendingRenderer = null
        externalSubtitleTracks = emptyList()
        val release = ClosingGraph(
            // The current item first: after a handoff the next item owns the audio device and the
            // ring the current one's clock reads, so the next item must be released after it.
            sessions = listOfNotNull(detached, preload.session),
            preloadBuild = preload.finishedBuild,
            // A build still unwinding runs on the dispatchers the finalizer closes.
            unwinding = retiringBuilds.toList() + listOfNotNull(preload.runningBuild),
        )
        retiringBuilds.clear()
        // A zero budget is used by tests to force the compromised-runtime result. It must not prevent
        // teardown from starting: a missed deadline changes the report, never resource ownership.
        val outcome = when {
            // First, and before the "nothing to release" case: a zero budget is the test override
            // that forces the compromised report deterministically, and it must do that whether or
            // not a session was open.
            closeDeadline <= Duration.ZERO -> {
                release.sessions.forEach { releaseReporting(it) }
                ReleaseOutcome.Overran
            }
            // A release of an earlier teardown is still running past its deadline (#590): this
            // close cannot prove anything finished, whatever it releases itself.
            teardownWedged.value -> {
                if (!release.isEmpty) awaitRelease(release)
                ReleaseOutcome.Overran
            }
            release.isEmpty -> ReleaseOutcome.Released
            else -> awaitRelease(release)
        }
        settleOutstandingForClose()
        // Nothing presents any more, so the last picture leaves the screen, as after a stop: a view
        // that stays on the page showed it like a video that froze (#1500). A renderer that throws
        // here has no player left to be reported to.
        val _ = runCatching { screen?.clearPicture() }
        val failure = when (outcome) {
            ReleaseOutcome.Released -> null
            ReleaseOutcome.Overran -> PlaybackException(
                PlaybackError.RuntimeCompromised(
                    if (teardownWedged.value) {
                        "teardown did not finish within $closeDeadline and is STILL RUNNING, so the " +
                            "playback threads were left alive rather than closed under it; a native " +
                            "call that has wedged cannot be killed from inside the process, so a caller " +
                            "that needs those threads back has to terminate the process"
                    } else {
                        "teardown did not finish within $closeDeadline, so a worker may still hold resources"
                    },
                ),
            )
            // A release that ended by throwing finished, and finishing is not releasing (#472).
            is ReleaseOutcome.Failed -> PlaybackException(
                PlaybackError.RuntimeCompromised(
                    "the session release stopped part way${causeDetail(outcome.cause)}, so a resource " +
                        "it had not reached may still be held",
                ),
            )
        }
        terminalCloseOutcome.compareAndSet(
            expect = null,
            update = TerminalCloseOutcome(reply = reply, failure = failure),
        )
        terminated = true
    }

    /**
     * Releases [graph] on a lifetime of its own and waits at most [closeDeadline] for it. That is
     * the close's one deadline: nothing before this call blocks, so a recording whose file is
     * still being written, a preload or a build still unwinding cannot hold a close past it (#473).
     *
     * The deadline used to wrap [teardownSession] directly, whose whole body is `NonCancellable`,
     * so it could never fire: a native close that wedged kept `closeAndAwait` suspended for ever
     * and the documented compromised-runtime report was unreachable. The release
     * is not abandoned, because abandoning it would leak the graph outright; what changes is that
     * the actor stops WAITING for it and reports the truth.
     *
     * @return how the release ended: inside the deadline cleanly, inside it by throwing, or not
     *         inside it at all.
     */
    private suspend fun awaitRelease(graph: ClosingGraph): ReleaseOutcome {
        var thrown: Throwable? = null
        // Parentless, so cancelling anything cannot abandon the graph half released, and on the
        // release lane, which is the one lane the actor is not standing on.
        val release = GlobalScope.launch(
            context = dispatchers.release + CoroutineName("kiteplayer-session-release"),
        ) {
            // Every session is released even when an earlier one threw; the first throw is the report.
            val built = graph.preloadBuild?.let { build -> runCatching { build.await() }.getOrNull()?.getOrNull()?.session }
            for (session in graph.sessions + listOfNotNull(built)) {
                releaseReporting(session)?.let { if (thrown == null) thrown = it }
            }
            for (build in graph.unwinding) { val _ = runCatching { build.join() } }
        }
        if (withTimeoutOrNull(closeDeadline) { release.join() } != null) {
            return thrown?.let { ReleaseOutcome.Failed(it) } ?: ReleaseOutcome.Released
        }
        // Still running. The dispatchers it is standing on must NOT be closed under it, so the
        // finalizer is told to leave them alone: leaked threads are recoverable by ending the
        // process, and closing a dispatcher a wedged native call is running on is not.
        teardownWedged.value = true
        return ReleaseOutcome.Overran
    }

    /**
     * Releases [detached] and returns what it threw, after warning about it. The release job has
     * no parent to report to, so a throw out of it would be an unhandled failure. warn() is
     * fence-locked and safe from any thread.
     */
    private suspend fun releaseReporting(detached: OpenSession): Throwable? = try {
        releaseSession(detached)
        null
    } catch (thrown: Throwable) {
        warn(PlaybackWarning.ResourcesNotReleased("the session release failed${causeDetail(thrown)}"))
        thrown
    }

    /**
     * Everything a close releases under its one deadline: the sessions it detached, the preload's
     * finished build whose session nobody adopted, and the cancelled builds still unwinding.
     */
    private class ClosingGraph(
        val sessions: List<OpenSession>,
        val preloadBuild: Deferred<Result<PreparedNext>>?,
        val unwinding: List<Job>,
    ) {
        val isEmpty: Boolean get() = sessions.isEmpty() && preloadBuild == null && unwinding.isEmpty()
    }

    /** What [takePreloadForClose] took: a session to release, a finished build to read one from, or a build to wait for. */
    private class ClosingPreload(
        val session: OpenSession? = null,
        val finishedBuild: Deferred<Result<PreparedNext>>? = null,
        val runningBuild: Job? = null,
    )

    /**
     * Takes the preload off the actor for a close, without releasing anything, so the close's
     * release does that under its deadline (#473). A handoff needs no taking back: the current
     * item no longer owns the audio, so it is released first and the next item, which owns it,
     * after it.
     */
    private fun takePreloadForClose(): ClosingPreload {
        val next = pendingNext ?: return ClosingPreload()
        pendingNext = null
        snapshotDirty = true
        next.build.warnings.discard()
        val prepared = next.prepared
        return when {
            prepared != null -> ClosingPreload(session = prepared.session)
            // A build the player's own cancellation stopped released what it opened, and awaiting
            // it would throw into the teardown.
            next.job.isCompleted -> ClosingPreload(finishedBuild = next.job.takeUnless { it.isCancelled })
            // Still opening: its own rollback releases what it opened, and the close waits for it.
            else -> {
                next.job.cancel()
                ClosingPreload(runningBuild = next.job)
            }
        }
    }

    /** How the release of a detached session ended, which decides what close reports. */
    private sealed interface ReleaseOutcome {
        /** It returned inside the deadline. A step that refused was warned about and the rest ran. */
        data object Released : ReleaseOutcome

        /** It threw inside the deadline, so the steps after the throw never ran. */
        class Failed(val cause: Throwable) : ReleaseOutcome

        /** It was still running at the deadline. */
        data object Overran : ReleaseOutcome
    }

    /** Set when a release outlived its deadline, so the finalizer leaves its dispatchers alone. */
    private val teardownWedged = atomic(false)

    /** Completes every command that close prevents from running, once, from the actor thread. */
    private fun settleOutstandingForClose() {
        pendingVideoRecovery = null
        discardPendingSelections("the player was closed before the selection could be applied")
        endDeviceChange(IllegalStateException("the player was closed before setAudioOutputDevice could finish"))
        pendingSeek = null
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
        commands.close()
        while (true) {
            val taken = heldCommands.removeFirstOrNull() ?: commands.tryReceive().getOrNull() ?: break
            val pending = fromMailbox(taken) ?: continue
            if (pending !is CoreCommand.Close) {
                pending.fail(IllegalStateException("the player was closed before ${pending.name} could run"))
            }
        }
        // And every setting left in a slot whose token the drain did not meet: one put there after
        // its kind's token was taken, as close raced it, would otherwise wait for ever (#790).
        val stranded = kotlinx.atomicfu.locks.synchronized(latestLock) {
            latestSettings.values.toList().also { latestSettings.clear() }
        }
        for (setting in stranded) {
            setting.answerReplacedWithThis()
            setting.fail(IllegalStateException("the player was closed before ${setting.name} could run"))
        }
    }

    private fun compromisedClose(detail: String): PlaybackException =
        PlaybackException(PlaybackError.RuntimeCompromised(detail))

    /**
     * Releases the actor's owned dispatchers only after its coroutine has returned.
     *
     * [GlobalScope] is deliberate here: this one-shot finalizer must have no caller, actor or worker job
     * as its parent, and [Dispatchers.Default] is not one of the six dispatchers it is about to close.
     * The returned deferred retains any scheduling failure so the completion hook can turn it into the
     * same typed terminal result instead of reporting an uncaught coroutine failure.
     */
    private fun launchCloseFinalizer(actorCause: Throwable?) {
        val outcome = terminalCloseOutcome.value
        if (outcome == null) {
            // An actor that dies before Close still leaves a terminal object. Transfer ownership here,
            // reject future commands immediately, and resolve everything the dead actor left behind.
            closedNow.compareAndSet(expect = false, update = true)
            settleOutstandingForClose()
        }
        var reportedFailure = when {
            outcome != null -> outcome.failure
            actorCause != null -> compromisedClose(
                "the session actor failed before terminal close settled${causeDetail(actorCause)}",
            )
            else -> compromisedClose("the session actor completed before terminal close settled")
        }
        val reply = outcome?.reply ?: terminalCloseResult
        val finalizer = GlobalScope.async(
            context = Dispatchers.Default + CoroutineName("kiteplayer-close-finalizer"),
        ) {
            try {
                // Never under a release that is still running: those threads ARE the dispatchers,
                // and closing one out from under a wedged native call turns a leak into a crash
                // The compromised report already names the leak.
                if (closeDispatchers && !teardownWedged.value) dispatchers.close()
            } catch (failure: Throwable) {
                reportedFailure = compromisedClose(
                    "the owned playback dispatchers did not close${causeDetail(failure)}",
                )
            }
            outputHold.value?.let(::giveBack)
            val terminalFailure = reportedFailure
            publishTerminalCloseState(terminalFailure)
            if (terminalFailure != null) {
                reply.completeExceptionally(terminalFailure)
            } else {
                reply.complete(Unit)
            }
        }
        finalizer.invokeOnCompletion { cause ->
            if (cause != null) {
                val failure = compromisedClose(
                    "the independent close finalizer failed${causeDetail(cause)}",
                )
                val _ = runCatching { publishTerminalCloseState(failure) }
                reply.completeExceptionally(failure)
            }
        }
    }

    /** Publishes the one terminal state after actor ownership ended and dispatcher shutdown resolved. */
    private fun publishTerminalCloseState(failure: PlaybackException?) {
        val error = failure?.error
        if (error != null) {
            lastError = error
            emitEvent(PlayerEvent.Failed(error))
        }
        if (status != PlaybackStatus.Idle) {
            recordTransition(status, PlaybackStatus.Idle)
            status = PlaybackStatus.Idle
        }
        // Terminal close leaves nothing of the closed media behind: a snapshot still naming the
        // media, its tracks or its position would describe a session that no longer exists.
        media = null
        tracks = Tracks.Empty
        maskedSeekTargetMicros.value = NO_SEEK_MASK
        publishedPositionMicros.value = 0L
        progressState.value = Progress(position = Duration.ZERO, bufferedAhead = Duration.ZERO)
        // The totals survive the close because they belong to the player and every session was
        // retired into them; every gauge is at its empty value because nothing is measurable any
        // more. Built by hand rather than through publishProgressAndStats for the reason below:
        // nothing here may consult the clock.
        statsState.value = PlaybackStats(
            decodedVideoFrames = retiredDecodedVideo,
            submittedFrames = retiredSubmitted,
            headlessFrames = retiredHeadless,
            droppedFramesLate = retiredDroppedLate,
            droppedFramesDecode = retiredDroppedDecode,
            refusedFrames = retiredRefused,
            damagedVideoInputs = retiredDamagedVideo,
            damagedAudioInputs = retiredDamagedAudio,
            repeatedFrames = retiredRepeated,
            audioUnderruns = retiredUnderruns,
            audioLimitedFrames = retiredLimited,
            droppedEvents = droppedEvents.value,
            rebuffers = rebuffers,
            syncMode = config.syncMode,
        )
        // No worker is asked and no clock is read: with no session, the projection holds only what
        // the player itself owns, so every setting keeps its value (#1225).
        snapshotState.value = projectSnapshot()
    }

    /**
     * Takes the session off the actor and folds its counters into the player's totals.
     *
     * Split from [releaseSession] for two reasons. Terminal close has to be able to BOUND its wait
     * for the release half, and it can only do that once the session is unreachable, which is this
     * line. And the counters must be retired at exactly this moment, because after
     * it nothing can read them again and their totals would otherwise fall back to the next
     * session's zero.
     */
    private fun detachSession(forHandoff: Boolean = false, quietRecordingEnd: Boolean = false): OpenSession? {
        val detached = session ?: return null
        session = null
        // Every path that retires a session comes through here: the next queue item, a video track
        // switch, a failure. None of them is an end the caller asked for, except a close. The
        // recording itself ends in the release: finishing its file waits for the demux worker's
        // write and then writes the trailer, and nothing that can block may run on the actor
        // before a close starts counting its deadline (#473).
        if (quietRecordingEnd) detached.recordingEnd = null
        // An armed capture waits for a frame that this session will never present (#197).
        detached.video?.captureRequest?.getAndSet(null)?.completeExceptionally(
            IllegalStateException("the media was closed before captureFrame got a frame"),
        )
        // The retiring worker keeps its old identity even if its final callback is still running.
        // A gapless swap marks the discontinuity for the incoming item itself.
        if (!forHandoff) tapsDiscontinuous(active = null)
        // No session, no cues. A stop or a close that left the last line published would have an
        // application drawing subtitles over nothing.
        cuesState.value = emptyList()
        retireCounters(detached)
        return detached
    }

    /**
     * Tears the session down in the reverse of the order it was built in.
     *
     * Workers first, so nothing is using a decoder when it closes, and each decoder on the dispatcher
     * that owned it. [rebuilds] is true when the same item opens again next. Everything is attempted even when something throws, because one backend refusing to
     * close is not a reason to leak the rest.
     */
    private suspend fun teardownSession(rebuilds: Boolean = false) {
        // The same item opens again, so what an application shows of its events stays up (#1199).
        if (rebuilds) {
            coldEntryDue = null
            timedCursorUs = NO_POSITION
            timedCursorEpoch = null
        } else {
            forgetItemMedia()
        }
        dropPending(null)
        releaseWithinDeadline(detachSession() ?: return)
    }

    /** Lets go of the item's cover picture and its timed events, which nothing open owns any more. */
    private fun forgetItemMedia() {
        coverArtState.value = null
        forgetTimedEvents()
    }

    /**
     * Releases [detached] on the release lane and waits at most [closeDeadline] for it, as close
     * releases its own (#590). Every other teardown, a stop's, a failed worker's, a rebuild's or a
     * gapless handoff's (#992), used to release inline on the actor with no deadline, so a device
     * stop that never returned kept the actor from its mailbox and a later close waited for ever. Past the deadline the
     * runtime is marked wedged and the actor goes on: the release keeps running, and a close
     * reports the compromised runtime at once. Once wedged, a later release is started and not
     * waited for, since it queues behind the one that wedged. A release that throws inside the
     * deadline throws here, as it did inline.
     */
    private suspend fun releaseWithinDeadline(detached: OpenSession) {
        // A zero budget is the tests' override that forces a compromised close, not a stop's.
        if (closeDeadline <= Duration.ZERO) {
            releaseSession(detached)
            return
        }
        var thrown: Throwable? = null
        val release = GlobalScope.launch(context = dispatchers.release + CoroutineName("kiteplayer-session-release")) {
            thrown = try {
                releaseSession(detached)
                null
            } catch (failure: Throwable) {
                failure
            }
        }
        if (teardownWedged.value) return
        if (withTimeoutOrNull(closeDeadline) { release.join() } == null) {
            teardownWedged.value = true
            warn(
                PlaybackWarning.ResourcesNotReleased(
                    "a session release did not finish within $closeDeadline and is still running",
                ),
            )
            return
        }
        thrown?.let { throw it }
    }

    /**
     * Ends the recording that [session]'s source makes, if one runs. A null [reason] is an end the
     * caller asked for and warns nothing. A file that cannot be finished warns in every case.
     */
    private fun endRecording(session: OpenSession, reason: String?) {
        val recorder = session.source as? RecordingCapable ?: return
        val path = recorder.recordingPath ?: return
        val failure = try {
            recorder.stopRecording()
            null
        } catch (failure: Exception) {
            failure
        }
        val why = failure?.let { "the file could not be finished: ${it.message ?: it::class.simpleName}" }
            ?: reason
            ?: return
        warn(PlaybackWarning.RecordingStopped(path, why))
    }

    /**
     * Traces the time from now until [reply] completes, when a trace sink is installed. [args] is
     * built only then.
     */
    private inline fun traceUntilReplied(
        reply: CompletableDeferred<*>,
        category: String,
        name: String,
        args: () -> Map<String, String>,
    ) {
        if (!KiteTrace.enabled) return
        val begin = clock.nanos()
        val fixed = args()
        reply.invokeOnCompletion { cause ->
            KiteTrace.span(category, name, begin, clock.nanos(), fixed + ("outcome" to if (cause == null) "done" else "failed"))
        }
    }

    private fun seekTraceArgs(target: Pts, landed: Pts?): Map<String, String> =
        mapOf("target" to target.micros.toString(), "landed" to (landed?.micros?.toString() ?: "none"))

    /** Folds one finished session's counters into the player's totals. Once per session, exactly. */
    private fun retireCounters(session: OpenSession) {
        retiredDecodedVideo += session.decodedVideoFrames.value
        retiredSubmitted += session.renderer.submittedFrames
        retiredHeadless += session.renderer.headlessFrames
        retiredDroppedLate += session.video?.droppedFrames ?: 0
        retiredDroppedDecode += session.droppedVideoBeforeDecode.value
        retiredRefused += session.video?.refusedFrames ?: 0
        retiredRepeated += session.video?.repeatedFrames ?: 0
        if (session.ownsAudio) retiredUnderruns += session.audio?.underruns ?: 0
        if (session.ownsAudio) retiredLimited += session.audio?.limitedFrames ?: 0
        retiredIoBytes += ioBytesOf(session)
        retiredDamagedVideo += session.damagedVideo.read(session.videoDecoder?.damagedInputs, session.videoDecoder)
        retiredDamagedAudio += session.damagedAudio.read(session.audioDecoder?.damagedInputs, session.audioDecoder)
    }

    /** Damaged packets the decoders of retired sessions skipped. */
    private var retiredDamagedVideo = 0L
    private var retiredDamagedAudio = 0L

    /** The damaged packets the decoders of [session] skipped, the picture's and the sound's, with the first one of an item told (#1335). */
    private fun noteDamage(session: OpenSession): Pair<Long, Long> {
        val video = session.damagedVideo.read(session.videoDecoder?.damagedInputs, session.videoDecoder)
        val audio = session.damagedAudio.read(session.audioDecoder?.damagedInputs, session.audioDecoder)
        if (video + audio > 0) warn(PlaybackWarning.SourceDamaged(position()))
        return video to audio
    }

    /** What a late start says about damaged data, or nothing when no decoder met any. */
    private fun damageNote(session: OpenSession): String {
        val (video, audio) = noteDamage(session)
        return if (video + audio > 0) ", and the decoders skipped ${video + audio} damaged packets" else ""
    }

    /** The bytes a session read over its reader and over every reader opened for its media. */
    private fun ioBytesOf(session: OpenSession?): Long =
        (session?.cachingIo?.upstreamBytesRead?.value ?: 0L) + (session?.relatedTraffic?.bytes?.value ?: 0L)

    /**
     * Stops the session's audio device, fading the sound out first where the device would cut it
     * (#486). A session with a device and no audio path yet has nothing playing to fade.
     */
    private suspend fun stopAudioDevice(session: OpenSession) {
        val audio = session.audio
        if (audio != null) audio.stopDevice() else session.sink?.stop()
    }

    private suspend fun releaseSession(session: OpenSession) {
        // Once detached, this is the only remaining owner of the graph. Cancellation and the close
        // reporting budget may no longer skip any release below, otherwise the detached decoder or
        // backend session becomes unreachable. A wedged native close may therefore outlive the budget;
        // that is preferable to returning while a worker can still touch freed native state.
        withContext(NonCancellable) {
            session.schedulerMode.value = SCHEDULER_IDLE
            // Every step still runs even when an earlier one failed, which is why each is wrapped.
            // What changed is that the failures are COLLECTED rather than dropped: a decoder or a
            // device that refused to close used to leave no trace anywhere.
            val releaseFailures = mutableListOf<String>()
            // A CancellationException is recorded like any other failure: under NonCancellable it
            // cannot be this release's own, so it came from a step, a renderer's own withTimeout
            // for one, and rethrowing it skipped every step after it, the decoder and backend
            // closes among them (#710).
            suspend fun release(what: String, block: suspend () -> Unit) {
                try {
                    block()
                } catch (failure: Throwable) {
                    releaseFailures += "$what: ${failure.message ?: failure::class.simpleName}"
                }
            }
            // Owner report 2026-08-26: the platform renderer is SHARED across
            // rebuilds while the "did I publish" key is per-session, so an overlay outlived the
            // session that published it: after a track change, the fresh session's empty key said
            // "nothing to clear" and the old text stayed on the glass for ever, which read as
            // "disable subtitles does nothing". A dying session therefore withdraws its own cues.
            // The withdrawal goes through the ledger like every close below it: a renderer that
            // throws while it withdraws, one that lost its target for instance, used to skip every
            // release after it, so the workers, decoders, queues and source of the session were
            // never closed and close still reported success (#472).
            val _ = session.typeset?.let { lane ->
                lane.epoch.incrementAndGet()
                lane.job?.let { job -> job.cancel(); runCatching { job.join() } }
            }
            // A raster job that could not be retired may have published, so it counts as published.
            var rasterPublished = true
            release("subtitle raster") { rasterPublished = retireRasterJob(session) }
            if (session.publishedCueKey != null || session.typeset?.published?.value == true || rasterPublished) {
                release("subtitle overlay withdrawal") {
                    session.renderer.setOverlay(
                        SubtitleOverlay(
                            images = emptyList(),
                            viewportWidth = session.publishedCanvas?.first ?: DEFAULT_SUBTITLE_CANVAS_WIDTH,
                            viewportHeight = session.publishedCanvas?.second ?: DEFAULT_SUBTITLE_CANVAS_HEIGHT,
                            contentHash = session.overlayGeneration.incrementAndGet(),
                        ),
                    )
                }
            }
            if (session.ownsAudio) release("audio device stop") { stopAudioDevice(session) }
            // A lane blocked inside an uncancellable native read would
            // make the quiesce below burn its whole deadline and the joins after it wait for
            // ever. The session is ending and the source is about to close, so aborting whatever
            // it is doing costs nothing. Best effort: a source that cannot interrupt returns
            // false and the old ordering stands.
            val _ = runCatching { session.source.interrupt() }
            // Every lane parks against one deadline, so three stuck lanes cost it once, not three times (#712).
            val _ = runCatching { quiesceAll(session.workers, QUIESCE_DEADLINE) }
            session.jobs.forEach { it.cancel() }
            session.jobs.forEach { val _ = runCatching { it.join() } }
            // The demux worker is joined, so no packet of the recording is mid-write, and the file
            // is finished here, inside whatever deadline the release runs under (#473).
            release("recording") { endRecording(session, session.recordingEnd) }
            session.typeset?.let { lane ->
                session.typeset = null
                release("subtitle typesetter") { withContext(dispatchers.raster) { lane.close() } }
            }
            // Direct hardware frames retain codec output slots. Release the playback queue while the
            // codec owner is still alive; closing MediaCodec first invalidates queued frame handles.
            release("video output") { session.video?.close() }
            session.videoDecoder?.let { decoder ->
                release("video decoder") { withContext(dispatchers.videoDecode) { decoder.close() } }
            }
            session.audioDecoder?.let { decoder ->
                release("audio decoder") { withContext(dispatchers.audioDecode) { decoder.close() } }
            }
            while (true) {
                val buffer = session.decodedAudio.tryReceive().getOrNull() ?: break
                val _ = runCatching { buffer.close() }
                session.audioInFlight.decrementAndGet()
            }
            release("video queue") { session.videoQueue?.close() }
            // The pictures the demux lane reads beside the one that plays hold packets too (#527).
            session.pictureQueues.values.forEach { queue ->
                if (queue !== session.videoQueue) release("picture cache ${queue.streamIndex}") { queue.close() }
            }
            session.audioQueues.values.forEach { queue ->
                release("audio queue ${queue.streamIndex}") { queue.close() }
            }
            // Subtitles are resources like the other two paths: the decoder holds backend state and
            // the queue holds owned packets, and skipping them here leaked both.
            release("subtitle decoder") { session.subtitleDecoder?.close() }
            release("secondary subtitle decoder") { session.subtitle2Decoder?.close() }
            session.subtitleQueues.values.forEach { queue ->
                release("subtitle queue ${queue.streamIndex}") { queue.close() }
            }
            // A packet a decoder refused is held off its queue for the next pass, so closing the
            // queues misses it. The secondary track holds one too, which used to be left open (#482).
            val _ = runCatching { session.pendingSubtitlePacket?.close() }
            session.pendingSubtitlePacket = null
            val _ = runCatching { session.pendingSubtitle2Packet?.close() }
            session.pendingSubtitle2Packet = null
            // Closes the sink too: the audio path owns the device it was given. A gapless handoff
            // gave both to the next item, which closes them.
            if (session.ownsAudio) release("audio playback") { session.audio?.close() }
            joinSourceCalls()
            val unjoined = session.inputsToJoin.getAndSet(emptyList())
            unjoined.forEach { joining -> release("added audio file") { joining.input.close() } }
            // Their callers are answered on the actor, once whatever takes this session's place is there.
            if (unjoined.isNotEmpty()) commands.trySend(CoreCommand.StreamsChanged { adoptJoinedAudio() })
            release("backend session") { session.backendSession.close() }
            if (releaseFailures.isNotEmpty()) {
                warn(PlaybackWarning.ResourcesNotReleased(releaseFailures.joinToString("; ")))
            }
        }
    }

    private fun fail(error: PlaybackError) {
        lastError = error
        emitEvent(PlayerEvent.Failed(error))
        setStatus(PlaybackStatus.Failed)
    }

    /**
     * Turns a failure from an open into a typed error, using the stage the open had reached.
     *
     * Everything that was not already typed used to become "source unavailable", whatever had
     * actually broken: a refusing audio device, a renderer, or a plain bug in assembly all told the
     * caller the file could not be read. That invites a pointless retry and hides the subsystem
     * that failed. Only a failure while the source itself was being opened is a
     * source failure now; the rest name their stage and keep their cause.
     */
    private fun classify(failure: Throwable, item: MediaItem): PlaybackError = when {
        failure is PlaybackException -> failure.error
        openStage == OpenStage.Source ->
            PlaybackError.SourceUnavailable(item.uri, failure, failure.message)
        // The subsystem is named in the detail and the original throwable survives, which a
        // support bundle needs.
        openStage == OpenStage.Output -> PlaybackError.Internal(
            "the audio output could not be built for ${redactUri(item.uri)}: ${failure.message?.let(::redactUrisIn)}",
            failure,
        )
        else -> PlaybackError.Internal(
            "the playback session failed while ${openStage.describe()} for ${redactUri(item.uri)}: " +
                "${failure.message?.let(::redactUrisIn)}",
            failure,
        )
    }

    /**
     * Keeps [session] playing what it has in memory after [error] ended its reads (#1144): up to half
     * a minute was thrown away. Each queue ends where the reads did, and [handleEof] takes the error
     * for the item's end. False when nothing is left to play, or when a request waits that needs the
     * source, and the caller fails at once.
     */
    private suspend fun playsOnAfter(session: OpenSession, error: PlaybackError): Boolean {
        if (status != PlaybackStatus.Playing && status != PlaybackStatus.Paused && status != PlaybackStatus.Buffering) return false
        if (needsSource()) return false
        val left = session.selectedQueues().any { it.count > 0 } || (session.video?.queuedFrames ?: 0) > 0 ||
            (session.audio?.buffered ?: Duration.ZERO) > Duration.ZERO
        if (!left) return false
        session.readFailure = error
        // The end of what was read is not the item's end, so nothing may follow it there.
        dropPending(null)
        session.demuxQueues.forEach { it.signalEndOfStream(requestedEpoch) }
        wakeIn(Duration.ZERO)
        return true
    }

    /** Whether something the caller asked for reads the source. */
    private fun needsSource(): Boolean = pendingSeek != null || pendingSelections.any { (kind, request) ->
        kind != TrackKind.Subtitle || request.track?.let { !isExternalSubtitle(it) } == true
    }

    /** Takes the failure that [playsOnAfter] kept: the wait for the network, or the item's failure. */
    private suspend fun settleFailedRead(session: OpenSession, error: PlaybackError) {
        if (startReconnect(session, error)) return
        teardownSession()
        fail(error)
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
    }

    private suspend fun handleWorkerOutcome(outcome: WorkerOutcome) {
        val cause = outcome.cause ?: return
        // Only wakes the actor. The next look at the tracks replaces the decoder (#1139).
        if (outcome.name == SOUND_DECODER) return
        if (pendingNext?.prepared?.session?.token == outcome.sessionToken) {
            dropPending("the ${outcome.name} worker of the next item failed${causeDetail(cause)}", broken = true)
            return
        }
        val session = session ?: return
        if (outcome.sessionToken != session.token) return
        val recovery = if (outcome.name == VIDEO_DECODE_WORKER) videoRecoveryFor(session, cause) else null
        if (recovery != null) {
            videoRecoveryAttempted = true
            forceBackendSoftwareForMedia = true
            setStatus(PlaybackStatus.Buffering)
            // Fences and closes every queued direct frame before the replacement session exists.
            teardownSession()
            pendingVideoRecovery = recovery
            return
        }
        if (outcome.name == VIDEO_DECODE_WORKER && joinLiveInSoftware(session, cause)) return
        // The end of the reads is known already, and what they left behind plays (#1144).
        if (outcome.name == DEMUX_WORKER && session.readFailure != null) return
        // A read that failed because the server refused an expired address is cured by a fresh one (#453).
        if (outcome.name == DEMUX_WORKER && renewIfRefused(session)) return
        val error = when {
            outcome.name == DEMUX_WORKER -> (cause as? PlaybackException)?.error ?: PlaybackError.SourceUnavailable(
                media?.uri ?: "", cause, "the demuxer failed: ${cause.message}",
            )
            outcome.name == VIDEO_DECODE_WORKER -> (cause as? PlaybackException)?.error
                ?: PlaybackError.DecoderFailed(
                    session.videoStream?.codec ?: "video", cause.message ?: cause.toString(), cause,
                )
            outcome.name == AUDIO_DECODE_WORKER -> (cause as? PlaybackException)?.error
                ?: PlaybackError.DecoderFailed(
                    session.audioStream?.codec ?: "audio", cause.message ?: cause.toString(), cause,
                )
            outcome.name == AUDIO_FEED_WORKER || outcome.name == AUDIO_DEVICE ->
                audioFeedError(session, cause) { "the ${outcome.name} worker failed" }
            else -> PlaybackError.Internal("the ${outcome.name} worker failed", cause)
        }
        if (outcome.name == DEMUX_WORKER && playsOnAfter(session, error)) return
        // A read the network failed waits for the network instead, when the recovery asks (#461).
        if (outcome.name == DEMUX_WORKER && startReconnect(session, error)) return
        // A dead worker is a handled failure and never a hang, which is why every worker reports here.
        teardownSession()
        fail(error)
        resolveSeekReplies(SeekResult.Superseded(requestedEpoch))
    }

    // ---------------------------------------------------------------------------------------------
    // Publication.
    // ---------------------------------------------------------------------------------------------

    private fun setStatus(next: PlaybackStatus) {
        if (status == next) return
        recordTransition(status, next)
        status = next
        // A picture is on screen again once an item shows one (#598).
        if (session?.videoStream != null && (next == PlaybackStatus.Paused || next == PlaybackStatus.Playing || next == PlaybackStatus.Buffering)) {
            rendererPictureCleared = false
        }
        // A new attempt replaces the old failure rather than leaving two truths on the snapshot.
        if (next == PlaybackStatus.Opening) lastError = null
        // Published here and not only at the end of the pass. A handler that then spends a second inside
        // a slow backend would otherwise leave every observer reading the status the player has left.
        publishSnapshot()
    }

    /**
     * The dirty flag: the per-pass handler used to allocate a full snapshot EVERY pass,
     * quiet or not. Snapshot content only moves through commands, worker outcomes, status
     * transitions and the explicit publication sites, and every one of those marks or calls
     * directly; a quiet pass allocates nothing. Progress and stats keep their own intervals
     * below and publish regardless, because position moves without commands.
     */
    private var snapshotDirty = true

    private fun publishSnapshotIfDirty() {
        if (snapshotDirty) publishSnapshot()
        // The progress and stats intervals live inside publishSnapshot; run them even on a
        // quiet pass without paying the snapshot allocation.
        else publishProgressAndStats()
    }

    private fun publishSnapshot() {
        snapshotDirty = false
        val session = session
        // Published from the actor for the renderer's event lane to read; see renderedStreamIndex.
        renderedStreamIndex.value = session?.videoStream?.index ?: -1
        if (session != null) itemHadLength = publishedDuration(session) != null
        snapshotState.value = projectSnapshot()
        publishProgressAndStats()
    }

    /** What the player reports of itself now, with a session or with none, as after a stop or a close. */
    private fun projectSnapshot(): PlayerSnapshot {
        val session = session
        val playing = detour
        return PlayerSnapshot(
            status = status,
            media = media,
            // A wait for the network keeps what the item had (#461), and an interstitial's asset
            // the main content's (#1010).
            duration = if (playing != null) playing.mainDuration else session?.let { publishedDuration(it) } ?: reconnect?.duration,
            durationIsEstimate = playing == null && session?.let { durationStillEstimated(it) } ?: false,
            // A live stream seeks inside its window by opening again there (#677).
            seekable = if (playing != null) playing.mainSeekable || playing.mainHasWindow
            else session?.source?.let { it.seekable || liveWindowOf(it) != null } ?: (reconnect?.atUs != null),
            videoSize = session?.let(::shownVideoSize),
            // The item's own thumbnail file stands before the stream's pictures (#433).
            tracks = itemThumbnails?.file?.takeIf { itemThumbnails?.source == media?.thumbnails }
                ?.let { tracks.copy(thumbnails = it.set) } ?: tracks,
            chapters = session?.chapters ?: emptyList(),
            editions = session?.mediaEditions ?: emptyList(),
            edition = session?.edition,
            metadata = session?.shownTags ?: emptyMap(),
            lyrics = if (session != null) tagLyricsText else null,
            speed = speed,
            volume = volume,
            /* Read from the live sink every publish rather than cached at open: it becomes null
             * when the device closes, and an effect attached to a closed session is inert. */
            audioSessionId = session?.audio?.platformSessionId,
            balance = balance,
            stereoMode = stereoMode,
            nightMode = nightMode,
            dialogueLevelDb = dialogueLevelDb,
            pitchSemitones = pitchSemitones,
            skipSilence = skipSilence,
            videoEnabled = videoEnabled,
            equalizer = equalizer,
            audioSettings = audioSettings,
            protectedFrom = if (playing != null) playing.mainProtectedFrom else session?.let { publishedProtectedFrom(it) },
            sleepTimer = sleepTimer,
            /* Reported as APPLIED, in dB, so a gain the peak clamp reduced shows the reduced
             * figure. Null when nothing is applied at all, which a plain 1.0 could not say: a file
             * measured as needing no change publishes 0 dB, not nothing. */
            appliedReplayGainDb = session?.audio?.replayGain
                ?.takeIf { audioSettings.replayGain != ReplayGainMode.Off }
                ?.let { (20.0 * log10(it.toDouble())).toFloat() },
            muted = muted,
            loop = loop,
            videoScale = videoScale,
            videoAdjustments = videoAdjustments,
            renderQuality = renderQuality,
            hdrPolicy = hdrPolicy,
            flashGuard = flashGuard,
            videoDynamicRange = videoDynamicRange,
            videoTransform = videoTransform,
            sphericalView = sphericalView,
            stereo3dMode = stereo3dMode,
            // Read from the live sink, as audioSessionId is: null until an output is open (#1008).
            audioOutput = session?.let { active ->
                val format = active.negotiatedFormat ?: return@let null
                val sink = active.sink ?: return@let null
                sink.outputState ?: AudioOutputState(AudioOutputMode.Pcm, format.channels, format.sampleRate)
            },
            shownAspect = session?.let { active ->
                val stream = active.videoStream
                videoTransform.shownAspect(shownVideoSize(active), stream?.rotationDegrees ?: 0, stream?.mirrored ?: false)
            },
            subtitleDelay = subtitleDelay,
            subtitleScale = subtitleScale,
            subtitleStyle = subtitleStyle,
            subtitlePosition = subtitlePosition,
            forcedPicturesOnly = forcedPicturesOnly,
            subtitleTypesetter = session?.typeset?.providerId,
            audioDelay = audioDelay,
            abLoopA = abLoopA,
            abLoopB = abLoopB,
            preservePitch = preservePitch,
            error = lastError,
            generation = requestedEpoch,
            queue = queueItems,
            queueIndex = queueIndex,
            shuffle = shuffleEnabled,
            queueOrder = queueOrder,
            failedQueueItems = failedQueueIndices,
            markers = markers,
            playRequested = publishedPlayIntent(),
            // The next run of an ordered edition is the same item, and no queue position (#501).
            preloadedIndex = pendingNext?.takeIf { it.prepared != null && it.index >= 0 && !it.nextRun }?.index,
            reconnecting = reconnect != null,
        )
    }

    /** Publishes position, host time, effective rate and identity as one atomic audio mapping. */
    private fun publishAudioClock(session: OpenSession?, now: Long) {
        val audio = session?.audio?.takeIf { session.audioLane != null }
        if (audio == null || pendingSeek != null || seekPhase.isRunning ||
            (status != PlaybackStatus.Playing && status != PlaybackStatus.Paused)
        ) {
            publishedAudioClock.value = AudioClockSnapshot.unavailable(audioGeneration, now)
            return
        }
        val reading = audio.clockSnapshot()
        publishedAudioClock.value = AudioClockSnapshot(
            position = reading.pts,
            hostTimeNanos = reading.hostTimeNanos,
            rate = if (reading.paused) 0.0 else reading.speed,
            generation = Generation(session.audioGeneration.value),
            quality = audio.latencyQuality,
        )
    }

    /** Counts the time that played between the last pass and this one, at [now]. */
    private fun notePlayed(session: OpenSession?, now: Long) {
        val playing = session != null && status == PlaybackStatus.Playing
        if (playing && playedLastPass) {
            playedSinceRenewalNanos = playedSinceRenewalNanos?.let { it + (now - lastPassNanos) }
            // With no picture to wait for, the sound is what says that the item plays (#1173).
            if (session?.video == null || session.videoParked.value) outputSeen = true
        }
        playedLastPass = playing
        lastPassNanos = now
    }

    /**
     * The interval-gated halves, shared by dirty and quiet passes.
     *
     * [force] publishes regardless of the intervals, which is what a stop needs: the session is
     * gone, and leaving the last playing session's queue depths and drift on the flow describes
     * media that is no longer open. The audible mapping is refreshed on every pass.
     */
    private fun publishProgressAndStats(force: Boolean = false) {
        val session = session
        val now = clock.nanos()
        notePlayed(session, now)
        publishAudioClock(session, now)
        // Every pass, so a caller's question about the time of day reaches the open source at once.
        timeOfDaySource.value = session?.source
        if (force || (now - lastProgressAtNanos).nanoseconds >= config.progressInterval) {
            lastProgressAtNanos = now
            if (session != null && detour == null) noteFurthestPosition(session)
            publishInterstitialPosition(session)
            // The masked read, deliberately: the progress flow feeds the same seek bars that
            // poll position(), and the two must never disagree about which timeline is current.
            val shown = position()
            val span = timeOfDaySpan()
            progressState.value = Progress(
                position = shown,
                bufferedAhead = bufferedAhead(session),
                bufferedRanges = bufferedRanges(session),
                timeOfDayMillis = timeOfDayAt(shown),
                firstTimeOfDayMillis = span?.first,
                lastTimeOfDayMillis = span?.last,
                liveWindow = session?.let(::shownLiveWindow),
            )
        }
        if (force || (now - lastStatsAtNanos).nanoseconds >= config.statsInterval) {
            val elapsed = (now - lastStatsAtNanos).nanoseconds
            lastStatsAtNanos = now
            val decoded = retiredDecodedVideo + (session?.decodedVideoFrames?.value ?: 0)
            // The total is monotonic by construction now that retired sessions are folded in, so
            // the difference cannot go negative. The coercion stays as a floor rather than as the
            // fix it used to be: a negative frames-per-second against a monotonic-total contract
            // is the kind of thing worth being defended against twice.
            val delta = (decoded - lastStatsDecoded).coerceAtLeast(0L)
            val fps = if (elapsed > Duration.ZERO) {
                delta * 1_000.0 / elapsed.inWholeMilliseconds.coerceAtLeast(1)
            } else {
                0.0
            }
            lastStatsDecoded = decoded
            // The audit found these two documented warnings wired to nothing. Both read
            // the player-level total now, so the rising edge is a real onset rather than the
            // silent re-baselining a per-session counter produced at every reopen.
            val underrunsNow = retiredUnderruns + (session?.audio?.underruns ?: 0)
            if (underrunsNow > lastStatsUnderruns) {
                warn(PlaybackWarning.AudioUnderrun(underrunsNow))
                // Seen by this pass, not at the moment the device ran dry: the device thread runs
                // no managed code, so the instant is as late as one stats interval.
                if (KiteTrace.enabled) {
                    KiteTrace.instant("audio", "underrun", clock.nanos(), mapOf("total" to underrunsNow.toString()))
                }
            }
            lastStatsUnderruns = underrunsNow
            val droppedLateNow = retiredDroppedLate + (session?.video?.droppedFrames ?: 0)
            val droppedDelta = (droppedLateNow - lastStatsDroppedLate).coerceAtLeast(0)
            if (droppedDelta >= FRAME_DROP_WARN_PER_INTERVAL) {
                warn(PlaybackWarning.FrameDropping(droppedDelta.toInt()))
            }
            lastStatsDroppedLate = droppedLateNow

            // Bytes over the wire. The rate is a difference between two samples divided by the
            // time that actually passed between them, as the frame rate above is: divided by the
            // configured interval, a late tick reported three seconds of bytes as one second's
            // (#811). A forced early publish is measured over at least half the interval, so a very
            // short gap does not report a spike.
            val ioBytesNow = retiredIoBytes + ioBytesOf(session)
            val ioDelta = (ioBytesNow - lastStatsIoBytes).coerceAtLeast(0)
            lastStatsIoBytes = ioBytesNow
            val ioPerSecond = if (config.statsInterval > Duration.ZERO && elapsed > Duration.ZERO) {
                val floorMs = (config.statsInterval.inWholeMilliseconds / 2).coerceAtLeast(1)
                ioDelta * 1000L / elapsed.inWholeMilliseconds.coerceAtLeast(floorMs)
            } else {
                0L
            }

            val (damagedVideo, damagedAudio) = session?.let(::noteDamage) ?: (0L to 0L)
            statsState.value = PlaybackStats(
                damagedVideoInputs = retiredDamagedVideo + damagedVideo,
                damagedAudioInputs = retiredDamagedAudio + damagedAudio,
                ioBytesTotal = ioBytesNow,
                ioBytesPerSecond = ioPerSecond,
                decodedVideoFrames = decoded,
                submittedFrames = retiredSubmitted + (session?.renderer?.submittedFrames ?: 0),
                headlessFrames = retiredHeadless + (session?.renderer?.headlessFrames ?: 0),
                droppedFramesLate = droppedLateNow,
                droppedFramesDecode = retiredDroppedDecode +
                    (session?.droppedVideoBeforeDecode?.value ?: 0),
                refusedFrames = retiredRefused + (session?.video?.refusedFrames ?: 0),
                repeatedFrames = retiredRepeated + (session?.video?.repeatedFrames ?: 0),
                audioUnderruns = underrunsNow,
                audioLimitedFrames = retiredLimited + (session?.audio?.limitedFrames ?: 0),
                droppedEvents = droppedEvents.value,
                rebuffers = rebuffers,
                avDrift = (session?.driftUs?.value ?: 0L).microseconds,
                videoDecodeFps = fps,
                videoQueueDepth = session?.video?.buffered ?: Duration.ZERO,
                audioQueueDepth = session?.audio?.buffered ?: Duration.ZERO,
                audioLatency = (session?.audio?.latencyNanos ?: 0L).nanoseconds,
                audioLatencyQuality = session?.audio?.latencyQuality ?: LatencyQuality.Unreliable,
                hardwareDecode = session?.videoDecoder?.hardware ?: HwdecStatus.Software,
                decodeTimeP50 = (session?.decodeTimes?.p(0.5) ?: 0L).nanoseconds,
                decodeTimeP95 = (session?.decodeTimes?.p(0.95) ?: 0L).nanoseconds,
                presentLatenessP95 = (session?.video?.presentLatenessP95Nanos() ?: 0L).nanoseconds,
                containerBitrate = session?.source?.containerBitrateBps,
                syncMode = config.syncMode,
                masterClock = masterClockKind(session),
                lostFrames = session?.renderer?.lostFrames,
                transport = session?.networkIo?.transportStats(),
            )
        }
    }

    /**
     * The byte cache window as a time range, byte-to-time mapped PROPORTIONALLY (byte fraction
     * times duration). Exact for constant bitrate, approximate for variable, honest about both
     * in the Progress KDoc; empty whenever size or duration is unknown, no cache is running, or
     * the media is read from other addresses than the cached one.
     */
    private fun bufferedRanges(session: OpenSession?): List<ClosedRange<Duration>> {
        val cache = session?.cachingIo ?: return emptyList()
        // Media read in parts from other addresses, such as an HLS stream: the cached reader holds
        // the playlist, whose bytes say nothing about the timeline.
        if ((session.relatedTraffic?.opens?.value ?: 0) > 0) return emptyList()
        val sizeBytes = cache.size ?: return emptyList()
        if (sizeBytes <= 0L) return emptyList()
        val durationUs = session.source.duration?.micros ?: return emptyList()
        if (durationUs <= 0L) return emptyList()
        val window = cache.window.value
        val start = window.start
        val end = window.end.coerceAtMost(sizeBytes)
        if (end <= start) return emptyList()
        fun toFileUs(byte: Long): Long = (byte.toDouble() / sizeBytes * durationUs).toLong()
        // Cut to the item and counted from its start (#456), and for an ordered edition to the run
        // that plays, at its place on the timeline (#501).
        val fromUs = maxOf(toFileUs(start), session.clipStartUs)
        val untilUs = minOf(toFileUs(end), session.itemEndUs ?: Long.MAX_VALUE)
        if (untilUs <= fromUs) return emptyList()
        return listOf((fromUs - session.originUs).microseconds..(untilUs - session.originUs).microseconds)
    }

    private fun bufferedAhead(session: OpenSession?): Duration {
        if (session == null) return Duration.ZERO
        val queues = session.selectedQueues()
        if (queues.isEmpty()) return Duration.ZERO
        // A stream that ended, as a cover does at its one packet, has nothing left to buffer (#1233).
        val going = queues.filterNot { it.hasEnded }
        return (going.minOfOrNull { it.bufferedUs } ?: queues.maxOf { it.bufferedUs }).microseconds
    }

    private fun masterClockKind(session: OpenSession?): MasterClock = when {
        session == null -> MasterClock.None
        session.audioLane != null && config.syncMode != SyncMode.VideoMaster -> MasterClock.Audio
        session.video != null -> MasterClock.Video
        else -> MasterClock.None
    }

    /**
     * Every event leaves through here, and a loss is counted instead of ignored.
     *
     * `tryEmit` answers false when the buffer is full, which is what a collector slower than the
     * session produces. Every call site used to discard that answer, so a lost `SeekCompleted` or
     * `Ended` was indistinguishable from one that was never emitted. The count is published as
     * [PlaybackStats.droppedEvents], a monotonic total a consumer can diff, and it is in the
     * diagnostics dump.
     *
     * The other way an event reaches nobody is not a defect and is not detectable: this flow
     * replays nothing, so one emitted while nobody is collecting is delivered to nobody and
     * `tryEmit` still says true. That is the documented split between state and occurrences, and
     * it is why every warning is ALSO written to the bounded history, which a late reader can read.
     */
    private fun emitEvent(event: PlayerEvent) {
        // An unlimited queue refuses only once its collector has gone, and then it is being removed.
        for (tap in eventTaps.value) tap.trySend(event)
        if (!eventSink.tryEmit(event)) droppedEvents.incrementAndGet()
    }

    /** Events the buffer could not take. Published as a stat and printed in the dump. */
    private val droppedEvents = atomic(0L)

    /** Whether the damage of the open item was told, by its source or by a decoder's count (#1335). */
    private val damageTold = atomic(false)

    private fun warn(warning: PlaybackWarning) {
        if (warning is PlaybackWarning.SourceDamaged && !damageTold.compareAndSet(expect = false, update = true)) return
        // The bounded history first: the event feed replays nothing to a late collector,
        // and a bug report is exactly a late collector, so the record cannot live only there.
        kotlinx.atomicfu.locks.synchronized(warningFence) {
            warningLog.addLast(TimedWarning(clock.nanos(), warning))
            while (warningLog.size > WARNING_HISTORY_LIMIT) warningLog.removeFirst()
        }
        io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", warning.message, warning.fields)
        emitEvent(PlayerEvent.Warning(warning))
    }

    /** Records a warning the facade decided on, in the same history and event feed. */
    fun reportWarning(warning: PlaybackWarning) = warn(warning)

    /** Warnings this core emitted, oldest first, capped at [WARNING_HISTORY_LIMIT]. */
    fun warningHistory(): List<TimedWarning> =
        kotlinx.atomicfu.locks.synchronized(warningFence) { warningLog.toList() }

    private val warningFence = kotlinx.atomicfu.locks.SynchronizedObject()
    private val warningLog = ArrayDeque<TimedWarning>()

    /** What the media backend says of its library, or null (#1131). */
    fun backendVersion(): String? = runCatching { backend.version }.getOrNull()

    /**
     * Everything a bug report needs, in one string: the resolved
     * configuration, the backends by name, the tracks and selections, the three published
     * snapshots, the filters of the media item, and the warning history. Safe from any thread at any
     * moment, including after failure, which is when it is usually called: it reads published state,
     * and of the session only names and sizes that a race can make old but not wrong to read. A new
     * line here must keep to that.
     */
    fun diagnosticsDump(redactPaths: Boolean = false): String = buildString {
        fun path(uri: String): String = if (redactPaths) redactUri(uri) else uri
        // Free text quotes the URI it failed on, so redacting only the path lines left the
        // token in the bundle one line further down.
        fun text(value: String): String = if (redactPaths) redactUrisIn(value) else value
        val snapshot = snapshotState.value
        val liveStats = statsState.value
        val liveProgress = progressState.value
        appendLine("KitePlayer diagnostics")
        appendLine("status      ${snapshot.status}")
        appendLine("media       ${snapshot.media?.uri?.let(::path) ?: "none"}")
        snapshot.media?.openOptions?.takeIf { it.isNotEmpty() }?.let { options ->
            // Values are withheld under redaction and keys are not: `headers` routinely carries an
            // Authorization line, and a bundle still has to show WHICH options were set.
            appendLine(
                if (redactPaths) {
                    "openOptions ${options.keys.sorted()} (values withheld; " +
                        "unconsumed keys warn typed at open)"
                } else {
                    "openOptions $options (unconsumed keys warn typed at open)"
                },
            )
        }
        if (snapshot.queue.isNotEmpty()) {
            appendLine(
                "queue       ${snapshot.queueIndex + 1} of ${snapshot.queue.size}: " +
                    snapshot.queue.joinToString { path(it.uri) },
            )
        }
        appendLine("duration    ${snapshot.duration ?: "unknown"}")
        appendLine("seekable    ${snapshot.seekable}")
        appendLine("position    ${liveProgress.position} (buffered ahead ${liveProgress.bufferedAhead})")
        appendLine("error       ${snapshot.error?.message?.let(::text) ?: "none"}")
        // Which decoder makes the picture, and whose it is: on the web the browser's own decoder or
        // FFmpeg's, chosen per stream (#642).
        val shown = session
        appendLine(
            "videoDecoder " + (
                shown?.videoDecoderName?.let { name ->
                    val origin = if (shown.videoDecoderOrigin == VideoDecoderOrigin.Renderer) "the renderer's" else "the backend's"
                    "$name ($origin, ${shown.videoDecoder?.hardware ?: "closed"})"
                } ?: "none"
            ),
        )
        shown?.videoDecodersPassedOver?.forEach { appendLine("  passed over: ${text(it)}") }
        appendLine()
        appendLine("config")
        appendLine("  backend           ${config.backends.backend?.describeForDiagnostics() ?: "none"}")
        appendLine("  decoder tuning    ${config.decoderTuning}")
        appendLine("  output            ${config.backends.output?.let(::typeName) ?: "none"}")
        appendLine("  hardwareDecode    ${config.hardwareDecode}")
        appendLine("  frameDrop         ${config.frameDrop}")
        appendLine("  syncMode          ${config.syncMode}")
        appendLine("  buffer            ready=${config.buffer.readyDuration}/${config.buffer.readyPackets}p " +
            "soft=${config.buffer.softTarget} frames=${config.buffer.videoFrameQueue}")
        appendLine("  readAhead         ${config.buffer.totalDuration}/${config.buffer.totalBytes}B " +
            "stallTimeout=${config.buffer.stallTimeout} decoderTimeout=${config.buffer.decoderTimeout} liveDelay=${config.buffer.liveDelay ?: "none"}")
        appendLine("  audio             ${config.audio}")
        val subtitles = config.subtitles
        // Without the fonts, whose names are of the application's files.
        appendLine("  subtitles         languages=${subtitles.preferredLanguages} secondary=${subtitles.secondaryLanguages} " +
            "autoSelect=${subtitles.autoSelect} forced=${subtitles.autoSelectForced} withMatchingAudio=${subtitles.withMatchingAudio} " +
            "delay=${subtitles.delay} fontScale=${subtitles.fontScale} typesetting=${subtitles.typesetting} " +
            "fallbackEncoding=${subtitles.fallbackEncoding} style=${subtitles.style}")
        // By whether each is set: a resolver, a store or a proxy can name a server or carry a password.
        val network = config.network
        fun set(value: Any?) = if (value == null) "none" else "set"
        appendLine("  network           resolver=${set(network.ioResolver)} autoResolve=${network.autoResolve} " +
            "recovery=${network.recovery?.maxWait ?: "none"} proxy=${set(network.proxy)} segmentStore=${set(network.segmentStore)} " +
            "downloadStore=${set(network.downloadStore)} offline=${network.offline} cache=${network.ioCache}")
        appendLine("  queue             ${config.queue}")
        appendLine("  intervals         progress=${config.progressInterval} stats=${config.statsInterval}")
        appendLine("  speed=${snapshot.speed} volume=${snapshot.volume} muted=${snapshot.muted} loop=${snapshot.loop}")
        appendLine()
        appendLine("tracks")
        snapshot.tracks.all.forEach { track ->
            val selected = track.id == snapshot.tracks.selectedVideo ||
                track.id == snapshot.tracks.selectedAudio ||
                track.id == snapshot.tracks.selectedSubtitle ||
                track.id == snapshot.tracks.selectedSecondarySubtitle
            appendLine("  ${if (selected) "*" else " "} ${track.id} ${track.kind} ${track.codec}" +
                (track.language?.let { " lang=$it" } ?: ""))
        }
        appendLine()
        appendLine("stats")
        appendLine("  decoded=${liveStats.decodedVideoFrames} submitted=${liveStats.submittedFrames} " +
            "headless=${liveStats.headlessFrames} droppedLate=${liveStats.droppedFramesLate} " +
            "refused=${liveStats.refusedFrames} repeated=${liveStats.repeatedFrames}")
        appendLine("  underruns=${liveStats.audioUnderruns} limited=${liveStats.audioLimitedFrames} " +
            "rebuffers=${liveStats.rebuffers} avDrift=${liveStats.avDrift} master=${liveStats.masterClock} hwdec=${liveStats.hardwareDecode}")
        // Anything but zero means this session's event feed is not a complete record, which a bug
        // report that reasons from the events needs to know before it reasons.
        appendLine("  eventsDropped=${liveStats.droppedEvents} (a full buffer: the collector was slower " +
            "than the session)")
        // Actor liveness: passes stop counting when the loop is stuck in a long step.
        appendLine("  actor passes=$loopPasses $debugState")
        // What subtitles were actually drawn at. A canvas smaller than the surface means the text
        // is being stretched, which is the difference between crisp lettering and soft lettering.
        appendLine("  subtitles: surface=" + (session?.renderer?.outputSize?.let { "${it.width}x${it.height}" } ?: "unreported") +
            " canvas=" + (session?.publishedCanvas?.let { "${it.first}x${it.second}" } ?: "video-sized"))
        appendLine()
        appendLine("filters")
        // The filter graphs that the media item carries, as raw strings.
        @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
        val attachedFilter = snapshot.media?.videoFilter
        @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
        val attachedAudioFilter = snapshot.media?.audioFilter
        appendLine(
            when {
                attachedFilter == null && attachedAudioFilter == null -> "  none attached"
                attachedAudioFilter == null -> "  video graph attached: ${text(attachedFilter!!)}"
                attachedFilter == null -> "  audio graph attached: ${text(attachedAudioFilter)}"
                else -> "  video graph attached: ${text(attachedFilter)}; " +
                    "audio graph attached: ${text(attachedAudioFilter)}"
            },
        )
        appendLine()
        appendLine("warnings (${warningHistory().size} kept, cap $WARNING_HISTORY_LIMIT)")
        warningHistory().forEach { entry ->
            appendLine("  [${entry.atNanos}] ${text(entry.warning.message)}")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // State reads shared by the handlers.
    // ---------------------------------------------------------------------------------------------

    private fun currentPosition(): Pts {
        val session = session ?: return Pts(publishedPositionMicros.value)
        // Paused after a frame step, the clocks still read where playback stopped.
        if (session.pictureHoldsPosition) session.video?.shownPts()?.let { return it }
        // A redraw decoded the picture again and moved no clock the viewer can see (#438).
        if (session.heldPositionUs != NO_POSITION) return Pts(session.heldPositionUs)
        // The same selector scheduling uses decides whose reading IS the position: under
        // VideoMaster the picture carries the timeline, and preferring audio here anyway made
        // position, relative seeks and subtitles follow a clock scheduling ignores.
        // The other side is still the fallback, because a master that has produced no reading yet
        // beats a stale published number.
        val audioReading = session.audio?.takeIf { session.audioLane != null }?.position()
        val videoReading = session.lastVideoPtsUs.value.takeIf { it != NO_POSITION }?.let(::Pts)
        val position = when (masterClockKind(session)) {
            MasterClock.Video -> videoReading ?: audioReading
            else -> audioReading ?: videoReading
        }
        return position ?: Pts(publishedPositionMicros.value)
    }

    /**
     * What a stream of [session] needs buffered to be ready: the buffer policy's `liveDelay` for a
     * real-time source when it is set (#809), else its `readyDuration`. The gate, the stream
     * statuses, the interleaving relief and the live trim all read this, so they agree.
     */
    private fun readyUs(session: OpenSession): Long {
        val live = config.buffer.liveDelay?.takeIf { session.source.realTime }
        return (live ?: config.buffer.readyDuration).inWholeMicroseconds
    }

    /**
     * The packet count that also makes a stream of [session] ready. A live delay counts time only:
     * 25 packets are a second of a 25 fps picture, so the count would end the wait before a longer
     * delay is reached (#809).
     */
    private fun readyPackets(session: OpenSession): Int =
        if (config.buffer.liveDelay != null && session.source.realTime) Int.MAX_VALUE else config.buffer.readyPackets

    /**
     * Whether the packet queues of [session] count as ready: each one by [readyUs] and
     * [readyPackets], or, for a live delay, all of them once the read-ahead is full. Without the
     * count, a delay the read-ahead cannot hold would wait for ever, as the budget stops the reads
     * and nothing plays to drain it (#809). The interleaving relief does not use this: there a full
     * budget with one queue empty is the starved stream it exists for (#570).
     */
    private fun queuesReady(session: OpenSession): Boolean {
        val readyUs = readyUs(session)
        val packets = readyPackets(session)
        if (session.selectedQueues().all { it.isReady(readyUs, packets) }) return true
        return config.buffer.liveDelay != null && session.source.realTime && workers.overBudget(session)
    }

    /** [queuesReady] for one queue, so the stream statuses agree with the gate. */
    private fun queueReady(session: OpenSession, queue: PacketQueue): Boolean =
        queue.isReady(readyUs(session), readyPackets(session)) ||
            (config.buffer.liveDelay != null && session.source.realTime && workers.overBudget(session))

    private fun everySelectedStreamReady(session: OpenSession): Boolean {
        if (!queuesReady(session)) return false
        // Decoded output too: a queue full of compressed packets proves nothing about a decoder
        // that is producing nothing, and declaring readiness on packets alone started playback
        // into an underrun or a blank first frame. A stream that already ended is
        // exempt, because no more output can ever arrive for it.
        val video = session.video
        val videoReady = video == null ||
            !session.pictureComes ||
            video.queuedFrames > 0 ||
            session.videoQueue?.isEndOfStream == true
        val audio = session.audio
        val audioReady = session.audioLane == null ||
            audio?.buffered?.let { it > Duration.ZERO } == true ||
            session.audioQueue?.isEndOfStream == true
        return videoReady && audioReady
    }

    private fun demuxerRanShort(session: OpenSession): Boolean =
        session.selectedQueues().any { it.count == 0 && !it.isEndOfStream }

    private fun wellBuffered(session: OpenSession): Boolean =
        session.selectedQueues().all { it.isWellBuffered }

    private fun outputStarved(session: OpenSession): Boolean {
        val video = session.video
        return when {
            session.audioLane != null -> (session.audio?.buffered ?: Duration.ZERO) <= Duration.ZERO
            video != null -> video.queuedFrames == 0
            else -> false
        }
    }

    private fun updateStreamStatuses(session: OpenSession) {
        session.videoQueue?.let { queue ->
            session.videoStatus = streamStatusOf(
                queueReady(session, queue),
                session.videoDecoder?.isDrained == true && queue.count == 0,
            )
        }
        session.audioQueue?.let { queue ->
            session.audioStatus = streamStatusOf(
                queueReady(session, queue),
                session.audioDecoder?.isDrained == true && queue.count == 0,
            )
        }
    }

    private fun streamStatusOf(ready: Boolean, drained: Boolean): StreamStatus = when {
        drained -> if (endOfStream.sinkDrained) StreamStatus.Eof else StreamStatus.Draining
        !ready -> StreamStatus.Syncing
        status == PlaybackStatus.Playing -> StreamStatus.Playing
        else -> StreamStatus.Ready
    }

    internal companion object {
        /** How far behind the position container cues survive before pruning. */
        const val CUE_PRUNE_BEHIND_MICROS = 30_000_000L

        /** How soon after a seek the next one counts as part of the same drag (#1248). */
        val SEEK_FOLLOWS_WITHIN = 1.seconds
        /** How far past a seek's target the lines already read are kept: a seek can land on the keyframe after it (#1387). */
        const val LINES_KEPT_AHEAD_MICROS = 10_000_000L

        /** How far before the last packet read the reads go on from after a [LineLook] (#1387). */
        const val READ_BACK_MARGIN_US = 500_000L

        /** How long the start of a recording waits for a [LineLook] to bring the reads back. */
        val READS_BACK_DEADLINE = 1.seconds

        /** How far after a line's start a landing on it may read and still be on it (#491). */
        const val LINE_LANDING_SLACK_US = 1_000L

        /**
         * The most line starts a subtitle stream keeps a record of (#491): a dense track of 70,000
         * cues stays well inside it, at eight bytes or so a line.
         */
        const val MAX_REMEMBERED_LINES = 200_000

        /** Alternate packet caches follow playback at this cadence, never the demux frontier. */
        const val SWITCH_CACHE_PRUNE_STEP_US = 250_000L

        /** Enough compressed preroll for decoder priming and a current-position audio swap. */
        const val AUDIO_SWITCH_MIN_HISTORY_US = 1_000_000L

        /**
         * How long a container seek may block before the engine aborts it through the source's
         * interrupt seam. Generous on purpose: an unindexed network scan can be slow
         * and legitimate, and a wedge is minutes, not seconds.
         */
        val SEEK_NATIVE_DEADLINE = 10.seconds

        /** The longest a seek runs on while a newer one waits, after a seek that ended with no picture (#1854). */
        val SEEK_LONGEST_TURN = 1.seconds

        /** How often a running seek looks for a stop and for a newer seek. Its landing wakes it at once. */
        val SEEK_POLL = 10.milliseconds

        /** How long a precise seek that gives way waits for the next picture on its way (#1854). */
        val NEWEST_PICTURE_WAIT = 100.milliseconds

        /** With no new request for this long, the finger rests and the newest request is the last one. */
        val FINGER_RESTS = 200.milliseconds

        /** How long an interrupted seek is given to actually return before the session fails. */
        val SEEK_INTERRUPT_GRACE = 2.seconds

        /**
         * How long a seek lets the demux read in flight finish before it cuts that read short
         * (#713). A read from a fast input ends well before, so its packet is kept.
         */
        val SEEK_READ_CUT_AFTER = 200.milliseconds

        /** How long a source's close waits for a call into it that outlived its grace time (#711). */
        val SOURCE_CALL_JOIN = 5.seconds

        /**
         * How often a paused player calls a held live sender again (#441). The source sends a
         * keepalive only when one is due, at half an RTSP session's timeout, so most calls send
         * nothing, and a second keeps up with a timeout as short as two seconds.
         */
        val LIVE_KEEPALIVE = 1.seconds

        /**
         * Stand-in end for an audio packet whose duration FFmpeg left at zero. A compressed audio
         * packet spans tens of milliseconds, so one second over-retains by an order of magnitude
         * and still keeps a duration-less lane trimmable.
         */
        const val AUDIO_PRUNE_ASSUMED_PACKET_DURATION_US = 1_000_000L

        /** A target beginning farther ahead would violate the user-visible switch latency bound. */
        const val AUDIO_SWITCH_MAX_START_GAP_US = 250_000L

        /**
         * How far apart in time two streams of one file can be stored (#570). FFmpeg's muxers
         * write a stream out once the others are 10 seconds ahead of it, so a stream that gives
         * nothing for this long is not merely stored late.
         */
        const val INTERLEAVE_REACH_US = 10_000_000L

        /**
         * How far the reads must have gone past the end of a sound's last packet before that sound
         * counts as run out (#509). Interleaving in a transport stream is well inside it.
         */
        const val SOUND_RAN_OUT_US = 1_000_000L

        /** Inline subtitle work yields the actor at these hard operation ceilings. */
        const val SUBTITLE_PACKETS_PER_PASS = 32
        const val SUBTITLE_RECEIVE_BATCHES_PER_PASS = 32

        /**
         * How often a subtitle decoder may refuse the end-of-stream drain before it counts as
         * drained, so a decoder that refuses it for ever cannot hold the end of the media (#480).
         */
        const val SUBTITLE_DRAIN_REFUSALS = 8

        /** Pruning is a memory bound, not a cue-edge operation; one scan per media second suffices. */
        const val CUE_PRUNE_STEP_MICROS = 1_000_000L

        /** No seek in flight: [maskedSeekTargetMicros] defers to the published clock. */
        const val NO_SEEK_MASK: Long = Long.MIN_VALUE

        /** A target past any live edge, which a seek in a live window takes to the edge (#677). */
        const val LIVE_EDGE_US: Long = Long.MAX_VALUE / 4

        /** Why a source that cannot seek refuses a variant it would not take in place (#464). */
        const val VARIANT_NEEDS_SEEK: String =
            "this source cannot move to that variant while it plays, and it cannot seek, so it " +
                "cannot open again and come back to where playback was"

        /** Said once, by every path where a stop or a close ends a selection before it applies. */
        const val PREEMPTED_SELECTION: String =
            "stop() or close() tore the session down before the selection could be applied"

        /**
         * The longest the loop sleeps when nothing asks for earlier.
         *
         * Level triggering needs a floor: a condition that becomes true without anyone signalling, a
         * device that quietly recovered, a queue that filled from the other side, is noticed on the next
         * pass, and this is how long that can take. Short enough that nothing user visible waits on it,
         * long enough that an idle player is not a busy loop.
         */
        val WAKE_FLOOR: Duration = 50.milliseconds

        /** How long a still image or a piece of cover art stays on screen before it counts as finished. */
        val STILL_IMAGE_DURATION: Duration = 5.seconds

        /** The ceiling on any wait inside a worker, which is what makes quiescence bounded. */
        val WORKER_POLL: Duration = 50.milliseconds

        /**
         * The most the end of a session waits for a cue that outlives the last frame.
         *
         * A real closing caption runs a second or two past the pictures. A cue whose end is
         * further out than this is a malformed file, and holding a finished player open on its
         * word would be worse than cutting the line short.
         */
        val SUBTITLE_TAIL_MAX: Duration = 10.seconds

        /** How long a capture waits for a picture whose packets have not come (#1192). */
        private val CAPTURE_GRACE = 500.milliseconds

        /** A list with the whole catalogue of a television provider is longer than any subtitle (#1254). */
        private val PLAYLIST_LIMIT = FileLimit(32 * 1024 * 1024, "playlist")
        const val NO_SUCH_FILE = "the file could not be read"

        /** Read in blocks rather than one call, because a reader may answer short. */
        const val SUBTITLE_READ_CHUNK: Int = 64 * 1024

        /** How long a subtitle read waits after a reader answers "nothing yet" before it asks again. */
        val SUBTITLE_EMPTY_READ_RETRY: Duration = 10.milliseconds

        /**
         * How far behind the clock a packet has to be before FrameDropPolicy.LateAndDecode throws
         * it away undecoded.
         *
         * Half a second, which is many frames rather than one. The schedule already drops a frame
         * that is late by a fraction of its own duration, and that costs one picture; this costs
         * everything up to the next keyframe, so it only fires when the decoder is losing the race
         * rather than merely wobbling.
         */
        const val LATE_BEFORE_DECODE_US: Long = 500_000L

        /** The change of the speed, as a share of it, that a decoder is told about (#1413). */
        const val SPEED_WORTH_TELLING: Double = 0.02

        /** An ASS event whose container declares no duration holds five seconds, libass' own habit. */
        const val TYPESET_DEFAULT_HOLD_MICROS: Long = 5_000_000L

        /** No render cadence faster than 100 frames a second, whatever the container claims. */
        const val TYPESET_MIN_INTERVAL_MICROS: Long = 10_000L

        /** Overlay canvas for subtitles on audio-only media, where no video size exists. */
        const val DEFAULT_SUBTITLE_CANVAS_WIDTH: Int = 1280
        const val DEFAULT_SUBTITLE_CANVAS_HEIGHT: Int = 720

        /** How long the actor waits for one worker to reach a boundary. */
        val QUIESCE_DEADLINE: Duration = 2.seconds

        /** How long a handover to a full ring is allowed to take before it is retried. */
        val HANDOVER_DEADLINE: Duration = 250.milliseconds

        /**
         * How long a full frame queue is left alone between attempts.
         *
         * Far below a frame period, so a slot that frees is used almost at once, and long enough that a
         * paused pipeline is not a busy loop on the decoder's thread.
         */
        val HANDOVER_RETRY: Duration = 5.milliseconds

        /** How long an open may spend filling before it gives up waiting and reports what it has. */
        val OPEN_FILL_DEADLINE: Duration = 10.seconds

        /** How long a seek may spend finding its landing. */
        val SEEK_DEADLINE: Duration = 10.seconds

        /**
         * How long a single frame step waits for its frame.
         *
         * Far shorter than an open's budget, because the frame it wants has already been decoded
         * and is sitting in the queue: anything that takes longer than this means the queue is
         * empty, which at the end of the media is the honest answer rather than something to wait
         * ten seconds for.
         */
        val STEP_DEADLINE: Duration = 1.seconds

        /** How long a seek prefers the video side's answer before it accepts the audio side's. */
        val LANDING_GRACE: Duration = 500.milliseconds

        /**
         * An exact seek shows the picture from before its target when the next one comes more than this
         * after the target: a slide, not a film, whose next picture is the closer one (#1126).
         */
        const val KEPT_PICTURE_GAP_US: Long = 100_000

        /** How long the sound stands still with sound waiting before its output is opened again (#1147). */
        val OUTPUT_STANDS: Duration = 10.seconds

        /** How far the picture may be ahead of a sound that comes back before both start again together (#1147). */
        const val STOOD_LEAD_US: Long = 1_000_000

        /** How long the device is given to play out what it holds. */
        val DRAIN_DEADLINE: Duration = 5.seconds

        /** How often the gapless handoff looks again while the ring carries the join. */
        val HANDOFF_POLL: Duration = 10.milliseconds

        /** The least of the current item the ring must hold while the handoff waits for the next one. */
        val HANDOFF_MARGIN: Duration = 40.milliseconds

        /** How long before a crossfade's start the next item opens, to be primed in time (#434). */
        const val CROSSFADE_PRIME_US: Long = 2_000_000L

        /**
         * The least time before B that a turn of an A-B loop needs for its next pass to open,
         * unless the section is shorter (#467). A turn that starts nearer B goes back by the seek.
         */
        val MIN_PASS_LEAD: Duration = 1.seconds

        /** How far an asset may play past its playout limit before a new open ends it (#1010). */
        const val PLAYOUT_LIMIT_SLACK_US = 100_000L

        /** How long an advertisement server has to answer with its asset list (#1471). */
        val ASSET_LIST_LIMIT: Duration = 5.seconds

        /** How long before an interstitial its asset list is read (#1471). */
        val ASSET_LIST_LEAD: Duration = 10.seconds

        /** How long an asset list that was read is good for, as its addresses can expire (#1471). */
        val ASSET_LIST_AGE: Duration = 60.seconds

        /**
         * How far before its end the main content opens again after a post-roll (#1010), since an
         * open refuses a start at the end itself.
         */
        const val POST_ROLL_RETURN_US = 1_000L

        /** The commands an interstitial's asset refuses, because they would take it for the item (#1010). */
        val REFUSED_DURING_INTERSTITIAL: Set<String> = setOf(
            "selectTrack", "selectSecondarySubtitle", "selectVariant", "selectProgram", "selectEdition",
            "stepFrame", "setAbLoop", "startRecording",
        )

        /**
         * How long before the end of a run of an ordered edition the next run opens when the queue
         * preloads nothing (#501): the default of `QueueConfig.preloadNext`.
         */
        val RUN_PASS_LEAD: Duration = 5.seconds

        /** How far playback runs past an estimated length before the snapshot's length follows it (#422). */
        const val DURATION_FOLLOW_STEP_US: Long = 1_000_000L

        /** How long a switch waits for a sound that is a download of its own to cover the position (#455). */
        val AUDIO_RENDITION_WAIT: Duration = 10.seconds

        /** How often a switch looks again at a sound being fetched (#455). */
        val AUDIO_ARRIVAL_POLL: Duration = 50.milliseconds

        /** How far before the position a fetched sound is read from, so it covers the position at once (#455). */
        const val AUDIO_REFETCH_LEAD_US: Long = 1_000_000L

        /** How much longer than a growing file's own wait the stall limit lets its reader wait (#430). */
        val GROWTH_STALL_MARGIN: Duration = 5.seconds

        /** Late drops in one stats interval that make dropping worth SAYING, not just counting. */
        const val FRAME_DROP_WARN_PER_INTERVAL: Long = 5L

        /** How long teardown may take before close reports a compromised runtime. */
        val CLOSE_DEADLINE: Duration = 10.seconds

        /** Wake soon enough that a frame due in the next period is not missed. */
        val FRAME_WAKE: Duration = 5.milliseconds

        val COALESCE_WINDOW: Duration = SeekTiming.COALESCE_WINDOW_US.microseconds

        const val NO_POSITION: Long = Long.MIN_VALUE

        const val SCHEDULER_IDLE = 0
        const val SCHEDULER_ONE_FRAME = 1
        const val SCHEDULER_RUNNING = 2

        /** Warnings kept for the dump: enough for a session's story, bounded by contract. */
        const val WARNING_HISTORY_LIMIT = 64

        const val DEMUX_WORKER = "demux"
        const val VIDEO_DECODE_WORKER = "video decode"
        const val AUDIO_DECODE_WORKER = "audio decode"
        const val AUDIO_FEED_WORKER = "audio feed"
        const val VIDEO_SCHEDULE_WORKER = "video schedule"

        /** Not a worker: the sound decoder, which threw while its lane goes on (#1139). */
        const val SOUND_DECODER = "sound decoder"

        /** A new sound decoder that throws within this time is broken as the one before it was (#1139). */
        val SOUND_REPAIR_WINDOW = 5.seconds

        /** Not a worker: the sink reporting that it cannot play again, through the same channel. */
        const val AUDIO_DEVICE = "audio device"
    }
    // ---------------------------------------------------------------------------------------------
    // The actor, started LAST.
    //
    // Kotlin runs property initializers in declaration order, and this one starts a coroutine on
    // another thread that reads fields declared thousands of lines above. When it sat near the top
    // of the class the actor could run before the constructor had initialised the rest, and on a
    // three-core CI runner it did: the first pass touched a still-null atomic, the actor died inside
    // <init>, and its completion hook reported a compromised close before open was ever called.
    // Nothing below this declaration may start work on another thread.
    // ---------------------------------------------------------------------------------------------

    private val actor: Job = scope.async { runLoop() }.also { job ->
        job.invokeOnCompletion { cause ->
            // This hook runs only after the actor body has returned. Closing its dispatcher from inside
            // runClose would make the native WorkerDispatcher wait on its own termination forever.
            launchCloseFinalizer(cause)
        }
    }
}

/**
 * Rounds a wait up to something a dispatcher can actually wait for.
 *
 * A delay shorter than the scheduler's own resolution is not a shorter wait, it is a busy loop: the
 * call returns immediately, nothing has moved on, and the same too-short wait is computed again. One
 * millisecond is the resolution every dispatcher this engine runs on has, so that is the floor. The cost
 * is at most a millisecond of scheduling precision, which every rule here re-measures on its next pass
 * anyway.
 */
internal fun Duration.atLeastOneTick(): Duration = if (this < DISPATCHER_TICK) DISPATCHER_TICK else this

private val DISPATCHER_TICK: Duration = 1.milliseconds

/** How long playback may wait for data before an HLS stream steps down a variant (#376). */
private val VARIANT_STEP_DOWN_AFTER: Duration = 4.seconds

/** How long the player does not choose a variant that could not be opened (#1459). Media3 waits as long. */
private val VARIANT_LEFT_OUT_FOR: Duration = 60.seconds

/** How much media the read rate must cover before a step down trusts it (#376). */
private val VARIANT_STEP_DOWN_SAMPLE: Duration = 6.seconds

/** How far the link must exceed a lower variant's bitrate for a step down to choose it. */
private const val VARIANT_FIT_HEADROOM: Double = 1.2

/** How long a step up waits after a step down (#376). Doubled after each step up that did not last. */
private val VARIANT_STEP_UP_WAIT: Duration = 30.seconds

/** The longest wait between a step down and the next step up. */
private val VARIANT_STEP_UP_WAIT_MAX: Duration = 5.minutes

/** How far the link must exceed the higher bitrate: 1.5 leaves a third of it spare. */
private const val VARIANT_STEP_UP_HEADROOM: Double = 1.5

// Following an external clock (#91). The thresholds are the starting values of the design.
private const val EXTERNAL_ASK_INTERVAL_NANOS: Long = 50_000_000L
private const val EXTERNAL_DEADBAND_US: Long = 2_000L
private const val EXTERNAL_SEEK_US: Long = 150_000L
private const val EXTERNAL_SEEK_COOLDOWN_NANOS: Long = 1_000_000_000L
private const val EXTERNAL_SEEK_LATENCY_CAP_NANOS: Long = 2_000_000_000L
private const val EXTERNAL_MOVED_US: Long = 1_000L
private const val EXTERNAL_SILENT_NANOS: Long = 2_000_000_000L
private const val EXTERNAL_TRIM_STEP: Double = 0.0005

/**
 * The most requests of the public calls that wait in the mailbox (#483), latest-value settings
 * apart, which take one place per kind. A caller at a human pace keeps a handful waiting; one that
 * sends faster than the player applies them is refused past this, and never silently dropped.
 */
private const val MAX_WAITING_REQUESTS: Int = 1024

/** The most commands one pass of the actor runs before the rest of the pass, so nothing starves (#483). */
private const val MAX_COMMANDS_PER_PASS: Int = 64

/**
 * The shortest silence a gapless join writes where a picture outlasts its sound or starts before it
 * (#1162). Below it a few pictures are left out, so that two songs with a picture meet with no pause.
 */
internal const val JOIN_SILENCE_MIN_US: Long = 100_000L

/** How much later than the sound the first picture comes before the two are said to start apart (#1830). */
private const val LATE_PICTURE_US: Long = 100_000L

/** How far playback must move past a renewal of the item's address before another may run (#453). */
private const val RENEWAL_PROGRESS_NANOS: Long = 2_000_000_000L

/** The waits before the first attempts to open an item again after the network failed it (#461). */
private val RECONNECT_DELAYS: List<Duration> = listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds)

/** The wait between the attempts after [RECONNECT_DELAYS] (#461). */
private val RECONNECT_DELAY_MAX: Duration = 10.seconds

/** True when [uri] is read over a network, by its scheme (#461). */
internal fun readsOverNetwork(uri: String): Boolean {
    val scheme = uri.substringBefore("://", missingDelimiterValue = "")
    return scheme.isNotEmpty() && scheme.lowercase() in NETWORK_SCHEMES
}

// Holding the delay behind a live sender (#395).
/** How much faster than the caller's speed the player catches up: a second of delay in ten. */
private const val LIVE_CATCH_UP_SPEED: Double = 1.1

/** How far past the ready duration the delay may grow before the player catches up. */
private const val LIVE_CATCH_UP_ABOVE_US: Long = 500_000L

/** How close to the ready duration the catching up brings the delay. */
private const val LIVE_CATCH_UP_UNTIL_US: Long = 100_000L

/** How often the delay is looked at: often enough that catching up overshoots by 25 ms at most. */
private const val LIVE_DELAY_CHECK_NANOS: Long = 250_000_000L

/** How long the sound of [playback] has stood still since it last moved (#1147). */
private class OutputWatch(val playback: AudioPlayback) {
    private var positionUs = Long.MIN_VALUE
    private var moved = false
    private var stoodNanos = 0L
    private var lastNanos = 0L

    /** True when [position] is not the one of the last look, nor the first that was looked at. */
    fun moves(position: Long): Boolean = positionUs != Long.MIN_VALUE && position != positionUs

    /** One look at the sound's [position]. True once, when it stood for [limit] after it had moved. */
    fun standsFor(position: Long, now: Long, limit: Duration): Boolean {
        if (position != positionUs) {
            moved = positionUs != Long.MIN_VALUE
            positionUs = position
            stoodNanos = 0L
        } else {
            // A device that slept in between did not play, so one step counts for little.
            stoodNanos += (now - lastNanos).coerceIn(0L, 500_000_000L)
        }
        lastNanos = now
        if (!moved || stoodNanos < limit.inWholeNanoseconds) return false
        moved = false
        return true
    }
}

/** The actor's immutable terminal handoff, read only by its completion finalizer. */
private data class TerminalCloseOutcome(
    val reply: CompletableDeferred<Unit>,
    val failure: PlaybackException?,
)

/** How many reasons for a picture that was not drawn an item warns about; a reason can hold a changing number. */
private const val MAX_FRAME_FAILURES_WARNED = 16

/** How many external subtitle files of one item are read at the same time (#1386). */
private const val SUBTITLE_READS_AT_ONCE = 4

/** Where a seek on this source is cut: its length, unless that length is only an estimate (#422). */
internal val PlayerMediaSource.seekCeiling: Pts? get() = if (durationIsEstimate) null else duration

/**
 * A list that refuses every edit, also through the `java.util.List` a JVM caller sees, where a
 * plain read-only Kotlin list still has a working `remove`.
 */
private class ReadOnlyList<T>(private val items: List<T>) : AbstractList<T>() {
    override val size: Int get() = items.size

    override fun get(index: Int): T = items[index]
}

/** [value] doubled, held at [Long.MAX_VALUE] where it would wrap. */
internal fun saturatingDouble(value: Long): Long = if (value > Long.MAX_VALUE / 2) Long.MAX_VALUE else value * 2
