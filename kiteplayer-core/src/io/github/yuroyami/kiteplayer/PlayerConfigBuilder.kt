package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioResamplerFactory
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Keeps a block of one config builder from setting the fields of the builder around it. */
@DslMarker
public annotation class PlayerConfigDsl

/**
 * Builds a [PlayerConfig] in a block, so a nested setting does not need its type named.
 *
 * ```kotlin
 * val config = PlayerConfig {
 *     hdrPolicy = HdrPolicy.ToneMap
 *     subtitles { preferredLanguages = listOf("ja") }
 *     audio { replayGain = ReplayGainMode.Track }
 * }
 * ```
 *
 * Every field starts at the default of [PlayerConfig], and the classes it holds check their values
 * when the block ends, exactly as their constructors do.
 */
@Throws(IllegalArgumentException::class)
public fun PlayerConfig(build: PlayerConfigBuilder.() -> Unit): PlayerConfig =
    PlayerConfigBuilder(PlayerConfig()).apply(build).build()

/**
 * The fields of a [PlayerConfig], set in a `PlayerConfig { }` block. Each one is the field of that name.
 *
 * Java, which has no such block, makes one directly and calls [build] (#394). Every builder here
 * works the same way, starting from the defaults or from the config it is given:
 *
 * ```java
 * PlayerConfigBuilder builder = new PlayerConfigBuilder();
 * builder.setVideoEnabled(false);
 * PlayerConfig config = builder.build();
 * ```
 */
@PlayerConfigDsl
public class PlayerConfigBuilder(from: PlayerConfig = PlayerConfig()) {
    /** See [PlayerConfig.renderQuality]. */
    public var renderQuality: RenderQuality = from.renderQuality

    /** See [PlayerConfig.syncMode]. */
    public var syncMode: SyncMode = from.syncMode

    /** See [PlayerConfig.hardwareDecode]. */
    public var hardwareDecode: HwdecPolicy = from.hardwareDecode

    /** See [PlayerConfig.frameDrop]. */
    public var frameDrop: FrameDropPolicy = from.frameDrop

    /** See [PlayerConfig.buffer], and [buffer] for the block form. */
    public var buffer: BufferPolicy = from.buffer

    /** See [PlayerConfig.audio], and [audio] for the block form. */
    public var audio: AudioConfig = from.audio

    /** See [PlayerConfig.subtitles], and [subtitles] for the block form. */
    public var subtitles: SubtitleConfig = from.subtitles

    /** See [PlayerConfig.progressInterval]. */
    public var progressInterval: Duration = from.progressInterval

    /** [PlayerConfig.progressInterval] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var progressIntervalMillis: Long
        get() = progressInterval.inWholeMilliseconds
        set(value) { progressInterval = value.milliseconds }

    /** See [PlayerConfig.statsInterval]. */
    public var statsInterval: Duration = from.statsInterval

    /** [PlayerConfig.statsInterval] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var statsIntervalMillis: Long
        get() = statsInterval.inWholeMilliseconds
        set(value) { statsInterval = value.milliseconds }

    /** See [PlayerConfig.frameEvents]. */
    public var frameEvents: Boolean = from.frameEvents

    /** See [PlayerConfig.backends]. */
    public var backends: Backends = from.backends

    /** See [PlayerConfig.network], and [network] for the block form. */
    public var network: NetworkConfig = from.network

    /** See [PlayerConfig.videoEnabled]. */
    public var videoEnabled: Boolean = from.videoEnabled

    /** See [PlayerConfig.deinterlace]. */
    public var deinterlace: DeinterlacePolicy = from.deinterlace

    /** See [PlayerConfig.queue], and [queue] for the block form. */
    public var queue: QueueConfig = from.queue

    /** See [PlayerConfig.hdrPolicy]. */
    public var hdrPolicy: HdrPolicy = from.hdrPolicy

    /** See [PlayerConfig.externalClock]. */
    public var externalClock: ExternalClockPolicy = from.externalClock

    /** See [PlayerConfig.keyframeChoice]. */
    public var keyframeChoice: KeyframeChoice = from.keyframeChoice

    /** See [PlayerConfig.flashGuard]. */
    public var flashGuard: FlashGuard = from.flashGuard

    /** See [PlayerConfig.interstitials]. */
    public var interstitials: Boolean = from.interstitials

    /** See [PlayerConfig.maxBitrate]. */
    public var maxBitrate: Long? = from.maxBitrate

    /** See [PlayerConfig.maxVideoHeight]. */
    public var maxVideoHeight: Int? = from.maxVideoHeight

