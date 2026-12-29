package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.EqualizerProfile
import io.github.yuroyami.kiteplayer.internal.GAIN_MAX
import io.github.yuroyami.kiteplayer.internal.SubtitleEncodings
import io.github.yuroyami.kiteplayer.spi.AudioResamplerFactory
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Everything that is decided when the player is created.
 *
 * Config is immutable and passed once. Anything genuinely changeable while playing is a method on
 * [KitePlayer] instead. This removes a whole class of bug that libmpv has and documents: an option
 * set after initialisation that is silently ignored.
 *
 * The engine's session core reads these values: the sync mode, the frame drop policy, every buffering
 * threshold, the audio language preference, the two publication intervals, and the backends. A member
 * that some setup does not read says so in its own documentation, with a pointer to where it is
 * decided instead.
 */
public class PlayerConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * How much work renderers spend on the picture beyond decoding it correctly.
     *
     * Off by default, which is the plain decoded picture exactly. Change it live with
     * [KitePlayer.setRenderQuality]; this is only the value a fresh player starts at.
     */
    public val renderQuality: RenderQuality = RenderQuality.Off,

    public val syncMode: SyncMode = SyncMode.Auto,
    /**
     * What to do about hardware decoding.
     *
     * Passed to every video decoder factory. A backend may select a platform decoder, fall back to
     * software when policy permits, or refuse the stream when hardware is required. The decoder's
     * current path is reported separately by [PlaybackStats.hardwareDecode].
     */
    public val hardwareDecode: HwdecPolicy = HwdecPolicy.Auto,
    public val frameDrop: FrameDropPolicy = FrameDropPolicy.LateOnly,
    public val buffer: BufferPolicy = BufferPolicy(),
    public val audio: AudioConfig = AudioConfig(),
    /**
     * Subtitle selection, timing and styling. The session core reads the language preferences and
     * the forced-track rule when it picks a track, applies [SubtitleConfig.delay] when it times
     * cues, and passes [SubtitleConfig.fontScale] to the platform rasterizer.
     */
    public val subtitles: SubtitleConfig = SubtitleConfig(),
    /** How often [KitePlayer.progress] is sampled while playing. */
    public val progressInterval: Duration = 200.milliseconds,
    /** How often [KitePlayer.stats] is sampled. */
    public val statsInterval: Duration = 1.seconds,
    /**
     * Emit [PlayerEvent.FramePresented] per frame. Off by default: sixty events a second is a cost
     * nobody should pay unasked. Every renderer of KitePlayer reports its frames, and
     * [PlayerEvent.FramePresented.exact] says whether the platform told the moment or the renderer
     * did, as it handed the picture over (#1423).
     */
    public val frameEvents: Boolean = false,
    /** The backends to build the pipeline from. Replace them for a test or a new platform. */
    public val backends: Backends = Backends(),
    /**
     * Network byte supply and the engine's byte cache. The resolver
     * turns URIs into [MediaIoResolver]-supplied readers at open; the cache wraps every
     * [MediaIo]-fed open with a forward window and a RAM seek-back window.
     */
    public val network: NetworkConfig = NetworkConfig(),
    /**
     * False opens media with video decoding parked: audio plays, no video frame is decoded.
     *
     * Where the stream allows, no video is downloaded either (#595): an HLS or DASH stream whose
     * sound is a download of its own leaves its picture out of the reads, and one whose variants
     * carry the sound with the picture moves to its cheapest variant while the picture is off. A
     * file is read as it is, since its sound and picture come in the same reads.
     *
     * For an application that knows from the start it is only playing sound. Change it while
     * playing with [KitePlayer.setVideoEnabled], which parks and resumes in place without
     * reopening anything.
     */
    public val videoEnabled: Boolean = true,
    /**
     * Whether interlaced video is deinterlaced. See [DeinterlacePolicy]. A deinterlaced stream
     * decodes in software, like any stream with a video filter.
     */
    public val deinterlace: DeinterlacePolicy = DeinterlacePolicy.Auto,
    /** How a queue moves from one item to the next, including the gapless handoff. See [QueueConfig]. */
    public val queue: QueueConfig = QueueConfig(),
    /**
     * How HDR video reaches the screen. Change it live with [KitePlayer.setHdrPolicy]; this is only
     * the value a fresh player starts at.
     */
    public val hdrPolicy: HdrPolicy = HdrPolicy.Auto,
    /** How playback follows a clock set with [KitePlayer.setExternalClock]. See [ExternalClock]. */
    public val externalClock: ExternalClockPolicy = ExternalClockPolicy(),
    /**
     * Which keyframe a [SeekMode.Keyframe] seek lands on. Change it live with
     * [KitePlayer.setKeyframeChoice]; this is only the value a fresh player starts at.
     */
    public val keyframeChoice: KeyframeChoice = KeyframeChoice.Before,
    /**
     * Whether flashing video is dimmed (#500). Change it live with [KitePlayer.setFlashGuard]; this
     * is only the value a fresh player starts at.
     */
    public val flashGuard: FlashGuard = FlashGuard.FollowSystem,
    /**
     * Whether interstitials play: those an HLS stream announces (#1010) and those of
     * [MediaItem.interstitials] (#1296). True plays each asset in its
     * place, as `docs/interstitials.md` describes. False plays the main content straight through,
     * and the interstitial's date range is only reported, in [KitePlayer.timedEvents].
     */
    public val interstitials: Boolean = true,
    /**
     * The highest bitrate, in bits per second, of the variant the player chooses from an adaptive
     * stream, for every item, or null for no limit. An item that sets [DemuxPolicy.maxBitrate] too
     * keeps the stricter one. Change it live with [KitePlayer.setVariantLimits]; this is only the
     * value a fresh player starts at (#1175).
     */
    public val maxBitrate: Long? = null,
    /** The tallest picture, in pixels, of the variant the player chooses. As [maxBitrate], beside [DemuxPolicy.maxVideoHeight]. */
    public val maxVideoHeight: Int? = null,
    /**
     * How the backend opens its video decoders, for every item (#1266). [PlaybackProfile.applyTo] sets
     * it. A backend with settings of its own, such as the constructor of `KiteFFmpegMediaBackend`,
     * adds these to them, and these win.
     */
    public val decoderTuning: DecoderTuning = DecoderTuning(),
    /**
     * How long an asset of an interstitial may keep the viewer waiting (#1877). It counts once for the first
     * picture or sound of the asset, from the asset's place in the item, and once for all waits in the
     * middle of the asset together. An asset that takes longer ends with [InterstitialEnd.Failed], and
     * the next asset or the item plays. [Duration.INFINITE] waits as long as for an item.
     */
    public val interstitialWait: Duration = 5.seconds,
    /**
     * How long a photo in the queue stays on the screen when its [MediaItem.stillDuration] does not
     * say (#1662). [Duration.INFINITE] keeps each one until the viewer goes on.
     */
    public val stillDuration: Duration = 5.seconds,
    /**
     * Looks up where each item plays from, just before it opens, for addresses that live only for
     * minutes (#1573). Null, the default, opens each item as it is. See [MediaItemResolver].
     */
    public val itemResolver: MediaItemResolver? = null,
    /**
     * Chooses the quality of an adaptive stream in place of the player's own rule (#1579). Null, the default,
     * leaves it to the player. See [VariantPolicy].
     */
    public val variantPolicy: VariantPolicy? = null,
    /**
     * How far playback goes back by itself when it plays on after a long pause (#1809), for a listener who no longer
     * knows the last sentence. Empty, the default, goes on at the exact place. [ResumeRewind.Speech] has steps for a
     * podcast. The step with the longest [ResumeRewind.after] that the pause reached counts.
     *
     * Every pause counts: the viewer's, one that the system made for a call or a pulled headset, that of a
     * [SleepTimer], and the time since a [PlayerMemento] was made. Playback never goes back past the start of the
     * item, past the place of the last seek, or over an ad break that would play again. A live stream, a source that cannot seek, a
     * recording and a player that follows an [ExternalClock] go on where they were.
     */
    public val resumeRewind: List<ResumeRewind> = emptyList(),
    /**
     * Asks after hours or items without an act of the viewer whether somebody still watches, and pauses when nobody
     * answers (#1790). Null, the default, never asks. See [ViewerCheck].
     */
    public val viewerCheck: ViewerCheck? = null,
    /**
     * Notes where each item was stopped, and opens it there the next time (#1683). Null, the default, notes nothing, because
     * the list says what a person watched. See [WatchHistory].
     */
    public val watchHistory: WatchHistory? = null,
    /**
     * Holds back quality, read-ahead and the preload of the next item on a network that costs by the amount (#1541).
     * Null, the default, treats every network alike. See [MeteredLimits].
     */
    public val meteredLimits: MeteredLimits? = null,
    /**
     * The quality an adaptive stream from a server starts in, by what the network carries (#1694). Null starts with the best
     * quality within the limits, at the price of a wait on a slow network. See [StartQuality].
     */
    public val startQuality: StartQuality? = StartQuality(),
    /**
     * Which picture codec to take where a stream has the same size in more than one, the best first, such as
     * `listOf("hevc", "avc")` (#1695). The names are `vvc`, `av1`, `hevc`, `vp9`, `avc` and `vp8`. Only a codec that the device
     * decodes in hardware counts, and one that the list does not name comes last. Null, the default, takes the newest one.
     * An empty list leaves the codec out of the choice, so the highest bitrate wins, and so does [HwdecPolicy.Off].
     */
    public val videoCodecOrder: List<String>? = null,
    /**
     * Whether the player follows the memory of the device (#1696). When Android or iOS warns that memory runs out, it does what
     * [KitePlayer.releaseMemory] does. On a device with about 2 GB of memory or less it also holds less than the defaults of
     * [BufferPolicy.totalBytes] and [IoCachePolicy]: 12 MiB of packets, a window of 8 MiB, and files of up to 24 MiB as a whole.
     * A value of your own that is not the default stays as it is. False turns both off.
     */
    public val savesMemory: Boolean = true,
) {
    init {
        videoCodecOrder?.forEach { name ->
            require(io.github.yuroyami.kiteplayer.internal.videoCodecFamily(name) != null) { "videoCodecOrder names $name, which is no picture codec it knows" }
        }
        checkVariantLimits(maxBitrate, maxVideoHeight)
        // Validated at construction, before a player exists to be wedged by it: a nonpositive
        // interval is a hot publication loop, and each nested policy carries its own checks.
        require(progressInterval > Duration.ZERO) { "progressInterval must be positive, was $progressInterval" }
        require(statsInterval > Duration.ZERO) { "statsInterval must be positive, was $statsInterval" }
        require(interstitialWait > Duration.ZERO) { "interstitialWait must be positive, was $interstitialWait" }
        require(stillDuration > Duration.ZERO) { "stillDuration must be positive, was $stillDuration" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerConfig) return false
        return renderQuality == other.renderQuality &&
            syncMode == other.syncMode &&
            hardwareDecode == other.hardwareDecode &&
            frameDrop == other.frameDrop &&
            buffer == other.buffer &&
            audio == other.audio &&
            subtitles == other.subtitles &&
            progressInterval == other.progressInterval &&
            statsInterval == other.statsInterval &&
            frameEvents == other.frameEvents &&
            backends == other.backends &&
            network == other.network &&
            videoEnabled == other.videoEnabled &&
            deinterlace == other.deinterlace &&
            queue == other.queue &&
            hdrPolicy == other.hdrPolicy &&
            externalClock == other.externalClock &&
            keyframeChoice == other.keyframeChoice &&
            flashGuard == other.flashGuard &&
            interstitials == other.interstitials &&
            maxBitrate == other.maxBitrate &&
            maxVideoHeight == other.maxVideoHeight &&
            decoderTuning == other.decoderTuning &&
            interstitialWait == other.interstitialWait &&
            stillDuration == other.stillDuration &&
            itemResolver == other.itemResolver &&
            variantPolicy == other.variantPolicy &&
            resumeRewind == other.resumeRewind &&
            viewerCheck == other.viewerCheck &&
            watchHistory == other.watchHistory &&
            meteredLimits == other.meteredLimits &&
            startQuality == other.startQuality &&
            videoCodecOrder == other.videoCodecOrder &&
            savesMemory == other.savesMemory
    }

    override fun hashCode(): Int {
        var result = renderQuality.hashCode()
        result = 31 * result + syncMode.hashCode()
        result = 31 * result + hardwareDecode.hashCode()
        result = 31 * result + frameDrop.hashCode()
        result = 31 * result + buffer.hashCode()
        result = 31 * result + audio.hashCode()
        result = 31 * result + subtitles.hashCode()
        result = 31 * result + progressInterval.hashCode()
        result = 31 * result + statsInterval.hashCode()
        result = 31 * result + frameEvents.hashCode()
        result = 31 * result + backends.hashCode()
        result = 31 * result + network.hashCode()
        result = 31 * result + videoEnabled.hashCode()
        result = 31 * result + deinterlace.hashCode()
        result = 31 * result + queue.hashCode()
        result = 31 * result + hdrPolicy.hashCode()
        result = 31 * result + externalClock.hashCode()
        result = 31 * result + keyframeChoice.hashCode()
        result = 31 * result + flashGuard.hashCode()
        result = 31 * result + interstitials.hashCode()
        result = 31 * result + maxBitrate.hashCode()
        result = 31 * result + maxVideoHeight.hashCode()
        result = 31 * result + decoderTuning.hashCode()
        result = 31 * result + interstitialWait.hashCode()
        result = 31 * result + stillDuration.hashCode()
        result = 31 * result + itemResolver.hashCode()
        result = 31 * result + variantPolicy.hashCode()
        result = 31 * result + resumeRewind.hashCode()
        result = 31 * result + viewerCheck.hashCode()
        result = 31 * result + watchHistory.hashCode()
        result = 31 * result + meteredLimits.hashCode()
        result = 31 * result + startQuality.hashCode()
        result = 31 * result + videoCodecOrder.hashCode()
        result = 31 * result + savesMemory.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerConfig(renderQuality=$renderQuality, syncMode=$syncMode, " +
            "hardwareDecode=$hardwareDecode, frameDrop=$frameDrop, buffer=$buffer, audio=$audio, " +
            "subtitles=$subtitles, progressInterval=$progressInterval, statsInterval=$statsInterval, " +
            "frameEvents=$frameEvents, backends=$backends, network=$network, " +
            "videoEnabled=$videoEnabled, deinterlace=$deinterlace, queue=$queue, " +
            "hdrPolicy=$hdrPolicy, externalClock=$externalClock, keyframeChoice=$keyframeChoice, " +
            "flashGuard=$flashGuard, interstitials=$interstitials, " +
            "maxBitrate=$maxBitrate, maxVideoHeight=$maxVideoHeight, " +
            "decoderTuning=$decoderTuning, interstitialWait=$interstitialWait, stillDuration=$stillDuration, itemResolver=$itemResolver, " +
            "variantPolicy=$variantPolicy, resumeRewind=$resumeRewind, viewerCheck=$viewerCheck, watchHistory=$watchHistory, " +
            "meteredLimits=$meteredLimits, startQuality=$startQuality, videoCodecOrder=$videoCodecOrder, savesMemory=$savesMemory)"

    /** The constructor from before [interstitials], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        renderQuality: RenderQuality = RenderQuality.Off,
        syncMode: SyncMode = SyncMode.Auto,
        hardwareDecode: HwdecPolicy = HwdecPolicy.Auto,
        frameDrop: FrameDropPolicy = FrameDropPolicy.LateOnly,
        buffer: BufferPolicy = BufferPolicy(),
        audio: AudioConfig = AudioConfig(),
        subtitles: SubtitleConfig = SubtitleConfig(),
        progressInterval: Duration = 200.milliseconds,
        statsInterval: Duration = 1.seconds,
        frameEvents: Boolean = false,
        backends: Backends = Backends(),
        network: NetworkConfig = NetworkConfig(),
        videoEnabled: Boolean = true,
        deinterlace: DeinterlacePolicy = DeinterlacePolicy.Auto,
        queue: QueueConfig = QueueConfig(),
        hdrPolicy: HdrPolicy = HdrPolicy.Auto,
        externalClock: ExternalClockPolicy = ExternalClockPolicy(),
        keyframeChoice: KeyframeChoice = KeyframeChoice.Before,
        flashGuard: FlashGuard = FlashGuard.FollowSystem,
    ) : this(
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
        interstitials = true,
    )

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        renderQuality: RenderQuality = this.renderQuality,
        syncMode: SyncMode = this.syncMode,
        hardwareDecode: HwdecPolicy = this.hardwareDecode,
        frameDrop: FrameDropPolicy = this.frameDrop,
        buffer: BufferPolicy = this.buffer,
        audio: AudioConfig = this.audio,
        subtitles: SubtitleConfig = this.subtitles,
        progressInterval: Duration = this.progressInterval,
        statsInterval: Duration = this.statsInterval,
        frameEvents: Boolean = this.frameEvents,
        backends: Backends = this.backends,
        network: NetworkConfig = this.network,
        videoEnabled: Boolean = this.videoEnabled,
        deinterlace: DeinterlacePolicy = this.deinterlace,
        queue: QueueConfig = this.queue,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        externalClock: ExternalClockPolicy = this.externalClock,
        keyframeChoice: KeyframeChoice = this.keyframeChoice,
        flashGuard: FlashGuard = this.flashGuard,
        interstitials: Boolean = this.interstitials,
        maxBitrate: Long? = this.maxBitrate,
        maxVideoHeight: Int? = this.maxVideoHeight,
        decoderTuning: DecoderTuning = this.decoderTuning,
        interstitialWait: Duration = this.interstitialWait,
        stillDuration: Duration = this.stillDuration,
        itemResolver: MediaItemResolver? = this.itemResolver,
        variantPolicy: VariantPolicy? = this.variantPolicy,
        resumeRewind: List<ResumeRewind> = this.resumeRewind,
        viewerCheck: ViewerCheck? = this.viewerCheck,
        watchHistory: WatchHistory? = this.watchHistory,
        meteredLimits: MeteredLimits? = this.meteredLimits,
        startQuality: StartQuality? = this.startQuality,
        videoCodecOrder: List<String>? = this.videoCodecOrder,
        savesMemory: Boolean = this.savesMemory,
    ): PlayerConfig = PlayerConfig(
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

    /** The copy from before [interstitials], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        renderQuality: RenderQuality = this.renderQuality,
        syncMode: SyncMode = this.syncMode,
        hardwareDecode: HwdecPolicy = this.hardwareDecode,
        frameDrop: FrameDropPolicy = this.frameDrop,
        buffer: BufferPolicy = this.buffer,
        audio: AudioConfig = this.audio,
        subtitles: SubtitleConfig = this.subtitles,
        progressInterval: Duration = this.progressInterval,
        statsInterval: Duration = this.statsInterval,
        frameEvents: Boolean = this.frameEvents,
        backends: Backends = this.backends,
        network: NetworkConfig = this.network,
        videoEnabled: Boolean = this.videoEnabled,
        deinterlace: DeinterlacePolicy = this.deinterlace,
        queue: QueueConfig = this.queue,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        externalClock: ExternalClockPolicy = this.externalClock,
        keyframeChoice: KeyframeChoice = this.keyframeChoice,
        flashGuard: FlashGuard = this.flashGuard,
    ): PlayerConfig = PlayerConfig(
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

/**
 * Whether to decode on a hardware device, and what to do when one is not available.
 *
 * A backend applies this policy when it creates a video decoder. The policy controls whether hardware
 * may be tried and whether a software fallback is legal; [PlaybackStats.hardwareDecode] reports what
 * the decoder is actually using after open and after any runtime fallback.
 */
public sealed class HwdecPolicy {
    /** Try hardware, fall back to software with a warning. The right default. */
    public data object Auto : HwdecPolicy()

    /** Never use hardware decoding. */
    public data object Off : HwdecPolicy()

    /**
     * Fail to open rather than fall back to software. For an application that must not decode 4K
     * on a phone's CPU under any circumstances.
     *
     * A backend that cannot open an eligible hardware decoder refuses the stream rather than silently
     * opening its software decoder. Runtime decoder failures are likewise not demoted to software.
     */
    public data object Require : HwdecPolicy()

    /**
     * Only these kinds, tried in this order.
     *
     * A backend tries only kinds it supports and preserves this order. Kinds belonging to another
     * platform are skipped rather than treated as permission to call that platform's APIs.
     *
     * As with [Require], a decoder that fails during playback is not replaced by a software one: the
     * item fails with [PlaybackError.DecoderFailed]. Only [Auto] goes on in software.
     */
    public data class Prefer(val order: List<HwdecKind>) : HwdecPolicy()
}

/**
 * How media bytes arrive over a network, and how the engine caches them.
 */
public class NetworkConfig(
    /**
     * Consulted at open for a [MediaItem] with no [MediaItem.io]. An explicit resolver takes
     * precedence over automatic providers, even when it returns null to select the backend.
     * With null, [autoResolve] controls whether installed providers may supply a reader.
     */
    public val ioResolver: MediaIoResolver? = null,
    /** The engine-owned byte cache every [MediaIo]-fed open gets. */
    public val ioCache: IoCachePolicy = IoCachePolicy(),
    /**
     * Consult installed optional transport providers when [ioResolver] and [MediaItem.io] are
     * absent. Adding kiteplayer-network supplies HTTP/HTTPS without configuring a resolver.
     * False preserves the backend's URI handling. Explicit readers and resolvers still apply.
     */
    public val autoResolve: Boolean = true,
    /**
     * Waiting for the network after an item that had opened fails for it, and opening the item
     * again where it was, or at the live edge, once the network is back (#461). Null, the default,
     * fails at once as before. `docs/cancellation-and-bounded-waits.md` has the whole rule.
     */
    public val recovery: NetworkRecovery? = null,
    /**
     * Where the automatic transport keeps the media and initialization segments of finished HLS
     * and DASH presentations, and plain files such as one MP4 film (#1580), between player lifetimes (#547). Null, the default, keeps nothing. An
     * explicit [ioResolver] does not read this field and takes its store itself.
     * `docs/segment-cache.md` has the whole rule.
     */
    public val segmentStore: SegmentStore? = null,
    /**
     * The HTTP or SOCKS5 proxy that every network request goes through (#703), or null, the default, to
     * connect directly. With a proxy set, an item that the proxy cannot carry fails with
     * [PlaybackError.ConfigurationInvalid] rather than connect past it. [NetworkProxy] has the rule.
     * An item's own [MediaItem.io] and an explicit [ioResolver] are the app's own, and the player
     * does not route them.
     */
    public val proxy: NetworkProxy? = null,
    /**
     * Where `KiteDownloads.download` put the renditions an app downloaded for offline playback
     * (#680), or null, the default, for none. The automatic transport answers from it before the
     * network and before [segmentStore], and a player can use both at once. Unlike [segmentStore]
     * it never evicts. With an explicit [ioResolver] a downloaded item plays from here too, and your
     * resolver brings only what is not stored (#1529). Leave this null when your resolver reads its own store.
     */
    public val downloadStore: SegmentStore? = null,
    /**
     * Make no network request at all (#680). The automatic transport answers every playlist,
     * manifest, segment and key from [downloadStore], and anything that is not there fails the item
     * with [PlaybackError.NotDownloaded]. So does every item of another network address, a share in
     * the home network over `smb` or `nfs` included. Your own [ioResolver] and `MediaItem.io` still
     * open what they like, but for an item that [downloadStore] holds, which plays from there alone. False, the default, uses the network as before.
     */
    public val offline: Boolean = false,
    /**
     * How long the open of an item or a subtitle file goes on while the server answers that it is busy:
     * with 408, 429 or any 5xx status but 501 and 505, or with a connection that it drops before the answer
     * (#1801). Each
     * wait is a little longer, and at least as long as `Retry-After` asks. The item then fails with the
     * last answer. [Duration.ZERO] fails at the first one. An unknown host, a closed port and an answer
     * such as 404 fail at once either way. An explicit [ioResolver] does not read this field:
     * `KtorMediaIoResolver` takes the time from its `HttpReaderPolicy`.
     */
    public val retryOpenFor: Duration = 15.seconds,
    /**
     * Sends Common Media Client Data, CTA-5004, with each request of the network module, so that a delivery network sees how
     * playback goes (#1578). Null, the default, sends nothing. An item with an [MediaItem.io] of its own, and an explicit
     * [ioResolver] other than `KtorMediaIoResolver`, make their own requests, which carry none. See [CmcdConfig].
     */
    public val cmcd: CmcdConfig? = null,
) {
    init {
        require(retryOpenFor >= Duration.ZERO) { "retryOpenFor must not be negative, was $retryOpenFor" }
    }

    /** [retryOpenFor] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val retryOpenForMillis: Long get() = retryOpenFor.inWholeMilliseconds

    /** The constructor from before [proxy], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        ioResolver: MediaIoResolver? = null,
        ioCache: IoCachePolicy = IoCachePolicy(),
        autoResolve: Boolean = true,
        recovery: NetworkRecovery? = null,
        segmentStore: SegmentStore? = null,
    ) : this(ioResolver, ioCache, autoResolve, recovery, segmentStore, proxy = null)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NetworkConfig) return false
        return ioResolver == other.ioResolver &&
            ioCache == other.ioCache &&
            autoResolve == other.autoResolve &&
            recovery == other.recovery &&
            segmentStore == other.segmentStore &&
            proxy == other.proxy &&
            downloadStore == other.downloadStore &&
            offline == other.offline &&
            retryOpenFor == other.retryOpenFor &&
            cmcd == other.cmcd
    }

    override fun hashCode(): Int {
        var result = ioResolver.hashCode()
        result = 31 * result + ioCache.hashCode()
        result = 31 * result + autoResolve.hashCode()
        result = 31 * result + recovery.hashCode()
        result = 31 * result + segmentStore.hashCode()
        result = 31 * result + proxy.hashCode()
        result = 31 * result + downloadStore.hashCode()
        result = 31 * result + offline.hashCode()
        result = 31 * result + retryOpenFor.hashCode()
        result = 31 * result + cmcd.hashCode()
        return result
    }

    override fun toString(): String =
        "NetworkConfig(ioResolver=$ioResolver, ioCache=$ioCache, autoResolve=$autoResolve, " +
            "recovery=$recovery, segmentStore=$segmentStore, proxy=$proxy, downloadStore=$downloadStore, " +
            "offline=$offline, retryOpenFor=$retryOpenFor, cmcd=$cmcd)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        ioResolver: MediaIoResolver? = this.ioResolver,
        ioCache: IoCachePolicy = this.ioCache,
        autoResolve: Boolean = this.autoResolve,
        recovery: NetworkRecovery? = this.recovery,
        segmentStore: SegmentStore? = this.segmentStore,
        proxy: NetworkProxy? = this.proxy,
        downloadStore: SegmentStore? = this.downloadStore,
        offline: Boolean = this.offline,
        retryOpenFor: Duration = this.retryOpenFor,
        cmcd: CmcdConfig? = this.cmcd,
    ): NetworkConfig = NetworkConfig(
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

    /** The copy from before [proxy], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        ioResolver: MediaIoResolver? = this.ioResolver,
        ioCache: IoCachePolicy = this.ioCache,
        autoResolve: Boolean = this.autoResolve,
        recovery: NetworkRecovery? = this.recovery,
        segmentStore: SegmentStore? = this.segmentStore,
    ): NetworkConfig = copy(
        ioResolver = ioResolver,
        ioCache = ioCache,
        autoResolve = autoResolve,
        recovery = recovery,
        segmentStore = segmentStore,
        proxy = proxy,
    )
}

/**
 * How the player gets an item back after the network failed it (#461): it waits, says so with
 * [PlayerSnapshot.reconnecting], and opens the item again at its position, or at the live edge for
 * a stream that cannot seek, then plays on if it was playing. See [NetworkConfig.recovery].
 */
public class NetworkRecovery @Throws(IllegalArgumentException::class) constructor(
    /**
     * How long the player keeps trying, from the failure on, before it fails with the error that
     * started the wait. [Duration.INFINITE] never gives up.
     */
    public val maxWait: Duration = 5.minutes,
    /**
     * Where the player learns that the device has a network again, to try at once rather than on
     * its timer. Null takes the one an installed provider gives for the platform, which the network
     * module does, or none, and then the timer alone tries.
     */
    public val status: NetworkStatus? = null,
) {
    init {
        require(maxWait.isPositive()) { "maxWait must be positive, was $maxWait" }
    }

    /** [maxWait] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val maxWaitMillis: Long get() = maxWait.inWholeMilliseconds

    public companion object {
        /** A recovery that keeps trying for [maxWaitMillis] milliseconds. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(maxWaitMillis: Long, status: NetworkStatus? = null): NetworkRecovery =
            NetworkRecovery(maxWaitMillis.milliseconds, status)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NetworkRecovery) return false
        return maxWait == other.maxWait &&
            status == other.status
    }

    override fun hashCode(): Int {
        var result = maxWait.hashCode()
        result = 31 * result + status.hashCode()
        return result
    }

    override fun toString(): String =
        "NetworkRecovery(maxWait=$maxWait, status=$status)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        maxWait: Duration = this.maxWait,
        status: NetworkStatus? = this.status,
    ): NetworkRecovery = NetworkRecovery(
        maxWait = maxWait,
        status = status,
    )
}

/** Whether the device has a network, as the platform tells it (#461). See [NetworkRecovery.status]. */
public fun interface NetworkStatus {
    /**
     * Calls [onChange] with whether the device has a network now, and again at each change, until
     * the handle closes. [onChange] may be called from any thread.
     */
    public fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable

    /**
     * Whether the network now costs by the amount, or the system asks to save data on it, or null, the default, when
     * this status cannot tell (#1541). The player asks every two seconds while [PlayerConfig.meteredLimits] is set and an item is
     * open, from any thread, so it must be quick.
     */
    public fun isMetered(): Boolean? = null
}

/**
 * The byte cache: one contiguous RAM window over an [MediaIo]'s bytes. Reads pull
 * [readChunkBytes] at a time and append to the window; a seek that lands inside the window is
 * served from RAM without touching the source, which is what makes a small seek-back free on a
 * network stream. The window keeps at least [backWindowBytes] behind the cursor before anything
 * is evicted, and [forwardWindowBytes] in total; [Progress.bufferedRanges] reports the window,
 * time-mapped.
 */
public class IoCachePolicy @Throws(IllegalArgumentException::class) constructor(
    public val enabled: Boolean = true,
    /**
     * How much one upstream read asks for, and the size of each block of the window. A source
     * answers at most this much a read and often less: a network reader answers about 8 KiB a
     * read whatever it is asked. The window fills whole blocks from those answers, so it allocates
     * about what it keeps. Bigger means fewer round trips only for a source that answers in full.
     */
    public val readChunkBytes: Int = 256 * 1024,
    /** How many bytes behind the cursor stay in RAM, at least, for free backward seeks. */
    public val backWindowBytes: Long = 8L * 1024 * 1024,
    /**
     * The whole window's byte budget, back window included. It is separate from the packet budget
     * of [BufferPolicy.totalBytes], which can reach twice its value, and adds to it: size one
     * player's memory from both.
     */
    public val forwardWindowBytes: Long = 32L * 1024 * 1024,
    /**
     * How large a file may be to be kept in memory as a whole when its server can send it only from the start (#1800).
     * The viewer can then seek in it, and an MP4 with its index at the end opens. These bytes take the place of the
     * window. A larger file plays from its start with no seeking. Zero keeps no file. See [MediaIo.isForwardOnlyFile].
     */
    public val wholeFileBytes: Long = 64L * 1024 * 1024,
) {
    /** The constructor from before [wholeFileBytes], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        enabled: Boolean = true,
        readChunkBytes: Int = 256 * 1024,
        backWindowBytes: Long = 8L * 1024 * 1024,
        forwardWindowBytes: Long = 32L * 1024 * 1024,
    ) : this(enabled, readChunkBytes, backWindowBytes, forwardWindowBytes, wholeFileBytes = 64L * 1024 * 1024)

    init {
        require(wholeFileBytes >= 0) { "wholeFileBytes must not be negative, was $wholeFileBytes" }
        require(readChunkBytes > 0) { "readChunkBytes must be positive, was $readChunkBytes" }
        require(backWindowBytes >= 0) { "backWindowBytes must not be negative, was $backWindowBytes" }
        require(forwardWindowBytes > backWindowBytes) {
            "forwardWindowBytes ($forwardWindowBytes) must exceed backWindowBytes ($backWindowBytes)"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IoCachePolicy) return false
        return enabled == other.enabled &&
            readChunkBytes == other.readChunkBytes &&
            backWindowBytes == other.backWindowBytes &&
            forwardWindowBytes == other.forwardWindowBytes &&
            wholeFileBytes == other.wholeFileBytes
    }

    override fun hashCode(): Int {
        var result = enabled.hashCode()
        result = 31 * result + readChunkBytes.hashCode()
        result = 31 * result + backWindowBytes.hashCode()
        result = 31 * result + forwardWindowBytes.hashCode()
        result = 31 * result + wholeFileBytes.hashCode()
        return result
    }

    override fun toString(): String =
        "IoCachePolicy(enabled=$enabled, readChunkBytes=$readChunkBytes, " +
            "backWindowBytes=$backWindowBytes, forwardWindowBytes=$forwardWindowBytes, wholeFileBytes=$wholeFileBytes)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        enabled: Boolean = this.enabled,
        readChunkBytes: Int = this.readChunkBytes,
        backWindowBytes: Long = this.backWindowBytes,
        forwardWindowBytes: Long = this.forwardWindowBytes,
        wholeFileBytes: Long = this.wholeFileBytes,
    ): IoCachePolicy = IoCachePolicy(
        enabled = enabled,
        readChunkBytes = readChunkBytes,
        backWindowBytes = backWindowBytes,
        forwardWindowBytes = forwardWindowBytes,
        wholeFileBytes = wholeFileBytes,
    )

    /** The copy from before [wholeFileBytes], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        enabled: Boolean = this.enabled,
        readChunkBytes: Int = this.readChunkBytes,
        backWindowBytes: Long = this.backWindowBytes,
        forwardWindowBytes: Long = this.forwardWindowBytes,
    ): IoCachePolicy = copy(enabled, readChunkBytes, backWindowBytes, forwardWindowBytes, wholeFileBytes)
}

/**
 * How much to read ahead, when to declare that playback can start, and how long to wait for a
 * source that stopped answering.
 *
 * The read-ahead defaults come from the values ffplay and mpv converged on after a decade of bug
 * reports. Do not retune them without evidence from real content.
 */
public class BufferPolicy @Throws(IllegalArgumentException::class) constructor(
    /**
     * A stream is ready when it has this much buffered, or this many packets, or has ended.
     *
     * Behind a live sender this is also the delay the player holds: it waits for this much at the
     * start and after every resume, and lets the delay grow to this plus half a second before it
     * catches up to this plus a tenth. [liveDelay] replaces it there when set (#809), and
     * [DemuxPolicy.lowLatency] does not lower it.
     */
    public val readyDuration: Duration = 1.seconds,
    public val readyPackets: Int = 25,
    /** Per-stream soft target. Exceeding it only marks the stream as well buffered. */
    public val softTarget: Duration = 5.seconds,
    /**
     * The demux worker stalls when the total across all streams reaches either of these. One
     * exception reads past them: while a selected stream is held under readiness and has an empty
     * queue, and it gave a packet within the last 10 seconds of media read, the interleaving relief
     * reads on up to twice [totalBytes], so a file whose streams are interleaved far apart keeps
     * playing (#570). The packets of one player can therefore reach
     * twice this. A reader-fed open also keeps its byte cache, [IoCachePolicy.forwardWindowBytes],
     * on top: with the defaults one network open can hold about 96 MiB in all, and less on a
     * device with little memory (see [PlayerConfig.savesMemory]).
     */
    public val totalBytes: Long = 32L * 1024 * 1024,
    public val totalDuration: Duration = 30.seconds,
    /** Decoded video frames held ahead of the one on screen. Bounded by the hardware pool. */
    public val videoFrameQueue: Int = 4,
    /**
     * How long a read may wait without progress before the session ends with
     * [PlaybackError.SourceStalled]. [Duration.INFINITE] waits for ever.
     *
     * The count runs only while the engine waits for the source: a packet read, an open that
     * reads through a [MediaIo], or the read of an external subtitle file. A packet from the source
     * or bytes from the reader start it again, so a slow source that still delivers never stalls.
     * An item that the backend reads with its own protocols, such as rtsp, udp, rtmp, tcp, and
     * http without `kiteplayer-network`, gets this time as those protocols' read timeout in the
     * FFmpeg backend, and udp and rtp one second more (#863). A timeout in `MediaItem.openOptions`
     * still wins, and [Duration.INFINITE] sets none. The open of such an item is bounded by that
     * timeout alone, and a silent sender fails it with [PlaybackError.SourceStalled]. On the loopback, at 2 and at 20 seconds, a sender of each of these schemes
     * that went silent ended the session with [PlaybackError.SourceStalled] within 0.15 seconds
     * of this time. A silent TCP sender failed a read after one timeout, not two. The automatic
     * HTTP reader of `kiteplayer-network` waits at most 10 seconds, and at most this time, for each
     * answer, and reconnects until one more wait past this time, so its session stalls too.
     * An external subtitle file that stalls is skipped with a warning instead. Ending a read needs
     * a source that can interrupt; the FFmpeg backend can.
     *
     * The player in a Web Worker reads with synchronous requests, whose time limit covers a whole
     * request rather than a silence. There each request is sized to what the measured link
     * delivers in half of this time and given this time plus twice its own, and a request that
     * still runs out is asked once more at a quarter of its size before the read stalls.
     */
    public val stallTimeout: Duration = 30.seconds,
    /**
     * The delay the player holds behind a live sender (#809), or null, the default, to hold
     * [readyDuration]. A stream of a real-time source is ready when it has this much buffered, at
     * the start and after every resume, and [readyPackets] does not end that wait. The player lets
     * the delay grow to this plus half a second before it catches up to this plus a tenth.
     * [PlaybackProfile.LowLatency] sets 200 ms. A delay the read-ahead cannot hold, by [totalBytes]
     * or [totalDuration], starts once the read-ahead is full. A live playlist does not use it yet.
     */
    public val liveDelay: Duration? = null,
    /**
     * How long the video decoder may take no packet and give no picture, with none waiting to be
     * shown, before the player takes it as broken (#1147). A hardware decoder then gives way to the
     * software one, once for each item and as after an error it reports itself; with none to give
     * way to, the item fails with [PlaybackError.DecoderFailed]. A slow decoder is not broken, so
     * keep this above what one picture takes. The sound decoder has the same limit (#1275).
     * [Duration.INFINITE] waits for ever.
     */
    public val decoderTimeout: Duration = 5.seconds,
) {
    /** The constructor from before [liveDelay], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        readyDuration: Duration = 1.seconds,
        readyPackets: Int = 25,
        softTarget: Duration = 5.seconds,
        totalBytes: Long = 32L * 1024 * 1024,
        totalDuration: Duration = 30.seconds,
        videoFrameQueue: Int = 4,
        stallTimeout: Duration = 30.seconds,
    ) : this(
        readyDuration, readyPackets, softTarget, totalBytes, totalDuration, videoFrameQueue, stallTimeout,
        liveDelay = null,
    )

    init {
        // A budget of zero or less never admits a packet and wedges the demuxer before the first
        // read; an empty frame queue can never present. Refused here, before any native resource
        // is acquired.
        require(readyDuration >= Duration.ZERO) { "readyDuration must not be negative, was $readyDuration" }
        require(readyPackets > 0) { "readyPackets must be positive, was $readyPackets" }
        require(softTarget > Duration.ZERO) { "softTarget must be positive, was $softTarget" }
        require(totalBytes > 0) { "totalBytes must be positive, was $totalBytes" }
        require(totalDuration > Duration.ZERO) { "totalDuration must be positive, was $totalDuration" }
        // Two, not one: timing a frame needs the NEXT frame's timestamp, which is FrameQueue's
        // own bound. One slot passed here and crashed the first open instead.
        require(videoFrameQueue >= 2) { "videoFrameQueue must hold at least two frames, was $videoFrameQueue" }
        // Zero would end every session on its first read.
        require(stallTimeout > Duration.ZERO) { "stallTimeout must be positive, was $stallTimeout" }
        require(liveDelay == null || liveDelay >= Duration.ZERO) { "liveDelay must not be negative, was $liveDelay" }
        require(decoderTimeout > Duration.ZERO) { "decoderTimeout must be positive, was $decoderTimeout" }
    }

    /** [readyDuration] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val readyDurationMillis: Long get() = readyDuration.inWholeMilliseconds

    /** [softTarget] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val softTargetMillis: Long get() = softTarget.inWholeMilliseconds

    /** [totalDuration] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val totalDurationMillis: Long get() = totalDuration.inWholeMilliseconds

    /** [stallTimeout] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val stallTimeoutMillis: Long get() = stallTimeout.inWholeMilliseconds

    /** [liveDelay] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val liveDelayMillis: Long? get() = liveDelay?.inWholeMilliseconds

    /** [decoderTimeout] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val decoderTimeoutMillis: Long get() = decoderTimeout.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BufferPolicy) return false
        return readyDuration == other.readyDuration &&
            readyPackets == other.readyPackets &&
            softTarget == other.softTarget &&
            totalBytes == other.totalBytes &&
            totalDuration == other.totalDuration &&
            videoFrameQueue == other.videoFrameQueue &&
            stallTimeout == other.stallTimeout &&
            liveDelay == other.liveDelay &&
            decoderTimeout == other.decoderTimeout
    }

    override fun hashCode(): Int {
        var result = readyDuration.hashCode()
        result = 31 * result + readyPackets.hashCode()
        result = 31 * result + softTarget.hashCode()
        result = 31 * result + totalBytes.hashCode()
        result = 31 * result + totalDuration.hashCode()
        result = 31 * result + videoFrameQueue.hashCode()
        result = 31 * result + stallTimeout.hashCode()
        result = 31 * result + liveDelay.hashCode()
        result = 31 * result + decoderTimeout.hashCode()
        return result
    }

    override fun toString(): String =
        "BufferPolicy(readyDuration=$readyDuration, readyPackets=$readyPackets, " +
            "softTarget=$softTarget, totalBytes=$totalBytes, totalDuration=$totalDuration, " +
            "videoFrameQueue=$videoFrameQueue, stallTimeout=$stallTimeout, liveDelay=$liveDelay, " +
            "decoderTimeout=$decoderTimeout)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        readyDuration: Duration = this.readyDuration,
        readyPackets: Int = this.readyPackets,
        softTarget: Duration = this.softTarget,
        totalBytes: Long = this.totalBytes,
        totalDuration: Duration = this.totalDuration,
        videoFrameQueue: Int = this.videoFrameQueue,
        stallTimeout: Duration = this.stallTimeout,
        liveDelay: Duration? = this.liveDelay,
        decoderTimeout: Duration = this.decoderTimeout,
    ): BufferPolicy = BufferPolicy(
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

    /** The copy from before [liveDelay], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        readyDuration: Duration = this.readyDuration,
        readyPackets: Int = this.readyPackets,
        softTarget: Duration = this.softTarget,
        totalBytes: Long = this.totalBytes,
        totalDuration: Duration = this.totalDuration,
        videoFrameQueue: Int = this.videoFrameQueue,
        stallTimeout: Duration = this.stallTimeout,
    ): BufferPolicy = copy(
        readyDuration = readyDuration,
        readyPackets = readyPackets,
        softTarget = softTarget,
        totalBytes = totalBytes,
        totalDuration = totalDuration,
        videoFrameQueue = videoFrameQueue,
        stallTimeout = stallTimeout,
        liveDelay = liveDelay,
    )
}

/**
 * How the player moves from one queue item to the next. See `docs/gapless-queue.md`.
 *
 * With the defaults the next item opens in the background five seconds before the current one
 * ends, and its sound follows the last sample of the current item on the same audio device, with
 * no silence between them. A repeat of the current item follows its own end the same way (#467).
 * [PlaybackWarning.GaplessFallback] says when an item opened the old way.
 */
public class QueueConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * Open and prime the next item this long before the current one ends, for the gapless
     * handoff. Zero turns preloading off, and with it the handoff.
     */
    public val preloadNext: Duration = 5.seconds,
    /**
     * Hand the audio device from one item to the next without stopping it. Needs [preloadNext]
     * above zero. False keeps the old path for every item and preloads nothing: the device stops
     * at the end of an item, and the next item opens from scratch.
     */
    public val gapless: Boolean = true,
    /**
     * With shuffle and [LoopMode.All] on, draw a fresh order each time the queue comes round
     * instead of playing the first order again on every lap (#488). The new lap never starts with
     * the item that ended the last one, and it comes from the shuffle's own random source, so a
     * seeded shuffle stays reproducible. False keeps one order for every lap.
     */
    public val reshuffleEachLap: Boolean = false,
    /**
     * What the queue does when an item cannot be opened, such as a moved file, an address that
     * answers 404 or a format this build cannot decode (#487). [QueueItemFailure.Stop] keeps the
     * player in [PlaybackStatus.Failed] on that item, for an application that handles the error
     * itself. [QueueItemFailure.Skip] moves on, as mpv does: see there.
     */
    public val onItemFailure: QueueItemFailure = QueueItemFailure.Stop,
    /**
     * How long the end of one queue item and the start of the next sound together, the first
     * fading out while the second fades in, each on an equal power curve (#434). Zero, the default,
     * keeps the gapless join, sample after sample. At most [MAX_CROSSFADE].
     *
     * It applies between two items with no picture, cover art aside, whose first item does not
     * [MediaItem.runsIntoNext], and only when the next item is ready in time. Items of another rate or
     * channel count are converted to the output that plays, which takes the next item's own format at the
     * next pause or seek (#1878). An output in [AudioOutputMode.BitPerfect] keeps the hard cut there. Every other join stays gapless. The next item
     * becomes the current one at the end of the fade, when the last sample of the item before it is
     * heard, so its position then reads the fade's length into it. `docs/gapless-queue.md` has the
     * whole rule.
     */
    public val crossfade: Duration = Duration.ZERO,
    /**
     * Makes the order of a shuffled queue (#1724): plain chance by default, or [ShuffleRule.SpreadArtists], which
     * keeps the songs of one artist apart, or a rule of your own.
     */
    public val shuffleRule: ShuffleRule = ShuffleRule.Chance,
    /**
     * Keep what the viewer chose with [KitePlayer.selectTrack] for the items that follow: the language of the
     * sound, the language of the subtitles, or no subtitles at all (#1727). See [KeptTracks]. It holds for
     * every later item of this player, one that [KitePlayer.open] opens too. False, the default, starts each
     * item with the preferred languages, and switching it off forgets what was kept.
     */
    public val keepTrackChoice: Boolean = false,
    /**
     * Let an item of another sample rate or channel count follow the current one without a gap too (#1878).
     * Its sound is converted to the output that plays, which takes the item's own format at the next pause
     * or seek. False, the default, opens a new output in the right format, with a short silence between the
     * two. A [crossfade] needs no such setting, and an output in [AudioOutputMode.BitPerfect] or
     * [AudioOutputMode.Passthrough] always opens anew.
     */
    public val gaplessAcrossFormats: Boolean = false,
) {
    init {
        require(!preloadNext.isNegative() && preloadNext.isFinite()) {
            "preloadNext must be zero or a finite positive duration, was $preloadNext"
        }
        require(!crossfade.isNegative() && crossfade <= MAX_CROSSFADE) {
            "crossfade must be between zero and $MAX_CROSSFADE, was $crossfade"
        }
    }

    public companion object {
        /** The longest [crossfade]. */
        public val MAX_CROSSFADE: Duration = 30.seconds
    }

    /** The constructor from before [shuffleRule], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        preloadNext: Duration = 5.seconds,
        gapless: Boolean = true,
        reshuffleEachLap: Boolean = false,
        onItemFailure: QueueItemFailure = QueueItemFailure.Stop,
        crossfade: Duration = Duration.ZERO,
    ) : this(preloadNext, gapless, reshuffleEachLap, onItemFailure, crossfade, ShuffleRule.Chance)

    /** [crossfade] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val crossfadeMillis: Long get() = crossfade.inWholeMilliseconds

    /** [preloadNext] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val preloadNextMillis: Long get() = preloadNext.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QueueConfig) return false
        return preloadNext == other.preloadNext &&
            gapless == other.gapless &&
            reshuffleEachLap == other.reshuffleEachLap &&
            onItemFailure == other.onItemFailure &&
            crossfade == other.crossfade &&
            shuffleRule == other.shuffleRule &&
            keepTrackChoice == other.keepTrackChoice &&
            gaplessAcrossFormats == other.gaplessAcrossFormats
    }

    override fun hashCode(): Int {
        var result = preloadNext.hashCode()
        result = 31 * result + gapless.hashCode()
        result = 31 * result + reshuffleEachLap.hashCode()
        result = 31 * result + onItemFailure.hashCode()
        result = 31 * result + crossfade.hashCode()
        result = 31 * result + shuffleRule.hashCode()
        result = 31 * result + keepTrackChoice.hashCode()
        result = 31 * result + gaplessAcrossFormats.hashCode()
        return result
    }

    override fun toString(): String =
        "QueueConfig(preloadNext=$preloadNext, gapless=$gapless, " +
            "reshuffleEachLap=$reshuffleEachLap, onItemFailure=$onItemFailure, crossfade=$crossfade, shuffleRule=$shuffleRule, " +
            "keepTrackChoice=$keepTrackChoice, gaplessAcrossFormats=$gaplessAcrossFormats)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preloadNext: Duration = this.preloadNext,
        gapless: Boolean = this.gapless,
        reshuffleEachLap: Boolean = this.reshuffleEachLap,
        onItemFailure: QueueItemFailure = this.onItemFailure,
        crossfade: Duration = this.crossfade,
        shuffleRule: ShuffleRule = this.shuffleRule,
        keepTrackChoice: Boolean = this.keepTrackChoice,
        gaplessAcrossFormats: Boolean = this.gaplessAcrossFormats,
    ): QueueConfig = QueueConfig(
        preloadNext = preloadNext,
        gapless = gapless,
        reshuffleEachLap = reshuffleEachLap,
        onItemFailure = onItemFailure,
        crossfade = crossfade,
        shuffleRule = shuffleRule,
        keepTrackChoice = keepTrackChoice,
        gaplessAcrossFormats = gaplessAcrossFormats,
    )

    /** The copy from before [shuffleRule], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preloadNext: Duration = this.preloadNext,
        gapless: Boolean = this.gapless,
        reshuffleEachLap: Boolean = this.reshuffleEachLap,
        onItemFailure: QueueItemFailure = this.onItemFailure,
        crossfade: Duration = this.crossfade,
    ): QueueConfig = copy(preloadNext, gapless, reshuffleEachLap, onItemFailure, crossfade, shuffleRule)
}

/** What a queue does with an item that cannot be opened. See [QueueConfig.onItemFailure]. */
public enum class QueueItemFailure {
    /** Stay on the item, in [PlaybackStatus.Failed] with its error, as a single open does. */
    Stop,

    /**
     * Move on in the direction the queue was going: forward at the end of an item and on next,
     * back on previous. Each item passed over is reported as [PlaybackWarning.QueueItemSkipped]
     * and listed in [PlayerSnapshot.failedQueueItems] until it opens, and a queue that was playing
     * keeps playing. Every item is tried again each time the queue reaches it, so with
     * [LoopMode.All] a file that comes back plays on the next lap. The player stops in
     * [PlaybackStatus.Failed], with the last error, when the queue has nowhere left to go, or when
     * every item in it has failed in a row, so a queue of broken items does not go round for ever.
     */
    Skip,
}

/**
 * How the player handles sound: which track to pick, the pitch law, the downmix, the volume
 * ceiling, the equaliser, ReplayGain and the resampler. A fresh player starts from these values.
 *
 * [KitePlayer.setPreservePitch], [KitePlayer.setEqualizer], [KitePlayer.setReplayGain],
 * [KitePlayer.setBinauralDownmix], [KitePlayer.setOutputMode] and [KitePlayer.setAudioPurpose] change
 * theirs while it plays. The others stay for the life of the player: [preferredLanguages], [downmix], [volumeCeiling],
 * [resampler], [upmix] and [matchOutputChannels].
 */
public class AudioConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * Preferred languages, best first, as ISO 639 codes or BCP 47 tags.
     *
     * A track matches when it names the same language in any spelling: `ja` matches a track tagged
     * `jpn` or `ja-JP`, and `de` one tagged `ger` or `deu`. The first preference any track matches
     * decides. Among its tracks, one whose script and region also agree comes first, so `pt-BR`
     * prefers a `pt-BR` track and takes a `pt-PT` one over nothing.
     */
    public val preferredLanguages: List<String> = emptyList(),
    /**
     * Play at a different rate without changing pitch. True stretches the sound in time; false
     * plays it faster or slower like a tape, so pitch moves with the rate. The seed for
     * [KitePlayer.setPreservePitch], which can change it at runtime.
     */
    public val preservePitch: Boolean = true,
    /** How multichannel audio is folded down when the device has fewer speakers. */
    public val downmix: DownmixConfig = DownmixConfig(),
    /**
     * The loudest [KitePlayer.setVolume] accepts. 1 is unity and refuses any boost, which is the
     * default because amplifying without being asked to is not a player's decision to make.
     *
     * Raise it to offer a boost, up to 2. A boosted sample that stays within full scale is a plain
     * multiply, and the ring's peak limiter turns the sound down smoothly around one that would pass
     * it, which [PlaybackStats.audioLimitedFrames] counts.
     *
     * It comes after `downmix` on purpose: inserting it earlier would have moved `downmix`'s
     * position and broken every caller that passed it positionally. The same holds for every field
     * added since, which is why each new one goes at the end.
     */
    public val volumeCeiling: Float = 1f,
    /** The equaliser a fresh player starts at. Change it live with [KitePlayer.setEqualizer]. */
    public val equalizer: EqualizerSettings = EqualizerSettings.Flat,
    /**
     * Whether to honour the loudness the encoder measured, and which measurement to use.
     *
     * Off by default: a player changing the level of what it was given, unasked, is a surprise.
     * Turn it on and a quiet album stops playing quiet without the listener touching the volume.
     * The gain is clamped by the file's own peak so it can never clip. A tag without a peak, which
     * is every Opus tag, can lower the level but never raise it, and [volumeCeiling] does not widen
     * the clamp. See [ReplayGainMode].
     */
    public val replayGain: ReplayGainMode = ReplayGainMode.Off,
    /** Added to whatever the tag asked for, in dB. The usual taste knob; 0 honours the tag exactly. */
    public val replayGainPreampDb: Float = 0f,
    /** Applied when [replayGain] is on and the media carries no usable tag, in dB. */
    public val replayGainFallbackDb: Float = 0f,
    /**
     * Replaces the engine's own rate conversion, a windowed sinc written in Kotlin. Null keeps
     * that sinc. `KiteFFmpegResampler` in `kiteplayer-ffmpeg` runs FFmpeg's libswresample
     * instead. A factory that throws leaves the sinc in place; see [AudioResamplerFactory].
     */
    public val resampler: AudioResamplerFactory? = null,
    /**
     * Whether mono or stereo audio also plays from the other speakers of a surround device. Off by
     * default, because widening a mix is a matter of taste. See [UpmixMode] for the matrix.
     */
    public val upmix: UpmixMode = UpmixMode.Off,
    /**
     * Choose between two mixes of one language by the speakers that play them (#466). Off by default.
     *
     * Films often carry a language twice, as a 5.1 mix and a 2.0 mix the studio made for stereo.
     * On headphones or a phone the stereo mix is the better choice, because its dialogue level was
     * set by ear, while a fold-down of the 5.1 often leaves voices quiet under the music. When this
     * is on, the track the usual rules choose gives way to one in the same language, of the same
     * accessibility, whose channel count is closer to the output's: stereo on two speakers and 5.1
     * on six. A commentary track never takes the main mix's place. Off by default because it can
     * overrule the track a file flags as default.
     *
     * The output's channel count is what [io.github.yuroyami.kiteplayer.spi.AudioSinkFactory.outputChannelCount]
     * answers. Where it answers null, which on Android is a backend built without a `Context`,
     * nothing changes.
     */
    public val matchOutputChannels: Boolean = false,
    /**
     * The kind of output to ask the system for (#1008). [AudioOutputMode.Pcm] by default. When the
     * system refuses another mode, the player plays PCM and warns once with
     * [PlaybackWarning.AudioOutputModeRefused]. [PlayerSnapshot.audioOutput] says what it got.
     */
    public val outputMode: AudioOutputMode = AudioOutputMode.Pcm,
    /**
     * Fold surround into stereo for headphones by placing each speaker around the listener (#1013).
     * Off by default, which keeps the plain [downmix] matrix.
     *
     * When on, a source of three or more channels that names its speakers, played on two channels,
     * passes each speaker through the head-related impulse responses measured from its direction,
     * one for each ear, and sums them: 30 degrees for the front pair, 0 for the centre, 110 for the
     * surrounds of 5.1 and quad, 90 and 150 for the side and back pairs of 7.1, and 180 for a back
     * centre. A height speaker takes the direction below it. A source above 48 kHz is brought down
     * to that rate first, because the measured responses hold nothing above it. The responses are
     * those of a dummy head in the SADIE II database; `NOTICE` names it and its licence. The
     * low-frequency channel follows [DownmixConfig.includeLfe], and the dialogue level still scales
     * the centre. Meant for headphones: on speakers it colours the sound.
     *
     * It does not run when the output already places the sound itself, which
     * [AudioOutputState.spatialized] reports, so the sound is never placed twice. Nor for stereo or
     * mono sources, or a device with more than two channels.
     */
    public val binauralDownmix: Boolean = false,
    /**
     * Which compressed formats pass through to a receiver when [outputMode] is
     * [AudioOutputMode.Passthrough] (#180). Every format by default, so the mode alone turns
     * passthrough on. Ignored in every other mode.
     */
    public val passthrough: PassthroughConfig = PassthroughConfig.Everything,
    /**
     * What the sound is for: media, an alarm, a notification, a voice message, a game or spoken
     * directions (#1808). It decides the volume the sound follows on Android and the audio session on
     * iOS, as the table of [AudioPurpose] says. [KitePlayer.setAudioPurpose] changes it while the
     * player runs. [outputMode] applies to [AudioPurpose.Media] only: any other purpose plays PCM.
     */
    public val purpose: AudioPurpose = AudioPurpose.Media,
    /** How long the sound fades at a pause, a play and a seek (#1759). No fade by default. */
    public val fades: AudioFades = AudioFades.None,
    /**
     * How much of its own compression a Dolby Digital sound keeps (#1820), from 0 for none to 1 for all
     * of it, which is the default. AC-3 and E-AC-3 carry a gain for each short block that makes loud
     * scenes quieter and quiet scenes louder. 0 plays the mix as it was made, for good speakers in a quiet
     * room, and 0.5 applies half of each gain in decibels. Other formats have no such gain.
     *
     * A change on a playing item needs no seek and leaves no gap. The night mode takes the stronger gain
     * that such a stream can carry for late hours, whatever this says ([KitePlayer.setNightMode]). Sound that passes to a receiver
     * undecoded keeps its gains, because the receiver decides there.
     */
    public val dolbyCompression: Float = 1f,
) {
    /** The constructor from before [outputMode], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        preferredLanguages: List<String> = emptyList(),
        preservePitch: Boolean = true,
        downmix: DownmixConfig = DownmixConfig(),
        volumeCeiling: Float = 1f,
        equalizer: EqualizerSettings = EqualizerSettings.Flat,
        replayGain: ReplayGainMode = ReplayGainMode.Off,
        replayGainPreampDb: Float = 0f,
        replayGainFallbackDb: Float = 0f,
        resampler: AudioResamplerFactory? = null,
        upmix: UpmixMode = UpmixMode.Off,
        matchOutputChannels: Boolean = false,
    ) : this(
        preferredLanguages, preservePitch, downmix, volumeCeiling, equalizer, replayGain,
        replayGainPreampDb, replayGainFallbackDb, resampler, upmix, matchOutputChannels,
        outputMode = AudioOutputMode.Pcm,
    )

    init {
        require(volumeCeiling.isFinite() && volumeCeiling >= 1f && volumeCeiling <= GAIN_MAX) {
            "volumeCeiling must be between 1 and $GAIN_MAX, was $volumeCeiling"
        }
        require(replayGainPreampDb.isFinite() && replayGainPreampDb in -30f..30f) {
            "replayGainPreampDb must be between -30 and 30, was $replayGainPreampDb"
        }
        require(replayGainFallbackDb.isFinite() && replayGainFallbackDb in -30f..30f) {
            "replayGainFallbackDb must be between -30 and 30, was $replayGainFallbackDb"
        }
        require(dolbyCompression in 0f..1f) { "dolbyCompression must be between 0 and 1, was $dolbyCompression" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioConfig) return false
        return preferredLanguages == other.preferredLanguages &&
            preservePitch == other.preservePitch &&
            downmix == other.downmix &&
            volumeCeiling.compareTo(other.volumeCeiling) == 0 &&
            equalizer == other.equalizer &&
            replayGain == other.replayGain &&
            replayGainPreampDb.compareTo(other.replayGainPreampDb) == 0 &&
            replayGainFallbackDb.compareTo(other.replayGainFallbackDb) == 0 &&
            resampler == other.resampler &&
            upmix == other.upmix &&
            matchOutputChannels == other.matchOutputChannels &&
            outputMode == other.outputMode &&
            binauralDownmix == other.binauralDownmix &&
            passthrough == other.passthrough &&
            purpose == other.purpose &&
            fades == other.fades &&
            dolbyCompression.compareTo(other.dolbyCompression) == 0
    }

    override fun hashCode(): Int {
        var result = preferredLanguages.hashCode()
        result = 31 * result + preservePitch.hashCode()
        result = 31 * result + downmix.hashCode()
        result = 31 * result + volumeCeiling.hashCode()
        result = 31 * result + equalizer.hashCode()
        result = 31 * result + replayGain.hashCode()
        result = 31 * result + replayGainPreampDb.hashCode()
        result = 31 * result + replayGainFallbackDb.hashCode()
        result = 31 * result + resampler.hashCode()
        result = 31 * result + upmix.hashCode()
        result = 31 * result + matchOutputChannels.hashCode()
        result = 31 * result + outputMode.hashCode()
        result = 31 * result + binauralDownmix.hashCode()
        result = 31 * result + passthrough.hashCode()
        result = 31 * result + purpose.hashCode()
        result = 31 * result + fades.hashCode()
        result = 31 * result + dolbyCompression.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioConfig(preferredLanguages=$preferredLanguages, preservePitch=$preservePitch, " +
            "downmix=$downmix, volumeCeiling=$volumeCeiling, equalizer=$equalizer, " +
            "replayGain=$replayGain, replayGainPreampDb=$replayGainPreampDb, " +
            "replayGainFallbackDb=$replayGainFallbackDb, resampler=$resampler, upmix=$upmix, " +
            "matchOutputChannels=$matchOutputChannels, outputMode=$outputMode, binauralDownmix=$binauralDownmix, " +
            "passthrough=$passthrough, purpose=$purpose, fades=$fades, dolbyCompression=$dolbyCompression)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preferredLanguages: List<String> = this.preferredLanguages,
        preservePitch: Boolean = this.preservePitch,
        downmix: DownmixConfig = this.downmix,
        volumeCeiling: Float = this.volumeCeiling,
        equalizer: EqualizerSettings = this.equalizer,
        replayGain: ReplayGainMode = this.replayGain,
        replayGainPreampDb: Float = this.replayGainPreampDb,
        replayGainFallbackDb: Float = this.replayGainFallbackDb,
        resampler: AudioResamplerFactory? = this.resampler,
        upmix: UpmixMode = this.upmix,
        matchOutputChannels: Boolean = this.matchOutputChannels,
        outputMode: AudioOutputMode = this.outputMode,
        binauralDownmix: Boolean = this.binauralDownmix,
        passthrough: PassthroughConfig = this.passthrough,
        purpose: AudioPurpose = this.purpose,
        fades: AudioFades = this.fades,
        dolbyCompression: Float = this.dolbyCompression,
    ): AudioConfig = AudioConfig(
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

    /** The copy from before [outputMode], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preferredLanguages: List<String> = this.preferredLanguages,
        preservePitch: Boolean = this.preservePitch,
        downmix: DownmixConfig = this.downmix,
        volumeCeiling: Float = this.volumeCeiling,
        equalizer: EqualizerSettings = this.equalizer,
        replayGain: ReplayGainMode = this.replayGain,
        replayGainPreampDb: Float = this.replayGainPreampDb,
        replayGainFallbackDb: Float = this.replayGainFallbackDb,
        resampler: AudioResamplerFactory? = this.resampler,
        upmix: UpmixMode = this.upmix,
        matchOutputChannels: Boolean = this.matchOutputChannels,
    ): AudioConfig = copy(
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
    )
}

/**
 * A ten-band graphic equaliser, in dB per band, and any [filters] of your own after it.
 *
 * The bands are the ISO octave centres from 31 Hz to 16 kHz, the ten every hardware equaliser has
 * had since the 1970s, so a preset written for one of those means the same thing here.
 *
 * The gain at each centre is the number on its slider, whatever the neighbours are at. Many
 * equalisers let neighbouring bands add up instead, so every slider at 6 dB gives nearly 9 dB there.
 *
 * All zero is bypass, and bypass is bit-exact: the filters are skipped entirely rather than run
 * with coefficients that happen to be the identity.
 */
public class EqualizerSettings @Throws(IllegalArgumentException::class) constructor(
    /** One gain per band, in the order of [Bands]. */
    public val gainsDb: List<Float> = List(10) { 0f },
    /**
     * Applied before the bands, in dB.
     *
     * Boosting several bands can push a mix past full scale, and the usual answer is to pull
     * everything down first. Negative values are the useful ones.
     */
    public val preampDb: Float = 0f,
    /**
     * Filters with a frequency, a width and a gain of their own, after the ten bands and in this order (#1672). Up to
     * [MAX_FILTERS]. [parse] reads them from the text of a headphone profile.
     */
    public val filters: List<EqualizerFilter> = emptyList(),
) {
    /** The constructor from before [filters], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        gainsDb: List<Float> = List(10) { 0f },
        preampDb: Float = 0f,
    ) : this(gainsDb, preampDb, emptyList())

    init {
        require(filters.size <= MAX_FILTERS) { "an equaliser takes up to $MAX_FILTERS filters, got ${filters.size}" }
        require(gainsDb.size == Bands.size) { "an equaliser has ${Bands.size} bands, got ${gainsDb.size}" }
        require(gainsDb.all { it.isFinite() && it in -12f..12f }) {
            "every band gain must be finite and within -12 to 12 dB, got $gainsDb"
        }
        require(preampDb.isFinite() && preampDb in -40f..12f) {
            "the preamp must be finite and within -40 to 12 dB, was $preampDb"
        }
    }

    /** True when this changes nothing, in which case the engine skips the filters entirely. */
    public val isFlat: Boolean get() = preampDb == 0f && gainsDb.all { it == 0f } && filters.all { it.isFlat }

    /** The band layout, and the setting that changes nothing. */
    public companion object {
        /**
         * The band centres in Hz, in order.
         *
         * FIRST in this companion, and it has to be: [Flat] constructs an instance whose `init`
         * reads this list, and a companion initialises its properties in source order, so
         * declaring it second leaves the check reading null and the whole class fails to load.
         */
        public val Bands: List<Float> =
            listOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

        /** No change at all. The default. */
        public val Flat: EqualizerSettings = EqualizerSettings()

        /** How many [filters] one equaliser takes. */
        public const val MAX_FILTERS: Int = 64

        /**
         * Reads a headphone profile in the text form that Equalizer APO, AutoEq and Room EQ Wizard share (#1672):
         *
         * ```
         * Preamp: -6.3 dB
         * Filter 1: ON LSC Fc 105 Hz Gain 6.5 dB Q 0.70
         * Filter 2: ON PK Fc 125 Hz Gain -2.7 dB Q 0.55
         * ```
         *
         * It knows peaks (`PK`), shelves (`LS`, `LSC`, `HS`, `HSC`) and cuts (`HP`, `LP`), and a line `GraphicEQ:` with
         * many points, as [graphic] draws it. Notes and filters that are off are skipped.
         *
         * @throws IllegalArgumentException when [text] holds no line of a profile, or one that this equaliser has no
         *         filter for, such as a notch or a gain for one channel only. The message names the line.
         */
        @kotlin.jvm.JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun parse(text: String): EqualizerSettings = EqualizerProfile.parse(text)

        /**
         * An equaliser that draws a curve through [points], each a gain in decibels at a frequency in hertz (#1672).
         *
         * The curve is a straight line over the octaves between two points and goes on level outside of them. 31
         * filters a third of an octave apart draw it, so a turn narrower than that is rounded off. What the whole
         * curve has in common becomes [preampDb].
         *
         * @throws IllegalArgumentException when there is no point, or one with a gain of more than 40 dB either way.
         */
        @kotlin.jvm.JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun graphic(points: Map<Float, Float>): EqualizerSettings = EqualizerProfile.graphic(points)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EqualizerSettings) return false
        return gainsDb == other.gainsDb &&
            preampDb.compareTo(other.preampDb) == 0 &&
            filters == other.filters
    }

    override fun hashCode(): Int {
        var result = gainsDb.hashCode()
        result = 31 * result + preampDb.hashCode()
        result = 31 * result + filters.hashCode()
        return result
    }

    override fun toString(): String =
        "EqualizerSettings(gainsDb=$gainsDb, preampDb=$preampDb, filters=$filters)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        gainsDb: List<Float> = this.gainsDb,
        preampDb: Float = this.preampDb,
        filters: List<EqualizerFilter> = this.filters,
    ): EqualizerSettings = EqualizerSettings(
        gainsDb = gainsDb,
        preampDb = preampDb,
        filters = filters,
    )

    /** The copy from before [filters], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        gainsDb: List<Float> = this.gainsDb,
        preampDb: Float = this.preampDb,
    ): EqualizerSettings = copy(gainsDb = gainsDb, preampDb = preampDb, filters = this.filters)
}

/**
 * Which loudness measurement to honour, when the container carries one.
 *
 * Almost every music file has one: FLAC and Ogg write it as a Vorbis comment, MP3 as an ID3v2
 * frame, Opus as `R128_TRACK_GAIN` in its own unit, Matroska as `REPLAYGAIN_GAIN` on the track or
 * the album. Honouring it is what stops a quiet album
 * playing quiet and a loud one being painful, without touching the volume the user set.
 */
public enum class ReplayGainMode {
    /** Ignore the tags. The default: a player should not change what it was given unasked. */
    Off,

    /** Level each track to itself. Right for shuffled listening. */
    Track,

    /** Level each album as a whole, so its own quiet and loud tracks keep their relationship. */
    Album,
}

/**
 * Whether interlaced video is deinterlaced, which removes the combing that DVD rips and broadcast
 * captures otherwise show on every moving edge.
 */
public enum class DeinterlacePolicy {
    /**
     * Deinterlaces a stream whose container says it is interlaced, and only its frames that are
     * marked interlaced. The default.
     *
     * Some containers never say it, as with the files of a MiniDV camera and interlaced MPEG-4. A stream of
     * unknown field order in DV, MPEG-4 Part 2, ProRes or DNxHD is therefore looked at frame by frame. In
     * any other codec it plays as it is, because the check would keep it off the hardware decoder.
     */
    Auto,

    /** Never deinterlaces. */
    Off,

    /** Deinterlaces every frame of every video stream, whatever it declares. */
    Always,
}

/**
 * Whether a source with fewer channels than the device also fills the device's other speakers.
 */
public enum class UpmixMode {
    /** Only the speakers the source has play. A stereo file on a 5.1 device plays from the front pair. */
    Off,

    /**
     * A mono or stereo source fills every front centre, low-frequency and surround speaker the
     * device has, with one fixed matrix. For a stereo source with channels L and R:
     *
     * - front left and front right: L and R, unchanged;
     * - front centre: 0.707 × (L + R);
     * - low-frequency channel: 0.5 × (L + R), through a 120 Hz low-pass;
     * - each surround pair, side or back: 0.5 × (L − R) on the left and 0.5 × (R − L) on the right.
     *   A 7.1 device plays this from both of its surround pairs.
     *
     * A mono source with channel M plays M at unity from both front speakers, 0.707 × M from the
     * centre, 0.5 × M through the low-pass from the low-frequency channel, and 0.35 × M from every
     * surround speaker. A source with more than two channels is never upmixed, and a device
     * without a front pair changes nothing.
     */
    Surround,
}

/**
 * How a multichannel mix is folded into fewer speakers.
 *
 * Both defaults follow the reference the rest of this project follows, which is FFmpeg's own
 * resampler, and both were previously neither implemented nor decided: the mixer applied the
 * standard coefficients raw, so a source loud in several channels at once summed past full scale
 * and clipped at the device.
 */
public class DownmixConfig(
    /**
     * Scale the matrix so a full-scale input can never sum past full scale.
     *
     * False by default, which is FFmpeg's own behaviour for float output and therefore what this
     * engine's reference recordings are made of: `ReferencePcmTest` compares the whole audio path
     * against `ffmpeg -ac 2`, and normalising by default would put the engine a fixed 7 dB below
     * its own oracle. It is also what a listener expects, because it is what mpv and VLC sound
     * like.
     *
     * The risk that leaves is real and worth naming: the coefficients can sum above full scale on
     * a passage loud in several channels at once. The engine's own pipeline is float and does not
     * clip there, so this only bites at the conversion into a device that takes integer samples.
     *
     * True removes that risk by arithmetic rather than by luck: the whole matrix is divided by its
     * largest row sum, so the balance between speakers is untouched and only the level moves. It
     * costs about 7 dB on a 5.1 film. Choose it for an integer output you cannot afford to clip.
     */
    public val normalize: Boolean = false,
    /**
     * Fold the low-frequency effects channel into the stereo mix.
     *
     * False by default, which drops it. This is not a preference, it is a measurement: a 5.1 clip
     * carrying a 60 Hz tone in its LFE and silence in every other speaker comes out of
     * `ffmpeg -ac 2` as EXACT silence, and `ReferencePcmTest` pins that. ITU-R BS.775 says the
     * same thing: the LFE is a separate effects feed for a subwoofer and not a bass instrument,
     * and summing it into two full-range speakers makes film audio boom and eats the headroom the
     * dialogue needs.
     *
     * True folds it in, at -3 dB into each front speaker or at unity into a lone centre, which is
     * FFmpeg with an LFE level of 1. That is for a caller who would rather keep the content than
     * match the reference.
     */
    public val includeLfe: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DownmixConfig) return false
        return normalize == other.normalize &&
            includeLfe == other.includeLfe
    }

    override fun hashCode(): Int {
        var result = normalize.hashCode()
        result = 31 * result + includeLfe.hashCode()
        return result
    }

    override fun toString(): String =
        "DownmixConfig(normalize=$normalize, includeLfe=$includeLfe)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        normalize: Boolean = this.normalize,
        includeLfe: Boolean = this.includeLfe,
    ): DownmixConfig = DownmixConfig(
        normalize = normalize,
        includeLfe = includeLfe,
    )
}

/**
 * Where the second subtitle track sits on the picture (#494).
 *
 * Above or below the primary, the two tracks share one bottom stack, so the secondary moves down
 * to the bottom while the primary shows nothing, as a second speaker's line does. A primary line its
 * author placed elsewhere keeps its place. While the libass typesetter draws the primary, the
 * secondary keeps to the top, because the stack cannot see the typeset lines. Picture subtitles keep
 * the place their pictures carry.
 */
public enum class SecondarySubtitlePlacement {
    /** At the top of the picture, apart from the primary track, so the two can never overlap. */
    Top,

    /**
     * Directly above the primary track at the bottom, so the two read together and both follow
     * the subtitle position.
     */
    AbovePrimary,

    /** Directly below the primary track, the primary standing on it. */
    BelowPrimary,
}

/**
 * Which subtitle track to pick, when to show its cues, and how large to draw them.
 *
 * Read by the session core: track selection uses the language preferences and the forced rule,
 * cue timing applies [delay], and the platform rasterizer receives [fontScale]. Decoded cues are
 * held for the session and pruned on flush.
 */
public class SubtitleConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * Select a subtitle track automatically when one matches these languages, best first, given as
     * ISO 639 codes or BCP 47 tags.
     *
     * Languages match as [AudioConfig.preferredLanguages] describes: `ja` matches a track tagged
     * `jpn`, a region or a script in the preference picks the closer of several tracks in one
     * language, and `zh-Hant` takes a plain Chinese track whose title says Traditional or 繁體.
     */
    public val preferredLanguages: List<String> = emptyList(),
    /**
     * Select a forced-subtitles track automatically: one in a preferred language when the audio
     * language is not preferred, and otherwise one matching the audio's own language, which is
     * the audience a forced track is authored for. The choice is made again whenever the audio
     * changes, until a subtitle is chosen by hand (#506).
     */
    public val autoSelectForced: Boolean = true,
    /**
     * With no language preference matched, select the container's default-flagged subtitle
     * track, or its first one, rather than none. On, because a viewer who opens subtitled media
     * expects to see the subtitles; a player wanting mpv's stricter no-preference-no-subtitles
     * behaviour turns this off.
     */
    public val autoSelect: Boolean = true,
    /** Shift every cue by this much. Positive shows cues later. At most [KitePlayer.DELAY_MAX] either way. */
    public val delay: Duration = Duration.ZERO,
    /** Scale applied to the authored font size. */
    public val fontScale: Float = 1.0f,
    /**
     * The viewer's style override, applied over every authored style, except on the signs that an ASS
     * script places itself when libass draws it. Null changes nothing.
     */
    public val style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
    /**
     * Route ASS and SSA tracks through an installed typesetting engine when one is present.
     * Adding `kiteplayer-libass` installs one; the standard entry points include it. False keeps
     * the Kotlin dialogue tier for every track, which draws styles but not animated typesetting.
     * With no engine installed this changes nothing.
     */
    public val typesetting: Boolean = true,
    /**
     * The application's own fonts, on top of what the platform and the media supply (#1382). Every
     * text track can use them: name one by its family in [style], or let the track name it.
     */
    public val fonts: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleFont> = emptyList(),
    /**
     * What happens to the notes that subtitles for deaf and hard-of-hearing viewers carry, such as
     * `[DOOR SLAMS]`, `(laughs)`, `JOHN:` and lines of `♪` music (#493). [HearingImpairedNotes.Keep]
     * shows them as authored. The setting reads SubRip, WebVTT, MP4 and other text tracks, from the
     * container or from a file; ASS signs, typesetting and karaoke are left alone.
     */
    public val hearingImpairedNotes: HearingImpairedNotes = HearingImpairedNotes.Keep,
    /**
     * The encoding an external subtitle file is read in when it has no byte-order mark and is not
     * UTF-8, in place of a guess from its bytes (#515). Null guesses.
     *
     * This is the standing preference a player's settings offer, as VLC's default subtitle encoding
     * and mpv's `sub-codepage` are: a UTF-8 file, which most files now are, is still read as UTF-8.
     * [SubtitleSource.encoding] is the other strength, a choice for one file that is used whatever
     * its bytes say. The names are [SubtitleSource.ENCODINGS] and the labels for them. A file read
     * this way raises no [PlaybackWarning.SubtitleCharsetGuessed], because nothing was guessed. An
     * East Asian encoding the backend has no table for leaves the guess to decide.
     */
    public val fallbackEncoding: String? = null,
    /**
     * What the player chooses by itself when the audio is in one of [preferredLanguages], a language
     * the viewer reads and so understands (#506), as mpv's `subs-with-matching-audio`.
     * [MatchingAudioSubtitles.All] chooses as ever, so a viewer who prefers English subtitles keeps
     * them under English audio, which is mpv's default too. A viewer who wants subtitles only for
     * what they do not understand asks for [MatchingAudioSubtitles.ForcedOnly], and gets the signs
     * and foreign lines a forced track carries and no more. The choice is made again at each audio
     * change, and a subtitle chosen by hand is never held back.
     */
    public val withMatchingAudio: MatchingAudioSubtitles = MatchingAudioSubtitles.All,
    /**
     * Draw only the pictures an image subtitle track marks as forced (#513), as mpv's
     * `sub-forced-events-only` does. A Blu-ray or DVD track often holds the full subtitles and a
     * few forced captions together, and this shows a viewer only the captions for the lines in
     * another language and the signs. A track the container flags as forced counts as forced
     * whole, and a text track has no such mark, so both draw as ever. Applies to both subtitle
     * slots, and [KitePlayer.setForcedPicturesOnly] changes it while playing.
     */
    public val forcedPicturesOnly: Boolean = false,
    /**
     * While no subtitle is selected, draw the forced pictures of the Blu-ray or DVD subtitle track
     * in the audio's language, as a disc player does with subtitles off (#513). The track is not
     * selected by this: [Tracks.selectedSubtitle] stays null, and the choice follows the audio.
     * Selecting any subtitle, a secondary one included, ends it; turning subtitles off brings it
     * back. Off by default, so subtitles off draws nothing.
     */
    public val forcedPicturesWhenOff: Boolean = false,
    /**
     * Match an ASS script's colours to the video the way its `YCbCr Matrix` header asks (#499), so a
     * sign coloured to blend into the picture blends in here too. Typesetters pick such colours from
     * a frame decoded with one matrix, and the header names it; a script with no header is an old
     * VSFilter one, which counts as BT.601 at studio range. Each colour goes from RGB to YCbCr with
     * the header's matrix and range, and back to RGB with the video's, as XySubFilter does and as
     * libass recommends. `None` keeps the colours as they are, and so do RGB video and HDR video.
     * Both the typesetting engine and the Kotlin tier follow it. False draws every colour as
     * authored, for an application that wants exactly those.
     */
    public val assColorMatching: Boolean = true,
    /**
     * A second subtitle track to select at each open, for a viewer who reads two (#494): a text
     * track in the first of these languages that has one, other than the primary track, as mpv's
     * `secondary-slang` picks it. Languages match as [preferredLanguages] do. Empty, the default,
     * selects none, and an application can still choose one with `selectSecondarySubtitle`.
     */
    public val secondaryLanguages: List<String> = emptyList(),
    /** Where the second subtitle track sits. See [SecondarySubtitlePlacement]. */
    public val secondaryPlacement: SecondarySubtitlePlacement = SecondarySubtitlePlacement.Top,
    /**
     * Whether the lines of a WebVTT region jump to their new row rather than slide there (#1641). Null, the
     * default, does as the viewer asked the system: Remove animations on Android, Reduce Motion on Apple
     * and `prefers-reduced-motion` on the web. The desktop has no such answer and slides.
     */
    public val reduceMotion: Boolean? = null,
) {
    /** The constructor from before [reduceMotion], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        preferredLanguages: List<String> = emptyList(),
        autoSelectForced: Boolean = true,
        autoSelect: Boolean = true,
        delay: Duration = Duration.ZERO,
        fontScale: Float = 1.0f,
        style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
        typesetting: Boolean = true,
        fonts: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleFont> = emptyList(),
        hearingImpairedNotes: HearingImpairedNotes = HearingImpairedNotes.Keep,
        fallbackEncoding: String? = null,
        withMatchingAudio: MatchingAudioSubtitles = MatchingAudioSubtitles.All,
        forcedPicturesOnly: Boolean = false,
        forcedPicturesWhenOff: Boolean = false,
        assColorMatching: Boolean = true,
        secondaryLanguages: List<String> = emptyList(),
        secondaryPlacement: SecondarySubtitlePlacement = SecondarySubtitlePlacement.Top,
    ) : this(
        preferredLanguages, autoSelectForced, autoSelect, delay, fontScale, style, typesetting, fonts,
        hearingImpairedNotes, fallbackEncoding, withMatchingAudio, forcedPicturesOnly, forcedPicturesWhenOff,
        assColorMatching, secondaryLanguages, secondaryPlacement, reduceMotion = null,
    )

    init {
        require(fallbackEncoding == null || SubtitleEncodings.canonical(fallbackEncoding) != null) {
            "fallbackEncoding $fallbackEncoding is not an encoding a subtitle file can be read in; " +
                "the names are ${SubtitleSource.ENCODINGS.joinToString()}"
        }
        require(fontScale.isFinite() && fontScale > 0f) { "fontScale must be finite and positive, was $fontScale" }
        require(delay.isFinite() && delay.absoluteValue <= KitePlayer.DELAY_MAX) {
            "delay must be finite and at most ${KitePlayer.DELAY_MAX} either way, was $delay"
        }
    }

    /** [delay] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val delayMillis: Long get() = delay.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleConfig) return false
        return preferredLanguages == other.preferredLanguages &&
            autoSelectForced == other.autoSelectForced &&
            autoSelect == other.autoSelect &&
            delay == other.delay &&
            fontScale.compareTo(other.fontScale) == 0 &&
            style == other.style &&
            typesetting == other.typesetting &&
            fonts == other.fonts &&
            hearingImpairedNotes == other.hearingImpairedNotes &&
            fallbackEncoding == other.fallbackEncoding &&
            withMatchingAudio == other.withMatchingAudio &&
            forcedPicturesOnly == other.forcedPicturesOnly &&
            forcedPicturesWhenOff == other.forcedPicturesWhenOff &&
            assColorMatching == other.assColorMatching &&
            secondaryLanguages == other.secondaryLanguages &&
            secondaryPlacement == other.secondaryPlacement &&
            reduceMotion == other.reduceMotion
    }

    override fun hashCode(): Int {
        var result = preferredLanguages.hashCode()
        result = 31 * result + autoSelectForced.hashCode()
        result = 31 * result + autoSelect.hashCode()
        result = 31 * result + delay.hashCode()
        result = 31 * result + fontScale.hashCode()
        result = 31 * result + style.hashCode()
        result = 31 * result + typesetting.hashCode()
        result = 31 * result + fonts.hashCode()
        result = 31 * result + hearingImpairedNotes.hashCode()
        result = 31 * result + fallbackEncoding.hashCode()
        result = 31 * result + withMatchingAudio.hashCode()
        result = 31 * result + forcedPicturesOnly.hashCode()
        result = 31 * result + forcedPicturesWhenOff.hashCode()
        result = 31 * result + assColorMatching.hashCode()
        result = 31 * result + secondaryLanguages.hashCode()
        result = 31 * result + secondaryPlacement.hashCode()
        result = 31 * result + reduceMotion.hashCode()
        return result
    }

    override fun toString(): String =
        "SubtitleConfig(preferredLanguages=$preferredLanguages, " +
            "autoSelectForced=$autoSelectForced, autoSelect=$autoSelect, delay=$delay, " +
            "fontScale=$fontScale, style=$style, typesetting=$typesetting, fonts=$fonts, " +
            "hearingImpairedNotes=$hearingImpairedNotes, fallbackEncoding=$fallbackEncoding, " +
            "withMatchingAudio=$withMatchingAudio, forcedPicturesOnly=$forcedPicturesOnly, " +
            "forcedPicturesWhenOff=$forcedPicturesWhenOff, assColorMatching=$assColorMatching, " +
            "secondaryLanguages=$secondaryLanguages, secondaryPlacement=$secondaryPlacement, " +
            "reduceMotion=$reduceMotion)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preferredLanguages: List<String> = this.preferredLanguages,
        autoSelectForced: Boolean = this.autoSelectForced,
        autoSelect: Boolean = this.autoSelect,
        delay: Duration = this.delay,
        fontScale: Float = this.fontScale,
        style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.style,
        typesetting: Boolean = this.typesetting,
        fonts: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleFont> = this.fonts,
        hearingImpairedNotes: HearingImpairedNotes = this.hearingImpairedNotes,
        fallbackEncoding: String? = this.fallbackEncoding,
        withMatchingAudio: MatchingAudioSubtitles = this.withMatchingAudio,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        forcedPicturesWhenOff: Boolean = this.forcedPicturesWhenOff,
        assColorMatching: Boolean = this.assColorMatching,
        secondaryLanguages: List<String> = this.secondaryLanguages,
        secondaryPlacement: SecondarySubtitlePlacement = this.secondaryPlacement,
        reduceMotion: Boolean? = this.reduceMotion,
    ): SubtitleConfig = SubtitleConfig(
        preferredLanguages = preferredLanguages,
        autoSelectForced = autoSelectForced,
        autoSelect = autoSelect,
        delay = delay,
        fontScale = fontScale,
        style = style,
        typesetting = typesetting,
        fonts = fonts,
        hearingImpairedNotes = hearingImpairedNotes,
        fallbackEncoding = fallbackEncoding,
        withMatchingAudio = withMatchingAudio,
        forcedPicturesOnly = forcedPicturesOnly,
        forcedPicturesWhenOff = forcedPicturesWhenOff,
        assColorMatching = assColorMatching,
        secondaryLanguages = secondaryLanguages,
        secondaryPlacement = secondaryPlacement,
        reduceMotion = reduceMotion,
    )

    /** The copy from before [reduceMotion], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        preferredLanguages: List<String> = this.preferredLanguages,
        autoSelectForced: Boolean = this.autoSelectForced,
        autoSelect: Boolean = this.autoSelect,
        delay: Duration = this.delay,
        fontScale: Float = this.fontScale,
        style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.style,
        typesetting: Boolean = this.typesetting,
        fonts: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleFont> = this.fonts,
        hearingImpairedNotes: HearingImpairedNotes = this.hearingImpairedNotes,
        fallbackEncoding: String? = this.fallbackEncoding,
        withMatchingAudio: MatchingAudioSubtitles = this.withMatchingAudio,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        forcedPicturesWhenOff: Boolean = this.forcedPicturesWhenOff,
        assColorMatching: Boolean = this.assColorMatching,
        secondaryLanguages: List<String> = this.secondaryLanguages,
        secondaryPlacement: SecondarySubtitlePlacement = this.secondaryPlacement,
    ): SubtitleConfig = SubtitleConfig(
        preferredLanguages, autoSelectForced, autoSelect, delay, fontScale, style, typesetting, fonts,
        hearingImpairedNotes, fallbackEncoding, withMatchingAudio, forcedPicturesOnly, forcedPicturesWhenOff,
        assColorMatching, secondaryLanguages, secondaryPlacement, reduceMotion,
    )
}

/**
 * The two implementations the engine builds its pipeline from.
 *
 * Both are passed in explicitly. Nothing is discovered: Kotlin/Native has no classpath service
 * lookup, so a null here means the pipeline cannot be built, never that a platform default was
 * found. Supplying them is how a test injects fakes, and how a new platform is reached without
 * touching the engine.
 *
 * Two objects rather than a bag of factories, because both groupings are load bearing. A
 * [MediaBackend] hands over a source and the decoder factories that belong to it as one session, so
 * the engine never has to reach a backend's internals to find its decoders. An [OutputBackend] pairs
 * the clock with the sink that reports on it, so a clock and a sink that measure different time bases
 * cannot be assembled at all.
 *
 * [KitePlayer.create] resolves both and refuses to build a player without them, with
 * [PlaybackError.ConfigurationInvalid] naming what to pass. On macOS that pair is
 * `KiteFFmpegMediaBackend()` from `kiteplayer-ffmpeg` and `AppleOutputBackend` from `kiteplayer-output`.
 */
public class Backends(
    public val backend: MediaBackend? = null,
    public val output: OutputBackend? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Backends) return false
        return backend == other.backend &&
            output == other.output
    }

    override fun hashCode(): Int {
        var result = backend.hashCode()
        result = 31 * result + output.hashCode()
        return result
    }

    override fun toString(): String =
        "Backends(backend=$backend, output=$output)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        backend: MediaBackend? = this.backend,
        output: OutputBackend? = this.output,
    ): Backends = Backends(
        backend = backend,
        output = output,
    )
}

