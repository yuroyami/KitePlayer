package io.github.yuroyami.kiteplayer

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Builds a [MediaItem] one setting at a time. Each call has the name of the field it sets, every
 * call is optional, and each returns this builder.
 *
 * Kotlin builds an item in the block of [mediaItem]. Java cannot call the [MediaItem] constructor,
 * because a parameter of the type [Duration] hides it, so it makes a builder, chains its calls and
 * ends with [build] (#394):
 *
 * ```java
 * MediaItem item = new MediaItemBuilder("https://example.com/movie.mp4")
 *         .title("Movie")
 *         .startPositionMillis(90_000)
 *         .build();
 * ```
 */
public class MediaItemBuilder(private val uri: String) {
    private val headers = LinkedHashMap<String, String>()
    private var thumbnails: ThumbnailSource? = null
    private val externalSubtitles = ArrayList<SubtitleSource>()
    private val externalAudio = ArrayList<AudioSource>()
    private val linkedFiles = ArrayList<LinkedFile>()
    private var videoFilter: String? = null
    private var audioFilter: String? = null
    private var startPosition: Duration? = null
    private var io: MediaIoFactory? = null
    private var formatHint: String? = null
    private val openOptions = LinkedHashMap<String, String>()
    private var demux = DemuxPolicy()
    private var title: String? = null
    private var artist: String? = null
    private var album: String? = null
    private var audioContent = AudioContent.Automatic
    private var clip: MediaClip? = null
    private var growth: FileGrowth? = null
    private var runsIntoNext = false
    private val interstitials = ArrayList<Interstitial>()
    private var thumbnailsFromVideo: Boolean? = null
    private var replayGainDb: Float? = null
    private var drm: DrmConfig? = null
    private var id: String? = null
    private val extras = LinkedHashMap<String, String>()
    private var cover: CoverSource? = null
    private var chapters: List<Chapter> = emptyList()
    private var keepsFileChapters: Boolean = false
    private var stillDuration: Duration? = null
    private var viewerRules: ViewerRules = ViewerRules()
    private var loudness: MeasuredLoudness? = null
    private var mirrors: List<MediaMirror> = emptyList()
    private var isLive: Boolean? = null
    private var chaptersUri: String? = null
    private var parts: List<MediaPart> = emptyList()

    /** Adds one request header. See [MediaItem.headers]. */
    public fun header(name: String, value: String): MediaItemBuilder = apply {
        headers[name] = value
    }

    /** Adds request headers. See [MediaItem.headers]. */
    public fun headers(vararg pairs: Pair<String, String>): MediaItemBuilder = apply {
        headers.putAll(pairs)
    }

    /** Adds request headers. See [MediaItem.headers]. */
    public fun headers(headers: Map<String, String>): MediaItemBuilder = apply {
        this.headers.putAll(headers)
    }

    /** Adds a subtitle file. See [SubtitleSource]. */
    public fun externalSubtitle(source: SubtitleSource): MediaItemBuilder = apply {
        externalSubtitles += source
    }

    /** Adds subtitle files. See [SubtitleSource]. */
    public fun externalSubtitles(sources: List<SubtitleSource>): MediaItemBuilder = apply {
        externalSubtitles += sources
    }

    /** Adds an audio file or stream that plays beside the media. See [AudioSource]. */
    public fun externalAudio(source: AudioSource): MediaItemBuilder = apply {
        externalAudio += source
    }

    /** Adds audio files or streams that play beside the media. See [AudioSource]. */
    public fun externalAudio(sources: List<AudioSource>): MediaItemBuilder = apply {
        externalAudio += sources
    }

    /** Adds a file that may hold a segment an ordered edition links to. See [LinkedFile]. */
    public fun linkedFile(file: LinkedFile): MediaItemBuilder = apply {
        linkedFiles += file
    }

    /** Adds files that may hold the segments an ordered edition links to. See [LinkedFile]. */
    public fun linkedFiles(files: List<LinkedFile>): MediaItemBuilder = apply {
        linkedFiles += files
    }

    /** See [MediaItem.videoFilter]. */
    @KitePlayerLowLevelApi
    public fun videoFilter(chain: String): MediaItemBuilder = apply {
        videoFilter = chain
    }

    /** See [MediaItem.audioFilter]. */
    @KitePlayerLowLevelApi
    public fun audioFilter(chain: String): MediaItemBuilder = apply {
        audioFilter = chain
    }

    /** See [MediaItem.startPosition]. */
    public fun startPosition(position: Duration): MediaItemBuilder = apply {
        startPosition = position
    }

    /** [MediaItem.startPosition] in milliseconds, for Java, which cannot make a [Duration]. */
    public fun startPositionMillis(millis: Long): MediaItemBuilder = apply {
        startPosition = millis.milliseconds
    }

    /** See [MediaItem.clip]. A null [end] runs to the end of the file. */
    public fun clip(start: Duration, end: Duration? = null): MediaItemBuilder = apply {
        clip = MediaClip(start, end)
    }

    /**
     * [MediaItem.clip] in milliseconds, for Java, which cannot make a [Duration]. A null
     * [endMillis] runs to the end of the file.
     */
    @kotlin.jvm.JvmOverloads
    public fun clipMillis(startMillis: Long, endMillis: Long? = null): MediaItemBuilder = apply {
        clip = MediaClip.ofMillis(startMillis, endMillis)
    }

    /**
     * See [MediaItem.growth]: plays a file that is still being written. For Java, make the value
     * with [FileGrowth.ofMillis].
     */
    public fun growth(growth: FileGrowth?): MediaItemBuilder = apply {
        this.growth = growth
    }

    /** See [MediaItem.io]. */
    public fun io(factory: MediaIoFactory): MediaItemBuilder = apply {
        io = factory
    }

    /** See [MediaItem.formatHint]. Null leaves the format to the probe. */
    public fun formatHint(name: String?): MediaItemBuilder = apply {
        formatHint = name
    }

    /** Adds one raw demuxer option. See [MediaItem.openOptions]. */
    @KitePlayerLowLevelApi
    public fun openOption(key: String, value: String): MediaItemBuilder = apply {
        openOptions[key] = value
    }

    /**
     * Replaces the whole of [MediaItem.demux]. The calls below, from [probe] to [liveStartMillis],
     * change one field of it each, so make this call before them. Java cannot call the
     * [DemuxPolicy] constructor and uses those calls instead (#1082).
     */
    public fun demux(policy: DemuxPolicy): MediaItemBuilder = apply {
        demux = policy
    }

    /** See [DemuxPolicy.probe]. */
    public fun probe(depth: ProbeDepth): MediaItemBuilder = apply {
        demux = demux.copy(probe = depth)
    }

    /** See [DemuxPolicy.corruptPackets]. */
    public fun corruptPackets(policy: CorruptPackets): MediaItemBuilder = apply {
        demux = demux.copy(corruptPackets = policy)
    }

    /** See [DemuxPolicy.generateTimestamps]. */
    public fun generateTimestamps(): MediaItemBuilder = apply {
        demux = demux.copy(generateTimestamps = true)
    }

    /** See [DemuxPolicy.lowLatency]. */
    public fun lowLatency(): MediaItemBuilder = apply {
        demux = demux.copy(lowLatency = true)
    }

    /** See [DemuxPolicy.skipInitialBytes]. */
    public fun skipInitialBytes(count: Long): MediaItemBuilder = apply {
        demux = demux.copy(skipInitialBytes = count)
    }

    /** See [DemuxPolicy.maxBitrate]. Null, the default, sets no limit. */
    public fun maxBitrate(bitsPerSecond: Long?): MediaItemBuilder = apply {
        demux = demux.copy(maxBitrate = bitsPerSecond)
    }

    /** See [DemuxPolicy.maxVideoHeight]. Null, the default, sets no limit. */
    public fun maxVideoHeight(pixels: Int?): MediaItemBuilder = apply {
        demux = demux.copy(maxVideoHeight = pixels)
    }

    /** See [DemuxPolicy.variant]. Null, the default, leaves the choice to the player. */
    public fun variant(index: Int?): MediaItemBuilder = apply {
        demux = demux.copy(variant = index)
    }

    /** See [DemuxPolicy.program]. Null, the default, plays the first programme with a picture. */
    public fun program(number: Int?): MediaItemBuilder = apply {
        demux = demux.copy(program = number)
    }

    /** See [DemuxPolicy.fit]. Null, the default, follows the renderer. */
    public fun fit(fit: VariantFit?): MediaItemBuilder = apply {
        demux = demux.copy(fit = fit)
    }

    /** See [DemuxPolicy.edition]. Null, the default, plays the one the file marks as its default. */
    public fun edition(index: Int?): MediaItemBuilder = apply {
        demux = demux.copy(edition = index)
    }

    /** See [DemuxPolicy.orderedEditions]. */
    public fun orderedEditions(enabled: Boolean): MediaItemBuilder = apply {
        demux = demux.copy(orderedEditions = enabled)
    }

    /** See [DemuxPolicy.tagEncoding]. Null, the default, decides from the letters. */
    public fun tagEncoding(encoding: String?): MediaItemBuilder = apply {
        demux = demux.copy(tagEncoding = encoding)
    }

    /** See [DemuxPolicy.liveStart]. Null, the default, starts where the stream asks to. */
    public fun liveStart(behindEdge: Duration?): MediaItemBuilder = apply {
        demux = demux.copy(liveStart = behindEdge)
    }

    /** [DemuxPolicy.liveStart] in milliseconds, for Java, which cannot make a [Duration]. */
    public fun liveStartMillis(behindEdgeMillis: Long): MediaItemBuilder = apply {
        demux = demux.copy(liveStart = behindEdgeMillis.milliseconds)
    }

    /** See [MediaItem.title]. */
    public fun title(text: String?): MediaItemBuilder = apply {
        title = text
    }

    /** See [MediaItem.artist]. */
    public fun artist(text: String?): MediaItemBuilder = apply {
        artist = text
    }

    /** See [MediaItem.album]. */
    public fun album(text: String?): MediaItemBuilder = apply {
        album = text
    }

    /** See [MediaItem.audioContent]. */
    public fun audioContent(content: AudioContent): MediaItemBuilder = apply {
        audioContent = content
    }

    /** A WebVTT thumbnail file for a seek bar's preview. See [MediaItem.thumbnails]. */
    public fun thumbnails(source: ThumbnailSource?): MediaItemBuilder = apply {
        thumbnails = source
    }

    /** See [MediaItem.runsIntoNext]. */
    public fun runsIntoNext(runs: Boolean): MediaItemBuilder = apply {
        runsIntoNext = runs
    }

    /** Adds media that plays in the middle of the item, before it or after it. See [MediaItem.interstitials]. */
    public fun interstitial(interstitial: Interstitial): MediaItemBuilder = apply {
        interstitials += interstitial
    }

    /** See [MediaItem.thumbnailsFromVideo]. */
    public fun thumbnailsFromVideo(make: Boolean?): MediaItemBuilder = apply {
        thumbnailsFromVideo = make
    }

    /** See [MediaItem.replayGainDb]. */
    public fun replayGainDb(db: Float?): MediaItemBuilder = apply {
        replayGainDb = db
    }

    /** See [MediaItem.drm]. */
    public fun drm(config: DrmConfig?): MediaItemBuilder = apply {
        drm = config
    }

    /** See [MediaItem.id]. */
    public fun id(text: String?): MediaItemBuilder = apply {
        id = text
    }

    /** Adds one text of the app's own. See [MediaItem.extras]. */
    public fun extra(name: String, value: String): MediaItemBuilder = apply {
        extras[name] = value
    }

    /** Adds texts of the app's own. See [MediaItem.extras]. */
    public fun extras(extras: Map<String, String>): MediaItemBuilder = apply {
        this.extras.putAll(extras)
    }

    /** See [MediaItem.cover]. */
    public fun cover(source: CoverSource?): MediaItemBuilder = apply {
        cover = source
    }

    /** The picture at [uri] as the item's cover. See [MediaItem.cover]. */
    public fun cover(uri: String): MediaItemBuilder = cover(CoverSource(uri))

    /** See [MediaItem.chapters]. */
    public fun chapters(list: List<Chapter>): MediaItemBuilder = apply {
        chapters = list
    }

    /** See [MediaItem.keepsFileChapters]. */
    public fun keepsFileChapters(keep: Boolean = true): MediaItemBuilder = apply {
        keepsFileChapters = keep
    }

    /** See [MediaItem.stillDuration]. */
    public fun stillDuration(length: Duration?): MediaItemBuilder = apply {
        stillDuration = length
    }

    /** [MediaItem.stillDuration] in milliseconds, for Java, which cannot make a [Duration]. */
    public fun stillDurationMillis(millis: Long): MediaItemBuilder = stillDuration(millis.milliseconds)

    /** Keeps a photo until the viewer goes on, as an endless [MediaItem.stillDuration] does. */
    public fun stillForever(): MediaItemBuilder = stillDuration(Duration.INFINITE)

    /** See [MediaItem.viewerRules]. */
    public fun viewerRules(rules: ViewerRules): MediaItemBuilder = apply {
        viewerRules = rules
    }

    /** See [MediaItem.loudness]. */
    public fun loudness(measured: MeasuredLoudness?): MediaItemBuilder = apply {
        loudness = measured
    }

    /** See [MediaItem.mirrors]. */
    public fun mirrors(mirrors: List<MediaMirror>): MediaItemBuilder = apply {
        this.mirrors = mirrors.toList()
    }

    /** See [MediaItem.isLive]. */
    public fun live(live: Boolean?): MediaItemBuilder = apply {
        isLive = live
    }

    /** See [MediaItem.chaptersUri]. */
    public fun chaptersUri(address: String?): MediaItemBuilder = apply {
        chaptersUri = address
    }

    /** See [MediaItem.parts]. */
    public fun parts(parts: List<MediaPart>): MediaItemBuilder = apply {
        this.parts = parts.toList()
    }

    /** The item these settings describe, checked as its constructor checks it. */
    @OptIn(KitePlayerLowLevelApi::class)
    @Throws(IllegalArgumentException::class)
    public fun build(): MediaItem = MediaItem(
        uri = uri,
        headers = headers.toMap(),
        externalSubtitles = externalSubtitles.toList(),
        videoFilter = videoFilter,
        startPosition = startPosition,
        io = io,
        formatHint = formatHint,
        openOptions = openOptions.toMap(),
        demux = demux,
        title = title,
        artist = artist,
        album = album,
        audioFilter = audioFilter,
        audioContent = audioContent,
        clip = clip,
        growth = growth,
        thumbnails = thumbnails,
        runsIntoNext = runsIntoNext,
        externalAudio = externalAudio.toList(),
        linkedFiles = linkedFiles.toList(),
        interstitials = interstitials.toList(),
        thumbnailsFromVideo = thumbnailsFromVideo,
        replayGainDb = replayGainDb,
        drm = drm,
        id = id,
        extras = extras.toMap(),
        cover = cover,
        chapters = chapters.toList(),
        keepsFileChapters = keepsFileChapters,
        stillDuration = stillDuration,
        viewerRules = viewerRules,
        loudness = loudness,
        mirrors = mirrors,
        isLive = isLive,
        chaptersUri = chaptersUri,
        parts = parts,
    )
}

/**
 * Builds a [MediaItem] for [uri]. An empty block builds exactly `MediaItem(uri)`.
 *
 * ```kotlin
 * val item = mediaItem("https://cdn.example/movie.mkv") {
 *     header("Authorization", "Bearer $token")
 *     startPosition(90.seconds)
 *     probe(ProbeDepth.Thorough)
 * }
 * ```
 */
@Throws(IllegalArgumentException::class)
public fun mediaItem(uri: String, block: MediaItemBuilder.() -> Unit = {}): MediaItem =
    MediaItemBuilder(uri).apply(block).build()
