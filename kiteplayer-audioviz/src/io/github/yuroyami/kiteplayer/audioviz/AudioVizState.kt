@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.readings.UpcomingAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderStats
import io.github.yuroyami.kiteplayer.audioviz.viz.SurfaceMemory
import io.github.yuroyami.kiteplayer.audioviz.viz.requireFrameCap
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizFuture
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.ChoiceGene
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.NumberGene
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What the visualiser shows and how: the drawing, the palette, whether the director picks drawings
 * with the music, and the finishing pass. Make one with [rememberAudioVizState], or with the
 * [AudioVizState] function beside a player that outlives the composition, and show it with
 * [KiteAudioViz].
 *
 * A state may be shown by several [KiteAudioViz] views at once (#674). The largest draws the
 * drawings the state holds, and each further one shows the same picture.
 */
@Stable
public class AudioVizState internal constructor(
    feed: AudioVizFeed? = null,
    /** Makes the drawings, a new instance of each on every call. A browser calls it again for its tiles (#1299). */
    internal val drawings: () -> List<Visualization> = VizCatalog::create,
    private val clock: () -> VizClockReading,
) : AutoCloseable {
    private var analysisFeed by mutableStateOf(feed)
    private var eventCursor = feed?.timeline?.eventCursor()

    /** Shared analysis diagnostics while this view is attached. Poll values for telemetry. */
    public val analysisStats: AudioAnalysisStats? get() = analysisFeed?.stats

    /** Shared event retention and detector completion, separate from this view's cursor. */
    public val eventStats: AudioEventHistoryStats? get() = analysisFeed?.timeline?.eventStats

    /**
     * Events this state's own cursor discarded as too late: over 30 ms for a transient, over 3 s for
     * structure. That cursor reads on every display frame. A surface or a browser tile that takes
     * frames less often keeps a cursor of its own, which these counters do not include.
     */
    public val lateEventDiscards: Long get() = eventCursor?.lateDiscards ?: 0L

    /** Past events discarded on attachment, pause, discontinuity, long suspension or overflow, by the same cursor. */
    public val catchUpEventDiscards: Long get() = eventCursor?.catchUpDiscards ?: 0L

    /** Live structural events the same cursor dropped because a complete song map covered their time. */
    public val duplicateEventDiscards: Long get() = eventCursor?.duplicateDiscards ?: 0L

    /** The picture on screen, whichever view leads it, so it goes on when that view or its canvas changes (#1470). */
    internal val surface = SurfaceMemory()

    /** What the leading view reads its frames through. One for the state, so the next leader goes on from it. */
    internal val surfaceSource: AudioVizFrameSource by lazy(LazyThreadSafetyMode.NONE) { frameSource() }

    /** The feed this view reads, or null while unbound. */
    internal val boundFeed: AudioVizFeed? get() = analysisFeed

    private var lease: AudioVizSessions.Lease? = null

    /** Takes the analysis of [lease], and gives it back in [close]. Null shows the empty picture. */
    internal fun attach(lease: AudioVizSessions.Lease?) {
        this.lease?.close()
        this.lease = lease
        bind(lease?.feed)
    }

    /**
     * Stops listening to the player. The picture is empty from then on, and the analysis ends with
     * the last state that listens. Closing twice does nothing more. A state from
     * [rememberAudioVizState] closes itself. Call it on the thread the state is shown on.
     */
    override fun close() {
        if (lease != null) attach(null)
    }

    internal fun bind(feed: AudioVizFeed?) {
        analysisFeed = feed
        eventCursor = feed?.timeline?.eventCursor()
        sampledAnalysisRevision = null
        sampledMicros = null
        sampledAligned = null
        sampledHeld = false
        resetEpoch++
        sampleSerial++
        frame = SILENT
    }

    /** Every drawing, in the order the state was given them: the built-in catalogue unless it was given others. */
    public val catalogue: List<Visualization> = drawings().also { all ->
        val twice = all.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
        require(twice.isEmpty()) { "every drawing needs a name of its own, found twice: $twice" }
    }

    /** Changes the drawing at supported musical boundaries while [directed] is on. */
    public val director: VizDirector = VizDirector(catalogue)

    // The director's first pick is random, and a state that is not directed opens on it too.
    private var chosen by mutableStateOf(director.current)
    private var directing by mutableStateOf(false)

    /** The drawing to show. Setting it puts it on screen at once, and the director carries on from it. */
    public var drawing: Visualization
        get() = chosen
        set(value) {
            chosen = value
            director.show(value)
        }

    /** Whether the director changes the drawing with the music. Turning it off keeps what it was showing. */
    public var directed: Boolean
        get() = directing
        set(value) {
            if (directing && !value) {
                director.endChange()
                chosen = director.current
            }
            directing = value
        }

    /**
     * The colours the drawings use. [VizPalette.Artist] by default.
     *
     * [VizPalette.Artist] shows each drawing in its own colours, and a drawing without colours of
     * its own in Prism. Any other palette, Prism included, is an explicit choice that every drawing
     * follows.
     */
    public var palette: VizPalette by mutableStateOf(VizPalette.Artist)

    /** Parts of the finishing pass to leave out, for every drawing. */
    public var switches: PostSwitches by mutableStateOf(PostSwitches.All)

    /**
     * Keeps the spectrum, the colours and the shapes, and damps what throws the picture about.
     *
     * The camera stops punching, shaking and cutting, the trail stops swimming, every change of
     * drawing becomes a plain fade, and the flash guard allows no flash of the shared light. A way
     * of changing that the director's `preferred` names still wins, except the strobe, which is
     * never used.
     *
     * [rememberAudioVizState] starts it from the system's own setting: Reduce Motion on iOS and
     * macOS, the reduced-motion preference of the browser, and Remove animations on Android. The
     * desktop JVM has no setting that can be read for every system, so there it starts false. It
     * stays writable, so an app with its own setting can set it.
     *
     * This is not a promise of no flashing at all. The guard scales only the shared light: a
     * drawing's own bright marks and the finishing pass are outside it. What is measured is that the
     * captured output of every drawing stays inside the general policy of at most three flashes a
     * second, as it does without reduced motion. Do not label this setting "no flashing".
     */
    public var reducedMotion: Boolean by mutableStateOf(false)

    /**
     * False draws the background alone.
     *
     * The audio is untouched: the analysis keeps running and the player keeps playing. A viewer who
     * turns the picture off keeps the music.
     */
    public var visible: Boolean by mutableStateOf(true)

    /** How much of the canvas trailing drawings render at, and whether that may drop when frames run slow. */
    public val quality: RenderQuality = RenderQuality()

    /**
     * Frames a second to redraw at, or 0 for every display frame.
     *
     * A cap under the display's rate skips display frames: 60 on a 120 Hz phone draws every second
     * frame and halves the work, and 60 on a 60 Hz display changes nothing. The analysis and the
     * player are untouched; only the drawing and the director run at this rate.
     *
     * A cap from 1 to 9 is refused with an [IllegalArgumentException]: one step of a drawing moves it
     * by 0.1 seconds at most, so under 10 frames a second it would fall behind the music.
     */
    public var framesPerSecond: Int
        get() = frameCap
        set(value) {
            requireFrameCap(value)
            frameCap = value
        }

    private var frameCap by mutableStateOf(0)

    /** How long each part of the last frame took. */
    public val stats: RenderStats = RenderStats()

    private var wantedDisplayDelay by mutableStateOf<Duration?>(null)

    /**
     * Estimated drawing-to-display delay. Null estimates one refresh period from frame callbacks,
     * initially 1/60 second. Set a measured route-specific estimate when one is available. Frame
     * callback timing is not presentation feedback; this value remains an estimate.
     */
    public var displayDelay: Duration?
        get() = wantedDisplayDelay
        set(value) {
            require(value == null || (value.isFinite() && value >= Duration.ZERO))
            wantedDisplayDelay = value
        }

    /** The estimate used by the latest sample, in presentation time. */
    public var estimatedDisplayDelay: Duration by mutableStateOf(INITIAL_REFRESH_NANOS.nanoseconds)
        private set

    /** The drawing on screen now: the director's choice while [directed] is on, otherwise [drawing]. */
    public val showing: Visualization get() = if (directing) director.current else chosen

    /** Changes a couple of genes in the recipe of the drawing on screen, now rather than at the next accepted boundary. */
    public fun mutate() {
        showing.genes?.mutateNow()
    }

    /** The analyses already made and not yet heard, for drawings that move ahead of a beat. */
    internal val future: VizFuture = object : VizFuture {
        override fun nextEvent(kind: AudioEventKind): UpcomingAudioEvent? {
            val at = sampledMicros ?: return null
            val feed = analysisFeed ?: return null
            if (sampledRate <= 0.0) return null
            val event = feed.timeline.nextEvent(at, kind) ?: return null
            if (event.generation != sampledGeneration || event.analysisRevision != sampledAnalysisRevision ||
                feed.timeline.generation != sampledGeneration || feed.timeline.revision != sampledAnalysisRevision) return null
            val seconds = ((event.detection.ptsMicros - at) / 1_000_000.0 / sampledRate).toFloat()
            return if (seconds in 0f..0.1f) UpcomingAudioEvent(event, seconds) else null
        }

        override fun at(secondsAhead: Float): SpectrumFrame? {
            val at = sampledMicros ?: return null
            val feed = analysisFeed ?: return null
            if (sampledRate <= 0.0 || secondsAhead !in 0f..0.1f) return null
            return feed.timeline.ahead(at, (secondsAhead * sampledRate).toFloat())
                ?.takeIf { it.generation == sampledGeneration && it.analysisRevision == sampledAnalysisRevision }
        }

        override val nextOnsetSeconds: Float
            get() {
                val at = sampledMicros ?: return -1f
                val feed = analysisFeed ?: return -1f
                if (sampledRate <= 0.0 || feed.timeline.generation != sampledGeneration || feed.timeline.revision != sampledAnalysisRevision) return -1f
                val mediaSeconds = feed.timeline.nextOnsetSeconds(at)
                val seconds = (mediaSeconds / sampledRate).toFloat()
                return if (seconds in 0f..0.1f) seconds else -1f
            }
    }

    /**
     * The analysis the picture draws this frame, for a level meter beside it or a
     * `VisualizerSurface` of the application's own (#1299). It is snapshot state, so reading it
     * while drawing redraws with every frame.
     *
     * It moves on while a [KiteAudioViz] shows this state and [visible] is true, and it is the
     * silent frame before that. The levels and the bands are always there. The features that only
     * some drawings read are filled while a drawing on screen asks for them. Its hits are those
     * since the last display frame, so a reader that skips frames misses the hits of those.
     */
    @AudioVizAuthoringApi
    public var frame: SpectrumFrame by mutableStateOf(SILENT)
        private set

    private var sampledMicros: Long? = null
    private var sampledAligned: SpectrumFrame? = null
    private var sampledHeld = false
    private var sampleSerial = 0L
    private var resetEpoch = 0L
    private var sampledGeneration: Generation? = null
    private var sampledAnalysisRevision: Long? = null
    private var sampledRate = 0.0
    private var previousFrameNanos: Long? = null
    private var refreshNanos = INITIAL_REFRESH_NANOS
    private val refreshIntervals = LongArray(9)
    private val refreshScratch = LongArray(9)
    private var refreshCount = 0
    private var refreshIndex = 0

    /** The refresh period of the display, in milliseconds, as the frame callbacks show it. */
    internal val refreshMillis: Float get() = refreshNanos / 1_000_000f

    /**
     * True once the clock of the player has stood still for [REST_NANOS] and nothing was changed: the
     * picture has come to rest, and the loops that draw it wait (#1304).
     */
    internal var resting: Boolean by mutableStateOf(false)
        private set
    private var stillNanos = 0L
    private var lastReading: VizClockReading? = null
    private var lastControls = 0

    /** Browsers open over this state. Their tiles need the analysis while the picture is hidden. */
    internal var browsers: Int by mutableStateOf(0)

    /** Starts the picture again after a change that the clock does not show. */
    internal fun wake() {
        stillNanos = 0L
        resting = false
    }

    /** Whether the clock runs, or a control that Compose does not see moved since the last frame. */
    internal fun movedOn(reading: VizClockReading = clock()): Boolean =
        (reading.positionMicros != null && reading.rate != 0.0) || reading != lastReading || controls() != lastControls

    /** The settings that are plain values, as one number that moves when any of them does. */
    private fun controls(): Int {
        val drawing = showing
        var sum = quality.scale.toRawBits() * 31 + if (quality.dynamic) 1 else 0
        for (i in drawing.params.indices) sum = sum * 31 + drawing.params[i].value.toRawBits()
        drawing.genes?.let { sum = sum * 31 + it.changes }
        drawing.genes?.all?.let { genes ->
            for (i in genes.indices) {
                sum = sum * 31 + when (val gene = genes[i]) {
                    is NumberGene -> gene.target.toRawBits()
                    is ChoiceGene -> gene.value
                }
            }
        }
        return sum
    }

    private fun noteStill(frameTimeNanos: Long, reading: VizClockReading) {
        // A change of drawing goes on under a pause until it is through.
        if (movedOn(reading) || (directing && director.changing)) {
            lastReading = reading
            lastControls = controls()
            wake()
        }
        if (stillNanos == 0L) stillNanos = frameTimeNanos
        if (frameTimeNanos - stillNanos > REST_NANOS) resting = true
    }

    /** Forgets what every event cursor has read, for a stall, a new track or a new feed. */
    private fun resetCursors() {
        eventCursor?.reset()
        resetEpoch++
    }

    /**
     * A reader of this state that may skip display frames, such as a surface capped below the
     * display rate. It keeps an event cursor of its own, so it gets every event once at its own
     * rate. Reading [frame] on a slower clock would lose the events of the frames it skips.
     *
     * The cursor treats a step of more than 250 ms of media time between two takes as a jump and
     * drops the events it spans. A reader that takes a frame 15 times a second at four times speed
     * takes one every 267 ms of media, so it receives none.
     */
    internal fun frameSource(): AudioVizFrameSource = AudioVizFrameSource(this)

    /** The frame for [source]: the moment last sampled, with every event since its last take. */
    internal fun frameFor(source: AudioVizFrameSource): SpectrumFrame {
        if (source.serial == sampleSerial) return source.frame
        val at = sampledMicros
        val feed = analysisFeed
        val next = if (at == null || feed == null) {
            source.forget()
            SILENT
        } else {
            source.follow(feed, resetEpoch)
            val aligned = sampledAligned
            val delivery = source.cursor?.sample(at, paused = sampledHeld || aligned == null)
            val sampled = if (delivery != null) (aligned ?: SILENT).withDeliveredEvents(delivery) else aligned ?: SILENT
            // A paused picture keeps its levels but carries no beat progression.
            if (sampledHeld) sampled.withPulseHeld() else sampled
        }
        source.serial = sampleSerial
        source.frame = next
        return next
    }

    /** Samples the analysis for the moment this frame reaches the eye. Called once a display frame. */
    internal fun nextFrame(frameTimeNanos: Long? = null): SpectrumFrame {
        if (frameTimeNanos != null) {
            val interval = previousFrameNanos?.let { frameTimeNanos - it }
            if (interval != null && interval > 250_000_000L) resetCursors()
            // A stall is not a new refresh rate. This estimates cadence only, never the media clock.
            if (interval != null && interval in 4_000_000L..50_000_000L) {
                refreshIntervals[refreshIndex] = interval
                refreshIndex = (refreshIndex + 1) % refreshIntervals.size
                refreshCount = minOf(refreshCount + 1, refreshIntervals.size)
                refreshIntervals.copyInto(refreshScratch, endIndex = refreshCount)
                refreshScratch.sort(0, refreshCount)
                // A missed callback is a multiple of the period, not evidence of a slower panel.
                refreshNanos = refreshScratch[(refreshCount - 1) / 2]
            }
            previousFrameNanos = frameTimeNanos
        }
        estimatedDisplayDelay = displayDelay ?: refreshNanos.nanoseconds
        val reading = clock()
        if (frameTimeNanos != null) noteStill(frameTimeNanos, reading)
        val feed = analysisFeed
        // The analysis runs ahead of the sound. This is where the picture moves on to the next song.
        reading.positionMicros?.let { feed?.timeline?.follow(reading.generation, it) }
        val revision = feed?.timeline?.revision
        val changed = sampledGeneration != reading.generation || sampledRate != reading.rate || sampledAnalysisRevision != revision
        sampledAnalysisRevision = revision
        sampledGeneration = reading.generation
        sampledRate = reading.rate
        val at = reading.positionMicros?.let {
            it + (estimatedDisplayDelay.inWholeNanoseconds / 1_000.0 * reading.rate).toLong()
        }
        sampledMicros = at
        sampleSerial++
        if (at == null || feed == null || feed.timeline.generation != reading.generation) {
            resetCursors()
            sampledAligned = null
            sampledHeld = false
            frame = SILENT
            return frame
        }
        if (changed) resetCursors()
        val aligned = feed.timeline.interpolated(at)?.takeIf {
            it.generation == reading.generation && it.analysisRevision == revision
        }
        val held = reading.rate == 0.0
        sampledAligned = aligned
        sampledHeld = held
        val delivery = eventCursor?.sample(at, paused = held || aligned == null)
        val sampled = if (delivery != null) (aligned ?: SILENT).withDeliveredEvents(delivery) else aligned ?: SILENT
        // A paused picture keeps its levels but carries no beat progression.
        val next = if (held) sampled.withPulseHeld() else sampled
        frame = next
        return next
    }
}

/**
 * An [AudioVizState] that listens to [player] until [AudioVizState.close], outside any composition.
 *
 * For an application that keeps its player where the screen cannot end it, such as a `ViewModel` on
 * Android. Keep the state beside the player and close it first. The analysis then runs on while the
 * phone turns or the screen is closed, so the drawing, the colours, the pulse and the loudness are
 * where they were when the picture comes back (#1460).
 *
 * [songScan] and [songMapStore] are as in [rememberAudioVizState]. [AudioVizState.reducedMotion]
 * starts false, because the system's setting is read in a composition: set it from there.
 * A player that is already closed gives a state that shows the empty picture.
 *
 * Call it on the thread the state is shown on, which is the main thread on a phone.
 *
 * [drawings] is as in [rememberAudioVizState].
 */
public fun AudioVizState(
    player: KitePlayer,
    songScan: SongScanPolicy = SongScanPolicy.Default,
    songMapStore: SongMapStore = SongMapStore.None,
    drawings: () -> List<Visualization> = VizCatalog::create,
): AudioVizState = stateFor(player, drawings).also { state ->
    state.attach(playerAudioVizSessions.acquireOrNull(player) { it.configureScan(songScan, songMapStore) })
}

private fun stateFor(player: KitePlayer, drawings: () -> List<Visualization>): AudioVizState =
    AudioVizState(drawings = drawings) {
        val reading = player.audioClock()
        VizClockReading(reading.position?.micros, reading.rate, reading.generation)
    }

/**
 * An [AudioVizState] that listens to [player] for as long as it stays in the composition.
 *
 * Remember it next to the player rather than inside the audio-only branch, so the analysis is
 * already running when a song starts. [songScan] decides which items a background scan may read
 * to build a song map; see docs/audioviz-song-scan-api.md.
 *
 * Its [AudioVizState.reducedMotion] starts from the system's reduce-motion setting where the platform
 * has one (#964).
 *
 * [songMapStore] keeps finished maps between runs, so a song played before is mapped from its
 * first note instead of scanned again. Give it a directory of the application's own, with
 * [SongMapStore.inDirectory]. Without one, a map lives only as long as the process.
 *
 * What a viewer chose is saved with the composition, so a phone that turns shows the same drawing in
 * the same colours with the same settings (#1460). A palette made by the application is not saved,
 * because only the built-in ones can be found again by name. The analysis starts over; to keep that
 * too, hold a state made with the [AudioVizState] function beside the player.
 *
 * [drawings] makes the drawings of this state, for an application that adds its own or leaves some
 * out: `{ VizCatalog.create() + MyDrawing() }`. The director chooses among them and the browser shows
 * them. The browser calls it again for its tiles, so it must make new instances on every call, each
 * with a name of its own. It is read once, when the state is made. docs/audioviz-custom-drawings.md
 * shows how to write one.
 */
@Composable
public fun rememberAudioVizState(
    player: KitePlayer,
    songScan: SongScanPolicy = SongScanPolicy.Default,
    songMapStore: SongMapStore = SongMapStore.None,
    drawings: () -> List<Visualization> = VizCatalog::create,
): AudioVizState {
    val systemCalm = systemReducesMotion()
    val choices = Saver<AudioVizState, ArrayList<String>>(
        save = { it.choices(systemCalm) },
        restore = { saved -> stateFor(player, drawings).also { it.reducedMotion = systemCalm; it.choose(saved) } },
    )
    val state = rememberSaveable(player, saver = choices) { stateFor(player, drawings).also { it.reducedMotion = systemCalm } }
    DisposableEffect(player, state) {
        // Configured before a new feed attaches, because attaching starts its scanner (#289).
        // A player that is already closed refuses the tap. The view then shows the empty picture.
        state.attach(playerAudioVizSessions.acquireOrNull(player) { it.configureScan(songScan, songMapStore) })
        onDispose { state.close() }
    }
    // A later composition with another policy or store reaches the shared feed as well.
    SideEffect { state.boundFeed?.configureScan(songScan, songMapStore) }
    return state
}

/**
 * One reader's view of an [AudioVizState]: its frames, with the events it has not seen yet.
 *
 * Take a frame with [take] as often or as rarely as the reader draws. Two readers of one state do
 * not take events from each other.
 */
internal class AudioVizFrameSource(private val state: AudioVizState) {
    internal var cursor: AudioEventCursor? = null
        private set
    private var feed: AudioVizFeed? = null
    private var epoch = -1L
    internal var serial = -1L
    internal var frame: SpectrumFrame = SILENT

    fun take(): SpectrumFrame = state.frameFor(this)

    /** Reads from [feed]'s events, starting afresh when the feed changed or the state reset its cursors. */
    fun follow(feed: AudioVizFeed, resetEpoch: Long) {
        if (this.feed !== feed) {
            this.feed = feed
            cursor = feed.timeline.eventCursor()
        } else if (epoch != resetEpoch) {
            cursor?.reset()
        }
        epoch = resetEpoch
    }

    /** No feed or no clock: the next reading starts afresh. */
    fun forget() {
        cursor?.reset()
        epoch = -1L
    }
}

internal data class VizClockReading(
    val positionMicros: Long?,
    val rate: Double = 1.0,
    val generation: Generation = Generation.Initial,
)

private const val INITIAL_REFRESH_NANOS = 16_666_667L

/** Every drawing stands still five seconds after a pause, see PausedPictureTest. */
private const val REST_NANOS = 6_000_000_000L

private val SILENT = SpectrumFrame.silent(BAND_COUNT, SCOPE_POINTS)