    /** See [PlayerConfig.decoderTuning]. */
    public var decoderTuning: DecoderTuning = from.decoderTuning

    /** See [PlayerConfig.interstitialWait]. */
    public var interstitialWait: Duration = from.interstitialWait

    /** [PlayerConfig.interstitialWait] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var interstitialWaitMillis: Long
        get() = interstitialWait.inWholeMilliseconds
        set(value) { interstitialWait = value.milliseconds }

    /** See [PlayerConfig.stillDuration]. */
    public var stillDuration: Duration = from.stillDuration

    /** [PlayerConfig.stillDuration] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var stillDurationMillis: Long
        get() = stillDuration.inWholeMilliseconds
        set(value) { stillDuration = value.milliseconds }

    /** See [PlayerConfig.itemResolver]. */
    public var itemResolver: MediaItemResolver? = from.itemResolver

    /** See [PlayerConfig.variantPolicy]. */
    public var variantPolicy: VariantPolicy? = from.variantPolicy

    /** See [PlayerConfig.resumeRewind]. */
    public var resumeRewind: List<ResumeRewind> = from.resumeRewind

    /** See [PlayerConfig.viewerCheck]. */
    public var viewerCheck: ViewerCheck? = from.viewerCheck

    /** See [PlayerConfig.watchHistory]. */
    public var watchHistory: WatchHistory? = from.watchHistory

    /** See [PlayerConfig.meteredLimits]. */
    public var meteredLimits: MeteredLimits? = from.meteredLimits

    /** See [PlayerConfig.startQuality]. */
    public var startQuality: StartQuality? = from.startQuality

    /** See [PlayerConfig.videoCodecOrder]. */
    public var videoCodecOrder: List<String>? = from.videoCodecOrder

    /** See [PlayerConfig.savesMemory]. */
    public var savesMemory: Boolean = from.savesMemory

    /** Changes [audio] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun audio(build: AudioConfigBuilder.() -> Unit) {
        audio = AudioConfigBuilder(audio).apply(build).build()
    }

    /** Changes [subtitles] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun subtitles(build: SubtitleConfigBuilder.() -> Unit) {
        subtitles = SubtitleConfigBuilder(subtitles).apply(build).build()
    }

    /** Changes [network] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun network(build: NetworkConfigBuilder.() -> Unit) {
        network = NetworkConfigBuilder(network).apply(build).build()
    }

    /** Changes [buffer] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun buffer(build: BufferPolicyBuilder.() -> Unit) {
        buffer = BufferPolicyBuilder(buffer).apply(build).build()
    }

    /** Changes [queue] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun queue(build: QueueConfigBuilder.() -> Unit) {
        queue = QueueConfigBuilder(queue).apply(build).build()
    }

    /** The [PlayerConfig] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): PlayerConfig = PlayerConfig(
        renderQuality = renderQuality,
        syncMode = syncMode,
        hardwareDecode = hardwareDecode,
        frameDrop = frameDrop,
        buffer = buffer,
        audio = audio,
        subtitles = subtitles,
        progressInterval = progressInterval,
        statsInterval = statsInterval,
        frameEvents = frameEvents,
        backends = backends,
        network = network,
        videoEnabled = videoEnabled,
        deinterlace = deinterlace,
        queue = queue,
        hdrPolicy = hdrPolicy,
        externalClock = externalClock,
        keyframeChoice = keyframeChoice,
        flashGuard = flashGuard,
        interstitials = interstitials,
        maxBitrate = maxBitrate,
        maxVideoHeight = maxVideoHeight,
        decoderTuning = decoderTuning,
        interstitialWait = interstitialWait,
        stillDuration = stillDuration,
        itemResolver = itemResolver,
        variantPolicy = variantPolicy,
        resumeRewind = resumeRewind,
        viewerCheck = viewerCheck,
        watchHistory = watchHistory,
        meteredLimits = meteredLimits,
        startQuality = startQuality,
        videoCodecOrder = videoCodecOrder,
        savesMemory = savesMemory,
    )
}

/** The fields of an [AudioConfig], set in an `audio { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class AudioConfigBuilder(from: AudioConfig = AudioConfig()) {
    /** See [AudioConfig.preferredLanguages]. */
    public var preferredLanguages: List<String> = from.preferredLanguages

    /** See [AudioConfig.preservePitch]. */
    public var preservePitch: Boolean = from.preservePitch

    /** See [AudioConfig.downmix]. */
    public var downmix: DownmixConfig = from.downmix

    /** See [AudioConfig.volumeCeiling]. */
    public var volumeCeiling: Float = from.volumeCeiling