/**
 * The subtitles [SubtitleConfig.withMatchingAudio] lets the player choose by itself under audio in a
 * preferred subtitle language (#506). Audio in any other language, or in none it names, is
 * subtitled as ever.
 */
public enum class MatchingAudioSubtitles {
    /** Any track the choice rules pick. */
    All,

    /** Only a forced track, which shows the lines that are not in the audio's language. */
    ForcedOnly,

    /** None, so subtitles show by themselves only under audio in another language. */
    None,
}

/** What [SubtitleConfig.hearingImpairedNotes] does with the notes of hearing-impaired subtitles (#493). */
public enum class HearingImpairedNotes {
    /** The notes show as authored. */
    Keep,

    /**
     * Sound descriptions in square brackets, a parenthesis that opens a line or fills it, a
     * speaker's name in capitals before a colon at the start of a line, and lines of `♪` music go.
     * A line left empty goes, and a cue left with no line is not shown.
     */
    Hide,

    /** As [Hide], and every parenthesis within a line goes too. */
    HideStrict,
}

/** The range check that [PlayerConfig] and [KitePlayer.setVariantLimits] share. */
internal fun checkVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) {
    require(maxBitrate == null || maxBitrate > 0) { "maxBitrate must be positive, was $maxBitrate" }
    require(maxVideoHeight == null || maxVideoHeight > 0) { "maxVideoHeight must be positive, was $maxVideoHeight" }
}
