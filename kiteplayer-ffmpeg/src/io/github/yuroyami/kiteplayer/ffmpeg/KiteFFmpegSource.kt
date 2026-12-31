// This module IS the one that speaks FFmpeg, so the raw-syntax opt-in belongs here: the annotation
// exists to name that coupling, not to forbid it. MediaItem.videoFilter is an FFmpeg filter chain
// and only this backend can act on one.
@file:OptIn(KiteFFmpegLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.startTimecode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.DolbyVisionInfo
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.KeyframeChoice
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.Stereo3dArrangement
import io.github.yuroyami.kiteplayer.Stereo3dLayout
import io.github.yuroyami.kiteplayer.StereoEye
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackDynamicRange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.internal.chaptersOfCueSheet
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.ChannelLayout
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.DisplayPrimaries
import io.github.yuroyami.kiteplayer.spi.HdrStaticMetadata
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.MediaAttachment
import io.github.yuroyami.kiteplayer.spi.FieldOrder
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.StreamReplayGain
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize
import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.spi.SourceEditionPart
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import io.github.yuroyami.kiteplayer.spi.cueSheetLettersOf
import io.github.yuroyami.kiteplayer.spi.tagLettersOf
import io.github.yuroyami.kiteplayer.subtitle.EastAsianText
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.Vp9BitDepth
import io.github.yuroyami.kiteplayer.spi.Vp9ChromaSubsampling
import io.github.yuroyami.kiteplayer.spi.Vp9CodecConfiguration
import io.github.yuroyami.kiteplayer.spi.Vp9Level
import io.github.yuroyami.kiteplayer.spi.Vp9Profile
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.DolbyVisionMetadata
import io.github.yuroyami.kiteffmpeg.HardwareAccel
import io.github.yuroyami.kiteffmpeg.dsl.DecoderOptions
import io.github.yuroyami.kiteffmpeg.dsl.DecoderSkip
import io.github.yuroyami.kiteffmpeg.MatroskaSegment
import io.github.yuroyami.kiteffmpeg.MatroskaSkipType
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.FFmpegError
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteffmpeg.Packet
import io.github.yuroyami.kiteffmpeg.Program
import io.github.yuroyami.kiteffmpeg.SeekDirection
import io.github.yuroyami.kiteffmpeg.SphericalMapping
import io.github.yuroyami.kiteffmpeg.Stereo3D
import io.github.yuroyami.kiteffmpeg.Stereo3DType
import io.github.yuroyami.kiteffmpeg.Stereo3DView
import io.github.yuroyami.kiteffmpeg.SphericalProjection
import io.github.yuroyami.kiteffmpeg.StreamDecoder
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteffmpeg.durationMicros
import io.github.yuroyami.kiteffmpeg.ptsMicros
import io.github.yuroyami.kiteffmpeg.Frame as KiteFrame
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource

/**
 * The source of this opened item, with everything the open learned. A part left out here is a part
 * the player never hears of: without the variants it lists no quality to choose or step to (#543).
 */
internal suspend fun OpenedItem.toSource(tagEncoding: String? = null, memory: io.github.yuroyami.kiteplayer.spi.LiveMemory? = null): KiteFFmpegSource {
    val source =
        KiteFFmpegSource(input, readers, hls, variants, selectedVariant, realTimeScheme, growing, thumbnails, times, switch, suggestedStartUs, cancel, runs, window, protectedPart, tagEncoding, endless, sessionData, container, sizeBytes, related, captionServices, arriving, angles, rawTags, memory)
    try {
        source.lookForAFilm()
    } catch (failure: Throwable) {
        source.close()
        throw failure
    }
    return source
}

/**
 * Applies [media]'s filter chains to this source. An audio chain where no filter graph runs, as in
 * the async codec modules of the web, closes the source and refuses the open, typed, rather than
 * playing the item without the effect it asked for. [readTimeout] is the one the source was opened with.
 */
internal fun KiteFFmpegSource.attachItemFilters(media: MediaItem, readTimeout: kotlin.time.Duration? = URL_FALLBACK_READ_TIMEOUT) {
    itemUri = media.uri
    hasKeys = media.hasKeys
    offerFilmThumbnails(media)
    this.readTimeout = fallbackReadTimeout(media.uri, media.openOptions, readTimeout)
    videoFilterDescription = media.videoFilter
    val audioChain = media.audioFilter ?: return
    if (!runsFilterGraphs || !io.github.yuroyami.kiteffmpeg.FFmpeg.hasFilter("abuffer")) {
        close()
        throw io.github.yuroyami.kiteplayer.PlaybackException(
            io.github.yuroyami.kiteplayer.PlaybackError.ConfigurationInvalid(
                "MediaItem.audioFilter needs FFmpeg filter graphs, and this item is read without them",
            ),
        )
    }
    audioFilterDescription = audioChain
}

public class KiteFFmpegSource internal constructor(
    /** What this source reads: a blocking KiteFFmpeg source, or on the web the async runtime's (#568). */
    private val source: SourceInput,
    /** The lifetime of the item's own readers, when it has one. [interrupt] cancels it too. */
    private val readers: kotlinx.coroutines.Job? = null,
    /** What happened to the addresses of an HLS stream read through the item's reader. */
    private val hls: HlsLedger? = null,
    override val variants: List<io.github.yuroyami.kiteplayer.StreamVariant> = emptyList(),
    private val openedVariant: Int? = null,
    /** True when the URL fallback opened a scheme whose sender pushes media at the pace it plays. */
    realTimeScheme: Boolean = false,
    /** The reader of a file still being written, when the item is one (#430). */
    private val growing: GrowingMediaIo? = null,
    /** The seek bar pictures an HLS stream, or a DASH one through its stand-in, names (#433). */
    private val listedThumbnails: io.github.yuroyami.kiteplayer.spi.PlayerThumbnails? = null,
    /** The time of day of an HLS stream's positions, or a DASH one's through its stand-in (#444). */
    private val times: HlsTimeOfDay? = null,
    /** Moves an HLS stream to another variant without a new open, when it has one (#464). */
    private val switch: HlsVariantSwitch? = null,
    /** Where a finished HLS playlist asks to start, in microseconds (#627), or null. */
    private val suggestedStartUs: Long? = null,
    /** The open's cancel request, bound to [source] until its close has finished (#714). */
    private val cancel: io.github.yuroyami.kiteffmpeg.OpenInterrupt? = null,
    /** The stream runs the item's reader cuts its stream into, which this open plays one of (#706). */
    private val runs: io.github.yuroyami.kiteplayer.MediaIoRuns? = null,
    /** The window of a sliding live HLS playlist, or of live DASH through its stand-in (#677). */
    private val window: HlsLiveWindow? = null,
    /** The protected part that follows what plays (#1522). */
    private val followedBy: () -> io.github.yuroyami.kiteplayer.spi.ProtectedPart? = { null },
    /** The encoding the item names for its tags, or null to decide it from their letters (#1822). */
    private val tagEncoding: String? = null,
    /** True for a camera's pictures that are no saved file, see [OpenedItem.endless]. */
    endless: Boolean = false,
    override val sessionData: List<io.github.yuroyami.kiteplayer.HlsSessionData> = emptyList(),
    override val container: io.github.yuroyami.kiteplayer.MediaContainer? = null,
    private val sizeAtOpen: Long? = null,
    /** What opens the addresses that the stream names, or null, see [OpenedItem.related]. The reader of the playlist closes it. */
    private val related: io.github.yuroyami.kiteplayer.MediaIo? = null,
    override val captionServices: List<io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo> = emptyList(),
    /** See [OpenedItem.arriving]. */
    private val arriving: (() -> Long?)? = null,
    override val angles: List<io.github.yuroyami.kiteplayer.CameraAngle> = emptyList(),
    private val rawTags: RawTags = RawTags(),
    /** What the opens of this item keep for each other. */
    memory: io.github.yuroyami.kiteplayer.spi.LiveMemory? = null,
) : PlayerMediaSource, RecordingCapable {

    /**
     * True when this open dates its packets on the stream's own clock rather than from its first
     * packet (#677): a live stream with a window, so that two opens of it at different moments of
     * the window give one moment the same time. Decided at the open, where FFmpeg has read the
     * playlist and opened its first segment. A stream in runs keeps counting from its first packet.
     */
    private val onStreamClock: Boolean =
        source.formatName == "hls" && source.durationMicros == null && window?.window() != null &&
            (runs?.runs() ?: switch?.runs()) == null

    /** How much a live playlist listed before the first segment FFmpeg opened, read at the open (#1454). */
    private val joinedUs: Long = if (source.formatName == "hls") window?.joined() ?: 0L else 0L

    /**
     * What this open's times are ahead of the times its playlists' readers count in, which start at
     * the first segment FFmpeg opened, or nothing (#677). FFmpeg's HLS reader dates a live stream's
     * start at the start of the segments its playlist lists, on the stream's own clock: the first
     * packet less the length of the listed segments before the one it opened. The window reads that
     * same length, so the two give the shift, both read at the open. An event playlist, and a live
     * stream in runs, count from that start and not from the stream's clock (#1454).
     */
    private val streamClockShiftUs: Long

    /** What puts this open's times on the clock of the item's first open, see [HlsLiveClock]. The DASH stand-in dates every open alike. */
    private val clockMoveUs: Long

    init {
        val shift = if (onStreamClock) source.startTimeMicros + joinedUs else joinedUs
        val clock = if (!onStreamClock || runs is io.github.yuroyami.kiteplayer.network.InbandEventSource) null else memory?.let {
            it.kept as? HlsLiveClock ?: HlsLiveClock().also { made -> it.kept = made }
        }
        clockMoveUs = window?.let { clock?.moveFor(it, shift) } ?: 0L
        streamClockShiftUs = shift + clockMoveUs
    }

    /** What this open's times are ahead of the start of the segments the playlist listed at the open (#1454). */
    private val listShiftUs: Long = if (onStreamClock) source.startTimeMicros + clockMoveUs else 0L

    /** The reader's snapshot of the stream runs, read with no I/O and no lock (#706). */
    override val streamRuns: io.github.yuroyami.kiteplayer.spi.SourceRuns?
        get() {
            val listed = runs?.runs() ?: switch?.runs() ?: return null
            if (streamClockShiftUs == 0L) return listed
            return listed.copy(endsAt = listed.endsAt?.let { Pts(it.micros + streamClockShiftUs) })
        }

    /** A low-latency playlist's `PART-HOLD-BACK`, while this open has a window (#458). */
    override val liveHoldBack: kotlin.time.Duration?
        get() = if (onStreamClock) window?.holdBack()?.microseconds else null

    override val liveLimits: io.github.yuroyami.kiteplayer.spi.LiveLimits?
        get() = if (onStreamClock) window?.limits() else null

    override val liveReserve: kotlin.time.Duration?
        get() = if (onStreamClock) window?.reserve()?.microseconds else null

    override val liveWindow: io.github.yuroyami.kiteplayer.LiveWindow?
        get() {
            if (!onStreamClock) return null
            val span = window?.window() ?: return null
            return io.github.yuroyami.kiteplayer.LiveWindow(
                (span.first + streamClockShiftUs).microseconds,
                (span.last + streamClockShiftUs).microseconds,
            )
        }

    init {
        // The DASH stand-in finds the events its segments carry, and the playlists place them (#702).
        (runs as? io.github.yuroyami.kiteplayer.network.InbandEventSource)?.let { times?.inband = it }
    }

    override val suggestedStart: kotlin.time.Duration?
        get() = suggestedStartUs?.let { with(kotlin.time.Duration) { it.microseconds } }

    override val protectedPart: io.github.yuroyami.kiteplayer.spi.ProtectedPart?
        // The playlist counts from its own start, and the times of a stream in runs from the run's.
        get() = followedBy()?.let { part -> if (streamRuns == null) part else io.github.yuroyami.kiteplayer.spi.ProtectedPart(null, part.error) }

    // A media playlist with no master is served by a switch too (#1017), and it has no variant to name or move to.
    override val selectedVariant: Int? get() = switch?.takeIf { variants.isNotEmpty() }?.selected ?: openedVariant

    override suspend fun switchVariant(index: Int?): Boolean = if (variants.isEmpty()) false else switch?.request(index) ?: false

    /** Whether FFmpeg here decodes each codec the variant's `CODECS` names, as the open's choice asks (#625). */
    override fun decodesVariant(index: Int): Boolean {
        val codecs = variants.firstOrNull { it.index == index }?.codecs ?: return true
        return codecs.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.all(::hlsCodecDecodable)
    }

    private var reader: SourceReader? = null

    /** The seek bar pictures made from the film itself, for an item that has no other (#1274). */
    internal var filmThumbnails: io.github.yuroyami.kiteplayer.spi.PlayerThumbnails? = null

    override val thumbnails: io.github.yuroyami.kiteplayer.spi.PlayerThumbnails? get() = listedThumbnails ?: filmThumbnails

    override suspend fun openRelated(address: String): io.github.yuroyami.kiteplayer.MediaIo? {
        val reader = related ?: return null
        check(!isClosed) { "the item is closed" }
        return reader.openRelated(address)
    }

    @Volatile
    private var isClosed = false

    /** Lets the seek bar pictures come from [media]'s own video, when it has no others and allows it (#1274). */
    internal fun offerFilmThumbnails(media: MediaItem) {
        countedItem = media
        // The async runtime of the web worker has one lane, which a second reader would hold up.
        // A run of a stream from a server is not opened a second time for pictures, and a part of a file is.
        if (source.blocking == null || listedThumbnails != null || streamRuns != null && runs !is JoinedMediaIo) return
        val stream = source.streams.firstOrNull { it.type == MediaType.Video && !it.disposition.attachedPicture }
        val pictures = FilmThumbnails.of(media, stream, seekable && source.durationMicros != null)
        val joined = (runs as? JoinedMediaIo)?.runs()
        filmThumbnails = if (joined == null || pictures == null || stream == null) pictures else {
            fun item(key: String) = media.copy(demux = media.demux.copy(streamRun = key))
            RunThumbnails(joined.runs, joined.playing, FilmThumbnails(item(joined.runs[joined.playing].key), stream)) { key -> FilmThumbnails(item(key), stream) }
        }
    }

    /** The item, for a second open that counts its pictures. */
    private var countedItem: MediaItem? = null
    private val counting = kotlinx.coroutines.sync.Mutex()
    private var counted: Pair<Int, io.github.yuroyami.kiteplayer.spi.FrameCounter?>? = null

    /** By the rate when the file proves it fixed. Else the pictures are listed once, for a file on this device that is complete (#1788). */
    override suspend fun frameCounter(stream: PlayerStreamInfo): io.github.yuroyami.kiteplayer.spi.FrameCounter? {
        if (source.durationMicros == null || streamRuns != null) return null
        val native = source.streams.firstOrNull { it.index == stream.index } ?: return null
        val start = source.blocking?.takeIf { it.primaryVideo?.index == native.index }?.startTimecode ?: native.startTimecode
        native.fixedRate()?.let { rate ->
            return SteadyFrames(stream.startTime?.micros ?: 0L, rate, native.declaredFrameCount ?: 0L, start)
        }
        val item = countedItem ?: return null
        if (item.growth != null || source.blocking == null || io.github.yuroyami.kiteplayer.uri.FileUri.localPath(item.uri) == null) return null
        return counting.withLock {
            counted?.takeIf { it.first == stream.index }?.let { return it.second }
            // A film that does not open a second time has no numbers, and plays on.
            val frames = try {
                listFrames(item, stream.index, start)
            } catch (_: FFmpegException) {
                null
            } catch (_: io.github.yuroyami.kiteplayer.PlaybackException) {
                null
            }
            frames.also { counted = stream.index to it }
        }
    }

    /** The item's address, which a stalled read names (#863). */
    internal var itemUri: String = ""

    /** Whether the item gave keys, so that a refused read can mean that one is missing (#1514). */
    internal var hasKeys: Boolean = false

    /**
     * When the last packet arrived. FFmpeg reports a timed-out read again at once on the next read,
     * so a stall is measured from here, not from the read that reported it (#863).
     */
    private var lastPacketAt = TimeSource.Monotonic.markNow()

    /** The read timeout the item's protocol was opened with, or null for none (#863). */
    internal var readTimeout: kotlin.time.Duration? = null

    /**
     * Where this source's decoders report a degradation they had to accept and carry on through.
     *
     * The decoders are the only place that knows, because the knowledge arrives with the frames and
     * not with the container: a stream can start standard dynamic range and change. Colour
     * approximation and a policy-permitted hardware fallback both come out here.
     *
     * The callback runs on whichever thread called `receive`, which is the decoder's own thread, so it
     * must be cheap and must not block. Set it before decoding starts. The default discards.
     *
     * An HLS stream also reports each address it could not read here, those from the open included.
     */
    public var onWarning: (PlaybackWarning) -> Unit = {}
        set(value) {
            field = value
            hls?.attach(value)
        }

    /** The hardware decoders that refused this item, kept over its opens by the backend (#1852). */
    internal var refusedHardware: RefusedHardware.Opened? = null

    /** Reads [onWarning] when it warns, because the engine replaces that listener after construction. */
    private val recorder: SourceRecorder? = source.blocking?.let { blocking -> SourceRecorder(blocking, { tags.value }, { chaptersInTheContainer() }) { onWarning(it) } }

    /** The streams the reader delivers, which are the streams a recording copies. */
    private var readStreams: List<StreamInfo> = emptyList()

    /**
     * The single place the container's timeline becomes the engine's. Declared before [streams]
     * because that list is normalised through it.
     */
    internal val mapper = TimestampMapper(if (onStreamClock) -clockMoveUs else source.startTimeMicros, wraps = source.formatName == "hls" && source.durationMicros != null)

    /** [events], placed from the first packet, in this open's time (#677). */
    private fun onThisClock(events: List<io.github.yuroyami.kiteplayer.TimedEvent>): List<io.github.yuroyami.kiteplayer.TimedEvent> {
        val shift = listShiftUs.microseconds
        if (shift == kotlin.time.Duration.ZERO) return events
        return events.map { event ->
            when (event) {
                is io.github.yuroyami.kiteplayer.HlsDateRange -> event.copy(position = event.position + shift)
                is io.github.yuroyami.kiteplayer.DashEvent -> event.copy(position = event.position + shift)
                is io.github.yuroyami.kiteplayer.PeriodStart -> event.copy(position = event.position + shift)
                is io.github.yuroyami.kiteplayer.TimedMetadata -> event.copy(position = event.position + shift)
                else -> event
            }
        }
    }

    /** Moves a stream that a resume dated again from zero back onto its own timeline (#996). */
    private val resumeShift = ResumeShift(mapper)

    /**
     * What a camera's clock said of a point of the timeline, the newest that a packet carried, or null while the sender of
     * an RTSP or RTP stream has not stated its time (#1305). The demux lane writes it and any thread reads it.
     */
    @Volatile
    private var captured: CapturedAt? = null

    /** Gives the names of the file's chapters and tracks their right letters, or null when they have them (#1822). */
    private val nameLetters: ((String) -> String)? = lettersOf(source.metadata)

    /** Reads [tags] and the names in the file in the encoding they are in together, or null when nothing changes. */
    private fun lettersOf(tags: Map<String, String>): ((String) -> String)? {
        val isId3 = source.formatName in FORMATS_WITH_ID3
        if (!isId3 && rawTags.isEmpty) return null
        val texts = tags.values + source.chapters.mapNotNull { it.title } + source.streams.flatMap { it.metadata.values }
        // Every other format has its tags in UTF-8 by rule, so only one that is not can be wrong there.
        val read = tagLettersOf(if (isId3) texts else texts.filter { it in rawTags }, tagEncoding, tags["language"], EastAsianText::decode)
        return if (isId3 || read == null) read else { text -> if (text in rawTags) read(text) else text }
    }

    /** The container's tags [tags], each value in its right letters. */
    private fun inTheirLetters(tags: Map<String, String>): Map<String, String> =
        withReadableCueSheet(tags).let { sheet ->
            lettersOf(tags)?.let { read -> sheet.mapValues { (key, value) -> if (value == tags[key]) read(value) else value } } ?: sheet
        }

    /**
     * [tags] with a cue sheet in its right letters (#1882). The tags of FLAC are UTF-8 by its rules, and a ripper still
     * put the sheet there as the bytes of the file on disk, which an ID3 tag and [RawTags] give as one character for each byte.
     */
    private fun withReadableCueSheet(tags: Map<String, String>): Map<String, String> {
        val sheet = tags.entries.firstOrNull { it.key.equals("cuesheet", ignoreCase = true) } ?: return tags
        val read = cueSheetLettersOf(sheet.value, tagEncoding, tags["language"], EastAsianText::decode)
        return if (read == sheet.value) tags else tags + (sheet.key to read)
    }

    /**
     * One canonical table for the public track list, every reader selection and every decoder, with
     * the programmes over it. The demux lane replaces it whole when a read finds the container's
     * streams or programmes changed (#509), and every other caller reads whichever table is current.
     */
    @Volatile
    private var layout: Layout = Layout.of(source.streams, source.programs, mapper, renditionNames = source.formatName == "hls", picture = source.isPictureFile, nameLetters)

    /** The packets [lookForAFilm] read, which [readPacket] gives before it reads on. */
    private val readAhead = ArrayDeque<SourcePacket>()

    /** True for a file of many pictures one after the other, which FFmpeg reads as it reads one picture (#1818). */
    private var filmOfPictures = false

    /** Whether this is one picture, which stays on the screen and not for the time that the file states. */
    private val isPicture: Boolean get() = source.isPictureFile && !filmOfPictures

    /**
     * Tells a film from a photo in a file that FFmpeg reads by the format of its pictures (#1818). A
     * second picture makes a film. A photo costs nothing more, because its one packet is the whole file.
     */
    internal suspend fun lookForAFilm() {
        if (!source.formatName.endsWith("_pipe")) return
        val pictures = source.streams.firstOrNull { it.type == MediaType.Video } ?: return
        val opened = source.openReader(listOf(pictures)).also { reader = it }
        try {
            while (readAhead.size < 2) readAhead.addLast(opened.read() ?: break)
        } catch (failure: FFmpegException) {
            // The read that playback makes meets the same failure and reports it.
            if (failure.error is FFmpegError.OutOfMemory || failure.error is FFmpegError.Internal) throw failure
        }
        if (readAhead.size < 2) return
        filmOfPictures = true
        layout = Layout.of(source.streams, source.programs, mapper, renditionNames = false, picture = false, nameLetters)
        announced = layout
    }

    private fun dropReadAhead() {
        while (true) (readAhead.removeFirstOrNull() ?: return).close()
    }

    /** What the container lists, as it stands after the latest read: a live stream can add to it (#509). */
    override val streams: List<PlayerStreamInfo> get() = layout.streams

    /**
     * Matroska attachments, read once from the container's attachment streams. FFmpeg keeps an
     * attachment's bytes in that stream's codec extradata and its name and type in the stream's
     * tags, so no packet is ever read for one. Fonts are what the subtitle typesetter loads.
     */
    override val attachments: List<MediaAttachment> = source.streams
        .filter { it.type == MediaType.Attachment }
        .mapNotNull { stream ->
            val bytes = stream.codecExtradata?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MediaAttachment(
                fileName = stream.metadata["filename"]?.substringAfterLast('/')?.substringAfterLast('\\') ?: "attachment-${stream.index}",
                mimeType = stream.metadata["mimetype"],
                data = bytes,
            )
        }

    /** Raw KiteFFmpeg descriptors only for indices actually exposed through [streams]. */
    private val byIndex: Map<Int, StreamInfo> get() = layout.byIndex

    /**
     * The channels of a multiplex (#505), as they stand after the latest read, because a live
     * transport stream can change them (#509). Only a programme the container numbers is one,
     * which leaves out those FFmpeg makes for the variants of an HLS master playlist and for a DASH
     * presentation, and a programme keeps only the streams [streams] lists.
     */
    override val programs: List<MediaProgram> get() = layout.programs

    /** The length at the open, which is an interval and so carries no origin. */
    override val sizeBytes: Long? get() = arriving?.invoke() ?: sizeAtOpen

    /** How many times the file is as large as the part that the open measured its length from (#1800). */
    private val arrivingScale: Double
        get() = sizeAtOpen?.takeIf { it > 0 }?.let { seen -> arriving?.invoke()?.toDouble()?.div(seen) }?.coerceAtLeast(1.0) ?: 1.0

    // An AVI from a pipe states 2^30 pictures, the count that its writer never put right (#1826).
    private val openDuration: Pts? = mapper.mapDuration(source.durationMicros)
        .takeUnless { source.formatName == "avi" && source.streams.any { it.declaredFrameCount == 1L shl 30 } }

    /** The length that another open measured, or null. */
    @kotlin.concurrent.Volatile
    private var learnedDuration: Pts? = null

    override fun learnDuration(measured: Pts) {
        learnedDuration = measured
    }

    override suspend fun measureDuration(): Pts? {
        val wanted = source.streams.filter { (it.type == MediaType.Audio || it.type == MediaType.Video) && !it.disposition.attachedPicture }
        if (wanted.isEmpty() || growing != null) return null
        val reader = source.openReader(wanted)
        return try {
            endOf(reader)
        } finally {
            reader.close()
        }
    }

    /** Where the last packet of [reader] ends, or null when none has a time. A packet without one follows the last. */
    private suspend fun endOf(reader: SourceReader): Pts? {
        val ends = HashMap<Int, Long>()
        var latest: Long? = null
        var count = 0
        while (true) {
            if (count++ % 256 == 0) currentCoroutineContext().ensureActive()
            // A file that breaks off is as long as what can be read.
            val packet = try {
                reader.read()
            } catch (failure: FFmpegException) {
                if (failure.error is FFmpegError.Interrupted) throw failure
                null
            } ?: break
            val held = packet.toPlayer(mapper)
            val stream = held.streamIndex
            val before = ends[stream] ?: 0L
            val at = held.pts?.micros ?: before
            val length = held.duration?.micros ?: 0L
            held.close()
            // Without a stated length the last picture stays as long as the one before it.
            val end = at + if (length > 0) length else (at - before).takeIf { it in 0..1_000_000 } ?: 0L
            ends[stream] = maxOf(before, if (length > 0) end else at)
            latest = maxOf(latest ?: end, end)
        }
        return latest?.takeIf { it > 0 }?.let(::Pts)
    }

    /**
     * The length of the content. A file still being written grows (#430), so its length is the
     * open's, scaled by how much the file has grown since, which is the open's own bit rate. A live
     * event keeps every segment, so its length is what its newest playlist lists (#1453).
     */
    override val duration: Pts? get() {
        // A photo stays for as long as the player shows it, and `image2` states 0.04 s for one (#1796).
        if (isPicture) return null
        // A live stream run has no length, even when its playlist ended (#706).
        if (streamRuns?.live == true) return null
        learnedDuration?.let { return it }
        val atOpen = openDuration ?: return null
        window?.eventLength()?.let { return Pts(maxOf(it, atOpen.micros)) }
        val growing = growing ?: return Pts((atOpen.micros * arrivingScale).toLong())
        val from = growing.sizeAtOpen?.takeIf { it > 0 } ?: return atOpen
        // Sampled on the demux worker: the engine's thread never calls the reader itself (#864).
        val now = growing.sampledSize?.takeIf { it > from } ?: return atOpen
        return Pts((atOpen.micros.toDouble() * now / from).toLong())
    }

    // FFmpeg's guess from the bit rate, for an input that states no length, can be minutes out
    // (#422). The length of a file still being written is one until it ends (#430), and so is that
    // of a live event (#1453).
    override val durationIsEstimate: Boolean
        get() = learnedDuration == null && (growing != null || arrivingScale > 1.0 || source.durationOrigin == io.github.yuroyami.kiteffmpeg.DurationOrigin.Bitrate ||
            openDuration != null && window?.eventGrows() == true)

    /**
     * Read from the input, never assumed. False for a pipe or a capture device, and a player that
     * offers a seek bar for one of those offers a control that fails on every use.
     *
     * An HLS stream can seek when its playlist has a duration, which FFmpeg sets for a finished
     * playlist and an event playlist, the two it can seek in. The playlist's own bytes say nothing,
     * because a server may answer a playlist without byte ranges.
     *
     * A video stream with no container has no times to seek by, and FFmpeg refuses there only after it
     * has read the file to its end. A file that refused one seek is not asked again (#1796).
     */
    override val seekable: Boolean get() = opensSeekable && !filmOfPictures && !seekRefused

    private val opensSeekable: Boolean = when {
        source.formatName == "hls" -> duration != null
        source.formatName in RAW_VIDEO_FORMATS -> false
        else -> source.isSeekable && streamRuns?.live != true
    }

    /** True once FFmpeg refused a seek (#1796). Written by the demux lane, read from any thread. */
    @Volatile
    private var seekRefused = false

    /**
     * The container's tags as they stand, which a packet that brings new ones replaces (#423): a
     * radio station's next song, a chained Ogg's next comments. Written by the demux lane, read by
     * the engine's snapshot from any thread.
     */
    override val metadata: Map<String, String> get() = tags.value

    /**
     * The stream whose comments are the file's own tags, or null: an Ogg file keeps its title and
     * artist in its first sound's comments, not in the container, and a chained Ogg brings the next
     * song's there (#423).
     */
    private val commentStream: Int? =
        if (source.formatName == "ogg") source.streams.firstOrNull { it.type == io.github.yuroyami.kiteffmpeg.MediaType.Audio }?.index else null

    /** The container's own tags and the comment stream's, as they last stood. */
    private var containerTags: Map<String, String> = inTheirLetters(source.metadata)
    private var commentTags: Map<String, String> =
        inTheirLetters(commentStream?.let { index -> source.streams.firstOrNull { it.index == index }?.metadata }.orEmpty())

    private val tags = kotlinx.atomicfu.atomic(containerTags + commentTags)

    /** The container's own claim, read once at open. Null when it declares none. */
    override val containerBitrateBps: Long? = source.bitrateBps

    /**
     * Read on every call rather than cached: the library fills this in as decoders produce their
     * first output, so a value read at open would always be empty.
     */
    override val streamDivergences: List<io.github.yuroyami.kiteplayer.spi.StreamDivergence>
        get() = source.streamDivergences.map { divergence ->
            io.github.yuroyami.kiteplayer.spi.StreamDivergence(
                streamIndex = divergence.streamIndex,
                field = divergence.field.name,
                declared = divergence.declared,
                decoded = divergence.decoded,
            )
        }

    /**
     * The container's chapters, empty only when the file declares none.
     *
     * Mapped from the container's own table. KiteFFmpeg reports ABSOLUTE microsecond
     * bounds; the engine's timeline starts at zero, so the same mapper every timestamp crosses
     * moves them, and a chapter whose start maps before zero is clamped rather than dropped.
     *
     * The songs of a cue sheet in the tags come first (#1882): the sheet has their names, and the block of a FLAC file that
     * FFmpeg makes chapters of has the same times without them.
     */
    override val chapters: List<Chapter> = chaptersOfCueSheet(inTheirLetters(source.metadata)) ?: source.chapters.mapIndexed { index, chapter ->
        Chapter(
            index = index,
            start = (mapper.mapTimestamp(chapter.startMicros) ?: Pts(0)).coerceAtLeast(Pts(0)).asDuration,
            end = mapper.mapTimestamp(chapter.endMicros)?.coerceAtLeast(Pts(0))?.asDuration,
            title = chapter.title?.let { nameLetters?.invoke(it) ?: it },
            skipType = skipTypeAt(chapter.startMicros),
        )
    }

    /** [chapters] on the container's clock, as a recording takes them (#1843). One without an end lasts until the next. */
    private fun chaptersInTheContainer(): List<io.github.yuroyami.kiteffmpeg.Chapter> = chapters.mapIndexed { index, chapter ->
        val end = chapter.end ?: chapters.getOrNull(index + 1)?.start
        io.github.yuroyami.kiteffmpeg.Chapter(
            id = index + 1L,
            startMicros = mapper.containerMicros(Pts(chapter.start.inWholeMicroseconds)),
            endMicros = end?.let { mapper.containerMicros(Pts(it.inWholeMicroseconds)) } ?: Long.MAX_VALUE,
            metadata = chapter.title?.let { mapOf("title" to it) }.orEmpty(),
        )
    }

    /** What a Matroska file says about its own segment and its editions (#501), or null. */
    private val matroska: MatroskaSegment? = source.matroska

    override val segmentUid: String? = matroska?.uid

    /**
     * The file's editions as it states them (#501). An ordered edition's ranges stay in the
     * segment's own time, which [fromSegmentTime] maps, because a range in another file is mapped by
     * that file's source; its marks are mapped here, as [chapters] are.
     */
    override val editions: List<SourceEdition> = matroska?.editions.orEmpty().map { edition ->
        SourceEdition(
            uid = edition.uid,
            title = edition.names.firstOrNull()?.text,
            isDefault = edition.isDefault,
            isHidden = edition.isHidden,
            isOrdered = edition.isOrdered,
            chapters = edition.chapters
                .filter { it.isEnabled && !it.isHidden }
                .mapIndexed { index, chapter ->
                    Chapter(
                        index = index,
                        start = (mapper.mapTimestamp(chapter.startNanos / 1_000L) ?: Pts(0)).coerceAtLeast(Pts(0)).asDuration,
                        end = chapter.endNanos?.let { mapper.mapTimestamp(it / 1_000L) }?.coerceAtLeast(Pts(0))?.asDuration,
                        title = chapter.names.firstOrNull()?.text,
                        skipType = chapter.skipType?.toCore(),
                    )
                },
            parts = edition.playlist?.map { chapter ->
                SourceEditionPart(
                    start = Pts(chapter.startNanos / 1_000L),
                    // The playlist is only answered when every chapter it plays states its end.
                    end = Pts(checkNotNull(chapter.endNanos) / 1_000L),
                    title = chapter.names.firstOrNull()?.text,
                    isHidden = chapter.isHidden,
                    segmentUid = chapter.segmentUid,
                    segmentEditionUid = chapter.segmentEditionUid,
                    skipType = chapter.skipType?.toCore(),
                )
            },
        )
    }

    /**
     * What the file says the chapter that starts at [micros] is (#1294). FFmpeg's own table of
     * chapters has no such field, and it lists the chapters of every edition, each at its start.
     */
    private fun skipTypeAt(micros: Long): ChapterSkipType? = source.matroska?.editions.orEmpty()
        .sortedByDescending { it.isDefault }
        .flatMap { it.chapters }
        .firstOrNull { it.skipType != null && abs(it.startNanos / 1_000L - micros) <= 1_000L }
        ?.skipType?.toCore()

    override fun fromSegmentTime(time: Pts): Pts = mapper.mapTimestamp(time.micros) ?: time

    /**
     * MPEG-TS and friends declare that their timestamps may jump. The engine uses this to pick a
     * 10 second rather than a 3600 second ceiling on a frame's duration, and to decide how large a
     * jump is a discontinuity rather than drift. HLS joins segments that may each start a new
     * timeline. FFmpeg moves a part after `EXT-X-DISCONTINUITY` to its place, and passes on a jump
     * that has no such tag.
     */
    override val timestampsMayJump: Boolean =
        source.formatName.let { it.contains("mpegts") || it.contains("rtsp") || it.contains("rtp") || it == "hls" }

    /**
     * True for a stream with no duration that came over udp, rtp, rtsp or rtmp, or from an SDP
     * file: a sender pushes it at the pace it plays. An RTMP server's recording has a duration and
     * is not one, and neither is anything read through the item's own reader.
     */
    override val realTime: Boolean = (realTimeScheme || endless) && duration == null

    /**
     * A row of JPEG pictures over HTTP has no times, and FFmpeg counts 25 of them for each second whatever
     * the camera sends, so each one gets the time of its arrival (#1803). The same pictures saved in a file
     * all arrive at once, so they keep FFmpeg's times.
     */
    private val arrivals: PictureArrivals? = if (realTime && source.formatName == CAMERA_FORMAT) PictureArrivals(mapper) else null

    override val showsOnArrival: Boolean get() = arrivals != null

    /** FFmpeg seeks a Matroska or WebM file as a whole, from one keyframe on, for every stream (#1387). */
    override val subtitlesStoredOnce: Boolean = source.formatName.contains("matroska")

    /**
     * FFmpeg's HLS reader downloads each rendition of a master playlist on its own, and a DASH
     * presentation reaches it as one, so a sound nobody hears there costs its download (#455).
     */
    // The map counts from the first segment the playlist listed, where FFmpeg dates the stream's start.
    override fun timeOfDayAt(position: Pts): Long? =
        (times?.timeOfDayAt(position.micros - listShiftUs) ?: captured?.timeAt(position.micros))?.floorDiv(1_000L)

    override fun positionAtTimeOfDay(epochMillis: Long): Pts? =
        times?.positionAt(epochMillis * 1_000)?.let { Pts(it + listShiftUs) } ?: captured?.positionAt(epochMillis * 1_000)?.let(::Pts)

    override val timeOfDaySpan: LongRange?
        get() = times?.span()?.let { it.first.floorDiv(1_000L)..it.last.floorDiv(1_000L) }

    override fun leavesOut(from: Pts, until: Pts): Boolean = hls?.leftOut(until.micros - from.micros) == true

    override val separateAudioRenditions: Boolean =
        source.formatName == "hls" && streams.count { it.kind == io.github.yuroyami.kiteplayer.TrackKind.Audio } > 1

    /**
     * The first call opens the reader. A later one, between reads, changes which streams it delivers
     * without moving it, which is how the demux lane adds a stream that appeared after the open; the
     * packets of it that FFmpeg read before then come first on the next read (#509).
     */
    override fun selectStreams(indices: Set<Int>) {
        // Named one by one, not filtered. A mapNotNull here meant {0, 999} selected 0 and never
        // mentioned 999: the caller asked for two streams, got one, and nothing said which request
        // went nowhere. A missing index is a caller mistake and this library answers those with
        // IllegalArgumentException, so it says so.
        val unknown = indices.filter { it !in byIndex }
        require(unknown.isEmpty()) {
            "no selectable stream at ${unknown.sorted()}; this source offers " +
                "${byIndex.keys.sorted()}"
        }
        // Several page tracks of one teletext stream are one stream to the reader (#510).
        val selected = indices.map { byIndex.getValue(it) }.distinctBy { it.index }
        require(selected.isNotEmpty()) { "selectStreams needs at least one stream" }
        val open = reader
        // A SCTE-35 stream is read too, never shown, for its splices (#702).
        signalStreams = spliceStreamsFor(selected, knownStreams, knownPrograms)
        val reading = (selected + signalStreams).distinctBy { it.index }
        // Nothing else places the lines of a stream in parts then.
        switch?.textAlone = selected.all { it.type == MediaType.Subtitle }
        if (open == null) reader = source.openReader(reading) else open.reselect(reading)
        if (selected.none { it.index == picturePlayed()?.index }) firstPictureUs = null
        readStreams = selected
        fanOut = indices.groupBy { byIndex.getValue(it).index }
            .filter { (stream, tracks) -> tracks != listOf(stream) }
            .mapValues { (_, tracks) -> tracks.sorted().toIntArray() }
        dropCopies { it in indices }
    }

    /**
     * The tracks each read stream's packets go to, for a stream whose packets do not simply go to
     * its own index, which is a teletext stream with a page chosen that is not its first, or with
     * more than one page chosen (#510).
     */
    private var fanOut: Map<Int, IntArray> = emptyMap()

    /** Copies of the packet last read, still owed to the further pages [fanOut] chose from its stream. */
    private val copies = ArrayDeque<PlayerPacket>()

    /** Closes every owed copy except those for a track [keep] answers true for. */
    private fun dropCopies(keep: (Int) -> Boolean = { false }) {
        val iterator = copies.iterator()
        while (iterator.hasNext()) {
            val copy = iterator.next()
            if (keep(copy.streamIndex)) continue
            iterator.remove()
            copy.close()
        }
    }

    override val recordingPath: String? get() = recorder?.path

    /**
     * Records the streams this source reads, except cover art, which is one picture the file
     * would never show again, and what Matroska cannot hold: a data stream, such as a camera's
     * timecode, and some subtitle formats.
     *
     * Every stream the source has is declared when the file starts, because Matroska takes no
     * new track once it has begun, so a track selected during the recording is in the file too;
     * one never read stays empty. A stream that appears later, which a transport stream may
     * announce after the open, ends the recording with a warning that names it (#868).
     */
    override fun startRecording(path: String) {
        record { streams, known, picture -> start(path, streams, known, picture) }
    }

    override fun startRecording(sink: io.github.yuroyami.kiteplayer.RecordingSink) {
        record { streams, known, picture -> start(sink, streams, known, picture) }
    }

    private fun record(start: SourceRecorder.(streams: List<StreamInfo>, known: Set<Int>, picture: Int?) -> Unit) {
        check(readStreams.isNotEmpty()) { "streams must be selected before a recording starts" }
        // The web reads through the async runtime, and the web has no muxer to record with either.
        val recorder = recorder ?: throw UnsupportedOperationException("this platform cannot record a stream")
        val now = recordedStreams()
        recorder.start(now.all, now.known, now.picture)
    }

    private fun recordedStreams() = RecordedStreams(
        all = source.streams.filterNot { it.disposition.attachedPicture },
        known = source.streams.map { it.index }.toSet(),
        picture = readStreams.firstOrNull { it.type == MediaType.Video && !it.disposition.attachedPicture }?.index,
    )

    override fun splitRecording(path: String) {
        checkNotNull(recorder) { "no recording runs" }.split(path, ::recordedStreams)
    }

    override fun splitRecording(next: () -> io.github.yuroyami.kiteplayer.RecordingSink) {
        checkNotNull(recorder) { "no recording runs" }.split(next, ::recordedStreams)
    }

    override fun recordUpTo(position: Pts): Boolean {
        recorder?.recordUpTo(mapper.containerMicros(position))
        return true
    }

    override fun stopRecording() {
        recorder?.stop()
    }

    override fun interrupt(): Boolean {
        // Through the open's cancel request when there is one, so that it stays raised for whatever
        // is still bound to it. An interrupt that races a close is safe on both ways: the close
        // waits for it, and after the close it does nothing (#714).
        cancel?.interrupt() ?: source.interrupt()
        // KiteFFmpeg reads that flag before it calls the reader, never while a read waits inside
        // the item's reader, so cancelling the readers' lifetime ends that wait.
        readers?.cancel(kotlinx.coroutines.CancellationException("the media source was interrupted"))
        return true
    }

    override val recoversFromCancel: Boolean get() = source.recoversFromCancel

    override val readState: io.github.yuroyami.kiteplayer.spi.ReadState
        get() = when (source.readState) {
            io.github.yuroyami.kiteffmpeg.ReadState.Ready -> io.github.yuroyami.kiteplayer.spi.ReadState.Ready
            io.github.yuroyami.kiteffmpeg.ReadState.NeedsSeek -> io.github.yuroyami.kiteplayer.spi.ReadState.NeedsSeek
            io.github.yuroyami.kiteffmpeg.ReadState.Stopped -> io.github.yuroyami.kiteplayer.spi.ReadState.Stopped
        }

    override fun cancelRead() {
        // A source that cannot recover treats the cancel as an interrupt, so the bridge must end
        // its wait as interrupt() makes it. A recovering source calls the bridge's own cancelRead,
        // which ends only the read in flight.
        if (!source.recoversFromCancel) {
            interrupt()
            return
        }
        source.cancelRead()
        hls?.cutRequest()
    }

    /**
     * KiteFFmpeg's pause (#441): RTSP's PAUSE once and then its keepalive whenever one is due, or
     * RTMP's pause command. A camera that sends pictures over HTTP is only not read, so it is not shown
     * what it sent during the pause. Every other input answers false.
     */
    override fun pauseReading(): Boolean = arrivals?.pause() ?: source.pause()

    /** KiteFFmpeg's resume, which asks the sender to play on only while a pause is in effect. */
    override fun resumeReading(): Boolean = arrivals?.resume() ?: source.resume().also { lifted -> if (lifted) resumeShift.resumed() }

    /** Every stream and programme of the container, as the last packet that changed them said. */
    private var knownStreams: List<StreamInfo> = source.streams
    private var knownPrograms: List<Program> = source.programs

    /** The SCTE-35 and timed ID3 streams of the programme that plays, read for their events and never shown (#702). */
    private var signalStreams: List<StreamInfo> = emptyList()

    /**
     * Reads the splices of the programme that plays after the container gained or lost a stream
     * (#1165), as a live channel's programme table does when its splice stream starts.
     */
    private suspend fun followSplices(reader: SourceReader, packet: SourcePacket) {
        if (packet.newStreams == null && packet.newPrograms == null) return
        packet.newStreams?.let { knownStreams = it }
        packet.newPrograms?.let { knownPrograms = it }
        val now = spliceStreamsFor(readStreams, knownStreams, knownPrograms)
        if (now.map { it.index } == signalStreams.map { it.index }) return
        signalStreams = now
        reader.reselect((readStreams + now).distinctBy { it.index })
    }

    /** The splices and ID3 tags read since the last packet the engine was handed. */
    private val splices = ArrayList<io.github.yuroyami.kiteplayer.TimedEvent>()

    /**
     * The ID3 tag of [packet] at its own time (#1416), or the splice of its SCTE-35 section (#702), at its splice time, or where it arrived for one
     * that is immediate or states none. A `splice_null`, the heartbeat an encoder sends between
     * splices, is no event.
     */
    private suspend fun readSignal(packet: SourcePacket) {
        val bytes = packet.payload()
        if (knownStreams.firstOrNull { it.index == packet.streamIndex }?.codec?.name == TIMED_ID3) {
            val at = packet.ptsMicros ?: packet.dtsMicros ?: return
            val position = mapper.mapTimestamp(at, packet.streamIndex) ?: return
            if (bytes.isNotEmpty()) signalled(io.github.yuroyami.kiteplayer.TimedMetadata(position.micros.microseconds, null, bytes))
            return
        }
        val section = Scte35Section.read(bytes) ?: return
        if (section.commandType == io.github.yuroyami.kiteplayer.Scte35Splice.SPLICE_NULL) return
        val arrival = packet.ptsMicros ?: packet.dtsMicros ?: return
        val at = section.spliceTicks?.let { Scte35Section.micros(it, arrival) } ?: arrival
        val position = mapper.mapTimestamp(at, packet.streamIndex) ?: return
        val duration = section.durationTicks?.let { (it * 100 / 9).microseconds }
        signalled(io.github.yuroyami.kiteplayer.Scte35Splice(position.micros.microseconds, duration, section.commandType, bytes))
    }

    private fun signalled(event: io.github.yuroyami.kiteplayer.TimedEvent) {
        splices += event
        if (splices.size > io.github.yuroyami.kiteplayer.KitePlayer.MAX_TIMED_EVENTS) splices.removeAt(0)
    }

    override suspend fun readPacket(): PlayerPacket? {
        val reader = reader ?: error("selectStreams must be called before readPacket")
        copies.removeFirstOrNull()?.let { return it }
        var packet = nextPacket(reader) ?: return null
        // A stream can hold any number of signals in a row, so this is a loop and never a call of itself.
        while (signalStreams.any { it.index == packet.streamIndex }) {
            // Its news of the streams go with the next packet the engine gets.
            absorbLayout(packet)
            try {
                readSignal(packet)
            } finally {
                packet.close()
            }
            currentCoroutineContext().ensureActive()
            packet = nextPacket(reader) ?: return null
        }
        val arrivedAt = arrivals?.read(packet.streamIndex, packet.ptsMicros)
        // Only a live source is ever paused at its sender, so only its streams can need the shift.
        if (realTime) resumeShift.read(packet.streamIndex, packet.dtsMicros ?: packet.ptsMicros)
        packet.captureTimeMicros?.let { time ->
            // On the timeline as it stands after the shift, so the pair stays right across a pause.
            mapper.mapTimestamp(packet.ptsMicros, packet.streamIndex)?.let { captured = CapturedAt(it.micros, time) }
        }
        recorder?.copy((packet as BlockingPacket).native, arrivedAt)
        absorbLayout(packet)
        // The whole new set, from this packet on (#423), with an Ogg's comments over its container's.
        packet.newContainerTags?.let { containerTags = inTheirLetters(it) }
        val comments = packet.newStreamTags?.takeIf { packet.streamIndex == commentStream }
        if (comments != null) commentTags = inTheirLetters(comments)
        val newTags = if (packet.newContainerTags != null || comments != null) containerTags + commentTags else null
        if (newTags != null) tags.value = newTags
        val tracks = fanOut[packet.streamIndex]
        if (tracks != null) for (track in 1 until tracks.size) copies.addLast(packet.duplicate().toPlayer(mapper, index = tracks[track]))
        val track = tracks?.first()
        // The date ranges and the stand-in's events the playlists placed since the last packet (#702).
        // The playlists' events count from the first packet, the splices are on this clock already (#677).
        val placed = times?.newEvents()?.takeIf { it.isNotEmpty() }?.let(::onThisClock).orEmpty()
        val events = if (splices.isEmpty()) placed.takeIf { it.isNotEmpty() } else (placed + splices).also { splices.clear() }
        val before = announced
        val after = layout
        if (after === before) return packet.toPlayer(mapper, index = track, newContainerTags = newTags, newTimedEvents = events)
        announced = after
        // Only what the engine sees: a change to a stream it is never shown is no change to it.
        return packet.toPlayer(
            mapper,
            index = track,
            newStreams = after.streams.takeIf { it != before.streams },
            newPrograms = after.programs.takeIf { it != before.programs },
            newContainerTags = newTags,
            newTimedEvents = events,
        )
    }

    /** The next packet of any stream read, signals too, or null at the end. */
    private suspend fun nextPacket(reader: SourceReader): SourcePacket? {
        // Only a packet read waits at the end of a file still being written (#430).
        growing?.waitAtEnd = true
        val read = try {
            readNext(reader)
        } catch (failure: FFmpegException) {
            // A protocol's own read timeout fired, so the sender went quiet. That is a stall, the
            // same error a MediaIo reader's stall timeout gives, not a generic demuxer failure (#863).
            if (failure.error is FFmpegError.TimedOut) {
                throw io.github.yuroyami.kiteplayer.PlaybackException(
                    io.github.yuroyami.kiteplayer.PlaybackError.SourceStalled(
                        itemUri,
                        maxOf(lastPacketAt.elapsedNow(), readTimeout ?: kotlin.time.Duration.ZERO),
                    ),
                )
            }
            throw failure.asUnreachable(itemUri) ?: failure
        } finally {
            growing?.waitAtEnd = false
        }
        if (read != null) {
            lastPacketAt = TimeSource.Monotonic.markNow()
        }
        val packet = read ?: run {
            // FFmpeg skips what it cannot read, so a stream whose server stopped answering ends here too.
            hls?.failureAtEnd()?.let { throw it }
            return null
        }
        notePicture(packet)
        followSplices(reader, packet)
        return packet
    }

    /** Where the reads are, on the engine's timeline. */
    private var lastRead = kotlin.time.Duration.ZERO
    private var damageTold = false

    /** The joints of an HLS stream, whose packets FFmpeg marks as damaged. No other source has them. */
    private val joints = if (source.formatName == "hls") SegmentJoints { hls?.segments } else null

    /** The next packet. FFmpeg reads on past a damaged stretch of a file, and this tells the first one (#1137). */
    private suspend fun readNext(reader: SourceReader): SourcePacket? {
        val skipped = source.corruptDataSkipped
        val packet = readUnlocked(reader)
        if (!damageTold && source.corruptDataSkipped > skipped) {
            damageTold = true
            onWarning(PlaybackWarning.SourceDamaged(lastRead))
        }
        if (packet == null) return null
        joints?.let { packet.isAtJoint = it.excuses(packet.streamIndex, packet.isDamaged) }
        mapper.mapTimestamp(packet.dtsMicros ?: packet.ptsMicros, packet.streamIndex)?.let { lastRead = it.micros.microseconds }
        return packet
    }

    /**
     * One read, whose refusal for want of a key names the key (#1514). FFmpeg gives that refusal the
     * bare code -1, which no other read of an open MP4 gives.
     */
    private suspend fun readUnlocked(reader: SourceReader): SourcePacket? {
        readAhead.removeFirstOrNull()?.let { return it }
        if (!hasKeys) return reader.read()
        val mark = MissingKeys.mark()
        try {
            return reader.read()
        } catch (failure: FFmpegException) {
            if (failure.error.code != -1) throw failure
            throw missingKey(MissingKeys.since(mark))
        }
    }

    /**
     * A backward seek, which reads packets on the way and so can lack a key too (#1514). The MP4
     * reader refuses other seeks with the same code, so only FFmpeg's own line says that it is a key.
     */
    private suspend fun seekUnlocked(reader: SourceReader, askedMicros: Long) {
        val targetMicros = beforeTheClockStartsAgain(askedMicros)
        dropReadAhead()
        val mark = MissingKeys.mark()
        try {
            if (picturesStartAfter(targetMicros) && seekBySound(reader, targetMicros)) {
                pictureSoughtAt = null
                return
            }
            pictureSoughtAt = targetMicros
            // With no lower limit: a limit at the target makes FFmpeg seek forward (#1795).
            reader.seek(targetMicros, SeekDirection.Backward)
        } catch (failure: FFmpegException) {
            val ids = if (hasKeys) MissingKeys.since(mark) else emptySet()
            if (ids.isNotEmpty()) throw missingKey(ids)
            if (!failure.refusesTheSeek) throw failure
            seekRefused = true
            throw UnsupportedOperationException("the file refused the seek: ${failure.message}", failure)
        }
    }

    /**
     * A seek into the segment where the MPEG-TS clock starts again reads to the end of an HLS film, which is
     * yuroyami/KiteFFmpeg#603. Such a seek goes to the segment before it, and the lanes drop what comes too early.
     */
    private fun beforeTheClockStartsAgain(target: Long): Long {
        if (source.formatName != "hls") return target
        return beforeClockRound(target, source.startTimeMicros, source.durationMicros ?: return target, times?.longestMicros?.takeIf { it > 0 })
    }

    /** The time of the file's first picture that decodes on its own, as far as the reads have told (#1830). */
    private var firstPictureUs: Long? = null

    /**
     * Where the last backward seek for a picture aimed, or the lowest time at the open, until the first
     * keyframe after it is read. That keyframe is the file's first one when it shows later than this.
     */
    private var pictureSoughtAt: Long? = Long.MIN_VALUE

    /** Learns [firstPictureUs] from a packet of the picture that plays. */
    private fun notePicture(packet: SourcePacket) {
        if (!packet.isKeyframe || packet.streamIndex != picturePlayed()?.index) return
        val shows = mapper.mapTimestamp(packet.ptsMicros)?.micros ?: return
        val sought = pictureSoughtAt
        pictureSoughtAt = null
        val first = firstPictureUs
        if (first != null && shows < first || sought != null && shows > sought) firstPictureUs = shows
    }

    private fun picturePlayed(): StreamInfo? =
        readStreams.firstOrNull { it.type == MediaType.Video && !it.disposition.attachedPicture }

    /**
     * Whether the sound that plays has something at [targetMicros] or after it that comes well before
     * the first picture (#1830). The container's own start of the picture serves until one was read.
     */
    private fun picturesStartAfter(targetMicros: Long): Boolean {
        val picture = picturePlayed() ?: return false
        val first = firstPictureUs ?: mapper.mapTimestamp(picture.startTimeMicros)?.micros ?: return false
        return first - targetMicros > LATE_PICTURE_US && readStreams.any { sound ->
            sound.type == MediaType.Audio && first - (mapper.mapTimestamp(sound.startTimeMicros)?.micros ?: 0L) > LATE_PICTURE_US
        }
    }

    /**
     * Moves the reads to the sound at [targetMicros]. A seek goes by the picture when one is read, and
     * there the first keyframe would leave out all sound before it. False when the container refused.
     */
    private suspend fun seekBySound(reader: SourceReader, targetMicros: Long): Boolean {
        reader.reselect(readStreams.filter { it.type == MediaType.Audio })
        return try {
            reader.seek(targetMicros, SeekDirection.Backward)
            true
        } catch (failure: FFmpegException) {
            when (failure.error) {
                is FFmpegError.Interrupted, is FFmpegError.OutOfMemory, is FFmpegError.Internal -> throw failure
                else -> false
            }
        } finally {
            reader.reselect((readStreams + signalStreams).distinctBy { it.index })
        }
    }

    private fun missingKey(ids: Set<String>) = io.github.yuroyami.kiteplayer.PlaybackException(
        io.github.yuroyami.kiteplayer.PlaybackError.DrmKeyMissing(itemUri, ids.singleOrNull()),
    )

    /** The table the engine last saw, which a keyframe search can leave behind [layout]. */
    private var announced: Layout = layout

    /** Takes in the streams and programmes [packet] says changed, before anything reads its stream. */
    private suspend fun absorbLayout(packet: SourcePacket) {
        val news = packet.newStreams != null || packet.newPrograms != null
        if (!hdr10Plus.isIn(packet, layout.byIndex[packet.streamIndex]) && !news) return
        layout = Layout.of(
            packet.newStreams ?: source.streams,
            packet.newPrograms ?: source.programs,
            mapper,
            renditionNames = source.formatName == "hls",
            picture = isPicture,
            nameLetters,
            hdr10Plus.streams,
        )
    }

    private val hdr10Plus = Hdr10PlusLook()

    override suspend fun seekToKeyframe(target: Pts): Pts? {
        val reader = reader ?: error("selectStreams must be called before seeking")
        dropCopies()
        recorder?.readsMoved()
        // [target] needs no conversion. KiteFFmpeg's seek already speaks the content-relative
        // timeline, and every timestamp this class produces is now on that same timeline.
        // The segments at the target, together. A stream in runs counts its time in the run that plays.
        if (streamRuns == null) {
            hls?.ahead?.let { ahead ->
                val sounds = source.streams.filter { it.type == MediaType.Audio }
                // During a change of sound both are selected, and the new one was added last.
                val sound = readStreams.lastOrNull { it.type == MediaType.Audio }
                ahead.seek(target.micros, sounds.indexOfFirst { it.index == sound?.index }, sounds.size)
            }
        }
        seekUnlocked(reader, target.micros)
        // The container reader does not report where it landed. The engine finds out from the first decoded
        // frame, which is also how it detects an overshoot and decides whether to retry.
        return null
    }

    override suspend fun seekToSound(target: Pts): Boolean {
        val reader = reader ?: error("selectStreams must be called before seeking")
        // The sound that plays is one of these. A stream in runs or segments keeps its streams together.
        if (streamRuns != null || hls != null || readStreams.none { it.type == MediaType.Audio }) return false
        if (!seekBySound(reader, target.micros)) return false
        dropCopies()
        dropReadAhead()
        recorder?.readsMoved()
        // The next keyframe read may be any, so it does not tell the file's first one.
        pictureSoughtAt = null
        return true
    }

    /**
     * Finds the keyframes either side of [target] by reading the first picture after a forward seek
     * and, for [KeyframeChoice.Closest], after a backward one, then lands with a backward seek aimed
     * at the chosen keyframe's own time, which KiteFFmpeg lands on exactly (#496). A source with no
     * picture has nothing to choose between, because every sound packet is a keyframe.
     */
    override suspend fun seekToKeyframe(target: Pts, choice: KeyframeChoice): Pts? {
        if (choice == KeyframeChoice.Before) return seekToKeyframe(target)
        val reader = reader ?: error("selectStreams must be called before seeking")
        val picture = readStreams.firstOrNull { it.type == MediaType.Video && !it.disposition.attachedPicture }
            ?: return seekToKeyframe(target)
        dropCopies()
        recorder?.readsMoved()
        val after = keyframeAfter(reader, picture.index, target.micros)
        val aim = when {
            after == null -> target.micros
            choice == KeyframeChoice.After -> after
            else -> {
                seekUnlocked(reader, target.micros)
                val before = firstKeyframe(reader, picture.index, Long.MIN_VALUE)
                if (before != null && target.micros - before <= after - target.micros) target.micros else after
            }
        }
        seekUnlocked(reader, aim)
        return null
    }

    /** The time of the first keyframe of [stream] that shows at or after [micros], or null when none follows. */
    private suspend fun keyframeAfter(reader: SourceReader, stream: Int, micros: Long): Long? {
        try {
            reader.seek(micros, SeekDirection.Forward)
        } catch (failure: FFmpegException) {
            // FFmpeg refuses a forward seek with nothing after the target, and how depends on the
            // demuxer. Any refusal means "take the one before", and the backward seek that follows
            // reports a real failure itself. An interrupt is the engine abandoning the seek, so it is
            // never swallowed.
            when (failure.error) {
                is FFmpegError.Interrupted, is FFmpegError.OutOfMemory, is FFmpegError.Internal -> throw failure
                else -> return null
            }
        }
        return firstKeyframe(reader, stream, micros)
    }

    /**
     * Reads on to the first keyframe of [stream] that shows at or after [notBefore] and returns its
     * time, closing every packet it reads. Null at the end of the media, or past
     * [KEYFRAME_SEARCH_BYTES] of input, which bounds a stream whose keyframes are lost.
     */
    private suspend fun firstKeyframe(reader: SourceReader, stream: Int, notBefore: Long): Long? {
        var bytes = 0L
        while (bytes < KEYFRAME_SEARCH_BYTES) {
            val packet = readNext(reader) ?: return null
            try {
                // The change still reaches the engine, on the next packet it reads.
                absorbLayout(packet)
                bytes += packet.sizeBytes
                notePicture(packet)
                if (packet.streamIndex != stream || !packet.isKeyframe) continue
                val shows = mapper.mapTimestamp(packet.ptsMicros)?.micros ?: continue
                if (shows >= notBefore) return shows
            } finally {
                packet.close()
            }
        }
        return null
    }

    /** What carries the connection of [source] through a SOCKS proxy (#1577). */
    internal var relay: ProxyRelay? = null

    override fun close() {
        isClosed = true
        closeInOrder(
            { recorder?.close() },
            { (filmThumbnails as? AutoCloseable)?.close() },
            { dropCopies() },
            { dropReadAhead() },
            { reader?.close() },
            { reader = null },
            { refusedHardware?.close() },
            source::close,
            // Last, so a camera still hears that the player leaves.
            { relay?.close() },
        )
    }

    /**
     * The library stream behind a caller-supplied index.
     *
     * Refuses with [IllegalArgumentException] rather than `error(...)`, which threw
     * IllegalStateException from the bottom of the decoder-factory stack. A stream this source
     * does not have is a caller mistake, and this repository answers those one way.
     */
    internal fun kiteStream(index: Int): StreamInfo =
        byIndex[index] ?: throw IllegalArgumentException(
            "no stream at index $index in this source; it offers ${byIndex.keys.sorted()}. " +
                "Pass a stream from this source's own stream list.",
        )

    /** The backend's profile knobs, applied to every VIDEO decoder opened here. */
    internal var videoDecoderOptions: Map<String, String> = emptyMap()
    internal var videoLowDelay: Boolean = false

    /** The media item's compiled video filter chain, or null for none. */
    internal var videoFilterDescription: String? = null

    /** The async runtime of the web decodes with no filter graph. */
    internal val runsFilterGraphs: Boolean get() = source.blocking != null

    /** The media item's audio filter chain, or null for none. */
    internal var audioFilterDescription: String? = null

    /**
     * Whether audio may open the platform's own decoder (see `platformAudioDecoder`).
     *
     * A knob and not a constant, because a platform decoder is a DIFFERENT decoder and not a faster
     * copy of the same one. Two conformant AAC decoders agree on the music and disagree in the last
     * bits, so any test that pins exact samples has to pick one and say which; `ReferencePcmTest`
     * turns this off for exactly that reason, since what it measures is the downmix matrix.
     *
     * On Apple platforms the platform decoders of AAC, ALAC, AC-3 and E-AC-3 hand out packed
     * 16-bit integers (32-bit for high-depth ALAC), because FFmpeg's AudioToolbox wrapper asks for
     * them, where FFmpeg's own decoders give floating point. A lossy decode that rebuilds a peak a
     * little above full scale is therefore clipped flat there before the volume, the downmix or
     * the limiter can bring it back, unlike on Android and the desktop. Whether the battery saving
     * is worth that is still to be measured (#833).
     */
    internal var preferPlatformAudioDecoder: Boolean = true

    /** The blocking source the decoders here open against. The async input brings decoders of its own (#568). */
    private val blockingSource: MediaSource
        get() = source.blocking ?: error("the async input opens its own decoders")

    /** The pre-open keys the demuxer never consumed, straight from KiteFFmpeg's funnel. */
    internal val unusedOpenOptions: List<String> get() = source.unusedOpenOptions

    internal fun openDecoder(
        index: Int,
        lowDelay: Boolean,
        decoder: DecoderId? = null,
        options: DecoderOptions? = null,
        hardwareAccel: HardwareAccel? = null,
    ): StreamDecoder = blockingSource.openDecoder(
        kiteStream(index),
        lowDelay = lowDelay,
        decoder = decoder,
        options = options,
        hardware = hardwareAccel,
    )

    /**
     * The decoder wrappers are built here rather than in the factories, because they need the
     * timestamp mapper and the mapper stays private to this file.
     *
     * The warning sink is passed as a lambda that reads [onWarning] when it fires, not as the current
     * value of it, so a caller that sets the property after building its decoders is still heard.
     */
    internal fun newVideoDecoder(
        stream: PlayerStreamInfo,
        decoder: DecoderId? = null,
        hardwareAccel: HardwareAccel? = null,
        hardware: HwdecStatus = HwdecStatus.Software,
        continuity: VideoDecoderContinuity = VideoDecoderContinuity(),
        filter: String? = videoFilterDescription,
    ): VideoDecoder = KiteFFmpegVideoDecoder(
        decoder = openDecoder(
            stream.index,
            lowDelay = videoLowDelay,
            decoder = decoder,
            options = routeDecoderOptions(videoDecoderOptions, hardwareAccel).takeIf { it.isNotEmpty() }?.let { DecoderOptions(options = it) },
            hardwareAccel = hardwareAccel,
        ),
        stream = stream,
        mapper = mapper,
        opened = hardware,
        continuity = continuity,
        warn = { onWarning(it) },
        // The graph runs on software frames only; the factory stands hardware down first.
        filterDescription = if (hardware == HwdecStatus.Software) filter else null,
        openingSkip = openingSkip(videoDecoderOptions["skip_frame"]),
    )

    /**
     * Low delay for audio: a player is waiting on these frames, and the decoder holding them back
     * for reordering costs latency for no benefit.
     */
    internal fun newAudioDecoder(
        stream: PlayerStreamInfo,
        decoder: DecoderId? = null,
    ): AudioDecoder =
        KiteFFmpegAudioDecoder(
            opened = openDecoder(stream.index, lowDelay = true, decoder = decoder),
            // FFmpeg's own decoder, because the wrapper of Apple's has no such options.
            reopen = { options -> openDecoder(stream.index, lowDelay = true, options = options) },
            stream = stream,
            mapper = mapper,
            // The container's answer, used until the decoder gives its own. A stream that declares no
            // layout, or one no mask can describe, reports null and the mixer falls back to the count.
            declaredChannelLayoutMask = kiteStream(stream.index).audio?.channelLayoutMask,
            filterDescription = audioFilterDescription,
        )

    /**
     * A decoder for the image subtitle stream [stream], such as Blu-ray, DVB or DVD subtitles. Built
     * here for the timestamp mapper, like the video and audio decoders. An image with no canvas size
     * is placed on the first video stream's picture.
     */
    internal suspend fun newImageSubtitleDecoder(stream: PlayerStreamInfo): io.github.yuroyami.kiteplayer.spi.SubtitleDecoder =
        KiteFFmpegImageSubtitleDecoder(
            decoder = source.openSubtitleCodec(kiteStream(stream.index), realTime = false),
            mapper = mapper,
            fallbackCanvas = firstVideo?.videoSize,
        )

    /** A decoder for the caption stream [stream], such as a MOV `c608` track. */
    internal suspend fun newCaptionDecoder(stream: PlayerStreamInfo): io.github.yuroyami.kiteplayer.spi.SubtitleDecoder =
        // CEA-608 captions show as they are sent (#542); the other formats carry their own times.
        (stream.codec == "eia_608").let { realTime ->
            KiteFFmpegCaptionDecoder(decoder = source.openSubtitleCodec(kiteStream(stream.index), realTime), mapper = mapper, realTime = realTime)
        }

    /** Video decoders for this source. The factory applies the caller's platform policy at open. */
    public fun videoDecoderFactories(): List<VideoDecoderFactory> =
        source.videoDecoders(this) ?: listOf(KiteFFmpegVideoDecoderFactory(this))

    public fun audioDecoderFactories(): List<AudioDecoderFactory> =
        source.audioDecoders(this) ?: listOf(KiteFFmpegAudioDecoderFactory(this))

    public val firstVideo: PlayerStreamInfo?
        get() = streams.firstOrNull { it.kind == TrackKind.Video && !it.isCoverArt }

    public val firstAudio: PlayerStreamInfo?
        get() = streams.firstOrNull { it.kind == TrackKind.Audio }
}

/**
 * Moves the container's timestamps onto the engine's timeline, which starts at zero.
 *
 * This is the only place that normalisation happens, and it happens exactly once. Above this class
 * every timestamp is content-relative, which is the timeline seeking already spoke, so a position
 * asked for and a position reported finally mean the same thing.
 *
 * The two functions are deliberately separate and are not interchangeable:
 *
 * - [mapTimestamp] takes a point on the timeline and moves it onto the new origin.
 * - [mapDuration] takes an interval and leaves it exactly as it is. An interval has no origin, so
 *   subtracting one from it produces a length that is wrong by the whole container start offset.
 *   On an MPEG-TS capture starting at 1401 seconds, a 33 millisecond frame would come out as minus
 *   1401 seconds.
 *
 * Neither function rescales. The values handed in are already microseconds, converted by KiteFFmpeg
 * through `av_rescale_q` and its 128 bit intermediate, because the obvious
 * `ticks * 1_000_000 * num / den` overflows a signed 64 bit multiply on a fine time base.
 */
internal class TimestampMapper(
    private val containerStartMicros: Long,
    /**
     * True for a film whose times can come out one round of the MPEG-TS clock too low after a seek, which is
     * yuroyami/KiteFFmpeg#603. Nothing of a film is half a round before its start.
     */
    private val wraps: Boolean = false,
) {

    private fun unwrapped(micros: Long): Long =
        if (wraps) onOneClock(micros, containerStartMicros) else micros

    /**
     * Microseconds added to each stream's timestamps, by KiteFFmpeg stream index, so that a stream
     * goes forward after a resume that dated it again from zero (#996). [ResumeShift] writes it on
     * the demux lane, and only at a stream's first packet after a resume, when the engine has
     * dropped every packet and frame read before it.
     */
    @Volatile
    var resumeShifts: Map<Int, Long> = emptyMap()

    /** For pictures that are dated on arrival, the time of each of the last ones by the time FFmpeg gave it, oldest first. */
    @Volatile
    var arrivals: Map<Long, Long>? = null

    /** The arrival of the picture of [micros]. One older than all that are kept came no later than the oldest of them. */
    private fun arrivalOf(micros: Long): Long? {
        val kept = arrivals ?: return null
        return kept[micros] ?: kept.entries.firstOrNull()?.takeIf { micros < it.key }?.value
    }

    /** A point on the timeline. Null in, null out: an absent timestamp is not a timestamp of zero. */
    fun mapTimestamp(micros: Long?): Pts? = micros?.let { Pts(unwrapped(it) - containerStartMicros) }

    /** The container's own time of [position], a point this mapper gave. */
    fun containerMicros(position: Pts): Long = position.micros + containerStartMicros

    /** A point on [stream]'s timeline, with that stream's resume shift. */
    fun mapTimestamp(micros: Long?, stream: Int): Pts? {
        micros?.let(::arrivalOf)?.let { return Pts(it) }
        val shifts = resumeShifts
        val shift = if (shifts.isEmpty()) 0L else shifts[stream] ?: 0L
        return micros?.let { Pts(unwrapped(it) - containerStartMicros + shift) }
    }

    /** An interval. Rescaled by KiteFFmpeg and shifted by nothing. */
    fun mapDuration(micros: Long?): Pts? = micros?.let { Pts(it) }
}

/** How long the 33 bit clock of an MPEG transport stream runs before it starts again. */
private const val TS_CLOCK_ROUND_US = 95_443_717_688L

/** [micros] of an HLS film that starts at [start], one round later when it came out half a round before the start (yuroyami/KiteFFmpeg#603). */
internal fun onOneClock(micros: Long, start: Long): Long = if (micros < start - TS_CLOCK_ROUND_US / 2) micros + TS_CLOCK_ROUND_US else micros

/** Where to seek for [target] of an HLS film of [length] that starts at [start]: before the segment where its clock starts again, when it is near. */
internal fun beforeClockRound(target: Long, start: Long, length: Long, segment: Long?): Long {
    val place = -start.mod(TS_CLOCK_ROUND_US) + TS_CLOCK_ROUND_US
    if (place > length) return target
    val around = segment ?: 10_000_000L
    return if (target in place - around..place + around) (place - around - 1_000).coerceAtLeast(0L) else target
}

/** The point [positionUs] of the timeline, which a camera captured at [epochUs] by its own clock (#1305). */
private class CapturedAt(private val positionUs: Long, private val epochUs: Long) {
    fun timeAt(position: Long): Long = epochUs + (position - positionUs)

    /** Null for a time before the stream began. */
    fun positionAt(time: Long): Long? = (positionUs + (time - epochUs)).takeIf { it >= 0 }
}

/**
 * Keeps a live stream's timestamps going forward across a pause of its sender (#996).
 *
 * FFmpeg dates the packets after an RTSP PLAY from the Range and RTP-Info of the reply. It pairs
 * each reply with the request that waits, in order, so a keepalive reply still unread when the
 * PAUSE goes out becomes the reply to the PAUSE. Each later request then takes the reply of the one
 * before, and the PLAY takes a keepalive reply, which has neither header: the stream starts again
 * from zero. A camera that answers PLAY without the two headers does the same.
 *
 * So after a resume, a stream whose first timestamp is not later than its last one before the
 * pause moves on: to that last timestamp plus the time between the two reads, which is where a
 * stream that plays on at the live edge stands. Demux lane only.
 */
internal class ResumeShift(
    private val mapper: TimestampMapper,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    /** A stream's last timestamp read, with its shift, and when it was read. */
    private class LastRead(val micros: Long, val at: ComparableTimeMark)

    private val last = HashMap<Int, LastRead>()

    /** The streams whose next packet is their first after a resume. */
    private val pending = HashSet<Int>()

    /** Marks every stream read so far, after a resume that lifted a pause. */
    fun resumed() {
        pending.addAll(last.keys)
    }

    /** Takes in a packet just read: [micros] is its decode time, or its presentation time without one. */
    fun read(stream: Int, micros: Long?) {
        if (micros == null) return
        val now = clock.markNow()
        val before = last[stream]
        var shift = mapper.resumeShifts[stream] ?: 0L
        if (pending.remove(stream) && before != null && micros + shift <= before.micros) {
            shift = before.micros + (now - before.at).inWholeMicroseconds - micros
            mapper.resumeShifts += stream to shift
        }
        last[stream] = LastRead(micros + shift, now)
    }
}

/**
 * Dates pictures that have no time of their own by when they arrive, counted from the first one and
 * without the time that the player was paused (#1803). Demux lane only.
 */
internal class PictureArrivals(
    private val mapper: TimestampMapper,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private var started: ComparableTimeMark? = null
    private var pausedAt: ComparableTimeMark? = null
    private var stream = -1
    private var last = -1L

    fun pause(): Boolean {
        if (pausedAt == null) pausedAt = clock.markNow()
        return true
    }

    fun resume(): Boolean {
        val since = pausedAt ?: return false
        pausedAt = null
        started = started?.let { it + since.elapsedNow() }
        return true
    }

    /** Takes in a picture just read, which FFmpeg gave the time [micros], and answers when it arrived. */
    fun read(index: Int, micros: Long?): Long? {
        if (micros == null) return null
        if (stream == -1) stream = index
        if (index != stream) return null
        val first = started ?: clock.markNow().also { started = it }
        // Pictures that waited together arrive together, and no two of them may have one time.
        last = maxOf(first.elapsedNow().inWholeMicroseconds, last + 1)
        val kept = LinkedHashMap(mapper.arrivals.orEmpty())
        kept[micros] = last
        if (kept.size > KEPT) kept.remove(kept.keys.first())
        mapper.arrivals = kept
        return last
    }

    private companion object {
        /** More pictures than arrive while a decoder has one, except after a pause. */
        const val KEPT = 256
    }
}

/**
 * How much input a keyframe choice reads looking for the next keyframe before it gives up and takes
 * the one before: the same 32 MB KiteFFmpeg's backward seek reads to check its own landing.
 */
private const val KEYFRAME_SEARCH_BYTES: Long = 32L * 1024 * 1024

/**
 * The last resort step between two synthesised video timestamps: 40 milliseconds, or 25 frames a
 * second. It is the same guess the engine's own frame duration estimator falls back to, and it only
 * ever applies to a stream that declares no frame rate and whose decoder reports no duration.
 */
private const val SYNTHESIZED_FRAME_STEP_US: Long = 40_000

/**
 * State that must survive replacing a hardware decoder wrapper with its software replay wrapper.
 *
 * Replay begins at the last decoded keyframe. Remembering the timestamp immediately before that
 * keyframe makes a timestampless replay reproduce the same synthetic sequence, so ordinal
 * suppression neither jumps backward to zero nor advances the timeline twice. The warning
 * latches are also per stream, not per wrapper, and deliberately survive seeks.
 */
internal class VideoDecoderContinuity {
    private var lastPts: Pts? = null
    private var replaySeed: Pts? = null
    private var replaySeedPending: Boolean = false
    private var colorWarningClaimed: Boolean = false
    private var conversionWarningClaimed: Boolean = false
    private var dolbyVisionWarningClaimed: Boolean = false
    internal fun timestamp(
        real: Pts?,
        duration: Pts?,
        frameRate: Double?,
        isKeyframe: Boolean,
    ): Pts {
        val before = lastPts
        val stepMicros = duration?.micros?.takeIf { it > 0 }
            ?: frameRate
                ?.takeIf { it.isFinite() && it > 0.0 && it < 1000.0 }
                ?.let { (1_000_000.0 / it).roundToLong() }
            ?: SYNTHESIZED_FRAME_STEP_US
        val value = real ?: before?.let { Pts(it.micros + stepMicros) } ?: Pts.Zero
        if (isKeyframe) {
            replaySeed = before
            replaySeedPending = true
        }
        lastPts = value
        return value
    }

    /** Restores the state immediately before the confirmed replay keyframe. */
    internal fun beginReplay() {
        lastPts = replaySeed
        replaySeedPending = false
    }

    /** A seek starts a new timestamp epoch but does not make a repeated colour warning useful. */
    internal fun resetEpoch() {
        lastPts = null
        if (!replaySeedPending) replaySeed = null
    }

    internal fun claimColorWarning(): Boolean {
        if (colorWarningClaimed) return false
        colorWarningClaimed = true
        return true
    }

    /** The latch of the warning that a layout conversion cut a deep frame's bits (#740). */
    internal fun claimConversionWarning(): Boolean {
        if (conversionWarningClaimed) return false
        conversionWarningClaimed = true
        return true
    }

    /** The latch of the warning that a Dolby Vision frame came without the RPU to compose it. */
    internal fun claimDolbyVisionWarning(): Boolean {
        if (dolbyVisionWarningClaimed) return false
        dolbyVisionWarningClaimed = true
        return true
    }
}

/** The media library's HDR metadata in the player's type, or null when it holds nothing usable. */
internal fun io.github.yuroyami.kiteffmpeg.HdrMetadata.toPlayerHdr(): HdrStaticMetadata? {
    fun io.github.yuroyami.kiteffmpeg.Rational.finite(): Float? = if (den == 0) null else asFloat.takeIf { it.isFinite() }
    val luminance = masteringDisplay?.luminance
    val metadata = HdrStaticMetadata(
        masteringPrimaries = masteringDisplay?.primaries?.let { p ->
            val values = listOf(p.redX, p.redY, p.greenX, p.greenY, p.blueX, p.blueY, p.whiteX, p.whiteY).map { it.finite() }
            if (values.any { it == null }) {
                null
            } else {
                DisplayPrimaries(values[0]!!, values[1]!!, values[2]!!, values[3]!!, values[4]!!, values[5]!!, values[6]!!, values[7]!!)
            }
        },
        masteringMinNits = luminance?.min?.finite(),
        masteringMaxNits = luminance?.max?.finite()?.takeIf { it > 0f },
        maxContentLightNits = contentLight?.maxCll?.takeIf { it > 0 },
        maxFrameAverageNits = contentLight?.maxFall?.takeIf { it > 0 },
    )
    return metadata.takeUnless { it == HdrStaticMetadata() }
}

/**
 * Whether the input is one picture by its format, such as a PNG or JPEG file (#1227). FFmpeg reads one
 * through a demuxer named for its format, such as `png_pipe`, or by its file name through `image2`,
 * which also reads a numbered sequence and gives each picture 0.04 s. A `_pipe` demuxer reads a film of
 * such pictures too, which only its second packet tells (#1818).
 */
internal val SourceInput.isPictureFile: Boolean
    get() = formatName.endsWith("_pipe") ||
        formatName == "image2" && (durationMicros ?: 0L) <= ONE_PICTURE_MICROS

/**
 * Whether FFmpeg says that this file cannot seek there, with nothing broken (#1796). Some of its
 * readers answer an invalid argument in place of a refusal.
 */
private val FFmpegException.refusesTheSeek: Boolean
    get() = error is FFmpegError.SeekRefused || error is FFmpegError.InvalidArgument

/** FFmpeg's readers of a video stream with no container, by the names of its `FF_DEF_RAWVIDEO_DEMUXER` list. */
private val RAW_VIDEO_FORMATS = setOf(
    "h264", "hevc", "vvc", "h261", "h263", "m4v", "mpegvideo", "mjpeg", "vc1", "dirac", "dnxhd",
    "cavsvideo", "avs2", "avs3", "mjpeg_2000",
)

/** How much later than a target the first picture stands before a seek goes by the sound (#1830). */
private const val LATE_PICTURE_US = 100_000L

/** One picture of `image2` at its 25 pictures a second, with room for a rounded time base. */
private const val ONE_PICTURE_MICROS = 50_000L

/**
 * This stream as the engine sees it. With [renditionNames], for an HLS input, a stream with no
 * title of its own takes its rendition's `NAME`, which FFmpeg's HLS reader files under `comment`
 * (#404), unless that name only repeats the stream's language. With [picture], the input is a picture
 * file, whose one frame carries no time (#1227).
 */
internal fun StreamInfo.toPlayerStream(
    mapper: TimestampMapper,
    renditionNames: Boolean = false,
    picture: Boolean = false,
): PlayerStreamInfo? {
    val kind = when (type) {
        MediaType.Video -> TrackKind.Video
        MediaType.Audio -> TrackKind.Audio
        MediaType.Subtitle -> TrackKind.Subtitle
        else -> return null
    }
    return PlayerStreamInfo(
        index = index,
        kind = kind,
        codec = codec.name,
        language = language,
        title = title ?: metadata["comment"]?.trim()?.takeIf { name ->
            renditionNames && name.isNotEmpty() && !name.equals(language, ignoreCase = true)
        },
        isDefault = disposition.default,
        isForced = disposition.forced,
        isAccessibility = disposition.hearingImpaired || disposition.visualImpaired,
        isHearingImpaired = disposition.hearingImpaired,
        isVisualImpaired = disposition.visualImpaired,
        isCommentary = disposition.comment,
        isKaraoke = disposition.karaoke,
        dynamicRange = trackDynamicRange(),
        bitDepth = video?.pixelFormat?.let(::colourBits) ?: audio?.bitsPerSample?.takeIf { it > 0 },
        channelLayout = audio?.channelLayout,
        objectAudio = objectAudioOf(codec.name, codecProfile),
        codecProfileName = codecProfileName,
        bitrate = bitrateBps,
        // Verbatim. `language` and `title` above are parsed readings of two of these keys; an
        // application that wants the rest, or wants the raw form, had no way to reach them.
        metadata = metadata,
        // A stream's own start is a point on the timeline, so it is normalised like every other one.
        // It is already in microseconds, so the mapper only has to move the origin.
        startTime = mapper.mapTimestamp(startTimeMicros),
        videoSize = video?.let {
            VideoSize(
                width = it.width,
                height = it.height,
                pixelAspectNumerator = it.sampleAspectRatio.num,
                pixelAspectDenominator = it.sampleAspectRatio.den,
            )
        },
        // The container's display matrix, already reduced to clockwise degrees by KiteFFmpeg. Only a
        // video stream is ever muxed with one, and a value on any other kind reaches no renderer, so
        // no stream kind has to be excluded here.
        rotationDegrees = rotationDegrees,
        // The rest of the same matrix: a mirror that the renderer applies before the turn.
        mirrored = mirrored,
        // FFmpeg says 0/1 for a rate it does not know, and 0 is no rate. The base rate often knows it then (#1899).
        frameRate = video?.let { listOf(it.frameRate, it.baseFrameRate) }
            ?.firstOrNull { it != null && it.num > 0 && it.den > 0 }?.let { it.num.toDouble() / it.den },
        colorSpace = video?.let { it.color.withKnownNames(it.width, it.height).toPlayerColorSpace(it.pixelFormat) },
        // A stream with exactly one frame of cover art must never carry the timeline or drive
        // synchronisation. Treating it as normal video makes the player hang at the end of every
        // audio file that has album art.
        isCoverArt = disposition.attachedPicture,
        isSparse = picture && kind == TrackKind.Video,
        // FFmpeg says 0 for what it does not know yet, as for a transport stream's sound listed from
        // its programme table before any of its packets was parsed, and 0 is no rate (#509).
        sampleRate = audio?.sampleRate?.takeIf { it > 0 },
        channels = audio?.channels?.takeIf { it > 0 },
        hdr = video?.hdr?.toPlayerHdr(),
        dolbyVision = video?.dolbyVision?.let { config ->
            DolbyVisionInfo(
                profile = config.profile,
                level = config.level,
                baseLayerCompatibility = config.baseLayerCompatibility,
                hasEnhancementLayer = config.hasEnhancementLayer,
            )
        },
        fieldOrder = when (video?.fieldOrder) {
            io.github.yuroyami.kiteffmpeg.FieldOrder.Progressive -> io.github.yuroyami.kiteplayer.spi.FieldOrder.Progressive
            io.github.yuroyami.kiteffmpeg.FieldOrder.TopFirst -> io.github.yuroyami.kiteplayer.spi.FieldOrder.TopFirst
            io.github.yuroyami.kiteffmpeg.FieldOrder.BottomFirst -> io.github.yuroyami.kiteplayer.spi.FieldOrder.BottomFirst
            else -> io.github.yuroyami.kiteplayer.spi.FieldOrder.Unknown
        },
        vp9 = video?.vp9?.let { metadata ->
            Vp9CodecConfiguration(
                profile = metadata.profile?.let { source ->
                    Vp9Profile.entries.firstOrNull { it.number == source.number }
                },
                level = metadata.level?.let { source ->
                    Vp9Level.entries.firstOrNull { it.code == source.code }
                },
                bitDepth = metadata.bitDepth?.let { source ->
                    Vp9BitDepth.entries.firstOrNull { it.bits == source.bits }
                },
                chromaSubsampling = metadata.chromaSubsampling?.let { source ->
                    Vp9ChromaSubsampling.entries.firstOrNull { it.code == source.code }
                },
            )
        },
        codecExtradata = codecExtradata?.copyOf(),
        // As the container states it. Whether it fits is a question for each decoded frame, whose
        // size can differ from the one declared here (#497).
        crop = video?.crop?.let { PictureCrop(top = it.top, bottom = it.bottom, left = it.left, right = it.right) }
            ?.takeUnless { it.isEmpty },
        // FFmpeg reads the mapping and applies none of it, so the renderer draws the view (#460).
        projection = video?.spherical?.toProjection(),
        // FFmpeg reads the layout and splits nothing, so the engine cuts one eye or the renderer
        // draws both (#697).
        stereo3d = video?.stereo3d?.toLayout(codec.name),
        // The gain in the header of LAME, which FFmpeg hands on beside the tags (#1285).
        replayGain = audio?.replayGain?.let {
            StreamReplayGain(trackGainDb = it.trackGainDb, trackPeak = it.trackPeak, albumGainDb = it.albumGainDb, albumPeak = it.albumPeak)
        },
    )
}

/**
 * The player's reading of a stream's stereo layout (#697), or null for a stream with one view: a
 * monoscopic one, or one that holds only one eye's view. FFmpeg names MV-HEVC's views a frame
 * sequence, and an MP4 file whose `vexu` box names no packing an unspecified one, so an HEVC
 * stream with either is [Stereo3dArrangement.MultiView].
 */
private fun Stereo3D.toLayout(codec: String): Stereo3dLayout? {
    if (view == Stereo3DView.Left || view == Stereo3DView.Right) return null
    val arrangement = when (type) {
        Stereo3DType.Monoscopic -> return null
        Stereo3DType.SideBySide -> Stereo3dArrangement.SideBySide
        Stereo3DType.TopBottom -> Stereo3dArrangement.TopBottom
        Stereo3DType.FrameSequence -> Stereo3dArrangement.MultiView
        Stereo3DType.Unspecified -> if (codec == "hevc") Stereo3dArrangement.MultiView else Stereo3dArrangement.Other
        else -> Stereo3dArrangement.Other
    }
    return Stereo3dLayout(
        arrangement = arrangement,
        inverted = inverted,
        primaryEye = when (primaryEye) {
            io.github.yuroyami.kiteffmpeg.StereoEye.Left -> StereoEye.Left
            io.github.yuroyami.kiteffmpeg.StereoEye.Right -> StereoEye.Right
            null -> null
        },
    )
}

/**
 * The player's reading of a stream's spherical mapping (#460), or null for a rectilinear one,
 * which is a flat picture. The pose is FFmpeg's, in the same degrees and the same sense.
 */
private fun SphericalMapping.toProjection(): VideoProjection? {
    val kind = when (val shape = projection) {
        SphericalProjection.Equirectangular -> ProjectionKind.Equirectangular
        is SphericalProjection.EquirectangularTile ->
            ProjectionKind.EquirectangularTile(left = shape.left, top = shape.top, right = shape.right, bottom = shape.bottom)
        is SphericalProjection.Cubemap -> ProjectionKind.Cubemap(shape.padding.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
        SphericalProjection.HalfEquirectangular -> ProjectionKind.Other("half equirectangular")
        SphericalProjection.Rectilinear -> return null
        SphericalProjection.Fisheye -> ProjectionKind.Other("fisheye")
        SphericalProjection.ParametricImmersive -> ProjectionKind.Other("parametric immersive")
        is SphericalProjection.Other -> ProjectionKind.Other("unknown")
    }
    return VideoProjection(kind, yaw = yaw, pitch = pitch, roll = roll)
}

/**
 * What FFmpeg calls the formats whose tags are ID3 ones, which an old tagger marked as Latin-1 whatever they were
 * (#1822). [RawTags] tells the texts of an ID3v1 tag, of the INFO list of a WAV or AVI file and of every other format.
 */
private val FORMATS_WITH_ID3 = setOf("mp3", "aac", "ac3", "eac3", "dts", "tta", "dsf", "wav", "w64", "aiff")

/**
 * The source's selectable streams as the engine sees them, keyed back to KiteFFmpeg's own entries,
 * and the programmes over them. A teletext stream is one entry for each subtitle page it carries,
 * all keyed back to the one stream (#510).
 */
private class Layout(
    val streams: List<PlayerStreamInfo>,
    val byIndex: Map<Int, StreamInfo>,
    val programs: List<MediaProgram>,
) {
    companion object {
        fun of(
            raw: List<StreamInfo>,
            rawPrograms: List<Program>,
            mapper: TimestampMapper,
            renditionNames: Boolean,
            picture: Boolean,
            letters: ((String) -> String)?,
            hdr10Plus: Set<Int> = emptySet(),
        ): Layout {
            val selectable = raw.flatMap { stream ->
                val stated = stream.toPlayerStream(mapper, renditionNames, picture) ?: return@flatMap emptyList()
                val asWritten = if (stream.index in hdr10Plus && stated.dynamicRange == TrackDynamicRange.Hdr10) stated.copy(dynamicRange = TrackDynamicRange.Hdr10Plus) else stated
                val exposed = if (letters == null) asWritten else {
                    asWritten.copy(title = asWritten.title?.let(letters), metadata = asWritten.metadata.mapValues { letters(it.value) })
                }
                if (exposed.codec == TELETEXT) teletextPages(exposed).map { stream to it } else listOf(stream to exposed)
            }
            val byIndex = selectable.associate { (stream, exposed) -> exposed.index to stream }
            val tracksOf = selectable.groupBy({ (stream, _) -> stream.index }, { (_, exposed) -> exposed.index })
            val programs = rawPrograms
                .mapNotNull { program ->
                    val number = program.number ?: return@mapNotNull null
                    MediaProgram(
                        number = number,
                        tracks = program.streamIndexes.flatMap { tracksOf[it].orEmpty() }.map(::TrackId),
                        name = program.serviceName,
                        provider = program.serviceProvider,
                        metadata = program.metadata,
                    )
                }
                .distinctBy { it.number }
            return Layout(selectable.map { it.second }, byIndex, programs)
        }
    }
}

internal class KiteFFmpegPacket(
    val native: Packet,
    private val mapper: TimestampMapper,
    override val newStreams: List<PlayerStreamInfo>? = null,
    override val newPrograms: List<MediaProgram>? = null,
    /** The track this packet goes to when that is not its stream, as for a teletext page (#510). */
    private val index: Int? = null,
    override val newContainerTags: Map<String, String>? = null,
    override val newTimedEvents: List<io.github.yuroyami.kiteplayer.TimedEvent>? = null,
    /** See [SourcePacket.isAtJoint]. */
    val isAtJoint: Boolean = false,
) : PlayerPacket, SideDataPacket {
    override val streamIndex: Int get() = index ?: native.streamIndex
    override val pts: Pts? get() = mapper.mapTimestamp(native.ptsMicros, native.streamIndex)

    /**
     * The decode timestamp, on the same relative timeline as [pts] and in the same unit.
     *
     * It used to be the packet's raw tick count wrapped in a microsecond type, which is only ever
     * right on a stream whose time base happens to be 1/1000000.
     */
    override val dts: Pts? get() = mapper.mapTimestamp(native.dtsMicros, native.streamIndex)

    override val duration: Pts? get() = mapper.mapDuration(native.durationMicros)
    override val isKeyframe: Boolean get() = native.isKeyframe
    override val sizeBytes: Int get() = native.sizeBytes
    override fun copyBytes(): ByteArray = native.copyBytes()
    override fun copyInto(destination: ByteArray, destinationOffset: Int, offset: Int, length: Int): Int =
        native.copyInto(destination, destinationOffset, offset, length)
    override val bytePosition: Long? get() = native.bytePosition.takeIf { it >= 0 }
    internal fun copyForReplay(): KiteFFmpegPacket = KiteFFmpegPacket(native.copy(), mapper, index = index)
    override fun sideData(type: io.github.yuroyami.kiteffmpeg.PacketSideDataType): ByteArray? = native.sideData(type)
    override fun close() = native.close()
}

/**
 * Creates the platform-selected decoder and, where policy allows, its replay-safe software fallback.
 */
public class KiteFFmpegVideoDecoderFactory internal constructor(
    private val source: KiteFFmpegSource,
) : VideoDecoderFactory {
    override val name: String = "KiteFFmpeg FFmpeg"

    /** Without a deinterlacing policy, as before the policy existed: no deinterlacer. */
    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? =
        create(stream, hwdec, DeinterlacePolicy.Off)

    override suspend fun create(
        stream: PlayerStreamInfo,
        hwdec: HwdecPolicy,
        deinterlace: DeinterlacePolicy,
    ): VideoDecoder? {
        if (stream.kind != TrackKind.Video) return null
        val selection = platformDecoderSelection(stream.codec, hwdec)
        if (selection.requiresHardware && selection.hardware == null) return null
        val filter = videoFilterChain(stream, deinterlace)

        // A video filter runs on software frames: under Auto and Prefer the hardware
        // route stands down with a warning; under Require the two demands cannot both hold and
        // the refusal is this factory's null, which the engine reports typed.
        if (filter != null && selection.hardware != null) {
            source.onWarning(
                PlaybackWarning.HardwareDecodeUnavailable(
                    stream.codec,
                    if (source.videoFilterDescription != null) {
                        "a video filter is attached and filters run on software frames"
                    } else {
                        "the stream is deinterlaced, and the deinterlacer runs on software frames"
                    },
                ),
            )
            return if (hwdec == HwdecPolicy.Require) null else source.newVideoDecoder(stream, filter = filter)
        }

        // MediaCodec hands back pictures without the RPU, so a stream whose base layer needs it
        // plays in software. VideoToolbox, Direct3D, CUDA and VA-API frames keep the RPU, and are
        // downloaded for the composer.
        val dolbyVision = stream.dolbyVision
        if (dolbyVision != null && !dolbyVision.baseLayerPlaysAlone && selection.hardware?.kind == HwdecKind.MediaCodec) {
            source.onWarning(
                PlaybackWarning.HardwareDecodeUnavailable(
                    stream.codec,
                    "the stream is Dolby Vision profile ${dolbyVision.profileName}, and MediaCodec hands back " +
                        "pictures without the RPU that composes them",
                ),
            )
            return if (hwdec == HwdecPolicy.Require) null else source.newVideoDecoder(stream, filter = filter)
        }

        if (selection.hardware == null) return source.newVideoDecoder(stream, filter = filter)
        return openSelected(stream, selection, filter)
    }

    /**
     * Opens [stream] on [selection]'s hardware route, with the software fallback its policy allows.
     * Apart from [create] so that a test can hand it a route this platform would not choose.
     */
    internal suspend fun openSelected(stream: PlayerStreamInfo, selection: DecoderSelection, filter: String?): VideoDecoder? {
        val continuity = VideoDecoderContinuity()

        return openDecoderWithFallback(
            stream = stream,
            selection = selection,
            open = { route ->
                source.newVideoDecoder(
                    stream = stream,
                    decoder = when (route) {
                        is HardwareRoute.NamedDecoder -> route.decoder
                        is HardwareRoute.Accel -> route.decoder
                        null -> null
                    },
                    hardwareAccel = (route as? HardwareRoute.Accel)?.accel,
                    // A VideoToolbox, Direct3D 11, CUDA or VA-API frame is downloaded only when a
                    // renderer reads its planes, so the decoder says zero copy until the first download
                    // happens and with download after it (#846). The Metal and sample buffer renderers draw the
                    // CVPixelBuffer itself and never download. Every other route downloads inside
                    // FFmpeg's wrapper, as mediacodec does, so it says so from the start.
                    hardware = when {
                        route == null -> HwdecStatus.Software
                        route.kind.downloadsLazily() -> HwdecStatus.HardwareZeroCopy(route.kind)
                        else -> HwdecStatus.HardwareWithDownload(route.kind)
                    },
                    continuity = continuity,
                )
            },
            copyPacket = { packet -> (packet as KiteFFmpegPacket).copyForReplay() },
            isKeyframe = { frame -> (frame as? KiteFFmpegVideoFrame)?.isKeyframe == true },
            prepareReplay = continuity::beginReplay,
            refuses = { route -> source.refusedHardware?.refuses(stream, route) == true },
            refused = { route -> source.refusedHardware?.refused(stream, route) },
            worked = { route -> source.refusedHardware?.worked(stream, route) },
            warn = { source.onWarning(it) },
        )
    }

    /**
     * The media item's filter chain, with a deinterlacer in front when [policy] and the stream's
     * field order ask for one. A build without the deinterlacer warns and plays the stream as it is
     * rather than failing at the first frame.
     */
    private fun videoFilterChain(stream: PlayerStreamInfo, policy: DeinterlacePolicy): String? {
        val itemFilter = source.videoFilterDescription
        val deinterlacer = deinterlaceFilter(policy, stream.fieldOrder, stream.codec) ?: return itemFilter
        if (!io.github.yuroyami.kiteffmpeg.FFmpeg.hasFilter(DEINTERLACER)) {
            // Nothing says that a stream of unknown order needed it.
            if (policy == DeinterlacePolicy.Auto && !stream.fieldOrder.isInterlaced) return itemFilter
            source.onWarning(PlaybackWarning.DeinterlaceUnavailable(stream.codec, "this build has no $DEINTERLACER filter"))
            return itemFilter
        }
        return if (itemFilter == null) deinterlacer else "$deinterlacer,$itemFilter"
    }
}

/**
 * The skip level the `skip_frame` decoder option names, by FFmpeg's own names for it, or
 * [DecoderSkip.None] when there is none. FFmpeg's `default` skips only empty packets, which no
 * decoder treats differently from `none`.
 */
internal fun openingSkip(option: String?): DecoderSkip = when (option?.trim()) {
    "noref" -> DecoderSkip.NonReference
    "bidir" -> DecoderSkip.Bidirectional
    "nointra" -> DecoderSkip.NonIntra
    "nokey" -> DecoderSkip.NonKey
    "all" -> DecoderSkip.All
    else -> DecoderSkip.None
}

/** The deinterlacer: FFmpeg's bwdif, which keeps the frame rate in send_frame mode. */
private const val DEINTERLACER = "bwdif"

/**
 * The deinterlacing filter [policy] asks for on a stream of [fieldOrder], or null for none. Under
 * [DeinterlacePolicy.Auto] a stream the container calls interlaced gets one, and so does one of unknown
 * order in a [codec] that marks its frames and has no hardware route to lose (#1306). It touches
 * only the frames marked interlaced; [DeinterlacePolicy.Always] deinterlaces every frame.
 */
internal fun deinterlaceFilter(policy: DeinterlacePolicy, fieldOrder: FieldOrder, codec: String): String? = when (policy) {
    DeinterlacePolicy.Off -> null
    DeinterlacePolicy.Auto -> {
        val marked = fieldOrder.isInterlaced || fieldOrder == FieldOrder.Unknown && codec in INTERLACED_IN_SOFTWARE
        if (marked) "$DEINTERLACER=mode=send_frame:parity=auto:deint=interlaced" else null
    }
    DeinterlacePolicy.Always -> "$DEINTERLACER=mode=send_frame:parity=auto:deint=all"
}

/** The codecs of cameras and capture cards that can be interlaced and that no hardware route here decodes. */
private val INTERLACED_IN_SOFTWARE = setOf("dvvideo", "mpeg4", "prores", "dnxhd")

/** Two frame times this close are one time written in two time bases: a millisecond. */
private const val SAME_TIME_US: Long = 1_000

/** A decoded picture, composed when its stream needs it, and the peak of its scene when its RPU says. */
private class DecodedPicture(
    val picture: KiteFrame,
    val sceneMaxNits: Float?,
    /** Set when the picture is left uncomposed for a renderer that composes in its shader (#459). */
    val dolbyVision: io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping? = null,
)

private class KiteFFmpegVideoDecoder(
    private val decoder: StreamDecoder,
    private val stream: PlayerStreamInfo,
    private val mapper: TimestampMapper,
    opened: HwdecStatus,
    private val continuity: VideoDecoderContinuity,
    private val warn: (PlaybackWarning) -> Unit,
    /** The compiled filter chain every decoded frame runs through, or null for none. */
    private val filterDescription: String? = null,
    /** The frames the decoder was opened to skip, which [skipNonReferenceFrames] goes back to. */
    private val openingSkip: DecoderSkip = DecoderSkip.None,
) : VideoDecoder {

    private var generation: Generation = Generation.Initial
    private var skippingNonReference = false

    /** False once the engine says the renderer composes Dolby Vision in its shader (#459). */
    private var composeOnCpu = true

    override fun composeDolbyVision(compose: Boolean) {
        composeOnCpu = compose
    }

    /** Read by the statistics on the actor while frames download on a renderer's thread. */
    private val status = kotlinx.atomicfu.atomic(opened)

    override val hardware: HwdecStatus get() = status.value

    /** Called by a frame when its download twin is made: from then on this decoder downloads (#846). */
    private val markDownloaded: () -> Unit = {
        val now = status.value
        if (now is HwdecStatus.HardwareZeroCopy) status.compareAndSet(now, HwdecStatus.HardwareWithDownload(now.kind))
    }

    /** The graph, built from the first decoded frame's own geometry and format and rebuilt when that changes. */
    private var filterGraph: io.github.yuroyami.kiteffmpeg.FilterGraph? = null
    private var graphInput: List<Any?>? = null
    private val filteredPending = ArrayDeque<DecodedPicture>()
    private var filterFlushed = false

    /** Takes the small copies an app follows the colours with (#1668), for frames that can outlive this decoder. */
    private val sampler = PictureSampler()

    override suspend fun send(packet: PlayerPacket?): Boolean {
        val own = packet as KiteFFmpegPacket?
        val taken = decoder.send(own?.native)
        damage.update(decoder.corruptDataSkipped, atJoint = taken && own?.isAtJoint == true)
        return taken
    }

    /**
     * FFmpeg's `skip_frame` at its non-reference level, raised and lowered between packets (#468).
     *
     * A decoder opened to skip more, such as the scrubbing profile's keyframes only, already skips
     * every frame this would and keeps its own level. A decoder with a filter graph decodes every
     * frame, because a filter such as the deinterlacer reads the frames beside the one it gives,
     * so the first picture kept would differ from the one an unskipped run gives.
     */
    override fun skipNonReferenceFrames(skip: Boolean) {
        if (skip == skippingNonReference) return
        skippingNonReference = skip
        if (filterDescription != null || openingSkip >= DecoderSkip.NonReference) return
        decoder.setSkipFrame(if (skip) DecoderSkip.NonReference else openingSkip)
    }

    /** KiteFFmpeg's own flag, set when its `receive` saw the end of the stream and cleared by flush. */
    override val isDrained: Boolean
        // A graph that was never built has nothing to flush: the lazy build waits
        // for the first decoded frame, and a stream that never produced one used to hold the
        // whole end of stream off for ever through the filterFlushed flag it could never set.
        // A graph can also exist with no chain, to convert a layout the engine does not model (#740).
        get() = decoder.isDrained && filteredPending.isEmpty() && (filterGraph == null || filterFlushed)

    private val damage = DecoderDamage()

    override val damagedInputs: Long get() = damage.count

    override suspend fun receive(): VideoFrame? {
        val decoded = nextDecodedFrame() ?: return null
        val frame = decoded.picture
        val duration = mapper.mapDuration(frame.durationMicros)
        val info = frame.info
        val pts = continuity.timestamp(
            real = mapper.mapTimestamp(frame.ptsMicros, decoder.stream.index),
            duration = duration,
            frameRate = stream.frameRate,
            isKeyframe = info.isKeyframe,
        )
        // The rotation is the stream's, taken from the container's display matrix once at open. Every
        // frame of the stream carries it, because the renderer sees frames and nothing else. So does
        // the container's crop, which FFmpeg's decoder never applies (#497).
        val wrapped = KiteFFmpegVideoFrame(
            frame, pts, duration, generation, stream.rotationDegrees, stream.mirrored, stream.hdr, decoded.sceneMaxNits,
            dolbyVision = decoded.dolbyVision,
            crop = cropFitting(info.width, info.height, info.sampleAspectRatio),
            shownSize = stream.frameSize(storedSize(info.width, info.height, info.sampleAspectRatio)),
            onDownload = markDownloaded,
            sampler = sampler,
        )
        try {
            warnIfColorIsApproximated(wrapped.colorSpace)
        } catch (failure: Throwable) {
            wrapped.close()
            throw failure
        }
        return wrapped
    }

    private fun receiveDecoded(): KiteFrame? = decoder.receive().also { damage.update(decoder.corruptDataSkipped) }

    /**
     * The decoder's next frame, run through the attached graph when one is attached.
     *
     * The graph is built from the first frame's own width, height, format, time base and rate,
     * which is the only honest moment to build it: the container's declared parameters can lie
     * and the decoder's output cannot. A graph takes one input shape, so a picture whose size,
     * format or pixel shape moves mid-stream gets a new graph, after the old one gave back what it
     * held (#484), as the `ffmpeg` command line does. Every output carries the time base of the
     * graph's own buffer sink, so a chain that changes the rate or the time base is dated
     * correctly; the deinterlacer the player adds already halves it. A Dolby Vision scene peak
     * follows its frame through the graph by time, so a chain that drops or makes frames gives an
     * output the peak of the input at its own time, as [scenePeakOf] describes.
     *
     * A software frame in a layout the engine does not model gets a graph even with no chain, whose
     * last step converts it to the nearest layout the engine models (#740). Hardware frames never do,
     * and nor does any frame on the web, which builds no graph: its painter converts every layout.
     */
    private fun nextDecodedFrame(): DecodedPicture? {
        while (filteredPending.isEmpty()) {
            val decoded = receiveDecoded()
            if (decoded == null) {
                if (decoder.isDrained && filterGraph != null && !filterFlushed) {
                    filterFlushed = true
                    filterGraph?.flushInput(0) { out -> filteredPending.addLast(DecodedPicture(out.copy(), scenePeakOf(out))) }
                    continue
                }
                return null
            }
            // Composed first, so a filter sees the picture rather than Dolby Vision's IPT signal.
            val picture = readDolbyVision(decoded)
            val raw = picture.picture
            val info = raw.info
            // The colour is part of the input the graph declares, so a frame whose matrix or range moves gets a new graph.
            val input = listOf(info.width, info.height, info.pixelFormat, info.sampleAspectRatio, info.color.matrix, info.color.fullRange)
            val description = try {
                graphDescription(info)
            } catch (failure: Throwable) {
                raw.close()
                throw failure
            }
            if (filterGraph != null && input != graphInput) {
                // The old graph's flush can throw, and the new picture is still this lane's (#717).
                try {
                    retireGraph { out -> filteredPending.addLast(DecodedPicture(out.copy(), scenePeakOf(out))) }
                } catch (failure: Throwable) {
                    raw.close()
                    throw failure
                }
            }
            if (description == null) {
                // No chain and a layout the engine models: the picture passes as it came, after
                // whatever a retired graph still gave back.
                if (filteredPending.isEmpty()) return picture
                filteredPending.addLast(picture)
                continue
            }
            val graph = filterGraph ?: try {
                io.github.yuroyami.kiteffmpeg.FilterGraph.buildVideo(
                    description = description,
                    width = info.width,
                    height = info.height,
                    pixelFormat = info.pixelFormat,
                    timeBase = info.timeBase,
                    frameRate = frameRateRational(),
                    sampleAspectRatio = info.sampleAspectRatio,
                    // What the frames carry, so a YUV to YUV step keeps the matrix and the range (#740).
                    inputColor = info.color.withKnownNames(info.width, info.height),
                )
            } catch (failure: Throwable) {
                // Only feedInput takes the frame, so a graph that cannot be built leaves it here (#263).
                raw.close()
                throw failure
            }.also {
                filterGraph = it
                graphInput = input
            }
            scenePeaksInGraph.addLast(raw.ptsMicros to picture.sceneMaxNits)
            // feedInput owns and closes the raw frame; every output is copied out of the callback.
            graph.feedInput(0, raw) { out -> filteredPending.addLast(DecodedPicture(out.copy(), scenePeakOf(out))) }
        }
        return filteredPending.removeFirst()
    }

    /**
     * The scene peaks of the frames inside the filter graph, in the order they went in, by their
     * times in microseconds. A filter such as the deinterlacer gives a frame back an input later
     * than it took it, and in a time base of its own, so an output takes the peak of the input at
     * its own time, not of the last one in.
     */
    private val scenePeaksInGraph = ArrayDeque<Pair<Long?, Float?>>()

    /** The scene peak of the input [out] came from, forgetting the inputs before it, which the graph dropped. */
    private fun scenePeakOf(out: KiteFrame): Float? {
        val time = out.ptsMicros ?: return scenePeaksInGraph.removeFirstOrNull()?.second
        while (scenePeaksInGraph.isNotEmpty() && (scenePeaksInGraph.first().first ?: Long.MIN_VALUE) < time - SAME_TIME_US) {
            scenePeaksInGraph.removeFirst()
        }
        val (inputTime, peak) = scenePeaksInGraph.firstOrNull() ?: return null
        return peak.takeIf { inputTime != null && inputTime <= time + SAME_TIME_US }
    }

    /** Whether this stream's frames mean nothing until they are composed with their RPU. */
    private val composesDolbyVision: Boolean = stream.dolbyVision?.baseLayerPlaysAlone == false

    /**
     * [frame] as a renderer should see it, with its scene's peak from the RPU it carries.
     *
     * Every frame of a Dolby Vision stream is read for its level 1, which profile 8 benefits from
     * as much as profile 5. A stream whose base layer does not play alone is composed into HDR10
     * here, in bands on the converter's row-slice threads. A hardware frame is downloaded first,
     * because the composer reads memory; a frame without an RPU passes as it came.
     */
    private fun readDolbyVision(frame: KiteFrame): DecodedPicture {
        if (stream.dolbyVision == null) return DecodedPicture(frame, null)
        val metadata = try {
            frame.dolbyVision()
        } catch (failure: Throwable) {
            frame.close()
            throw failure
        }
        if (metadata == null) {
            if (composesDolbyVision) warnUncomposed()
            return DecodedPicture(frame, null)
        }
        val sceneMaxNits = metadata.sceneBrightness?.let { DolbyVisionMetadata.nitsOfPq(it.maxPq).toFloat() }
        if (!composesDolbyVision) return DecodedPicture(frame, sceneMaxNits)
        // The renderer composes a software frame in a layout it reads as it is: a filter or a
        // format step would see IPT and drop the reshaping (#459).
        val readAsItIs = !frame.info.isHardware && filterDescription == null &&
            platformConvertedLayoutFor(frame.info.pixelFormat.name) == null
        val shaderReshaping = if (!composeOnCpu && readAsItIs) {
            try {
                frame.dolbyVisionRpu()?.let(::reshapingOf)
            } catch (failure: Throwable) {
                frame.close()
                throw failure
            }
        } else {
            null
        }
        if (shaderReshaping != null) return DecodedPicture(frame, sceneMaxNits, shaderReshaping)
        return DecodedPicture(composeDolbyVision(frame), sceneMaxNits)
    }

    /** The HDR10 composition of [frame], which this takes and closes. */
    private fun composeDolbyVision(frame: KiteFrame): KiteFrame {
        val readable = if (frame.info.isHardware) {
            try {
                frame.downloadFromHardware()
            } finally {
                frame.close()
            }
        } else {
            frame
        }
        val composition = try {
            readable.beginDolbyVisionComposition()
        } catch (failure: Throwable) {
            readable.close()
            throw failure
        } ?: return readable
        val width = readable.info.width
        // The composition holds its own reference to the picture it reads.
        readable.close()
        return composition.use {
            parallelRowSlices(width, it.height) { start, end -> it.composeRows(start, end) }
            it.finish()
        }
    }

    /** Says once that a frame of a stream that needs composition came without the RPU to compose it. */
    private fun warnUncomposed() {
        if (!continuity.claimDolbyVisionWarning()) return
        warn(
            PlaybackWarning.ColorApproximated(
                "a frame of Dolby Vision profile ${stream.dolbyVision?.profileName} on stream ${stream.index} " +
                    "carries no RPU, so its base layer is shown as it is",
            ),
        )
    }

    /**
     * The graph a frame described by [info] runs through: the chain, then a conversion to a layout
     * the engine models when the frame needs one (#740). Null when the frame needs no graph.
     */
    private fun graphDescription(info: io.github.yuroyami.kiteffmpeg.FrameInfo): String? {
        if (info.isHardware) return filterDescription
        val source = info.pixelFormat.name
        val layout = platformConvertedLayoutFor(source) ?: return filterDescription
        if (conversionLosesBits(source, layout) && continuity.claimConversionWarning()) {
            // Latched before the callback runs, as the colour warning is.
            warn(PlaybackWarning.ColorApproximated("$source converted to $layout, ${bitsOf(layout)} bits a channel, on stream ${stream.index}"))
        }
        val step = "format=$layout"
        return if (filterDescription == null) step else "$filterDescription,$step"
    }

    private fun frameRateRational(): io.github.yuroyami.kiteffmpeg.Rational {
        val rate = stream.frameRate?.takeIf { it > 0.0 } ?: return io.github.yuroyami.kiteffmpeg.Rational(25, 1)
        return io.github.yuroyami.kiteffmpeg.Rational((rate * 1000).toInt(), 1000)
    }

    /**
     * Ends the graph's input, hands [output] every picture it still held, and closes it. The new
     * graph's pictures follow these, so the order stays the order the decoder gave (#484).
     */
    private fun retireGraph(output: (KiteFrame) -> Unit) {
        val graph = filterGraph ?: return
        filterGraph = null
        graphInput = null
        try {
            graph.flushInput(0, output)
        } finally {
            graph.close()
        }
    }

    private fun dropFilterState() {
        while (true) filteredPending.removeFirstOrNull()?.picture?.close() ?: break
        scenePeaksInGraph.clear()
        filterGraph?.close()
        filterGraph = null
        graphInput = null
        filterFlushed = false
    }

    /**
     * The stream's crop, then the stereo eye's half (#697), when it leaves something of a [width] by
     * [height] frame, else null. A crop that leaves nothing is the file's mistake, and showing the whole picture beats showing none;
     * the engine, which sees the stream's crop beside each frame, says so once.
     */
    private fun cropFitting(width: Int, height: Int, sar: io.github.yuroyami.kiteffmpeg.Rational): PictureCrop? =
        stream.frameCrop(storedSize(width, height, sar))?.takeIf { it.fits(width, height) }

    /** A decoded picture's stored size, as [KiteFFmpegVideoFrame] reports it. */
    private fun storedSize(width: Int, height: Int, sar: io.github.yuroyami.kiteffmpeg.Rational): VideoSize =
        VideoSize(width = width, height = height, pixelAspectNumerator = sar.num, pixelAspectDenominator = sar.den)

    /**
     * Says once, out loud, that this stream's colour will be APPROXIMATED and shown anyway.
     *
     * One cause now, not two. BT.2020 constant luminance encodes
     * luma after the transfer function rather than before it, so the non-constant luminance matrix
     * every conversion path here runs is the wrong inverse for it and chroma-heavy areas shift.
     * That is not fixable with a matrix; it needs the transfer function in the loop, which is the
     * colour-managed pipeline this engine does not have.
     *
     * **The HDR half was REMOVED from here on 2026-08-25 and it was the false one.** It warned
     * `TonemappingUnavailable` on every HDR stream from the stream's METADATA, while the engine
     * has tone mapped HDR since 2026-08-16 on every built-in display path. Metadata cannot tell a
     * path that tone maps from one that hands HDR to a display able to show it, so this site could
     * only ever have been right by accident. Tone mapping now announces itself where it ENGAGES,
     * as `RendererEvent.ToneMapEngaged` from the renderer that did it.
     */
    private fun warnIfColorIsApproximated(color: ColorSpaceInfo) {
        val detail = when (color.matrix) {
            ColorMatrix.Bt2020Cl ->
                "BT.2020 constant luminance converted with the non-constant luminance matrix"
            // Its inverse runs the PQ curve between two matrices, which no converter here does.
            ColorMatrix.ICtCp -> "ICtCp converted with the BT.709 matrix"
            else -> return
        } + " on stream ${stream.index}"
        if (!continuity.claimColorWarning()) return
        // Latched before the callback runs, so a callback that throws cannot turn a one-time warning
        // into one per frame.
        warn(PlaybackWarning.ColorApproximated(detail))
    }

    override suspend fun flush(newGeneration: Generation) {
        // Flush first: nothing buffered survives it, so the new epoch cannot reach an old frame. The
        // wrapper only claims the epoch once the decoder is actually in it.
        decoder.flush()
        damage.reset()
        // The graph's internal state is the old timeline's too; it rebuilds from the next frame.
        dropFilterState()
        generation = newGeneration
        // A timestamp measured before a seek is no base for one after it.
        continuity.resetEpoch()
    }

    override fun close() {
        dropFilterState()
        sampler.close()
        decoder.close()
    }
}

/** Creates audio decoders. */
public class KiteFFmpegAudioDecoderFactory internal constructor(
    private val source: KiteFFmpegSource,
) : AudioDecoderFactory {
    override val name: String = "KiteFFmpeg FFmpeg"

    /**
     * Prefers the platform's own decoder when one exists, and open is the ONLY place it may refuse.
     *
     * The video path needs a whole replay machine to demote mid-stream, because an hwaccel can accept
     * its attach and then fail on a later picture. Audio needs none of that: a named audio decoder
     * either opens or does not, and at open nothing has been decoded, nothing delivered, and no
     * timeline exists to rebuild. So the fallback is one retry on the native decoder, and the warning
     * says which codec lost its platform path so the loss is visible rather than silent.
     *
     * A failure here is not a playback failure. If BOTH opens fail, the second exception propagates
     * exactly as it did before any of this existed, and the engine reports it typed.
     */
    override suspend fun create(stream: PlayerStreamInfo): AudioDecoder? {
        if (stream.kind != TrackKind.Audio) return null
        val platform = stream.codec
            .takeIf { source.preferPlatformAudioDecoder }
            ?.let { platformAudioDecoder(it) }
            ?: return source.newAudioDecoder(stream)
        return try {
            source.newAudioDecoder(stream, decoder = platform)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            source.onWarning(
                PlaybackWarning.HardwareDecodeUnavailable(
                    codec = stream.codec,
                    reason = "platform audio decoder ${platform.name} refused to open: " +
                        (failure.message?.takeIf { it.isNotBlank() } ?: failure::class.simpleName ?: "unknown"),
                ),
            )
            source.newAudioDecoder(stream)
        }
    }
}

/** The most channels the engine models. Anything wider is truncated, and then the mask cannot stand. */
private const val MAX_MODELLED_CHANNELS: Int = 8

/**
 * One decoded audio format, with the channel mask kept only while it still describes the channels.
 *
 * The mask is FFmpeg's native order mask, one bit per speaker, and it is the only thing that
 * distinguishes 5.1 with side surrounds from 5.1 with back surrounds. The count cannot: both are six.
 * A mixer keyed on the count sends the surround content to the wrong pair of speakers, which sounds
 * like a broken file.
 *
 * The mask is dropped when its bit count and the reported channel count disagree, which happens when
 * a stream is wider than [MAX_MODELLED_CHANNELS] and the count is truncated to fit. Reporting a mask
 * for channels that are not there would be worse than reporting none: none means "fall back to the
 * count and say that you did", which is a defined behaviour, while a mismatched mask names speakers
 * for samples that were never handed over.
 */
internal fun audioFormat(sampleRate: Int, sourceChannels: Int, mask: Long?): AudioFormat {
    val channels = sourceChannels.coerceIn(1, MAX_MODELLED_CHANNELS)
    return AudioFormat(
        sampleRate = sampleRate,
        channels = channels,
        sampleFormat = SampleFormat.F32,
        channelLayout = ChannelLayout.forChannelCount(channels),
        channelLayoutMask = mask?.takeIf { it.countOneBits() == channels },
    )
}

private class KiteFFmpegAudioDecoder(
    opened: StreamDecoder,
    /** Opens another decoder of the same stream with other options (#1820). */
    private val reopen: (DecoderOptions) -> StreamDecoder,
    stream: PlayerStreamInfo,
    private val mapper: TimestampMapper,
    declaredChannelLayoutMask: Long?,
    /** The media item's audio filter chain every decoded frame runs through, or null for none. */
    private val filterDescription: String? = null,
) : AudioDecoder {

    @Volatile
    private var decoder: StreamDecoder = opened

    private val dolby = DolbyGain(stream.codec)

    /** The last packet of a Dolby sound, which a decoder that takes over hears first (#1820). */
    private var lastPacket: Packet? = null

    /** What the decoder before this one still held. */
    private val leftOver = ArrayDeque<KiteFrame>()

    /** The graph, built from the first decoded frame's own format and rebuilt when that changes. */
    private var filterGraph: io.github.yuroyami.kiteffmpeg.FilterGraph? = null
    private var graphInput: List<Any?>? = null
    private val filteredPending = ArrayDeque<KiteFrame>()
    private var filterFlushed = false

    private var generation: Generation = Generation.Initial

    /**
     * Where the last real timestamp sat, and how many sample frames have gone out since it.
     *
     * Audio needs no duration guessing: a buffer's length is its sample count over its rate, exactly.
     * Counting samples rather than adding rounded durations is what keeps a long run of timestampless
     * buffers from drifting, because one division happens at the end instead of one per buffer.
     */
    private var anchorMicros: Long = 0
    private var samplesSinceAnchor: Long = 0
    private val planeBytes = PlaneBytes()

    override var outputFormat: AudioFormat = audioFormat(
        sampleRate = stream.sampleRate ?: 48_000,
        sourceChannels = stream.channels ?: 2,
        mask = declaredChannelLayoutMask,
    )
        private set

    override suspend fun send(packet: PlayerPacket?): Boolean {
        val own = packet as KiteFFmpegPacket?
        if (own != null && dolby.isStale) changeDecoder()
        val taken = decoder.send(own?.native)
        damage.update(decoder.corruptDataSkipped, atJoint = taken && own?.isAtJoint == true)
        if (taken && own != null && dolby.applies) {
            if (dolby.reads && own.sizeBytes >= DolbyGain.HEADER_BYTES) {
                dolby.read(ByteArray(DolbyGain.HEADER_BYTES).also { own.copyInto(it, 0, 0, it.size) })
            }
            lastPacket?.close()
            lastPacket = null
            lastPacket = own.native.copy()
        }
        return taken
    }

    override fun setDynamicRange(strength: Float, night: Boolean) = dolby.want(strength, night)

    /** Opens a decoder with the gains wanted now, and lets it go on where the old one stands (#1820). */
    private fun changeDecoder() {
        val next = reopen(dolby.takeOptions())
        try {
            // A damaged packet is the old decoder's to report.
            lastPacket?.let { runCatching { next.send(it) } }
            while (true) (runCatching { next.receive() }.getOrNull() ?: break).close()
        } catch (failure: Throwable) {
            next.close()
            throw failure
        }
        val old = decoder
        decoder = next
        damage.restart(next.corruptDataSkipped)
        try {
            if (old.send(null)) while (true) leftOver.addLast(old.receive() ?: break)
        } finally {
            old.close()
        }
    }

    /**
     * KiteFFmpeg's own flag, set when its `receive` saw the end of the stream and cleared by flush,
     * and with a filter, only once the graph gave back its tail.
     */
    override val isDrained: Boolean
        get() = decoder.isDrained && leftOver.isEmpty() &&
            (filterDescription == null || filterGraph == null || (filterFlushed && filteredPending.isEmpty()))

    private val damage = DecoderDamage()

    override val damagedInputs: Long get() = damage.count

    override suspend fun receive(): AudioBuffer? {
        val frame = nextFrame() ?: return null
        val info = frame.info
        // A stream can change its rate, channel count or layout mid-file. Reporting it here lets the
        // engine rebuild its mixer and resampler rather than quietly playing at the wrong speed or
        // sending surround content to the wrong speakers.
        if (info.sampleRate > 0 && info.channelCount > 0) {
            val candidate = audioFormat(info.sampleRate, info.channelCount, info.channelLayoutMask)
            if (candidate != outputFormat) {
                // Re-anchor before adopting the new format: the sample counter is denominated in
                // the OLD rate, and applying the new rate to samples accumulated at the old one
                // would misdate every synthetic timestamp after the transition.
                val oldRate = outputFormat.sampleRate
                if (oldRate > 0 && samplesSinceAnchor > 0) {
                    anchorMicros += samplesSinceAnchor * 1_000_000L / oldRate
                    samplesSinceAnchor = 0
                }
                outputFormat = candidate
            }
        }

        val mapped = mapper.mapTimestamp(frame.ptsMicros, decoder.stream.index)
        val pts = if (mapped != null) {
            anchorMicros = mapped.micros
            samplesSinceAnchor = 0
            mapped
        } else {
            // Without a rate a sample count cannot become a duration. A stream that declares none and
            // whose decoder reports none is broken rather than unusual, and holding the anchor is
            // bounded where dividing by a coerced 1 would date the next buffer days into the file.
            val rate = if (info.sampleRate > 0) info.sampleRate else outputFormat.sampleRate
            if (rate > 0) Pts(anchorMicros + samplesSinceAnchor * 1_000_000L / rate) else Pts(anchorMicros)
        }
        samplesSinceAnchor += info.sampleCount
        return KiteFFmpegAudioBuffer(frame, pts, generation, outputFormat, planeBytes, isNightCompressed = dolby.narrowsForNight)
    }

    override suspend fun flush(newGeneration: Generation) {
        decoder.flush()
        damage.reset()
        dropFilterState()
        dropLast()
        generation = newGeneration
        // The sample counter measured a run that the seek ended. Nothing about it survives, so the
        // count restarts and waits for the first real timestamp of the new position, which every
        // container this backend can open provides.
        anchorMicros = 0
        samplesSinceAnchor = 0
    }

    override fun close() {
        dropFilterState()
        dropLast()
        decoder.close()
    }

    /** Forgets the packet and the sound from before a seek. */
    private fun dropLast() {
        lastPacket?.close()
        lastPacket = null
        while (true) (leftOver.removeFirstOrNull() ?: break).close()
    }

    private fun receiveDecoded(): KiteFrame? = leftOver.removeFirstOrNull() ?: decoder.receive().also { damage.update(decoder.corruptDataSkipped) }

    /** The next frame for the engine: the decoder's own, or the filter graph's when there is a chain. */
    private fun nextFrame(): KiteFrame? {
        val description = filterDescription ?: return receiveDecoded()
        while (filteredPending.isEmpty()) {
            val raw = receiveDecoded()
            if (raw == null) {
                if (decoder.isDrained && filterGraph != null && !filterFlushed) {
                    filterFlushed = true
                    filterGraph?.flushInput(0) { out -> filteredPending.addLast(out.copy()) }
                    continue
                }
                return null
            }
            val info = raw.info
            val input = listOf(info.sampleRate, info.sampleFormat, info.channelCount, info.channelLayoutMask)
            if (filterGraph != null && input != graphInput) {
                // The decoder changed its format mid-stream, and a graph takes one input format. The
                // old graph's tail, such as the window a tempo filter holds, comes out first (#484).
                // The old graph's flush can throw, and the new frame is still this lane's (#717).
                try {
                    retireGraph { out -> filteredPending.addLast(out.copy()) }
                } catch (failure: Throwable) {
                    raw.close()
                    throw failure
                }
            }
            val graph = filterGraph ?: try {
                io.github.yuroyami.kiteffmpeg.FilterGraph.buildAudio(
                    description = description,
                    sampleRate = info.sampleRate,
                    sampleFormat = info.sampleFormat,
                    channels = info.channelCount,
                    timeBase = info.timeBase,
                    channelLayoutMask = info.channelLayoutMask,
                )
            } catch (failure: Throwable) {
                // Only feedInput takes the frame, so a graph that cannot be built leaves it here.
                raw.close()
                throw failure
            }.also {
                filterGraph = it
                graphInput = input
            }
            // feedInput owns and closes the raw frame; every output is copied out of the callback.
            graph.feedInput(0, raw) { out -> filteredPending.addLast(out.copy()) }
        }
        return filteredPending.removeFirst()
    }

    /** Ends the graph's input, hands [output] every frame it still held, and closes it (#484). */
    private fun retireGraph(output: (KiteFrame) -> Unit) {
        val graph = filterGraph ?: return
        filterGraph = null
        graphInput = null
        try {
            graph.flushInput(0, output)
        } finally {
            graph.close()
        }
    }

    private fun dropFilterState() {
        while (true) filteredPending.removeFirstOrNull()?.close() ?: break
        filterGraph?.close()
        filterGraph = null
        graphInput = null
        filterFlushed = false
    }
}

/**
 * A decoded video frame, still in native memory.
 *
 * The pixels are not copied here and they never reach Kotlin memory unless a renderer asks for them.
 * That is the whole point: a 1080p frame is 3.11 MB and a 4K 10-bit frame is 24.9 MB, so copying at
 * 60 frames a second would cost between 187 MB/s and 1.5 GB/s for nothing.
 */
public class KiteFFmpegVideoFrame internal constructor(
    /** The media library's frame. Internal, so no media library type is part of this module's surface. */
    internal val frame: KiteFrame,
    /** Already on the engine's relative timeline, and synthesised when the decoder gave none. */
    override val pts: Pts,
    override val duration: Pts?,
    override val generation: Generation,
    /**
     * The stream's own clockwise rotation, from the container's display matrix.
     *
     * No default on purpose, like every other parameter here. A default of zero would let a new call
     * site drop the rotation silently, which is the exact bug this phase exists to remove.
     */
    override val rotationDegrees: Int,
    /** Whether the stream's display matrix also mirrors the picture. No default, for the same reason. */
    override val mirrored: Boolean,
    /** The stream's static HDR metadata, which a frame that carries none of its own reports. */
    private val streamHdr: HdrStaticMetadata? = null,
    /** The peak of this frame's scene, from the Dolby Vision RPU the decoder read, in nits. */
    override val sceneMaxNits: Float? = null,
    /** The reshaping of a Dolby Vision frame left uncomposed for the renderer's shader (#459). */
    override val dolbyVision: io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping? = null,
    /** The container's crop, already checked to fit this frame, and the stereo eye's half (#697). */
    crop: PictureCrop? = null,
    /**
     * The frame's size as [frameSize] gives it, with the pixel aspect a half-packed stereo eye is
     * stretched by (#697), or null for the size the decoder reports.
     */
    private val shownSize: VideoSize? = null,
    /** Runs when this hardware frame's download twin is made, so its decoder can say it downloads (#846). */
    private val onDownload: (() -> Unit)? = null,
    /** Its decoder's own, for [sampledRgba] (#1668). */
    private val sampler: PictureSampler? = null,
) : SoftwareReadableFrame {

    override var crop: PictureCrop? = crop
        private set

    override fun cropTo(crop: PictureCrop): Boolean {
        this.crop = crop
        return true
    }

    private val info = frame.info

    /** The decoder's own reading first, because a raw HEVC or MPEG-TS stream says it only in the bitstream. */
    override val hdr: HdrStaticMetadata? = info.hdr?.toPlayerHdr() ?: streamHdr

    override val size: VideoSize = shownSize ?: VideoSize(
        width = info.width,
        height = info.height,
        pixelAspectNumerator = info.sampleAspectRatio.num,
        pixelAspectDenominator = info.sampleAspectRatio.den,
    )

    override val pixelFormat: PlayerPixelFormat = info.pixelFormat.toPlayerFormat()

    /** An uncomposed Dolby Vision frame describes the picture its renderer composes: HDR10 (#459). */
    override val colorSpace: ColorSpaceInfo = if (dolbyVision != null) {
        ColorSpaceInfo(
            matrix = io.github.yuroyami.kiteplayer.spi.ColorMatrix.Bt2020Ncl,
            primaries = io.github.yuroyami.kiteplayer.spi.ColorPrimaries.Bt2020,
            transfer = io.github.yuroyami.kiteplayer.spi.ColorTransfer.Pq,
            fullRange = true,
        )
    } else {
        info.color.withKnownNames(info.width, info.height).toPlayerColorSpace(info.pixelFormat)
    }

    override val hardwareSurface: HwSurfaceKind? =
        if (info.isHardware) hardwareKindFor(info.pixelFormat.name) else null

    /**
     * False when the decoder gave this frame no timestamp, so [pts] was counted forward from the
     * previous frame rather than read from the media.
     */
    public val hasPts: Boolean = info.hasPts

    /** Decoder-keyframe truth used only to confirm the fallback replay handover boundary. */
    internal val isKeyframe: Boolean = info.isKeyframe

    /**
     * The A/53 caption bytes FFmpeg's decoder attached to this picture (#236). Unreadable side
     * data costs this picture's captions and nothing more.
     */
    override val closedCaptions: ByteArray? by lazy {
        try {
            frame.closedCaptions()
        } catch (unreadable: io.github.yuroyami.kiteffmpeg.FFmpegException) {
            null
        }
    }

    /**
     * The software twin of a VideoToolbox, Direct3D 11, CUDA or VA-API frame, downloaded ONCE on
     * first need and owned by this wrapper. Lazy on purpose: a newest-wins renderer supersedes most frames without ever
     * reading pixels, and an eager download would pay 3 to 25 MB of copying for every one of
     * them. A renderer that can draw the CVPixelBuffer itself never triggers this.
     */
    private var downloadedTwin: KiteFrame? = null

    /**
     * The frame whose planes may be read: the frame itself when it is software, its downloaded
     * twin when it is a VideoToolbox, Direct3D 11, CUDA or VA-API frame. Other hardware kinds refuse
     * here, because nothing in this backend downloads them and pretending otherwise would hide a
     * wiring bug.
     */
    internal fun readableFrame(): KiteFrame {
        if (!info.isHardware) return frame
        check(hardwareSurface?.downloadsToMemory() == true) {
            "a $hardwareSurface frame needs its matching renderer"
        }
        return downloadedTwin ?: frame.downloadFromHardware().also {
            downloadedTwin = it
            onDownload?.invoke()
        }
    }

    /**
     * Tightly packed planes, copied out of native memory ONCE on first plane read.
     * [KiteFrame.copyPlanesToByteArray] documents the layout: plane after plane, no padding, so
     * every stride below is exactly the plane's width in bytes. A copy from a graphics chip in a
     * layout of its own is moved into one the engine models (#1395).
     */
    private val packed: PlanarCopy by lazy {
        val frame = readableFrame()
        val bytes = frame.copyPlanesToByteArray()
        val moved = if (info.isHardware) planarCopyOf(frame.info.pixelFormat.name, bytes, info.width, info.height) else null
        moved ?: PlanarCopy(if (info.isHardware) frame.info.pixelFormat.toPlayerFormat() else pixelFormat, bytes)
    }

    /** The downloaded copy's format for a hardware frame, which downloads it on first read. */
    override val planeFormat: PlayerPixelFormat
        get() = if (info.isHardware) packed.format else pixelFormat

    private val planeLayout: List<PlaneSpec> by lazy {
        planeLayoutFor(planeFormat, info.width, info.height)
    }

    override val planeCount: Int get() = planeLayout.size

    override fun planeStride(index: Int): Int = planeLayout[index].strideBytes

    override fun planeHeight(index: Int): Int = planeLayout[index].height

    override fun copyPlane(index: Int, into: ByteArray, offset: Int) {
        val plane = planeLayout[index]
        packed.bytes.copyInto(
            destination = into,
            destinationOffset = offset,
            startIndex = plane.offset,
            endIndex = plane.offset + plane.strideBytes * plane.height,
        )
    }

    override fun sampledRgba(columns: Int, rows: Int): ByteArray? {
        val sampler = sampler ?: return null
        if (info.isHardware && hardwareSurface?.downloadsToMemory() != true) return null
        // A Dolby Vision picture needs its own metadata applied, which the sampler does.
        if (info.isHardware && downloadedTwin == null && dolbyVision == null) {
            surfacePoints(frame, info.width, info.height, columns, rows)?.let {
                return tightlyPackedToRgba(it.bytes, columns, rows, it.format, colorSpace)
            }
        }
        return sampler.sample(readableFrame(), columns, rows)
    }

    override fun close() {
        downloadedTwin?.close()
        downloadedTwin = null
        frame.close()
    }
}

internal class PlaneSpec(val strideBytes: Int, val height: Int, val offset: Int)

/**
 * The tightly packed geometry of each modelled software format, matching FFmpeg's own
 * `av_image_copy_to_buffer(align = 1)` layout that [KiteFrame.copyPlanesToByteArray] produces.
 * Chroma dimensions use ceiling division, exactly as libavutil computes them for odd sizes.
 */
internal fun planeLayoutFor(format: PlayerPixelFormat, width: Int, height: Int): List<PlaneSpec> {
    val chromaW = (width + 1) / 2
    val chromaH = (height + 1) / 2
    fun specs(vararg dims: Pair<Int, Int>): List<PlaneSpec> {
        var offset = 0
        return dims.map { (stride, planeHeight) ->
            PlaneSpec(stride, planeHeight, offset).also { offset += stride * planeHeight }
        }
    }
    return when (format) {
        PlayerPixelFormat.Yuv420p -> specs(width to height, chromaW to chromaH, chromaW to chromaH)
        PlayerPixelFormat.Yuv422p -> specs(width to height, chromaW to height, chromaW to height)
        PlayerPixelFormat.Yuv444p -> specs(width to height, width to height, width to height)
        PlayerPixelFormat.Yuv420p10le ->
            specs(width * 2 to height, chromaW * 2 to chromaH, chromaW * 2 to chromaH)
        PlayerPixelFormat.Yuv422p10le ->
            specs(width * 2 to height, chromaW * 2 to height, chromaW * 2 to height)
        PlayerPixelFormat.Nv12 -> specs(width to height, chromaW * 2 to chromaH)
        PlayerPixelFormat.P010le -> specs(width * 2 to height, chromaW * 4 to chromaH)
        PlayerPixelFormat.Rgba, PlayerPixelFormat.Bgra -> specs(width * 4 to height)
        PlayerPixelFormat.Rgb24 -> specs(width * 3 to height)
        PlayerPixelFormat.Opaque -> throw UnsupportedOperationException(
            "an Opaque frame has no modelled plane layout; capture needs a format the engine models",
        )
    }
}

internal class KiteFFmpegAudioBuffer(
    private val frame: KiteFrame,
    /** Already on the engine's relative timeline, and counted from samples when none was given. */
    override val pts: Pts,
    override val generation: Generation,
    override val format: AudioFormat,
    /** The decoder's own array for the bytes of its frames (#1313). */
    private val planeBytes: PlaneBytes = PlaneBytes(),
    override val isNightCompressed: Boolean = false,
) : AudioBuffer {

    private val info = frame.info

    /**
     * Decoded straight into the MODELLED layout. The stride has to be [format].channels, because
     * every consumer indexes with it: a 16-channel source decoded at its own stride but read at
     * the truncated stride interleaved wrong-channel samples into every frame.
     * decodeToFloat itself maps source channels onto the requested count.
     */
    private val samplesDecoded: Lazy<FloatArray> = lazy {
        FloatArray(info.sampleCount.coerceAtLeast(0) * format.channels.coerceAtLeast(1)).also { decodeInto(it, 0) }
    }
    private val samples: FloatArray by samplesDecoded

    override val frameCount: Int get() = info.sampleCount

    override fun copyChannel(channel: Int, into: FloatArray, offset: Int) {
        val channels = format.channels
        val source = if (channel < channels) channel else 0
        for (i in 0 until frameCount) {
            into[offset + i] = samples[i * channels + source]
        }
    }

    /** Decodes straight into [into], with no interleaved copy of its own, unless one was made already. */
    override fun copyInterleaved(into: FloatArray, offset: Int) {
        if (samplesDecoded.isInitialized()) {
            samples.copyInto(into, offset, 0, frameCount * format.channels)
        } else {
            decodeInto(into, offset)
        }
    }

    private fun decodeInto(into: FloatArray, offset: Int) = planeBytes.of(frame) { bytes, count ->
        decodeToFloatInto(bytes, info, format.channels, into, offset, count)
    }

    internal fun interleaved(): FloatArray = samples

    override fun close() = frame.close()
}

/**
 * The buffer's samples as interleaved float, which is what the engine's ring and every audio device
 * want.
 *
 * A copy for audio and none for video is not an inconsistency. One second of 48 kHz stereo float is
 * 384 KB against 187 MB for a second of 1080p60 video, and the engine has to touch every audio sample
 * anyway to resample and mix.
 */
public fun AudioBuffer.interleavedFloat(): FloatArray = when (this) {
    is KiteFFmpegAudioBuffer -> interleaved()
    else -> FloatArray(frameCount * format.channels).also { copyInterleaved(it) }
}


/**
 * The reshaping a shader composes with, from one frame's [rpu] (#459). The same numbers as the
 * CPU composer of KiteFFmpeg reads: pivots over the base layer's code range, coefficients over
 * their fixed-point denominator, and the linear matrix as the Hunt-Pointer-Estevez LMS to RGB
 * times the RPU's RGB to LMS. Null when the RPU describes something the shader cannot compose.
 */
internal fun reshapingOf(rpu: io.github.yuroyami.kiteffmpeg.DolbyVisionRpu): io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping? {
    val depth = rpu.header.baseLayerBitDepth
    if (depth !in 8..16 || rpu.header.coefficientLog2Denominator > 32) return null
    if (rpu.mapping.curves.size != 3) return null
    val pivotScale = 1.0 / ((1 shl depth) - 1)
    val curves = rpu.mapping.curves.map { curve ->
        if (curve.pivots.size !in 2..io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.MAX_PIECES + 1) return null
        if (curve.pieces.size != curve.pivots.size - 1) return null
        io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.Curve(
            pivots = FloatArray(curve.pivots.size) { (curve.pivots[it] * pivotScale).toFloat() },
            pieces = curve.pieces.map { piece ->
                when (piece) {
                    is io.github.yuroyami.kiteffmpeg.DolbyVisionPiece.Polynomial -> {
                        val c = piece.coefficients.map { rpu.coefficientValue(it).toFloat() }
                        io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.Piece.Polynomial(
                            c.getOrElse(0) { 0f }, c.getOrElse(1) { 0f }, c.getOrElse(2) { 0f },
                        )
                    }
                    is io.github.yuroyami.kiteffmpeg.DolbyVisionPiece.Mmr -> {
                        val order = piece.coefficients.size
                        if (order !in 1..3 || piece.coefficients.any { it.size != 7 }) return null
                        io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.Piece.Mmr(
                            order = order,
                            constant = rpu.coefficientValue(piece.constant).toFloat(),
                            coefficients = FloatArray(order * 7) { rpu.coefficientValue(piece.coefficients[it / 7][it % 7]).toFloat() },
                        )
                    }
                }
            },
        )
    }
    val color = rpu.color
    if (color.yccToRgbMatrix.size != 9 || color.rgbToLmsMatrix.size != 9 || color.yccToRgbOffset.size != 3) return null
    if ((color.yccToRgbMatrix + color.rgbToLmsMatrix + color.yccToRgbOffset).any { it.den == 0 }) return null
    fun io.github.yuroyami.kiteffmpeg.Rational.value(): Double = num.toDouble() / den
    val hpe = io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.HPE_LMS_TO_RGB
    return io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping(
        curves = curves,
        offset = FloatArray(3) { color.yccToRgbOffset[it].value().toFloat() },
        nonlinear = FloatArray(9) { color.yccToRgbMatrix[it].value().toFloat() },
        linear = FloatArray(9) { i ->
            val r = i / 3
            val c = i % 3
            (0 until 3).sumOf { k -> hpe[r * 3 + k] * color.rgbToLmsMatrix[k * 3 + c].value() }.toFloat()
        },
    )
}

/** The core's name for a Matroska skip type, or null for the one that says to skip nothing (#1294). */
private fun MatroskaSkipType.toCore(): ChapterSkipType? = when (this) {
    MatroskaSkipType.NoSkipping -> null
    MatroskaSkipType.OpeningCredits -> ChapterSkipType.OpeningCredits
    MatroskaSkipType.EndCredits -> ChapterSkipType.EndCredits
    MatroskaSkipType.Recap -> ChapterSkipType.Recap
    MatroskaSkipType.NextPreview -> ChapterSkipType.NextPreview
    MatroskaSkipType.Preview -> ChapterSkipType.Preview
    MatroskaSkipType.Advertisement -> ChapterSkipType.Advertisement
    MatroskaSkipType.Intermission -> ChapterSkipType.Intermission
}