    /** See [AudioConfig.equalizer]. */
    public var equalizer: EqualizerSettings = from.equalizer

    /** See [AudioConfig.replayGain]. */
    public var replayGain: ReplayGainMode = from.replayGain

    /** See [AudioConfig.replayGainPreampDb]. */
    public var replayGainPreampDb: Float = from.replayGainPreampDb

    /** See [AudioConfig.replayGainFallbackDb]. */
    public var replayGainFallbackDb: Float = from.replayGainFallbackDb

    /** See [AudioConfig.resampler]. */
    public var resampler: AudioResamplerFactory? = from.resampler

    /** See [AudioConfig.upmix]. */
    public var upmix: UpmixMode = from.upmix

    /** See [AudioConfig.matchOutputChannels]. */
    public var matchOutputChannels: Boolean = from.matchOutputChannels

    /** See [AudioConfig.outputMode]. */
    public var outputMode: AudioOutputMode = from.outputMode

    /** See [AudioConfig.binauralDownmix]. */
    public var binauralDownmix: Boolean = from.binauralDownmix

    /** See [AudioConfig.passthrough]. */
    public var passthrough: PassthroughConfig = from.passthrough

    /** See [AudioConfig.purpose]. */
    public var purpose: AudioPurpose = from.purpose

    /** See [AudioConfig.fades]. */
    public var fades: AudioFades = from.fades

    /** See [AudioConfig.dolbyCompression]. */
    public var dolbyCompression: Float = from.dolbyCompression

    /** The [AudioConfig] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): AudioConfig = AudioConfig(
        preferredLanguages = preferredLanguages,
        preservePitch = preservePitch,
        downmix = downmix,
        volumeCeiling = volumeCeiling,
        equalizer = equalizer,
        replayGain = replayGain,
        replayGainPreampDb = replayGainPreampDb,
        replayGainFallbackDb = replayGainFallbackDb,
        resampler = resampler,
        upmix = upmix,
        matchOutputChannels = matchOutputChannels,
        outputMode = outputMode,
        binauralDownmix = binauralDownmix,
        passthrough = passthrough,
        purpose = purpose,
        fades = fades,
        dolbyCompression = dolbyCompression,
    )
}

/** The fields of a [SubtitleConfig], set in a `subtitles { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class SubtitleConfigBuilder(from: SubtitleConfig = SubtitleConfig()) {
    /** See [SubtitleConfig.preferredLanguages]. */
    public var preferredLanguages: List<String> = from.preferredLanguages

    /** See [SubtitleConfig.autoSelectForced]. */
    public var autoSelectForced: Boolean = from.autoSelectForced

    /** See [SubtitleConfig.autoSelect]. */
    public var autoSelect: Boolean = from.autoSelect

    /** See [SubtitleConfig.delay]. */
    public var delay: Duration = from.delay

    /** [SubtitleConfig.delay] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var delayMillis: Long
        get() = delay.inWholeMilliseconds
        set(value) { delay = value.milliseconds }

    /** See [SubtitleConfig.fontScale]. */
    public var fontScale: Float = from.fontScale

    /** See [SubtitleConfig.style]. */
    public var style: SubtitleStyleOverride? = from.style

    /** See [SubtitleConfig.typesetting]. */
    public var typesetting: Boolean = from.typesetting

    /** See [SubtitleConfig.fonts]. */
    public var fonts: List<SubtitleFont> = from.fonts

    /** See [SubtitleConfig.assColorMatching]. */
    public var assColorMatching: Boolean = from.assColorMatching

    /** See [SubtitleConfig.hearingImpairedNotes]. */
    public var hearingImpairedNotes: HearingImpairedNotes = from.hearingImpairedNotes

    /** See [SubtitleConfig.fallbackEncoding]. */
    public var fallbackEncoding: String? = from.fallbackEncoding

    /** See [SubtitleConfig.withMatchingAudio]. */
    public var withMatchingAudio: MatchingAudioSubtitles = from.withMatchingAudio

    /** See [SubtitleConfig.forcedPicturesOnly]. */
    public var forcedPicturesOnly: Boolean = from.forcedPicturesOnly

    /** See [SubtitleConfig.forcedPicturesWhenOff]. */
    public var forcedPicturesWhenOff: Boolean = from.forcedPicturesWhenOff

    /** See [SubtitleConfig.secondaryLanguages]. */
    public var secondaryLanguages: List<String> = from.secondaryLanguages

    /** See [SubtitleConfig.secondaryPlacement]. */
    public var secondaryPlacement: SecondarySubtitlePlacement = from.secondaryPlacement

