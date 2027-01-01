package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoRuns
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.network.RequestNotes
import io.github.yuroyami.kiteplayer.network.webVttWithBlocks
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import io.github.yuroyami.kiteplayer.webm.Webm
import io.github.yuroyami.kiteplayer.webm.WebmUnsupportedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.microseconds

/**
 * The reader of a DASH item played as HLS (#295). It reads as the master playlist of
 * [presentation], answers the address of each media playlist with a playlist written from the
 * manifest, and opens every other address, a segment or an initialization the manifest named,
 * through [openUrl] once [policy] accepts it.
 *
 * A static presentation writes each media playlist once. A live one writes it again whenever
 * FFmpeg loads it, and fetches the manifest again through [refetch] once its minimum update period
 * has passed, from the address its `Location` names when it names one (#404). Its window follows
 * the time of day that its `UTCTiming` names, read through [DashLiveClock], or else the device's,
 * which [nowMicros] gives. The media sequence stays continuous across those loads even when a
 * refreshed manifest counts its segments from a different number.
 *
 * A [DashSegmentBase] representation names its segments only in its file's segment index, which
 * this reads through [openUrl] the first time the representation's playlist is asked for: the
 * `sidx` of an MP4 file, or the `Cues` of a WebM one (#401).
 *
 * A manifest of several Periods plays as one presentation (#403). Each track's playlist joins the
 * matching representation of every Period, and names its segments and initializations under this
 * reader's own host, where each segment is served moved onto the presentation's timeline: the
 * timeline of the first Period's picture, which a single-Period manifest keeps untouched. An MP4
 * segment is written against the initialization of the first Period listed for its track, the only
 * one its playlist names, because FFmpeg's MP4 reader keeps the first it reads for the whole
 * stream. The segment loses the samples from its Period's end on. A WebM track's playlist names
 * one header too, which FFmpeg's Matroska reader keeps, and a later Period's clusters take that
 * header's track numbers. A WebM or MPEG-TS segment keeps every sample, so media that runs past
 * its Period's end overlaps the next Period; packagers end a Period's last segment at its end, as
 * the fixtures do.
 *
 * Every address of this reader's own host that a playlist hands out stays resolvable for as long as
 * the playlist is valid (#405): for the reader's life in a static presentation, and in a live one
 * for as long as the track's current playlist or the one before lists it. An initialization read
 * for a joined Period or an MP4 subtitle segment is kept while something still listed needs it,
 * within [initBudgetBytes] for all of them together, and read again when it is asked for after it
 * went (#407).
 *
 * A presentation whose Periods change codec is cut into stream runs (#706), which [DashRuns]
 * plans. The reader serves one run, from its first Period to its last, with playlists that end
 * there. [startAt] picks the run before the first read. A reader never asked serves the first run
 * of a finished presentation, and the last listed run of a live one. The player opens each later
 * run in an open of its own.
 *
 * A live presentation is planned again at each refresh of its manifest. A run counts as listed once
 * each of its picture and sound tracks lists a segment at the reader's clock. Only listed runs are
 * named in [runs] or served. Once the run after the served one is listed, the served run's
 * playlists end, and [runs] states where the run ends in this open's time.
 */