    /** See [SubtitleConfig.reduceMotion]. */
    public var reduceMotion: Boolean? = from.reduceMotion

    /** The [SubtitleConfig] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): SubtitleConfig = SubtitleConfig(
        preferredLanguages = preferredLanguages,
        autoSelectForced = autoSelectForced,
        autoSelect = autoSelect,
        delay = delay,
        fontScale = fontScale,
        style = style,
        typesetting = typesetting,
        fonts = fonts,
        assColorMatching = assColorMatching,
        hearingImpairedNotes = hearingImpairedNotes,
        fallbackEncoding = fallbackEncoding,
        withMatchingAudio = withMatchingAudio,
        forcedPicturesOnly = forcedPicturesOnly,
        forcedPicturesWhenOff = forcedPicturesWhenOff,
        secondaryLanguages = secondaryLanguages,
        secondaryPlacement = secondaryPlacement,
        reduceMotion = reduceMotion,
    )
}

/** The fields of a [NetworkConfig], set in a `network { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class NetworkConfigBuilder(from: NetworkConfig = NetworkConfig()) {
    /** See [NetworkConfig.ioResolver]. */
    public var ioResolver: MediaIoResolver? = from.ioResolver

    /** See [NetworkConfig.ioCache], and [ioCache] for the block form. */
    public var ioCache: IoCachePolicy = from.ioCache

    /** See [NetworkConfig.autoResolve]. */
    public var autoResolve: Boolean = from.autoResolve

    /** See [NetworkConfig.recovery]. */
    public var recovery: NetworkRecovery? = from.recovery

    /** See [NetworkConfig.segmentStore]. */
    public var segmentStore: SegmentStore? = from.segmentStore

    /** See [NetworkConfig.proxy]. */
    public var proxy: NetworkProxy? = from.proxy

    /** See [NetworkConfig.downloadStore]. */
    public var downloadStore: SegmentStore? = from.downloadStore

    /** See [NetworkConfig.offline]. */
    public var offline: Boolean = from.offline

    /** See [NetworkConfig.retryOpenFor]. */
    public var retryOpenFor: Duration = from.retryOpenFor

    /** [NetworkConfig.retryOpenFor] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var retryOpenForMillis: Long
        get() = retryOpenFor.inWholeMilliseconds
        set(value) { retryOpenFor = value.milliseconds }

    /** See [NetworkConfig.cmcd]. */
    public var cmcd: CmcdConfig? = from.cmcd

    /** Changes [ioCache] field by field. */
    @Throws(IllegalArgumentException::class)
    public fun ioCache(build: IoCachePolicyBuilder.() -> Unit) {
        ioCache = IoCachePolicyBuilder(ioCache).apply(build).build()
    }

    /** The [NetworkConfig] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): NetworkConfig = NetworkConfig(
        ioResolver = ioResolver,
        ioCache = ioCache,
        autoResolve = autoResolve,
        recovery = recovery,
        segmentStore = segmentStore,
        proxy = proxy,
        downloadStore = downloadStore,
        offline = offline,
        retryOpenFor = retryOpenFor,
        cmcd = cmcd,
    )
}

/** The fields of an [IoCachePolicy], set in an `ioCache { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class IoCachePolicyBuilder(from: IoCachePolicy = IoCachePolicy()) {
    /** See [IoCachePolicy.enabled]. */
    public var enabled: Boolean = from.enabled

    /** See [IoCachePolicy.readChunkBytes]. */
    public var readChunkBytes: Int = from.readChunkBytes

    /** See [IoCachePolicy.backWindowBytes]. */
    public var backWindowBytes: Long = from.backWindowBytes

    /** See [IoCachePolicy.forwardWindowBytes]. */
    public var forwardWindowBytes: Long = from.forwardWindowBytes

    /** See [IoCachePolicy.wholeFileBytes]. */
    public var wholeFileBytes: Long = from.wholeFileBytes

    /** The [IoCachePolicy] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): IoCachePolicy = IoCachePolicy(
        enabled = enabled,
        readChunkBytes = readChunkBytes,
        backWindowBytes = backWindowBytes,
        forwardWindowBytes = forwardWindowBytes,
        wholeFileBytes = wholeFileBytes,
    )
}

/** The fields of a [BufferPolicy], set in a `buffer { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class BufferPolicyBuilder(from: BufferPolicy = BufferPolicy()) {
    /** See [BufferPolicy.readyDuration]. */
    public var readyDuration: Duration = from.readyDuration

    /** [BufferPolicy.readyDuration] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var readyDurationMillis: Long
        get() = readyDuration.inWholeMilliseconds
        set(value) { readyDuration = value.milliseconds }

    /** See [BufferPolicy.readyPackets]. */
    public var readyPackets: Int = from.readyPackets

    /** See [BufferPolicy.softTarget]. */
    public var softTarget: Duration = from.softTarget

    /** [BufferPolicy.softTarget] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var softTargetMillis: Long
        get() = softTarget.inWholeMilliseconds
        set(value) { softTarget = value.milliseconds }

    /** See [BufferPolicy.totalBytes]. */
    public var totalBytes: Long = from.totalBytes

    /** See [BufferPolicy.totalDuration]. */
    public var totalDuration: Duration = from.totalDuration

    /** [BufferPolicy.totalDuration] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var totalDurationMillis: Long
        get() = totalDuration.inWholeMilliseconds
        set(value) { totalDuration = value.milliseconds }

    /** See [BufferPolicy.videoFrameQueue]. */
    public var videoFrameQueue: Int = from.videoFrameQueue

    /** See [BufferPolicy.stallTimeout]. */
    public var stallTimeout: Duration = from.stallTimeout

    /** [BufferPolicy.stallTimeout] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var stallTimeoutMillis: Long
        get() = stallTimeout.inWholeMilliseconds
        set(value) { stallTimeout = value.milliseconds }

    /** See [BufferPolicy.liveDelay]. */
    public var liveDelay: Duration? = from.liveDelay

    /** [BufferPolicy.liveDelay] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var liveDelayMillis: Long?
        get() = liveDelay?.inWholeMilliseconds
        set(value) { liveDelay = value?.milliseconds }

    /** See [BufferPolicy.decoderTimeout]. */
    public var decoderTimeout: Duration = from.decoderTimeout

    /** [BufferPolicy.decoderTimeout] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var decoderTimeoutMillis: Long
        get() = decoderTimeout.inWholeMilliseconds
        set(value) { decoderTimeout = value.milliseconds }

    /** The [BufferPolicy] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): BufferPolicy = BufferPolicy(
        readyDuration = readyDuration,
        readyPackets = readyPackets,
        softTarget = softTarget,
        totalBytes = totalBytes,
        totalDuration = totalDuration,
        videoFrameQueue = videoFrameQueue,
        stallTimeout = stallTimeout,
        liveDelay = liveDelay,
        decoderTimeout = decoderTimeout,
    )
}

/** The fields of a [QueueConfig], set in a `queue { }` block. Each one is the field of that name. */
@PlayerConfigDsl
public class QueueConfigBuilder(from: QueueConfig = QueueConfig()) {
    /** See [QueueConfig.preloadNext]. */
    public var preloadNext: Duration = from.preloadNext

    /** [QueueConfig.preloadNext] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var preloadNextMillis: Long
        get() = preloadNext.inWholeMilliseconds
        set(value) { preloadNext = value.milliseconds }

    /** See [QueueConfig.gapless]. */
    public var gapless: Boolean = from.gapless

    /** See [QueueConfig.reshuffleEachLap]. */
    public var reshuffleEachLap: Boolean = from.reshuffleEachLap

    /** See [QueueConfig.onItemFailure]. */
    public var onItemFailure: QueueItemFailure = from.onItemFailure

    /** See [QueueConfig.crossfade]. */
    public var crossfade: Duration = from.crossfade

    /** [QueueConfig.crossfade] in milliseconds. For Java, which cannot write a [Duration] (#1241). */
    public var crossfadeMillis: Long
        get() = crossfade.inWholeMilliseconds
        set(value) { crossfade = value.milliseconds }

    /** See [QueueConfig.shuffleRule]. */
    public var shuffleRule: ShuffleRule = from.shuffleRule

    /** See [QueueConfig.keepTrackChoice]. */
    public var keepTrackChoice: Boolean = from.keepTrackChoice

    /** See [QueueConfig.gaplessAcrossFormats]. */
    public var gaplessAcrossFormats: Boolean = from.gaplessAcrossFormats

    /** The [QueueConfig] these fields describe, checked as its constructor checks it. */
    @Throws(IllegalArgumentException::class)
    public fun build(): QueueConfig = QueueConfig(
        preloadNext = preloadNext,
        gapless = gapless,
        reshuffleEachLap = reshuffleEachLap,
        onItemFailure = onItemFailure,
        crossfade = crossfade,
        shuffleRule = shuffleRule,
        keepTrackChoice = keepTrackChoice,
        gaplessAcrossFormats = gaplessAcrossFormats,
    )
}