internal class DashHlsMediaIo(
    private var presentation: DashHlsPresentation,
    private var manifest: DashManifest,
    private val manifestUrl: String,
    private val policy: DashUrlPolicy,
    private val openUrl: suspend (String) -> MediaIo,
    private val refetch: (suspend (url: String) -> DashManifest)?,
    private val nowMicros: () -> Long,
    private val bitsPerSecond: () -> Long? = { null },
    /** Called once when this reader closes, for what its segment readers depend on, such as the client. */
    private val release: () -> Unit = {},
    /** The `Date` header of a URL's response, for a live clock whose `UTCTiming` reads one. */
    private val fetchDate: suspend (url: String) -> String? = { null },
    /** How many bytes of initializations this reader keeps at most, together. */
    private val initBudgetBytes: Long = MAX_INIT_BYTES,
    /** Told of each live manifest fetched again, so the locations its segments come from follow it (#440). */
    private val onManifest: suspend (DashManifest) -> Unit = {},
    /** The newest refusal of a request a reader of this item made, once (#453). */
    private val refusal: () -> io.github.yuroyami.kiteplayer.SourceRefusal? = { null },
    /**
     * A reader of a media or initialization segment that the transport may keep in a segment store
     * (#547), or null for a transport with no store. Only a presentation that has ended uses it.
     */
    private val openSegment: (suspend (String) -> MediaIo)? = null,
    /** A reader at a byte offset whose first request carries the range (#619), or null to open and seek. */
    private val openRange: (suspend (String, Long, Long?) -> MediaIo)? = null,
    /** Told what each address is, or null (#1578). */
    private val notes: RequestNotes? = null,
    /** The Period [presentation] was made from, or null for the manifest's first (#1018). */
    standIn: DashPeriodTiming? = null,
    /** A clock that never goes back, in microseconds, which says when a refresh is due (#1179). */
    private val elapsedMicros: () -> Long = nowMicros,
    /** A reader of a segment the server may still be writing (#1406), or null for a transport that reads only whole responses. */
    private val openArriving: (suspend (String) -> MediaIo)? = null,
    /** The keys of a protected presentation (#1514), or null. What is written here is written plain, and FFmpeg decrypts the rest. */
    private val keys: io.github.yuroyami.kiteplayer.network.StreamKeys? = null,
    /** Fetches the content of a Period that the manifest names by address (#1584), or null when nothing may be asked. */
    fetchPeriods: (suspend (url: String, limit: Long, what: String) -> ByteArray)? = null,
) : MediaIo, MediaIoRuns, io.github.yuroyami.kiteplayer.network.InbandEventSource {

    private val answers = RemoteAnswers.of(manifestUrl)
    private val remotePeriods = DashRemotePeriods(policy, answers, fetchPeriods) { it.openedWith(keys) }

    private var master = presentation.master.encodeToByteArray()
    private var position = 0
    private var closed = false
    private var warningSink: (PlaybackWarning) -> Unit = {}

    /** How many fetches of the live manifest failed since the last good one. */
    private var failedRefreshes = 0

    private val lock = Mutex()
    private val written = HashMap<String, String>()

    /** The addresses the playlists of a presentation that has ended named as segments or initializations (#547). */
    private val named = HashSet<String>()

    /** The segments of each file read by its index, on the file's own media time, by the file and its index's place. */
    private val indexed = HashMap<String, IndexedFile>()

    /** One read at a time of each file's index that is not in [indexed] yet (#1853). */
    private val indexTurns = HashMap<String, Mutex>()
    private val sequences = HashMap<String, LiveSequence>()

    /** The subtitle segments served as WebVTT, by the address their playlist names them under. */
    private val conversions = HashMap<String, Conversion>()

    /** The initialization segments read, by address and range, the least recently used first. */
    private val inits = LinkedHashMap<String, ByteArray>()

    /**
     * The initializations the playlists of a presentation that has ended name at the server, by address
     * and range. FFmpeg asks for them again after every seek, so they are kept in [inits] (#1861).
     */
    private val servedInits = HashSet<String>()

    /** One read at a time of each initialization that is not kept yet. */
    private val initTurns = HashMap<String, Mutex>()

    /** The bytes of every initialization in [inits] together. */
    private var initBytes = 0L

    /** The segments and initializations of joined Periods, by the address their playlist names them under. */
    private val pieces = HashMap<String, Piece>()

    /**
     * Each segment address a live playlist lists, with its track and its start on the plan's
     * timeline, and for each track the start of the latest segment FFmpeg asked for. FFmpeg never
     * reads behind that segment in a live playlist, so each reload lists from it (#969).
     */
    private val segmentStarts = HashMap<String, SegmentStart>()

    /**
     * How much later than the manifest says the segments of a live stream come, as two in a row showed
     * (#1895). The playlists list each segment that much later. Under [lock].
     */
    private var lateMicros = 0L

    /** How late the last segment of each track came, 0 for one that was there at its time. Under [lock]. */
    private val lastLateMicros = HashMap<String, Long>()

    /** How many segments in a row were there at the first request. Under [lock]. */
    private var onTime = 0
    private val readFrom = HashMap<String, Long>()

    /**
     * The start on the plan's timeline of each segment whose `emsg` boxes are read (#702), by its
     * address and the byte it starts at, and the events found in them that were not taken yet.
     */
    private val inbandStarts = LinkedHashMap<String, InbandStart>()
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private val inbandFound = kotlin.concurrent.atomics.AtomicReference(emptyList<Pair<Long, io.github.yuroyami.kiteplayer.TimedEvent>>())

    /** For each track, the first segment FFmpeg asked for (#706). */
    private val firstAsked = HashMap<String, SegmentStart>()

    /**
     * For each track of a live presentation, the addresses of this reader's own host that its
     * current playlist and the one before it list. Nothing else is kept (#405).
     */
    private val listed = HashMap<String, Listed>()

    /** The tracks whose set or representation a live refresh dropped, each reported once (#406). */
    private val goneReported = HashSet<String>()

    /** The Periods of each track whose segments were refused, each reported once (#706). */
    private val skippedPeriods = HashSet<String>()

    /**
     * The initialization each MP4 or WebM track of joined Periods is written against, by the HLS
     * track's address: that of the first Period listed for it. It is kept for the reader's life,
     * because a live server may drop a Period's files once the Period leaves the window.
     */
    private val baseInits = HashMap<String, ByteArray>()

    /** The MP4 track of each of [baseInits]. */
    private val baseTracks = HashMap<String, Fmp4.Track>()

    /**
     * The Period whose timeline the presentation keeps: the first of the manifest at the open, or
     * the first of the stream run this reader serves (#706).
     */
    private var reference: DashPeriod = manifest.periods.first()
    private var referenceStartMicros: Long = manifest.periodTimings().first().startMicros

    /**
     * The Period the presentation's tracks were taken from: the widest of the stream run, which
     * may come after [reference] (#1018).
     */
    private var tracksPeriod: DashPeriod = standIn?.period ?: reference
    private var tracksStartMicros: Long = standIn?.startMicros ?: referenceStartMicros

    /** The presentation time offset of the reference Period's picture, or else its sound, whose timeline the presentation keeps. */
    private var referenceOffsetMicros: Long = offsetOf(presentation)

    /** The keys of the Periods of the stream run this reader serves, or null for every Period (#706). */
    private var runKeys: Set<String>? = null

    /** The key this reader gave the stream run it serves, which it keeps while the run plays (#706). */
    private var runKey: String? = null

    /** The stream runs of a live presentation as its last plan cut them, or null while it is one run (#706). */
    private var liveRuns: List<DashRunPlan>? = null

    /** The listed runs of a live presentation, as the last playlist saw them, for [publish]. */
    private var liveListing: LiveListing? = null

    /** True for a live reader opened by a run's key: its playlists start at the run's first segment. */
    private var startAtFirstSegment = false

    /** The initializations a live plan read, by address and range, since it runs under [lock]. */
    private val planInits = LinkedHashMap<String, ByteArray>()

    /** The stream runs as the plan left them, or null for a presentation of one run (#706). */
    @kotlin.concurrent.Volatile
    private var snapshot: SourceRuns? = null

    /** Guards the plan of the stream runs, which is made once, before the first playlist. */
    private val runLock = Mutex()
    private var planned = false
    private var fetchedAtMicros = elapsedMicros()

    /** Where a refresh fetches the manifest: the address it came from, or the last `Location` it named. */
    private var manifestAddress: String = allowedLocation(manifest) ?: manifestUrl

    // A clock's address may be relative, to the manifest's own, and the policy judges it as any other.
    private val clock = DashLiveClock(
        manifest.utcTimings,
        nowMicros,
        // The clock is not media, so it never meets a segment store.
        fetchText = { url ->
            fetch(DashManifestParser.resolveUrl(manifestUrl, url, policy), null, MAX_TIME_BYTES, segment = false).decodeToString()
        },
        fetchDate = { url -> fetchDate(DashManifestParser.resolveUrl(manifestUrl, url, policy)) },
        // The manifest's own response, the last word before the device's clock (#966).
        manifestDate = { fetchDate(manifestAddress) },
        elapsedMicros = elapsedMicros,
    )

    override val size: Long get() = master.size.toLong()
    override val seekable: Boolean get() = true
    override val location: String get() = presentation.masterAddress
    override val contentType: String get() = HLS_MEDIA_TYPE

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IllegalStateException("read after close")
        // A live reader never asked serves its last listed run, whose stand-in the master is (#706).
        if (!planned) choose(null)
        if (length == 0) return 0
        if (position >= master.size) return -1
        val count = minOf(length, master.size - position)
        master.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun seek(position: Long) {
        require(position in 0L..size) { "seek to $position outside 0..$size" }
        this.position = position.toInt()
    }

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        warningSink = sink
    }

    override fun networkBitsPerSecond(): Long? = bitsPerSecond()

    override fun takeRefusal(): io.github.yuroyami.kiteplayer.SourceRefusal? = refusal()

    override val streamRuns: MediaIoRuns get() = this

    override suspend fun startAt(key: String): Boolean = choose(key)

    override fun runs(): SourceRuns? = snapshot

    /**
     * Cuts the presentation into stream runs, once, and serves run [key], or the first run when
     * [key] is null or not listed (#706). True when the presentation lists [key].
     */
    private suspend fun choose(key: String?): Boolean = runLock.withLock {
        if (planned) return@withLock key != null && runKey == key
        planned = true
        if (manifest.periods.size < 2) return@withLock false
        if (manifest.isDynamic) return@withLock chooseLive(key)
        val runs = DashRuns.plan(manifest) { timing, _, representation -> initializationOf(timing, representation, null, ::cachedInit) }
        if (runs.size < 2) return@withLock false
        val listed = key?.let { wanted -> runs.indexOfFirst { it.key == wanted } } ?: -1
        val index = listed.coerceAtLeast(0)
        val run = runs[index].let { asked -> if (asked.timings.first().period.loadsLater) loaded(asked) else asked }
        serveRun(run, index > 0)
        snapshot = SourceRuns(
            runs.map { SourceRun(it.key, it.durationMicros?.let(::Pts)) },
            playing = index,
            endsAt = run.durationMicros?.let(::Pts),
            live = false,
        )
        listed >= 0
    }

    /**
     * The stream run that stands for [slot], a Period whose content is loaded only now that it is about to play (#1584). A slot
     * that gives nothing fails the open, and the player then leaves the run out.
     */
    private suspend fun loaded(slot: DashRunPlan): DashRunPlan {
        val timing = slot.timings.single()
        val content = remotePeriods.contentOf(manifest, timing)
            // What the manifest itself holds for the slot stands in for an answer that never came.
            .ifEmpty { listOf(timing.period.copy(startMicros = timing.startMicros, durationMicros = timing.durationMicros).also { it.loadsLater = false }) }
            .filter(DashHls::carries)
        if (content.isEmpty()) {
            throw io.github.yuroyami.kiteplayer.PlaybackException(
                io.github.yuroyami.kiteplayer.PlaybackError.NotMedia(manifestUrl, "the Period loaded for ${timing.startMicros.microseconds} gave nothing that plays"),
            )
        }
        manifest = manifest.copy(periods = manifest.periodTimings().flatMap { if (it.key == timing.key) content else listOf(it.period) })
        // One open plays one form, and a second form in the same slot has no open to play in.
        val runs = DashRuns.plan(manifest.copy(periods = content)) { at, _, representation -> initializationOf(at, representation, null, ::cachedInit) }
        for (left in runs.drop(1)) warningSink(PlaybackWarning.SegmentSkipped(manifestUrl, "a part of the ad slot at ${left.timings.first().startMicros.microseconds} is in another codec than its start"))
        return runs.first()
    }

    /**
     * Plans a live presentation's stream runs at the open, and serves run [key] when it is listed,
     * from its first segment, or else the last listed run (#706). True when it serves [key].
     */
    private suspend fun chooseLive(key: String?): Boolean {
        val now = clock.nowMicros()
        val runs = DashRuns.plan(manifest) { timing, _, representation -> initializationOf(timing, representation, now, ::cachedInit) }
        if (runs.size < 2) return false
        val listed = runs.indices.filter { isListed(runs[it], now) }
        val asked = key?.let { wanted -> runs.indexOfFirst { it.key == wanted } }?.takeIf { it in listed }
        val index = asked ?: listed.lastOrNull() ?: 0
        serveRun(runs[index], index > 0)
        liveRuns = runs
        startAtFirstSegment = asked != null
        return asked != null
    }

    /**
     * Serves [run] from here on, with a stand-in made from its widest Period when [ownStandIn]
     * (#706, #1018). The first run keeps the stand-in the reader was made with, which the door
     * chose by the manifest's attributes alone and whose master may already have been measured.
     */
    private fun serveRun(run: DashRunPlan, ownStandIn: Boolean) {
        if (ownStandIn) {
            val first = run.timings.first()
            presentation = DashHls.presentation(run.standIn.period, live = manifest.isDynamic)
            master = presentation.master.encodeToByteArray()
            reference = first.period
            referenceStartMicros = first.startMicros
            tracksPeriod = run.standIn.period
            tracksStartMicros = run.standIn.startMicros
            referenceOffsetMicros = offsetOf(presentation)
        }
        runKeys = run.timings.mapTo(HashSet()) { it.key }
        runKey = run.key
    }

    /**
     * The initialization of [representation] in [timing]'s Period, for the plan of the stream runs,
     * read through [read], or null. [now] is the reader's clock, which a live plan needs.
     */
    private suspend fun initializationOf(
        timing: DashPeriodTiming,
        representation: DashRepresentation,
        now: Long?,
        read: suspend (String, LongRange?) -> ByteArray,
    ): ByteArray? {
        val plan = DashManifestParser.timedPlan(
            manifest, timing.period, representation, policy, now,
            periodStartMicros = timing.startMicros, periodDurationMicros = timing.durationMicros,
        )
        val url = plan?.initializationUrl ?: representation.segmentBase?.initializationUrl ?: return null
        val range = if (plan != null) plan.initializationRange else representation.segmentBase?.initializationRange
        return read(url, range)
    }

    /**
     * An initialization for a live plan made under [lock], read once and kept for later plans.
     * [cachedInit] takes the lock, so a plan under it cannot use it.
     */
    private suspend fun planInit(url: String, range: LongRange?): ByteArray {
        val key = initKey(url, range)
        planInits[key]?.let { return it }
        val bytes = fetch(url, range, MAX_SUBTITLE_BYTES)
        planInits[key] = bytes
        while (planInits.size > MAX_PLAN_INITS) planInits.remove(planInits.keys.first())
        return bytes
    }

    /** True when each picture and sound track of [run]'s stand-in lists a segment at [now] (#706). */
    private fun isListed(run: DashRunPlan, now: Long): Boolean {
        val first = run.timings.first()
        return try {
            val standIn = DashHls.presentation(first.period, live = true, thumbnails = false)
            standIn.tracks.filter { it.role == DashHlsRole.Video || it.role == DashHlsRole.Audio }.all { track ->
                DashManifestParser.timedPlan(
                    manifest, first.period, track.representation, policy, now,
                    periodStartMicros = first.startMicros, periodDurationMicros = first.durationMicros,
                )?.segments?.isNotEmpty() ?: true
            }
        } catch (refused: Exception) {
            false
        }
    }

    /**
     * Plans a live presentation's stream runs again after a refresh, under [lock] (#706). The run
     * this reader serves is the one that holds its Periods, and keeps its key.
     */
    private suspend fun planLive(now: Long) {
        if (manifest.periods.size < 2) return
        val runs = DashRuns.plan(manifest) { timing, _, representation -> initializationOf(timing, representation, now, ::planInit) }
        if (runs.size < 2 && liveRuns == null) return
        val served = runKeys?.let { keys -> runs.indexOfFirst { run -> run.timings.any { it.key in keys } } } ?: 0
        if (served < 0) return
        runKeys = runs[served].timings.mapTo(HashSet()) { it.key }
        if (runKey == null) runKey = runs[served].key
        liveRuns = runs
    }

    /**
     * Which runs of a live presentation are listed at [now], under [lock], and whether the run after
     * the served one is among them, in which case the served run's playlists end (#706).
     */
    private fun listLive(now: Long): Boolean {
        val runs = liveRuns ?: return false
        val keys = runKeys ?: return false
        val served = runs.indexOfFirst { run -> run.timings.any { it.key in keys } }
        if (served < 0) return false
        val listed = runs.indices.filter { it == served || isListed(runs[it], now) }
        // A run after the served one counts only when every run between them is listed too.
        val shown = listed.filter { it <= served } + (served + 1 until runs.size).takeWhile { it in listed }
        val following = served + 1 in shown
        liveListing = LiveListing(
            runs = shown.map { index ->
                val key = if (index == served) checkNotNull(runKey) else runs[index].key
                SourceRun(key, runs[index].durationMicros?.takeIf { index + 1 < runs.size }?.let(::Pts))
            },
            playing = shown.indexOf(served),
            endMicros = if (following) runs[served].timings.last().endMicros else null,
        )
        publish()
        return following
    }

    /** Replaces the live [snapshot] from [liveListing] and the first segments FFmpeg asked for, under [lock]. */
    private fun publish() {
        val listing = liveListing ?: return
        if (listing.runs.size < 2) {
            snapshot = null
            return
        }
        val first = firstAsked.filterKeys { address ->
            presentation.track(address)?.role.let { it == DashHlsRole.Video || it == DashHlsRole.Audio }
        }.values.minByOrNull { it.presentationMicros }
        // In the time the open's packets carry, which is the plan's time of the first segment read.
        val endsAt = listing.endMicros?.let { end -> first?.let { (end - it.presentationMicros + it.startMicros).coerceAtLeast(0L) } }
        snapshot = SourceRuns(listing.runs, listing.playing, endsAt?.let(::Pts), live = true)
    }

    /** The runs a live presentation lists, and where the served run ends in the presentation's time once the next is listed. */
    private class LiveListing(val runs: List<SourceRun>, val playing: Int, val endMicros: Long?)

    /** A live segment's track, its start on the plan's timeline, and its start in the presentation's time. */
    private class SegmentStart(
        val track: String,
        val startMicros: Long,
        val presentationMicros: Long,
        /** When a segment listed early may be asked for and when it is complete, on the packager's clock, or null (#1406). */
        val early: EarlySegment? = null,
        val durationMicros: Long = 0L,
        /** When the manifest says that it can be asked for, on the packager's clock, or null when it does not say. */
        val dueMicros: Long? = null,
    )

    /** The times of day at which a segment that is listed early may be asked for, and is complete. The two are one for a segment that is not sent before it is whole. */
    private class EarlySegment(val availableMicros: Long, val completeMicros: Long)

    override suspend fun openRelated(uri: String): MediaIo? = openServed(uri, 0L, null)

    /**
     * [uri] from [offset] on. A byte range segment at its own server is asked for with its range in
     * the first request, so FFmpeg's open of the range costs one request rather than a probe from
     * byte 0 (#871). An address written here is in memory and is only positioned.
     */
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = openServed(uri, offset, length)

    private suspend fun openServed(uri: String, offset: Long, length: Long?): MediaIo? {
        if (closed) throw IllegalStateException("openRelated after close")
        answers.touch()
        // The first playlist FFmpeg asks for is written for the stream run this reader serves.
        if (!planned) choose(null)
        if (uri == presentation.masterAddress) return MemoryMediaIo(master, uri).at(offset)
        presentation.track(uri)?.let { track ->
            readIndexAhead(track)
            return MemoryMediaIo(playlist(track).also { notes?.playlist(track, it) }.encodeToByteArray(), uri).at(offset)
        }
        if (length != null) lock.withLock { indexed.values.firstNotNullOfOrNull { it.headerAt(uri, offset, length) } }?.let { return MemoryMediaIo(it, uri, null) }
        val range = if (length == null) null else offset until offset + length
        if ((offset == 0L || length != null) && lock.withLock { initKey(uri, range) in servedInits && pieces[uri] == null }) {
            return MemoryMediaIo(cachedInit(uri, range), uri, null)
        }
        var asked: SegmentStart? = null
        var early: EarlySegment? = null
        val conversion = lock.withLock {
            segmentStarts[uri]?.let { listed ->
                asked = listed
                early = listed.early
                if (listed.startMicros > (readFrom[listed.track] ?: Long.MIN_VALUE)) readFrom[listed.track] = listed.startMicros
                if (listed.track !in firstAsked) {
                    firstAsked[listed.track] = listed
                    publish()
                }
            }
            conversions[uri]
        }
        early?.let { awaitAvailable(it) }
        return untilItComes(asked) { openAsked(uri, offset, length, early, conversion) }
    }

    /** [openServed] for what is read from the packager's server now: a segment or a file the playlist names. */
    private suspend fun openAsked(uri: String, offset: Long, length: Long?, early: EarlySegment?, conversion: Conversion?): MediaIo? {
        if (conversion != null) {
            notes?.same(conversion.segment.url, uri)
            return MemoryMediaIo(convert(conversion).encodeToByteArray(), uri, WEBVTT_MEDIA_TYPE).at(offset)
        }
        lock.withLock { pieces[uri] }?.let { piece ->
            notes?.same(if (piece is Piece.Media) piece.url else (piece as Piece.Init).url, uri)
            val bytes = try {
                serve(piece, if (piece is Piece.Media) inbandScanner(uri, 0L) else null)
            } catch (refused: DashUnsupportedException) {
                // FFmpeg skips a segment it cannot open, so a Period it cannot read plays as a gap.
                KiteLog.log("KiteDash", "a segment of a joined Period is skipped: ${refused.message}")
                reportSkippedPeriod(uri, piece, refused)
                throw refused
            }
            return MemoryMediaIo(bytes, uri, null).at(offset)
        }
        // Every other address came from a playlist written here, so from the manifest; it is
        // checked again all the same, because FFmpeg is free to ask for anything.
        if (uri.substringAfter("://").substringBefore('/').equals(DashHls.HOST, ignoreCase = true)) return null
        DashManifestParser.requireAllowed(manifestUrl, uri, policy)
        early?.takeIf { offset == 0L && length == null }?.let { listed ->
            openEarly(uri, listed)?.let { opened ->
                opened.setWarningSink(warningSink)
                return inbandScanner(uri, 0L)?.let { EmsgScanningMediaIo(opened, it) } ?: opened
            }
        }
        val segment = openSegment != null && lock.withLock { uri in named }
        // A segment store keeps whole responses, so a segment it may keep opens whole (#547).
        val stored = segment && !manifest.isDynamic
        val ranged = openRange?.takeIf { (offset != 0L || length != null) && !stored }
        val opened = ranged?.invoke(uri, offset, length) ?: openOriginal(uri, segment).at(offset)
        opened.setWarningSink(warningSink)
        // The segments of a set that declares events in segments are read for them as they pass (#702).
        inbandScanner(uri, offset)?.let { return EmsgScanningMediaIo(opened, it) }
        return if (offset == 0L && length == null) webVttWithBlocks(opened, uri) { openOriginal(uri, segment) } else opened
    }

    /**
     * Runs [open] for the segment [asked] of a live stream, and again while the server does not have it
     * yet: a packager and a delivery network are often a second or more behind the manifest (#1895). It
     * ends once a segment after it is there, because this one is then missing and not late.
     */
    private suspend fun <T> untilItComes(asked: SegmentStart?, open: suspend () -> T): T {
        val due = asked?.dueMicros ?: return open()
        var refused = false
        var looked = 1L
        while (true) {
            val at = packagerMicros()
            try {
                val opened = open()
                learnLateness(asked.track, if (refused) at - due else 0L)
                return opened
            } catch (failure: Exception) {
                if (failure is CancellationException || failure.cause !is ResourceGone || closed || !manifest.isDynamic) throw failure
                val late = at - due
                val window = manifest.timeShiftBufferDepthMicros ?: Long.MAX_VALUE
                if (late >= minOf(window, maxOf(MAX_LATE_MICROS, 3 * asked.durationMicros))) throw failure
                // The one after it is due by now, and tells a late segment from a missing one.
                if (late >= looked * asked.durationMicros) {
                    looked = late / asked.durationMicros.coerceAtLeast(1) + 1
                    if (isAnyThereAfter(asked, at)) throw failure
                }
            }
            refused = true
            delay(LATE_STEP_MILLIS)
        }
    }

    private suspend fun learnLateness(track: String, late: Long) = lock.withLock {
        // One late segment can be a moment of a slow server.
        lateMicros = maxOf(lateMicros, minOf(late, lastLateMicros[track] ?: 0L))
        lastLateMicros[track] = late
        onTime = if (late == 0L) onTime + 1 else 0
        // A server that caught up shows it only when a segment is asked for sooner again. One that did not
        // costs two short waits, which learn its lateness again.
        if (lateMicros > 0 && onTime >= ON_TIME_TO_TRY) {
            lateMicros = (lateMicros * 3 / 4).takeIf { it >= SMALL_LATE_MICROS } ?: 0L
            onTime = 0
        }
    }

    /** Whether the server has a segment of [asked]'s track that comes after it and is due at [now]. */
    private suspend fun isAnyThereAfter(asked: SegmentStart, now: Long): Boolean {
        val later = lock.withLock {
            val track = presentation.track(asked.track) ?: return false
            servedPlan(track, manifest, now, asked.startMicros).segments
                .filter { it.startMicros > asked.startMicros }
                .map { (pieces[it.url] as? Piece.Media)?.url ?: conversions[it.url]?.segment?.url ?: it.url }
        }
        return later.any { url ->
            try {
                openOriginal(DashManifestParser.requireAllowed(manifestUrl, url, policy)).close()
                true
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                false
            }
        }
    }

    /** The packager's time of day, for a caller that does not hold [lock]. */
    private suspend fun packagerMicros(): Long = lock.withLock { clock.nowMicros() }

    /**
     * Waits until [listed] may be asked for (#1406). FFmpeg reloads a playlist only once in a
     * segment's length, so the next segment is in the list before its time, and is waited for here.
     */
    private suspend fun awaitAvailable(listed: EarlySegment) {
        var waited = 0L
        while (!closed) {
            val left = listed.availableMicros - packagerMicros() + lock.withLock { lateMicros }
            if (left <= 0 || waited >= MAX_AVAILABILITY_WAIT_MICROS) return
            val step = minOf(left, AVAILABILITY_STEP_MICROS)
            delay((step + 999) / 1_000)
            waited += step
        }
        throw IllegalStateException("closed while a segment was waited for")
    }

    /**
     * The reader of a segment that is not complete yet, or null for one that is, whose bytes measure
     * the network as any other's do. A server whose clock is a little behind the one the manifest
     * names refuses the first request, so it is asked again for a second (#1406).
     */
    private suspend fun openEarly(uri: String, listed: EarlySegment): MediaIo? {
        val arriving = openArriving ?: return null
        while (true) {
            val now = packagerMicros()
            if (now >= listed.completeMicros) return null
            try {
                return arriving(uri)
            } catch (failure: Throwable) {
                if (failure is CancellationException || closed || now > listed.availableMicros + EARLY_RETRY_MICROS) throw failure
            }
            delay(EARLY_RETRY_STEP_MILLIS)
        }
    }

    /** This reader at [offset], closed when the seek fails. */
    private suspend fun MediaIo.at(offset: Long): MediaIo {
        if (offset == 0L) return this
        try {
            seek(offset)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        return this
    }

    /**
     * A reader of [url] at its own server. [segment] says that the manifest named it as a media or
     * initialization segment, which a segment store may keep once the presentation has ended. A
     * live presentation's window is not played again, so it keeps none.
     */
    private suspend fun openOriginal(url: String, segment: Boolean = true): MediaIo =
        (openSegment?.takeIf { segment && !manifest.isDynamic } ?: openUrl)(url)

    override fun close() {
        if (closed) return
        closed = true
        // The initializations go with the reader (#407). A read still in flight finds the reader
        // closed and keeps nothing it reads after this.
        if (lock.tryLock()) {
            try {
                inits.clear()
                initBytes = 0
                baseInits.clear()
            } finally {
                lock.unlock()
            }
        }
        release()
    }

    /** The presentation time offset of [standIn]'s picture, or else its sound. */
    private fun offsetOf(standIn: DashHlsPresentation): Long {
        val track = standIn.tracks.firstOrNull { it.role == DashHlsRole.Video } ?: standIn.tracks.firstOrNull { it.role == DashHlsRole.Audio }
            ?: return 0L
        if (tracksStartMicros == referenceStartMicros && tracksPeriod === reference) return track.representation.offsetMicros()
        // Tracks taken from a later Period keep the timeline of the run's first, through their like there (#1018).
        val (setIndex, representationIndex) = DashPeriods.match(track, tracksPeriod, reference) ?: return track.representation.offsetMicros()
        return reference.adaptationSets[setIndex].representations[representationIndex].offsetMicros()
    }

    /** How many initializations this reader keeps now, for a test. */
    internal val retainedInitializations: Int get() = inits.size

    /** How many bytes of initializations this reader keeps now, for a test. */
    internal val retainedInitializationBytes: Long get() = initBytes

    /** The media playlist of [track] as it stands now. */
    private suspend fun playlist(track: DashHlsTrack): String = lock.withLock {
        // A live track keeps its live numbering after its manifest turns static, so FFmpeg finds
        // its place in the last playlist it reloads.
        if (!manifest.isDynamic && track.address !in sequences) {
            return@withLock written.getOrPut(track.address) {
                val plan = servedPlan(track, manifest, null)
                noteInband(plan)
                plan.initializationUrl?.let { servedInits += initKey(it, plan.initializationRange) }
                for (segment in plan.segments) segment.initializationUrl?.let { servedInits += initKey(it, segment.initializationRange) }
                if (openSegment != null) {
                    plan.initializationUrl?.let(named::add)
                    for (segment in plan.segments) {
                        named += segment.url
                        segment.initializationUrl?.let(named::add)
                    }
                }
                DashHls.mediaPlaylist(
                    plan,
                    live = false,
                    images = track.representation.takeIf { track.role == DashHlsRole.Images },
                    dateOriginMicros = dateOrigin(manifest),
                    events = timedEventsOf(manifest),
                    planTimes = inbandSchemes(manifest).isNotEmpty(),
                    protectedEnd = protectedEndOf(manifest),
                )
            }
        }
        refreshIfDue()
        val now = clock.nowMicros() - lateMicros
        // A run ends once the run after it is listed, and the runs are told before FFmpeg reads the end (#706).
        val runEnded = listLive(now)
        val plan = servedPlan(track, manifest, now, readFrom[track.address])
        retainListed(track, plan)
        // One Period's plan counts in its Period's time, and a joined plan in the presentation's.
        val single = manifest.periods.size == 1 && manifest.periodTimings().first().startMicros == referenceStartMicros
        val base = if (single) referenceStartMicros else 0L
        val origin = dateOrigin(manifest)
        val listing = listingOf(track, manifest)
        for (segment in plan.segments) {
            val early = origin?.takeIf { listing.arriving || listing.ahead > 0 }?.let {
                val complete = it + segment.startMicros + segment.durationMicros
                // However early the manifest says, never before it begins.
                val available = complete - minOf(listing.early, segment.durationMicros)
                EarlySegment(available, if (listing.arriving) complete else available)
            }
            segmentStarts[segment.url] = SegmentStart(
                track.address, segment.startMicros, segment.startMicros + base, early, segment.durationMicros,
                dueMicros = if (!manifest.isDynamic) null else early?.availableMicros ?: origin?.let { it + segment.startMicros + segment.durationMicros - listing.early },
            )
        }
        noteInband(plan)
        val sequence = sequences.getOrPut(track.address) { LiveSequence() }.first(plan)
        // An event that ended, by an update that made the manifest static or by a stated length the
        // clock has passed, ends its playlist, so FFmpeg ends there instead of reloading a playlist
        // that never grows again for minutes (#616).
        val ended = !manifest.isDynamic || DashManifestParser.liveEnded(manifest, now) || runEnded
        DashHls.mediaPlaylist(
            plan,
            live = true,
            sequence = sequence,
            dateOriginMicros = dateOrigin(manifest),
            ended = ended,
            startBehindLiveMicros = manifest.suggestedPresentationDelayMicros,
            startAtFirstSegment = startAtFirstSegment,
            events = timedEventsOf(manifest),
            planTimes = inbandSchemes(manifest).isNotEmpty(),
            delay = delayOf(track, listing, plan, now),
            protectedEnd = protectedEndOf(manifest).takeIf { ended },
        )
    }

    /** The protected end of [from], when the stream run served is the one before it. */
    private fun protectedEndOf(from: DashManifest): DashProtectedEnd? =
        from.protectedEnd?.takeIf { runKeys?.let { keys -> from.periodTimings().last().key in keys } != false }

    /**
     * How a live track's segments are listed before their end (#1406): [early] microseconds before
     * it, and [ahead] more after those, which [awaitAvailable] holds until their time. [arriving]
     * says that such a segment is still being written.
     */
    private class Listing(val early: Long, val ahead: Int, val arriving: Boolean)

    /** How [track]'s segments are listed in the live manifest [from]. */
    private fun listingOf(track: DashHlsTrack, from: DashManifest): Listing {
        val single = isSingle(from)
        val period = if (single) from.periods.single() else tracksPeriod
        val bound = DashPeriods.bind(track, period) ?: return NOT_EARLY
        val set = period.adaptationSets[bound.first]
        val representation = set.representations[bound.second]
        val early = earlyOf(track, set, representation, single)
        val ahead = if (single && holdsExactly(from) && isSteady(representation)) 1 else 0
        return if (early <= 0 && ahead == 0) NOT_EARLY else Listing(early, ahead, representation.arrivesWhileWritten && early > 0)
    }

    /**
     * How long before its end a segment of [representation] can be read. One that is still being
     * written can only as fragmented MP4 that FFmpeg reads as it is, through a transport that hands
     * bytes on as they come. A subtitle segment that is converted and a segment of joined Periods are
     * read whole here first, so they wait for their end.
     */
    private fun earlyOf(track: DashHlsTrack, set: DashAdaptationSet, representation: DashRepresentation, single: Boolean): Long {
        if (!representation.arrivesWhileWritten) return representation.availableEarlyMicros
        val streams = openArriving != null && single && track.subtitleFormat == null &&
            DashPeriods.containerOf(set, representation) == DashContainer.Mp4
        return if (streams) representation.availableEarlyMicros else 0L
    }

    /** Whether the manifest says where the segments after the newest one lie, by one length or by a last `S` that repeats. */
    private fun isSteady(representation: DashRepresentation): Boolean {
        if (representation.segmentList?.segments?.isNotEmpty() == true) return false
        val template = representation.segmentTemplate ?: return false
        return if (template.timeline.isEmpty()) template.duration != null else template.timeline.last().r < 0
    }

    /**
     * Whether `Latency@target` can be held as it is (#1406): the transport can wait for a segment
     * and read it as it comes, and every picture and sound of the one Period is early and steady.
     */
    private fun holdsExactly(from: DashManifest): Boolean {
        if (from.latencyTargetMicros == null || openArriving == null || !isSingle(from)) return false
        val period = from.periods.single()
        return presentation.tracks.filter { it.role == DashHlsRole.Video || it.role == DashHlsRole.Audio }.all { track ->
            val (setIndex, index) = DashPeriods.bind(track, period) ?: return@all true
            val set = period.adaptationSets[setIndex]
            val representation = set.representations[index]
            earlyOf(track, set, representation, single = true) > 0 && isSteady(representation)
        }
    }

    /** What the playlist of [plan] says of its delay, or null when the manifest states none and lists nothing early. */
    private fun delayOf(track: DashHlsTrack, listing: Listing, plan: DashTimedPlan, now: Long): DashDelay? {
        val target = manifest.latencyTargetMicros
        if (target == null && listing === NOT_EARLY || track.role == DashHlsRole.Images) return null
        val last = plan.segments.lastOrNull() ?: return null
        val origin = dateOrigin(manifest) ?: return null
        val ahead = origin + last.startMicros + last.durationMicros - now
        return DashDelay(target, ahead, listing.early, holdsExactly(manifest), listing.arriving, manifest.latencyLimits)
    }

    /** Whether [from] plays as the one Period this reader began with, rather than as Periods joined. */
    private fun isSingle(from: DashManifest): Boolean =
        from.periods.size == 1 && from.periodTimings().first().startMicros == referenceStartMicros

    /** The schemes of the `emsg` boxes the manifest declares with `InbandEventStream` (#702). */
    private fun inbandSchemes(from: DashManifest): Set<String> =
        from.periods.flatMapTo(HashSet()) { period -> period.adaptationSets.flatMap { it.inbandEventSchemes } }

    /** Keeps where each segment of [plan] starts, when the manifest declares events in segments. Called under [lock]. */
    private fun noteInband(plan: DashTimedPlan) {
        if (inbandSchemes(manifest).isEmpty()) return
        for (segment in plan.segments) {
            // A segment of joined Periods is read with the initialization of its own Period.
            val piece = pieces[segment.url] as? Piece.Media
            inbandStarts[inbandKey(segment.url, segment.range?.first ?: 0L)] = InbandStart(
                segment.startMicros - segment.beforeMicros,
                piece?.initializationUrl ?: plan.initializationUrl,
                if (piece != null) piece.initializationRange else plan.initializationRange,
            )
        }
        // A day of two second segments in two tracks; the oldest leave first.
        if (inbandStarts.size > MAX_INBAND_SEGMENTS) inbandStarts.keys.take(inbandStarts.size - MAX_INBAND_SEGMENTS).forEach(inbandStarts::remove)
    }

    /** Where a segment that may carry events starts on the served plan's timeline, and its initialization. */
    private class InbandStart(val micros: Long, val initializationUrl: String?, val initializationRange: LongRange?)

    /** The timescale of the track [start]'s segment holds, or null when its initialization does not say (#1302). */
    private suspend fun trackTimescale(start: InbandStart): Long? {
        val url = start.initializationUrl ?: return null
        return try {
            Fmp4.tracks(cachedInit(url, start.initializationRange)).firstOrNull()?.timescale?.takeIf { it > 0 }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            KiteLog.log("KiteDash", "events are placed without the timescale of their track: ${failure.message}")
            null
        }
    }

    private fun inbandKey(url: String, offset: Long): String = "$url@$offset"

    /** A reader of the segment at [url] from [offset] that finds its `emsg` events, or null when it carries none to find. */
    private suspend fun inbandScanner(url: String, offset: Long): EmsgScanner? {
        val schemes = inbandSchemes(manifest).takeIf { it.isNotEmpty() } ?: return null
        val start = lock.withLock { inbandStarts[inbandKey(url, offset)] } ?: return null
        return EmsgScanner(schemes, start.micros, trackTimescale(start)) { at, event ->
            @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
            while (true) {
                val before = inbandFound.load()
                // Events nobody takes, as in a test that reads no packet, stop at a bound.
                if (before.size >= MAX_INBAND_EVENTS || before.sumOf { (it.second as? io.github.yuroyami.kiteplayer.DashEvent)?.messageData?.size ?: 0 } + event.messageData.size > MAX_WAITING_EMSG_BYTES) break
                if (inbandFound.compareAndSet(before, before + (at to event))) break
            }
        }
    }

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    override fun takeInbandEvents(): List<Pair<Long, io.github.yuroyami.kiteplayer.TimedEvent>> =
        if (inbandFound.load().isEmpty()) emptyList() else inbandFound.exchange(emptyList())

    /**
     * The timed events of [from] on the served plan's timeline (#702): the events of each Period's
     * `EventStream`s, and the start of each Period when the presentation has more than one. One
     * Period's plan counts in its Period's time, and a joined plan in the presentation's.
     */
    private fun timedEventsOf(from: DashManifest): List<Pair<Long, io.github.yuroyami.kiteplayer.TimedEvent>> {
        val timings = from.periodTimings()
        val single = from.periods.size == 1 && timings.first().startMicros == referenceStartMicros
        val base = if (single) referenceStartMicros else 0L
        val out = ArrayList<Pair<Long, io.github.yuroyami.kiteplayer.TimedEvent>>()
        for (timing in timings) {
            if (timings.size > 1) {
                out += (timing.startMicros - base) to io.github.yuroyami.kiteplayer.PeriodStart(
                    kotlin.time.Duration.ZERO,
                    timing.period.id,
                    timing.startMicros.microseconds,
                    timing.durationMicros?.microseconds,
                )
            }
            for (event in timing.period.events) out += (timing.startMicros + event.position.inWholeMicroseconds - base) to event
        }
        return out
    }

    /**
     * The time of day of the served plan's time zero, or null when [from] states no
     * `availabilityStartTime` (#444). One Period's plan counts in its Period's time, which starts
     * that far after the availability start; a joined plan counts in the presentation's own time.
     */
    private fun dateOrigin(from: DashManifest): Long? {
        val start = from.availabilityStartTimeMicros ?: return null
        val single = from.periods.size == 1 && from.periodTimings().first().startMicros == referenceStartMicros
        return start + if (single) referenceStartMicros else 0L
    }

    /** [track]'s plan as FFmpeg is to read it: one Period's, or every Period's joined when [from] has more or another. */
    private suspend fun servedPlan(track: DashHlsTrack, from: DashManifest, now: Long?, notBefore: Long? = null): DashTimedPlan {
        val single = from.periods.size == 1 && from.periodTimings().first().startMicros == referenceStartMicros
        return if (single) served(track, plan(track, from, now, notBefore)) else joinedPlan(track, from, now, notBefore)
    }

    /**
     * [track]'s segments in every Period of [from], in order, on the presentation's timeline
     * (#403). Each Period gives the representation that [DashPeriods.match] finds; a Period with
     * none gives nothing. A segment that begins after its Period ends is left out, and one that runs
     * past it is listed only until it, because the next Period's time begins there. Every segment
     * and initialization is named under this reader's own host, with what serving it takes.
     */
    private suspend fun joinedPlan(track: DashHlsTrack, from: DashManifest, now: Long?, notBefore: Long? = null): DashTimedPlan {
        val timings = from.periodTimings()
        val segments = ArrayList<DashTimedSegment>()
        val root = "https://${DashHls.HOST}/${track.setIndex}-${track.representationIndex}"
        // A stream run lists its own Periods only, and its first Period starts it with no discontinuity
        // (#706). A thumbnail set stands for the whole presentation in every run (#1019).
        val images = track.role == DashHlsRole.Images
        val keys = runKeys.takeIf { !images }
        val runStart = keys?.let { wanted -> timings.indexOfFirst { it.key in wanted } } ?: 0
        for ((index, timing) in timings.withIndex()) {
            if (keys != null && timing.key !in keys) continue
            // The Period the track came from, fetched again, keeps the track's own set (#406); another
            // Period gives its like.
            val refreshed = timing.startMicros == tracksStartMicros && timing.period.id == tracksPeriod.id
            val bound = if (refreshed) {
                DashPeriods.bind(track, timing.period).also { if (it == null) reportGone(track) }
            } else {
                DashPeriods.match(track, tracksPeriod, timing.period)
            }
            // An image playlist dates each image by the ones before it, so it stops at a Period with none.
            val (setIndex, representationIndex) = bound ?: if (images) break else continue
            val set = timing.period.adaptationSets[setIndex]
            val representation = set.representations[representationIndex]
            val periodPlan = DashManifestParser.timedPlan(
                from, timing.period, representation, policy, now,
                periodStartMicros = timing.startMicros, periodDurationMicros = timing.durationMicros,
                // The joined plan counts in the presentation's time, and the Period's in its own.
                notBeforeMicros = notBefore?.let { it - timing.startMicros },
                earlyMicros = if (representation.arrivesWhileWritten) 0L else representation.availableEarlyMicros,
            ) ?: filePlan(set, representation, timing.durationMicros)
            // The Period's media time, less its offset, is Period time; the presentation keeps the
            // reference Period's picture where its own media time put it.
            val shift = (timing.startMicros - referenceStartMicros) + referenceOffsetMicros - representation.offsetMicros()
            val end = timing.endMicros?.let { it - referenceStartMicros + referenceOffsetMicros }
            val container = DashPeriods.containerOf(set, representation)
            val format = track.subtitleFormat
            // Every MP4 or WebM segment is written against one initialization, so the playlist names
            // only that one: FFmpeg's readers would skip another, and a variant change must know
            // which one a segment was written for (#566).
            val initAddress = periodPlan.initializationUrl?.takeIf { format == null }?.let { url ->
                if (container == DashContainer.Mp4 || container == DashContainer.Webm) {
                    "$root/init".also { val _ = pieces.getOrPut(it) { Piece.Init(track, url, periodPlan.initializationRange, container) } }
                } else {
                    "$root/${timing.key}/init".also { pieces[it] = Piece.Init(track, url, periodPlan.initializationRange, container) }
                }
            }
            var first = index > runStart
            for (segment in periodPlan.segments) {
                // A segment that began before its Period is listed from the Period's start, where
                // the last Period's time ends (#1084).
                val start = timing.startMicros + maxOf(segment.startMicros, 0L)
                val periodEnd = timing.endMicros
                if (periodEnd != null && start >= periodEnd) break
                val whole = segment.durationMicros + minOf(segment.startMicros, 0L)
                val duration = if (periodEnd != null) minOf(whole, periodEnd - start) else whole
                val address: String
                if (format != null) {
                    address = "$root/${timing.key}/${segment.number}.vtt"
                    conversions[address] = Conversion(
                        track, format, segment,
                        segment.initializationUrl ?: periodPlan.initializationUrl,
                        segment.initializationRange ?: periodPlan.initializationRange,
                        offsetMicros = shift,
                    )
                } else {
                    address = "$root/${timing.key}/${segment.number}"
                    pieces[address] = Piece.Media(
                        track, segment.url, segment.range, container, shift,
                        endMicros = end.takeIf { container == DashContainer.Mp4 },
                        initializationUrl = periodPlan.initializationUrl,
                        initializationRange = periodPlan.initializationRange,
                    )
                }
                segments += DashTimedSegment(
                    address, null, segment.number, start, duration.coerceAtLeast(1),
                    initializationUrl = initAddress, discontinuity = first, beforeMicros = maxOf(-segment.startMicros, 0L),
                )
                first = false
            }
        }
        return DashTimedPlan(null, null, segments)
    }

    /**
     * The bytes of [piece] as FFmpeg is to read them. An initialization is served as it is, and
     * an MP4 or WebM track's is kept as the one its stream began with. A segment is moved onto the
     * presentation's timeline: an MP4 one written against that initialization, a WebM one by
     * its clusters' timestamps, with that header's track numbers, an MPEG-TS one by its PTS, DTS
     * and PCR.
     */
    private suspend fun serve(piece: Piece, scanner: EmsgScanner? = null): ByteArray = when (piece) {
        is Piece.Init -> when (piece.container) {
            DashContainer.Mp4, DashContainer.Webm -> baseInit(piece)
            else -> cachedInit(piece.url, piece.range)
        }
        is Piece.Media -> {
            val bytes = fetch(piece.url, piece.range, MAX_SEGMENT_BYTES)
            // Read before the segment is written again, which keeps no `emsg` box (#702).
            scanner?.feed(bytes, 0, bytes.size)
            val init = piece.initializationUrl?.let { cachedInit(it, piece.initializationRange) }
            when (piece.container) {
                DashContainer.Mp4 -> {
                    val tracks = init?.let(Fmp4::tracks).orEmpty()
                    val source = tracks.firstOrNull()?.let { if (keys == null) it else it.unprotected() }
                    if (source == null) {
                        bytes
                    } else {
                        val target = baseTrack(piece.track) ?: source
                        val plain = keys?.plain(bytes, tracks) ?: bytes
                        dashFmp4 { Fmp4Rewrite.rewrite(plain, Fmp4Rewrite.Plan(source, target, piece.shiftMicros, piece.endMicros)) }
                    }
                }
                DashContainer.Webm -> {
                    val own = init?.let { dashWebm { Webm.header(it) } }
                    val moved = WebmRewrite.shiftClusters(bytes, piece.shiftMicros * 1000 / (own?.timestampScaleNanos ?: 1_000_000L))
                    val base = baseInitOf(piece.track)?.let { dashWebm { Webm.header(it) } }
                    if (own == null || base == null) {
                        moved
                    } else {
                        val numbers = Webm.numbersFor(own, base)
                            ?: throw DashUnsupportedException("the WebM of ${shownUri(piece.url)} does not fit the header its stream began with")
                        Webm.retrack(moved, numbers)
                    }
                }
                DashContainer.Ts -> TsRewrite.shift(bytes, rounded(piece.shiftMicros * 9, 100))
                DashContainer.Other -> bytes
            }
        }
    }

    /** The initialization [piece] names, read once and kept as the one its track's segments are written against. */
    private suspend fun baseInit(piece: Piece.Init): ByteArray {
        val address = piece.track.address
        lock.withLock { baseInits[address] }?.let { return it }
        val read = cachedInit(piece.url, piece.range)
        // The segments are written plain, each with the key of its own Period, so FFmpeg is told of no key.
        val bytes = if (keys != null && piece.container == DashContainer.Mp4) Fmp4.withoutProtection(read) else read
        return lock.withLock {
            baseInits.getOrPut(address) {
                if (piece.container == DashContainer.Mp4) Fmp4.tracks(bytes).firstOrNull()?.let { baseTracks[address] = it }
                bytes
            }
        }
    }

    /** The initialization that [track]'s segments are written against, or null when its playlist names none. */
    private suspend fun baseInitOf(track: DashHlsTrack): ByteArray? {
        lock.withLock { baseInits[track.address] }?.let { return it }
        val piece = lock.withLock { pieces["https://${DashHls.HOST}/${track.setIndex}-${track.representationIndex}/init"] } as? Piece.Init ?: return null
        return baseInit(piece)
    }

    /** The MP4 track that [track]'s segments are written against, or null when its playlist names no initialization. */
    private suspend fun baseTrack(track: DashHlsTrack): Fmp4.Track? {
        baseInitOf(track) ?: return null
        return lock.withLock { baseTracks[track.address] }
    }

    /** [block], with a WebM header that cannot be read told as a presentation the reader cannot play. */
    private inline fun <T> dashWebm(block: () -> T): T = try {
        block()
    } catch (refused: WebmUnsupportedException) {
        throw DashUnsupportedException(refused.message ?: "the WebM header cannot be read")
    }

    /** [value] divided by [divisor], to the nearest whole number, halves away from zero. */
    private fun rounded(value: Long, divisor: Long): Long = if (value >= 0) (value + divisor / 2) / divisor else (value - divisor / 2) / divisor

    /**
     * The initialization at [url], or its [range] of it, read once and kept within the budget. The
     * least recently used go first when the budget is passed, never the one just read, and one that
     * went is read again here when a listed address asks for it (#407).
     */
    private suspend fun cachedInit(url: String, range: LongRange?): ByteArray {
        val key = initKey(url, range)
        val turn = lock.withLock {
            keptInit(key)?.let { return it }
            initTurns.getOrPut(key) { Mutex() }
        }
        // The stream's header and its first segment are asked for together, and both need this (#1850).
        return turn.withLock { lock.withLock { keptInit(key) } ?: readInit(key, url, range) }
    }

    /** The initialization kept under [key], now the most recently used. Under [lock]. */
    private fun keptInit(key: String): ByteArray? = inits.remove(key)?.also { inits[key] = it }

    /** Reads the initialization at [url] and keeps it under [key]. */
    private suspend fun readInit(key: String, url: String, range: LongRange?): ByteArray {
        val bytes = fetch(url, range, MAX_SUBTITLE_BYTES)
        lock.withLock {
            initTurns.remove(key)
            if (closed) return bytes
            inits.remove(key)?.let { initBytes -= it.size }
            inits[key] = bytes
            initBytes += bytes.size
            while (initBytes > initBudgetBytes && inits.size > 1) {
                initBytes -= inits.remove(inits.keys.first())!!.size
            }
        }
        return bytes
    }

    /** What [inits] is keyed by. */
    private fun initKey(url: String, range: LongRange?): String = "$url#$range"

    /**
     * Records the addresses of this reader's own host that [track]'s live [plan] lists, and lets go
     * of every one that neither the current nor the previous playlist of any track lists, with the
     * initializations nothing kept refers to (#405, #407). The previous playlist counts too,
     * because FFmpeg may still be asking for a segment it named.
     */
    private fun retainListed(track: DashHlsTrack, plan: DashTimedPlan) {
        val current = HashSet<String>()
        for (segment in plan.segments) {
            current += segment.url
            segment.initializationUrl?.let(current::add)
        }
        listed[track.address] = Listed(current, listed[track.address]?.current.orEmpty())
        val keep = HashSet<String>()
        for (addresses in listed.values) {
            keep += addresses.current
            keep += addresses.previous
        }
        conversions.keys.retainAll(keep)
        pieces.keys.retainAll(keep)
        segmentStarts.keys.retainAll(keep)
        val needed = HashSet<String>()
        for (piece in pieces.values) {
            when (piece) {
                is Piece.Init -> needed += initKey(piece.url, piece.range)
                is Piece.Media -> piece.initializationUrl?.let { needed += initKey(it, piece.initializationRange) }
            }
        }
        for (conversion in conversions.values) {
            conversion.initializationUrl?.let { needed += initKey(it, conversion.initializationRange) }
        }
        val unneeded = inits.keys.filter { it !in needed }
        for (key in unneeded) initBytes -= inits.remove(key)!!.size
    }

    /** The addresses one live track's [current] playlist and the one before it, [previous], list. */
    private class Listed(val current: Set<String>, val previous: Set<String>)

    /** A segment or initialization of a joined Period, served from this reader's own address. */
    private sealed interface Piece {
        class Init(val track: DashHlsTrack, val url: String, val range: LongRange?, val container: DashContainer) : Piece

        class Media(
            val track: DashHlsTrack,
            val url: String,
            val range: LongRange?,
            val container: DashContainer,
            val shiftMicros: Long,
            val endMicros: Long?,
            val initializationUrl: String?,
            val initializationRange: LongRange?,
        ) : Piece
    }

    /**
     * [plan] as FFmpeg is to read it. A TTML or MP4 subtitle track's segments are named under this
     * reader's own host, where each is served as WebVTT (#402); every other plan is left as it is.
     */
    private fun served(track: DashHlsTrack, plan: DashTimedPlan): DashTimedPlan {
        val format = track.subtitleFormat
        if (format == null || format == DashSubtitleFormat.WebVtt) return plan
        val segments = plan.segments.map { segment ->
            val address = "https://${DashHls.HOST}/${track.setIndex}-${track.representationIndex}/${segment.number}.vtt"
            conversions[address] = Conversion(track, format, segment, plan.initializationUrl, plan.initializationRange, timelineOffset(track))
            DashTimedSegment(address, null, segment.number, segment.startMicros, segment.durationMicros)
        }
        return DashTimedPlan(null, null, segments)
    }

    /** The WebVTT that [conversion]'s segment holds, on the picture's timeline. */
    private suspend fun convert(conversion: Conversion): String {
        val segment = conversion.segment
        val bytes = fetch(segment.url, segment.range, MAX_SUBTITLE_BYTES)
        val cues = when (conversion.format) {
            DashSubtitleFormat.Mp4 -> {
                val initUrl = conversion.initializationUrl
                    ?: throw DashUnsupportedException("the MP4 subtitles of ${conversion.track.representation.id} have no initialization")
                val init = cachedInit(initUrl, conversion.initializationRange)
                if (keys == null) DashSubtitles.mp4Cues(init, bytes) else DashSubtitles.mp4Cues(Fmp4.withoutProtection(init), keys.plain(bytes, Fmp4.tracks(init)))
            }
            DashSubtitleFormat.Ttml -> Ttml.cues(bytes.decodeToString())
            // WebVTT is converted only to move it, when Periods are joined.
            DashSubtitleFormat.WebVtt -> return DashSubtitles.shiftWebVtt(bytes.decodeToString(), conversion.offsetMicros).let { WebVttParser.carrying(it) ?: it }
        }
        return webVtt(DashSubtitles.shift(cues, conversion.offsetMicros))
    }

    /**
     * How far a subtitle track's own time sits from the time of the picture FFmpeg reads. Each
     * representation's time less its presentation time offset is the presentation's time, and
     * FFmpeg reads the picture's samples at their own time, so a cue moves by the picture's offset
     * less its own.
     */
    private fun timelineOffset(track: DashHlsTrack): Long {
        val main = presentation.tracks.firstOrNull { it.role == DashHlsRole.Video }
            ?: presentation.tracks.firstOrNull { it.role == DashHlsRole.Audio }
        return (main?.representation?.offsetMicros() ?: 0L) - track.representation.offsetMicros()
    }

    /** The bytes of [url], or of its [range] of it, after [policy] accepts it, at most [limit] of them. */
    private suspend fun fetch(url: String, range: LongRange?, limit: Long, segment: Boolean = true): ByteArray {
        if (range != null) {
            require(range.last - range.first < limit) { "${shownUri(url)} asks for more than $limit bytes" }
            // The fetch's own limit: a media segment of a joined Period may be up to 64 MiB, which
            // the 16 MiB of an index read refused, so it was skipped (#752).
            return readRange(url, range, limit = limit)
        }
        val io = openOriginal(DashManifestParser.requireAllowed(manifestUrl, url, policy), segment)
        try {
            return readAllBounded(io, limit, "the segment at ${shownUri(url)}")
        } finally {
            io.close()
        }
    }

    /** A subtitle segment that this reader serves as WebVTT, its cues moved by [offsetMicros]. */
    private class Conversion(
        val track: DashHlsTrack,
        val format: DashSubtitleFormat,
        val segment: DashTimedSegment,
        val initializationUrl: String?,
        val initializationRange: LongRange?,
        val offsetMicros: Long,
    )

    private suspend fun plan(track: DashHlsTrack, from: DashManifest, now: Long?, notBefore: Long? = null): DashTimedPlan {
        val period = from.periods.single()
        // A refresh may have moved the track's set or representation, or dropped it (#406).
        val (setIndex, representationIndex) = DashPeriods.bind(track, period) ?: throw gone(track)
        val set = period.adaptationSets[setIndex]
        val representation = set.representations[representationIndex]
        val listing = if (now == null) NOT_EARLY else listingOf(track, from)
        DashManifestParser.timedPlan(
            from, period, representation, policy, now, notBeforeMicros = notBefore, earlyMicros = listing.early, ahead = listing.ahead,
        )?.let { return it }
        return filePlan(set, representation, from.periodTimings().single().durationMicros)
    }

    /**
     * The segments of [representation]'s one file that a Period of [totalMicros] plays, by the
     * file's own index. The index gives media time, and a Period starts at the presentation time
     * offset in it: what ends before that or begins after the Period's end is left out (#1084).
     */
    private suspend fun filePlan(set: DashAdaptationSet, representation: DashRepresentation, totalMicros: Long?): DashTimedPlan {
        val base = checkNotNull(representation.segmentBase) { "a representation without segments" }
        val offset = representation.offsetMicros()
        val file = indexed.getOrPut(indexKey(representation, base)) { readIndex(set, representation, base) }.plan
        fun from(start: Long): List<DashTimedSegment> {
            val end = totalMicros?.takeIf { it > 0 }?.let { start + it }
            return file.segments.mapNotNull { segment ->
                val ends = when {
                    segment.durationMicros != UNKNOWN_LENGTH -> segment.startMicros + segment.durationMicros
                    // The last clusters of a WebM file that states no length last as long as the Period does.
                    end != null && end > segment.startMicros -> end
                    else -> segment.startMicros + (file.segments.getOrNull(file.segments.size - 2)?.durationMicros ?: 1_000_000L)
                }
                if (ends <= start || (end != null && segment.startMicros >= end)) return@mapNotNull null
                DashTimedSegment(segment.url, segment.range, segment.number, segment.startMicros - start, ends - segment.startMicros)
            }
        }
        // A manifest may state no offset for media that starts late. Such a file has always been
        // counted from its first segment, and nothing else of it fits the Period.
        val segments = from(offset).ifEmpty { from(file.segments.first().startMicros) }
        return DashTimedPlan(file.initializationUrl, file.initializationRange, segments)
    }

    /**
     * The failure that a track's playlist meets when the live manifest no longer has its set or its
     * representation (#406). Serving the set now at its old place would give it another set's
     * segments, so the playlist is refused instead, and [reportGone] says so once.
     */
    private fun gone(track: DashHlsTrack): DashTrackGoneException {
        reportGone(track)
        return DashTrackGoneException(goneDetail(track))
    }

    /**
     * Says once for each Period of each track, through the warning sink, that the Period's
     * segments are skipped and why, such as a Period in another codec than the stream began with
     * (#706). Its segments' addresses here share the Period's path, so the first refusal speaks
     * for the rest.
     */
    private suspend fun reportSkippedPeriod(address: String, piece: Piece, refused: DashUnsupportedException) {
        if (!lock.withLock { skippedPeriods.add(address.substringBeforeLast('/')) }) return
        val url = when (piece) {
            is Piece.Init -> piece.url
            is Piece.Media -> piece.url
        }
        warningSink(PlaybackWarning.SegmentSkipped(url, "the segments of its Period are skipped: ${refused.message}"))
    }

    /** Says once, through the warning sink, that [track] is gone from the live manifest. */
    private fun reportGone(track: DashHlsTrack) {
        if (!goneReported.add(track.address)) return
        val detail = goneDetail(track)
        KiteLog.log("KiteDash", detail)
        warningSink(PlaybackWarning.SegmentSkipped(track.address, detail))
    }

    private fun goneDetail(track: DashHlsTrack): String =
        "the live manifest no longer has the adaptation set ${track.set.id ?: "at ${track.setIndex}"} " +
            "with the representation ${track.representation.id ?: "at ${track.representationIndex}"}"

    /** The manifest fetched again when it is live and its minimum update period has passed. */
    private suspend fun refreshIfDue() {
        loadDueSlots()
        val fetch = refetch ?: return
        val period = manifest.minimumUpdatePeriodMicros ?: return
        val elapsed = elapsedMicros()
        if (elapsed - fetchedAtMicros < period) return
        fetchedAtMicros = elapsed
        val fresh = try {
            // As the open left them out, so a refresh's Periods line up with the ones playing (#751).
            readied(fetch(manifestAddress))
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            // The old manifest still describes the segments it named, and the window it writes
            // keeps moving with the clock. The next load after another period tries again.
            KiteLog.log("KiteDash", "the live manifest could not be fetched again: ${failure.message}")
            // One failure may pass. A second in a row is told once, before the segments run out (#1329).
            if (++failedRefreshes == LASTING_REFRESH_FAILURES) warningSink(manifestAway(manifestAddress, failure))
            return
        }
        failedRefreshes = 0
        // A static update is the end of the event (ISO/IEC 23009-1, 5.4), and it is taken as well.
        // Once the clear part has left the window, the old manifest still says how it ended (#1522).
        val past = manifest.protectedEnd != null && fresh.periods.firstOrNull()?.protection() != null
        if (fresh.periods.isNotEmpty() && !past) {
            manifest = fresh
            allowedLocation(fresh)?.let { manifestAddress = it }
            // The refreshed manifest may name other clocks, or mend a broken one (#966).
            clock.update(fresh.utcTimings)
            onManifest(fresh)
            // A Period in another codec that the refresh added starts a run of its own (#706).
            if (fresh.isDynamic) planLive(clock.nowMicros())
        }
    }

    /** [from], a live manifest, as this reader plays it, with the slots loaded whose time has come. */
    private suspend fun readied(from: DashManifest): DashManifest =
        remotePeriods.load(from, presentationNow(from)).withoutEmptyPeriods().untilProtected()

    private suspend fun presentationNow(from: DashManifest): Long? = from.availabilityStartTimeMicros?.let { clock.nowMicros() - it }

    /** Puts the content of each live slot in place that is about to begin and was not loaded yet (#1584). */
    private suspend fun loadDueSlots() {
        val whole = manifest.takeIf { it.isDynamic }?.unloaded ?: return
        val now = presentationNow(whole) ?: return
        val due = whole.periods.any { period ->
            val address = period.remote?.takeIf { it.onRequest }?.address
            address != null && !answers.has(address) && period.startMicros?.let { now >= it - REMOTE_LEAD_MICROS && now <= it + (period.durationMicros ?: 0L) } == true
        }
        if (!due) return
        val fresh = readied(whole)
        if (fresh.periods.isEmpty()) return
        manifest = fresh
        onManifest(fresh)
        planLive(clock.nowMicros())
    }

    /** [from]'s `Location`, or null when it names none, or one that [policy] refuses beside the first address. */
    private fun allowedLocation(from: DashManifest): String? {
        val location = from.location ?: return null
        return try {
            DashManifestParser.requireAllowed(manifestUrl, location, policy)
        } catch (refused: Exception) {
            KiteLog.log("KiteDash", "the live manifest's Location is not followed: ${refused.message}")
            null
        }
    }

    /** What [indexed] is keyed by. */
    private fun indexKey(representation: DashRepresentation, base: DashSegmentBase): String = "${representation.baseUrl}#${base.indexRange}"

    private suspend fun readIndex(set: DashAdaptationSet, representation: DashRepresentation, base: DashSegmentBase): IndexedFile =
        if (DashHls.isWebm(set, representation)) webmPlan(representation, base) else IndexedFile(indexedPlan(representation, base))

    /**
     * Reads the index of [track]'s file before its playlist is written, which happens under [lock], so
     * the tracks of a presentation do not wait for each other's (#1853). Only for a finished
     * presentation of one Period: any other plan reads what it needs under the lock.
     */
    private suspend fun readIndexAhead(track: DashHlsTrack) {
        val period = manifest.takeIf { !it.isDynamic }?.periods?.singleOrNull() ?: return
        val (setIndex, representationIndex) = DashPeriods.bind(track, period) ?: return
        val set = period.adaptationSets[setIndex]
        val representation = set.representations[representationIndex]
        val base = representation.segmentBase ?: return
        val key = indexKey(representation, base)
        val turn = lock.withLock {
            if (key in indexed) return
            indexTurns.getOrPut(key) { Mutex() }
        }
        turn.withLock {
            if (lock.withLock { key in indexed }) return
            val file = readIndex(set, representation, base)
            lock.withLock {
                indexed[key] = file
                indexTurns.remove(key)
            }
        }
    }

    /** The segments that [base]'s segment index names, read from its file, on the file's own media time. */
    private suspend fun indexedPlan(representation: DashRepresentation, base: DashSegmentBase): DashTimedPlan {
        val file = representation.baseUrl
        val indexRange = base.indexRange ?: findIndex(file)
        require(indexRange.last - indexRange.first < MAX_INDEX_BYTES) {
            "the segment index of ${representation.id} is larger than $MAX_INDEX_BYTES bytes"
        }
        val references = SegmentIndex.parse(readRange(file, indexRange), indexRange.first)
        if (references.isEmpty()) throw DashUnsupportedException("the segment index of ${representation.id} names no segments")
        return DashTimedPlan(
            initializationUrl = base.initializationUrl ?: file,
            initializationRange = base.initializationRange ?: (0L until indexRange.first).takeIf { indexRange.first > 0 },
            segments = references.mapIndexed { index, reference ->
                DashTimedSegment(file, reference.range, index + 1L, reference.startMicros, reference.durationMicros)
            },
        )
    }

    /**
     * The segments that the `Cues` of [base]'s WebM file name, each the run of clusters from one
     * cue point's cluster to the next (#401). The start of the file says where the `Segment`'s
     * data begins, which the cluster positions count from, the timestamp scale, and, when the
     * manifest gives no index range, where the `Cues` are. The last run ends where the `Cues`
     * begin when they follow the clusters, or else at the end of the `Segment` or the file. It lasts
     * as long as the file says it does, or [UNKNOWN_LENGTH] when the file does not say. The times are
     * the file's own media time.
     */
    private suspend fun webmPlan(representation: DashRepresentation, base: DashSegmentBase): IndexedFile = coroutineScope {
        val file = representation.baseUrl
        val headEnd = base.initializationRange?.let { it.last + 1 } ?: WEBM_HEAD_BYTES
        // The range comes from the manifest, and a head of 1 GiB was allocated before a byte came (#626).
        if (headEnd > MAX_INDEX_BYTES) {
            throw DashUnsupportedException("the initialization of ${representation.id} is larger than $MAX_INDEX_BYTES bytes")
        }
        val statedCues = base.indexRange?.also(::requireShortCues)
        // Both ranges stand in the manifest, so neither waits for the other. A store keeps whole
        // responses, and answers the second range from the first one's. Undispatched, because the
        // reader in a Web Worker answers without suspending.
        val cuesAhead = statedCues?.takeIf { readsRanges }?.let { async(start = CoroutineStart.UNDISPATCHED) { readRange(file, it) } }
        val head = readRange(file, 0L until headEnd, allowShort = true)
        val layout = WebmIndex.layout(head)
        val cuesRange = statedCues ?: run {
            val start = layout.cuesStart ?: throw DashUnsupportedException("$file names no Cues, so its clusters cannot be found")
            val size = WebmIndex.elementSize(readRange(file, start until start + EBML_HEADER_BYTES, allowShort = true))
                ?: throw DashUnsupportedException("the Cues of $file have no size")
            start until start + size
        }
        requireShortCues(cuesRange)
        val points = WebmIndex.cuePoints(cuesAhead?.await() ?: readRange(file, cuesRange))
        if (points.isEmpty()) throw DashUnsupportedException("the Cues of ${representation.id} name no clusters")
        val starts = points.map { layout.segmentDataStart + it.clusterPosition }.toMutableList()
        val ticks = points.map { it.time }.toMutableList()
        // Clusters before the first cue point play from the start.
        layout.firstCluster?.let { first ->
            if (first < starts.first()) {
                starts.add(0, first)
                ticks.add(0, 0L)
            }
        }
        val end = if (cuesRange.first > starts.last()) cuesRange.first else layout.segmentEnd ?: sizeOf(file)
        fun micros(tick: Long): Long = tick * layout.timestampScaleNanos / 1000
        val total = layout.durationNanos?.let { (it / 1000).toLong() }
        val segments = ArrayList<DashTimedSegment>(starts.size)
        for (i in starts.indices) {
            val startMicros = micros(ticks[i])
            val durationMicros = when {
                i + 1 < starts.size -> (micros(ticks[i + 1]) - startMicros).coerceAtLeast(1)
                total != null && total > startMicros -> total - startMicros
                else -> UNKNOWN_LENGTH
            }
            val until = if (i + 1 < starts.size) starts[i + 1] else end
            segments += DashTimedSegment(file, starts[i] until until, i + 1L, startMicros, durationMicros)
        }
        val plan = DashTimedPlan(
            initializationUrl = base.initializationUrl ?: file,
            initializationRange = base.initializationRange ?: (0L until starts.first()),
            segments = segments,
        )
        // The head is the header FFmpeg asks for next, when the manifest says where that one ends.
        IndexedFile(plan, head.takeIf { base.initializationRange?.first == 0L && plan.initializationUrl == file && it.size.toLong() == headEnd && it.size <= MAX_KEPT_HEADER_BYTES })
    }

    private fun requireShortCues(range: LongRange) = require(range.last - range.first < MAX_INDEX_BYTES) {
        "the Cues are larger than $MAX_INDEX_BYTES bytes"
    }

    /** A file read by its index: its segments, and the [header] when reading the index read it too (#1853). */
    private class IndexedFile(val plan: DashTimedPlan, private val header: ByteArray? = null) {
        /** The header when [length] bytes from [offset] of [url] are exactly it, or null. */
        fun headerAt(url: String, offset: Long, length: Long): ByteArray? =
            header?.takeIf { offset == 0L && length == it.size.toLong() && url == plan.initializationUrl }
    }

    /** The size of [file], which its first response states. */
    private suspend fun sizeOf(file: String): Long {
        val io = openOriginal(DashManifestParser.requireAllowed(manifestUrl, file, policy))
        try {
            return io.size ?: throw DashUnsupportedException("$file states no size, so where its last clusters end is unknown")
        } finally {
            io.close()
        }
    }

    /** Where the segment index of [file] is, read from the top-level boxes at its start. */
    private suspend fun findIndex(file: String): LongRange {
        var offset = 0L
        repeat(MAX_BOXES_BEFORE_INDEX) {
            val header = readRange(file, offset until offset + BOX_HEADER_BYTES, allowShort = true)
            val box = SegmentIndex.first(header) ?: throw DashUnsupportedException("$file has no segment index")
            if (box.type == "sidx") return offset until offset + box.size
            offset += box.size
        }
        throw DashUnsupportedException("$file has no segment index among its first $MAX_BOXES_BEFORE_INDEX boxes")
    }

    /** Whether a range is asked for by itself, and not cut from a whole response that a store keeps. */
    private val readsRanges: Boolean get() = openRange != null && (openSegment == null || manifest.isDynamic)

    /**
     * The bytes of [range] of [file]; fewer only at the end of the file, when [allowShort]. A range
     * of more than [limit] is refused before anything is allocated, whoever asks; the limit is an
     * index read's [MAX_INDEX_BYTES] unless the caller says otherwise.
     */
    private suspend fun readRange(file: String, range: LongRange, allowShort: Boolean = false, limit: Long = MAX_INDEX_BYTES): ByteArray {
        val length = range.last - range.first + 1
        if (length > limit) {
            throw DashUnsupportedException("${shownUri(file)} asks for $length bytes at once, and the limit is $limit")
        }
        val wanted = length.coerceAtLeast(0L).toInt()
        val allowed = DashManifestParser.requireAllowed(manifestUrl, file, policy)
        // A store keeps whole responses, so a presentation that reads through one opens whole (#547).
        val ranged = openRange?.takeIf { readsRanges }
        val io = ranged?.invoke(allowed, range.first, wanted.toLong()) ?: openOriginal(allowed).also { opened ->
            try {
                if (range.first > 0) opened.seek(range.first)
            } catch (failure: Throwable) {
                opened.close()
                throw failure
            }
        }
        try {
            val out = ByteArray(wanted)
            var filled = 0
            while (filled < wanted) {
                val count = io.read(out, filled, wanted - filled)
                if (count < 0) break
                filled += count
            }
            if (filled < wanted && !allowShort) {
                throw DashUnsupportedException("$file ended after $filled of the $wanted bytes of ${range.first}-${range.last}")
            }
            return if (filled == wanted) out else out.copyOf(filled)
        } finally {
            io.close()
        }
    }

    /**
     * The media sequence of a live playlist, kept continuous across loads. The first load takes
     * the DASH numbers. Later loads follow the last segment given, by its start time, so a manifest
     * that counts from a different number after a refresh moves no segment.
     */
    internal class LiveSequence {
        private var lastStartMicros: Long? = null
        private var lastDurationMicros = 0L
        private var lastSequence = 0L

        /** The numbers given to the segments listed last, by their starts. */
        private var given = emptyMap<Long, Long>()

        fun first(plan: DashTimedPlan): Long {
            val segments = plan.segments
            if (segments.isEmpty()) return lastSequence + 1
            val first = numberOf(segments)
            given = given.filterKeys { it >= segments.first().startMicros } + segments.indices.associate { segments[it].startMicros to first + it }
            // The end goes back when the segments come later than they did (#1895).
            if (lastStartMicros.let { it == null || segments.last().startMicros >= it }) {
                lastStartMicros = segments.last().startMicros
                lastDurationMicros = segments.last().durationMicros
                lastSequence = first + segments.size - 1
            }
            return first
        }

        private fun numberOf(segments: List<DashTimedSegment>): Long {
            val previous = lastStartMicros
            return when {
                previous == null -> segments.first().number
                else -> {
                    val at = segments.indexOfLast { it.startMicros in given }
                    when {
                        at >= 0 -> given.getValue(segments[at].startMicros) - at
                        // Segments left the window between the loads: the sequence moves on by as
                        // many as fit between the last start given and the new first, so the gap
                        // shows, and the time of day, which places a continuous sequence segment
                        // after segment, does not drift by what was skipped (#756).
                        segments.first().startMicros > previous -> {
                            val gap = segments.first().startMicros - previous
                            val skipped = if (lastDurationMicros > 0) (gap + lastDurationMicros / 2) / lastDurationMicros else 1L
                            lastSequence + skipped.coerceAtLeast(1L)
                        }
                        else -> {
                            val back = previous - segments.first().startMicros
                            (lastSequence - if (lastDurationMicros > 0) (back + lastDurationMicros / 2) / lastDurationMicros else 0L).coerceAtLeast(0L)
                        }
                    }
                }
            }
        }
    }

    /** A playlist, a subtitle segment or a moved segment written in memory, read under its own address. */
    private class MemoryMediaIo(
        private val bytes: ByteArray,
        override val location: String,
        override val contentType: String? = HLS_MEDIA_TYPE,
    ) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            require(position in 0L..size) { "seek to $position outside 0..$size" }
            this.position = position.toInt()
        }

        override fun close() {}
    }

    internal companion object {
        const val HLS_MEDIA_TYPE: String = "application/vnd.apple.mpegurl"

        /** The largest segment index read. A day of one second fragments needs about 1 MB. */
        const val MAX_INDEX_BYTES: Long = 16L shl 20

        /** A header longer than this is asked for again rather than kept. */
        private const val MAX_KEPT_HEADER_BYTES = 256 * 1024

        /** The most segments whose start is kept for the events in them, and the most events kept untaken (#702). */
        const val MAX_INBAND_SEGMENTS: Int = 100_000
        const val MAX_INBAND_EVENTS: Int = 1_000

        private const val MAX_BOXES_BEFORE_INDEX = 16
        private const val BOX_HEADER_BYTES = 16L

        const val WEBVTT_MEDIA_TYPE: String = "text/vtt"

        /** The largest subtitle segment or file read. A whole film of TTML is a few megabytes. */
        const val MAX_SUBTITLE_BYTES: Long = 16L shl 20

        /** The largest answer read from a live clock's address. A time of day is a few dozen bytes. */
        private const val MAX_TIME_BYTES: Long = 4096

        /**
         * How many bytes of initializations a reader keeps together. Each is usually a small `moov`
         * box; one may be as large as [MAX_SUBTITLE_BYTES], and the one just read is always kept.
         */
        const val MAX_INIT_BYTES: Long = 32L shl 20

        /** How many initializations a live plan keeps for the plans after it. */
        private const val MAX_PLAN_INITS = 64

        /** How much of a WebM file is read to find its layout when the manifest gives no initialization range. */
        private const val WEBM_HEAD_BYTES = 64L * 1024

        /** The length of a file's last segment when the file does not say how long it lasts. */
        private const val UNKNOWN_LENGTH = -1L

        private val NOT_EARLY = Listing(0L, 0, arriving = false)

        /** The longest one open waits for a segment listed ahead, and how often it looks at the clock meanwhile (#1406). */
        private const val MAX_AVAILABILITY_WAIT_MICROS = 20_000_000L
        private const val AVAILABILITY_STEP_MICROS = 100_000L

        /** How late a segment of a live stream can come at the most, unless three of them last longer, and how often it is asked for (#1895). */
        private const val MAX_LATE_MICROS = 10_000_000L
        private const val LATE_STEP_MILLIS = 400L

        /** After this many segments in a row that were there in time, they are asked for a quarter sooner again. */
        private const val ON_TIME_TO_TRY = 30
        private const val SMALL_LATE_MICROS = 200_000L

        /** How long past its time a segment that is refused is asked for again, and how often. */
        private const val EARLY_RETRY_MICROS = 1_000_000L
        private const val EARLY_RETRY_STEP_MILLIS = 200L

        /** The longest EBML element header: a four byte ID and an eight byte size. */
        private const val EBML_HEADER_BYTES = 12L
    }
}

/** A live track's playlist was asked for after a refresh of the manifest dropped its set or its representation (#406). */
internal class DashTrackGoneException(message: String) : IllegalStateException(message)

/** How many fetches of a live manifest fail in a row before the player is told that it stays away (#1329). */
internal const val LASTING_REFRESH_FAILURES: Int = 2

/** The warning that the live manifest at [address] cannot be fetched again, after [failure] (#1329). */
internal fun manifestAway(address: String, failure: Throwable): PlaybackWarning = PlaybackWarning.SegmentSkipped(
    address,
    "the live manifest stays away, and the stream plays on only as far as the last one goes: ${failure.message ?: failure}",
)
