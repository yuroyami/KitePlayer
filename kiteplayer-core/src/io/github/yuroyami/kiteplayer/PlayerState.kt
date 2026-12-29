package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * Everything about the player that changes rarely, as one immutable value.
 *
 * Position is deliberately not here. A position field would make this snapshot change sixty times
 * a second, and every consumer collecting it would recompose or redraw at that rate for a value
 * most of them wanted at 4 Hz. Read the position from [KitePlayer.position] when you need it now, or
 * collect [KitePlayer.progress] when you want it on a timer.
 */
public class PlayerSnapshot(
    public val status: PlaybackStatus = PlaybackStatus.Idle,
    public val media: MediaItem? = null,
    /**
     * Null when the duration is genuinely unknown, for example a live stream. Possibly only an
     * estimate, which [durationIsEstimate] says.
     */
    public val duration: Duration? = null,
    public val seekable: Boolean = false,
    /**
     * The size of the picture as it is shown, after any crop its container states (#497). See
     * [PictureCrop].
     */
    public val videoSize: VideoSize? = null,
    public val tracks: Tracks = Tracks.Empty,
    /**
     * The chapters of the current media item, the app's own from [MediaItem.chapters] or those of the
     * file in container order. Empty for media with no chapter
     * table.
     */
    public val chapters: List<Chapter> = emptyList(),
    /** The markers set with [io.github.yuroyami.kiteplayer.KitePlayer.setMarkers], sorted by position. */
    public val markers: List<Marker> = emptyList(),
    /**
     * The container's own tags: `title`, `artist`, `encoder` and whatever else it wrote.
     *
     * These were read on open and reachable only from inside the engine until now, so an
     * application that wanted to show a file's title had to parse the filename. Empty for a
     * container that carries none.
     */
    public val metadata: Map<String, String> = emptyMap(),
    public val speed: Double = 1.0,
    public val volume: Float = 1.0f,
    public val muted: Boolean = false,
    public val loop: LoopMode = LoopMode.Off,
    /** How the picture occupies its surface. The engine's choice; renderers honour it. */
    public val videoScale: VideoScale = VideoScale.Fit,
    /** The live picture controls (brightness, contrast, saturation, hue). Renderers honour them. */
    public val videoAdjustments: VideoAdjustments = VideoAdjustments.Identity,
    /** The render-quality passes in force. */
    public val renderQuality: RenderQuality = RenderQuality.Off,
    /** The live framing controls (aspect override, zoom, pan). Renderers honour them. */
    public val videoTransform: VideoTransform = VideoTransform.Identity,
    /** The runtime subtitle timing shift. Positive shows cues later. */
    public val subtitleDelay: Duration = Duration.ZERO,
    /** The runtime subtitle size multiplier over the authored size. */
    public val subtitleScale: Float = 1.0f,
    /** The viewer's live subtitle style override, or null when the authored styles stand. */
    public val subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
    /** Where the implicit subtitle stack anchors, as a fraction of the height. 1.0 is the bottom. */
    public val subtitlePosition: Float = 1.0f,
    /** True while only the forced pictures of an image subtitle track draw. See [KitePlayer.setForcedPicturesOnly]. */
    public val forcedPicturesOnly: Boolean = false,
    /**
     * The identifier of the typesetting engine drawing the selected subtitle track, or null when
     * the built-in styling draws it. Non-null only for an ASS or SSA track with `kiteplayer-libass`
     * installed and [SubtitleConfig.typesetting] on.
     */
    public val subtitleTypesetter: String? = null,
    /**
     * The runtime audio timing shift, mpv's sign. Positive presents the picture earlier, for sound
     * that reaches the ear early. Late sound, such as unreported Bluetooth latency, needs a negative one.
     */
    public val audioDelay: Duration = Duration.ZERO,
    /** The A of the armed A-B loop, or null when none is armed. */
    public val abLoopA: Duration? = null,
    /** The B of the armed A-B loop. Null with a non-null [abLoopA] wraps at the end of the media. */
    public val abLoopB: Duration? = null,
    /** Whether [speed] keeps pitch. False plays rate through the resampler, pitch moving with it. */
    public val preservePitch: Boolean = true,
    /**
     * The last failure, retained until another one replaces it or the player is opened again.
     *
     * Set when [status] becomes [PlaybackStatus.Failed], and deliberately not cleared when the status
     * moves on. An event stream replays nothing to a consumer that subscribes late, so if the snapshot
     * forgot the error too, a fatal failure would have no record at all for anyone who was not already
     * listening. State conflates and is therefore the right place for the one fact a consumer must not
     * miss.
     */
    public val error: PlaybackError? = null,
    /** Increments on every seek and every stream reconfiguration. */
    public val generation: Generation = Generation.Initial,
    /** The open queue's items. Empty outside queue playback. */
    public val queue: List<MediaItem> = emptyList(),
    /** The index of [media] inside [queue], or -1 outside queue playback. */
    public val queueIndex: Int = -1,
    /**
     * The audio device's platform handle for effects, or null when there is no device open or the
     * platform has no such concept.
     *
     * Android's audio session id, and nothing else today. It is what `LoudnessEnhancer`,
     * `Equalizer` and `Visualizer` attach to, and an application cannot work it out: a session it
     * allocates itself is one nothing plays on, so the effect attaches and does nothing. Watch this
     * field, attach when it becomes non-null, and release the effect when it goes back to null,
     * which happens when the device closes and its session stops meaning anything.
     */
    public val audioSessionId: Int? = null,
    /**
     * The ReplayGain actually applied to the current track, in dB, or null when none is.
     *
     * Null covers three different situations on purpose: the feature is off, the media carries no
     * usable tag and no fallback was configured, or no audio track is open. What it never means is
     * "the tag said zero": a file measured as needing no change publishes 0, not null.
     *
     * It reports what was APPLIED, so a gain the peak clamp reduced shows the reduced figure and
     * not what the tag asked for.
     */
    public val appliedReplayGainDb: Float? = null,
    /** Stereo balance: -1 hard left, 0 centre, 1 hard right. See [KitePlayer.setBalance]. */
    public val balance: Float = 0f,
    /** False while video decoding is parked. See [KitePlayer.setVideoEnabled]. */
    public val videoEnabled: Boolean = true,
    /** The armed sleep timer, or null. Cleared when it fires. See [KitePlayer.setSleepTimer]. */
    public val sleepTimer: SleepTimer? = null,
    /** The equaliser in force. See [KitePlayer.setEqualizer]. */
    public val equalizer: EqualizerSettings = EqualizerSettings.Flat,
    /** Whether the queue is playing in a shuffled order. See [KitePlayer.setShuffle]. */
    public val shuffle: Boolean = false,
    /**
     * Positions into [queue] in PLAY order, which is what next, previous and the advance at the
     * end of an item all follow.
     *
     * Plain 0, 1, 2 while [shuffle] is off, and empty when no queue is open. The items in [queue]
     * never move, shuffled or not, so this is the only thing that changes and an application can
     * read it to show what is coming next.
     */
    public val queueOrder: List<Int> = emptyList(),
    /**
     * Positions into [queue] of the items the queue skipped because they could not be opened, as
     * [QueueItemFailure.Skip] does (#487). An item leaves the set once it opens, and an edit of the
     * queue carries the set along with the items it moves.
     */
    public val failedQueueItems: Set<Int> = emptySet(),
    /**
     * True while the player means to make sound: while it plays, while it buffers, and while a
     * queue that was playing opens its next item. [status] says whether sound comes out now; this
     * says whether it will once the pipeline can supply it. A guard that pauses for a call or for
     * headphones coming out reads this, not [status] alone.
     */
    public val playRequested: Boolean = false,
    /**
     * The position in [queue] of the next item while it is open in the background for the
     * gapless handoff, or null. Under a repeat it is the current item's own position, because its
     * next pass is what opens, and null outside queue playback. A next item that is the next part
     * of the current item's file opens nothing, because it joins on the current item's reads, so it
     * reads null too (#456). See [QueueConfig].
     */
    public val preloadedIndex: Int? = null,
    /** How HDR video reaches the screen. */
    public val hdrPolicy: HdrPolicy = HdrPolicy.Auto,
    /**
     * What the screen shows of this item's dynamic range, as the renderer last reported it. Back to
     * [VideoDynamicRange.Standard] at every open.
     */
    public val videoDynamicRange: VideoDynamicRange = VideoDynamicRange.Standard,
    /**
     * True while [duration] is only an estimate, such as FFmpeg's guess from the bit rate of an
     * ADTS AAC file or of an MP3 without its Xing header, which for variable bit rate audio can be
     * minutes out (#422). A seek bar can draw it as approximate. Seeks are not cut at it, and once
     * playback passes it [duration] follows what has played; once the item ends it is the real
     * length and this goes false.
     */
    public val durationIsEstimate: Boolean = false,
    /** What the two front speakers play. See [KitePlayer.setStereoMode]. */
    public val stereoMode: StereoMode = StereoMode.Stereo,
    /**
     * The song's lyrics as its tags carry them without times, for an application to show beside
     * the music, or null when it carries none (#443). An ID3 `USLT` frame, a Vorbis `LYRICS` or
     * `UNSYNCEDLYRICS` comment, an MP4 `©lyr` atom and a Matroska `LYRICS` tag all arrive here.
     *
     * Lyrics whose lines carry LRC time stamps are a subtitle track instead, with the codec
     * `tag/lrc`, so they show line by line through [KitePlayer.subtitleCues] and the delay and the
     * selection work on them as on any track. They are not repeated here.
     */
    public val lyrics: String? = null,
    /** Whether the night mode is on. See [KitePlayer.setNightMode]. */
    public val nightMode: Boolean = false,
    /** How far the voices are raised or lowered, in decibels. See [KitePlayer.setDialogueLevel]. */
    public val dialogueLevelDb: Float = 0f,
    /** How far the pitch is moved, in semitones. See [KitePlayer.setPitch]. */
    public val pitchSemitones: Double = 0.0,
    /**
     * Whether the silent stretches are shortened. See [KitePlayer.setSkipSilence]: the setting, which
     * is true even while an item with a picture or a live stream plays uncut.
     */
    public val skipSilence: Boolean = false,
    /**
     * True while the item failed for the network and the player waits to open it again, as
     * [NetworkConfig.recovery] asks (#461). [status] is [PlaybackStatus.Buffering] meanwhile, or
     * [PlaybackStatus.Paused] for a paused player, and [media], [duration] and the position stay.
     */
    public val reconnecting: Boolean = false,
    /** Whether flashing video is dimmed (#500). See [KitePlayer.setFlashGuard]. */
    public val flashGuard: FlashGuard = FlashGuard.FollowSystem,
    /**
     * The editions of the current media's chapters, such as a theatrical and an extended cut, in the
     * order the file stores them (#501). Empty for media with none, which is all media but Matroska.
     * [KitePlayer.selectEdition] plays another.
     */
    public val editions: List<MediaEdition> = emptyList(),
    /** The [MediaEdition.index] of the edition that plays, or null for media with no editions (#501). */
    public val edition: Int? = null,
    /** The view into a 360 degree video (#460). See [KitePlayer.setSphericalView]. */
    public val sphericalView: SphericalView = SphericalView(),
    /**
     * The width over height of the picture as it is shown, or null while there is no picture (#936).
     *
     * The aspect override of [videoTransform] when the app set one, because every renderer draws
     * that override as the aspect after any turn. Otherwise the display aspect of [videoSize],
     * inverted when the file's turn and the viewer's own turn together make a quarter turn. A
     * picture-in-picture window or a Compose box sized from it matches the drawn picture.
     */
    public val shownAspect: Float? = null,
    /**
     * What the audio output that is open plays (#1008), or null until an output is open. This is
     * what the system gave, which can differ from [AudioConfig.outputMode]: see
     * [PlaybackWarning.AudioOutputModeRefused].
     */
    public val audioOutput: AudioOutputState? = null,
    /** What the player shows of a stereo 3D video (#697). See [KitePlayer.setStereo3dMode]. */
    public val stereo3dMode: Stereo3dMode = Stereo3dMode.PrimaryEye,
    /** The sound settings that can change during playback, as the app last asked for them (#1267). */
    public val audioSettings: AudioSettings = AudioSettings(),
    /**
     * Where the protected part of the item starts, when a clear part before it plays and the player
     * cannot play the rest, or null (#1522). It is known from the open on, so an app can offer its
     * subscription in time. Playback fails there with [PlaybackError.DrmUnsupported] or
     * [PlaybackError.DrmKeyMissing], and [duration] is the length of the clear part.
     *
     * Null for a live stream, whose protected part is met only when it is listed.
     */
    public val protectedFrom: Duration? = null,
    /** Whether the queue stops at the end of each item until `play` (#1757). See [KitePlayer.setPauseAtItemEnd]. */
    public val pauseAtItemEnd: Boolean = false,
    /**
     * The marker that paused playback, while the player stands at it, or null (#1814). A `play`, a seek and another
     * item end it. See [Marker.stops].
     */
    public val stoppedAtMarker: Marker? = null,
    /** The rounds of the A-B loop, or else of the repeated item, or null for a loop without them (#1763). */
    public val loopRounds: LoopRounds? = null,
    /**
     * The round of [loopRounds] that plays, from 1, or null before playback reached the section. It stays the same
     * in the silence after a round.
     */
    public val loopRound: Int? = null,
    /**
     * Why playback is paused, or null while it plays, while nothing is open and after a plain end (#1758). It is
     * null too for an item that opened and never played. A later pause replaces the reason, such as one by the viewer during
     * a call.
     */
    public val pauseReason: PauseReason? = null,
    /**
     * Whether the paused player goes on by itself: when the call is over, when the app comes back to the screen, or
     * when the wait at a marker or between two rounds ends (#1758). Any play or pause ends the wait.
     */
    public val resumesByItself: Boolean = false,
    /** What an HLS stream carries for the app (#1590), in the order of its main playlist. See [HlsSessionData]. */
    public val sessionData: List<HlsSessionData> = emptyList(),
    /** What the times of the subtitle lines are multiplied by, see [KitePlayer.setSubtitleStretch] (#1762). */
    public val subtitleStretch: Double = 1.0,
    /** The same for the second subtitle track, see [KitePlayer.setSecondarySubtitleStretch]. */
    public val secondarySubtitleStretch: Double = 1.0,
    /** Which kind of file or stream plays, read from its content, or null while that is not known (#1776). */
    public val container: MediaContainer? = null,
    /**
     * How many bytes the file has, or null when nothing says so, as with a server that does not state it. An HLS or
     * a DASH stream has none, and a file that is still being written neither.
     */
    public val sizeBytes: Long? = null,
    /** The choice of tracks that the next items play too, or null when there is none (#1727). See [KeptTracks]. */
    public val keptTracks: KeptTracks? = null,
    /** What [KitePlayer.setDialogueLevel] moves in the sound that plays (#1789). */
    public val dialogueSource: DialogueSource = DialogueSource.None,
    /** The output that plays now, or null while none is open and on a platform that does not say (#1753). */
    public val audioRoute: AudioRoute? = null,
    /**
     * The sound delay of each output by its [AudioRoute.id], or null while one delay counts for every output. See
     * [KitePlayer.setAudioDelays].
     */
    public val audioDelays: Map<String, Duration>? = null,
    /**
     * Whether the player asks if somebody still watches, and will pause when nobody answers (#1790). An act of the
     * viewer answers. See [PlayerConfig.viewerCheck] and [KitePlayer.reportViewerAct].
     */
    public val asksViewer: Boolean = false,
    /** Which of [MediaItem.mirrors] is open, counted from 0, or null for the item's own address (#1743). */
    public val mirrorInUse: Int? = null,
    /** Whether the player looks for black bars in the picture and cuts them. See [KitePlayer.setCutsBlackBars]. */
    public val cutsBlackBars: Boolean = false,
    /** The edges the app asked to cut, or null. See [KitePlayer.setPictureCrop]. */
    public val pictureCrop: PictureCrop? = null,
    /**
     * What the player cuts from the picture that shows, for either of the two before, in stored pixels, or null for nothing
     * (#1649). [videoSize] and [shownAspect] are without it.
     */
    public val cutEdges: PictureCrop? = null,
) {
    /** The constructor from before [shownAspect] and [audioOutput], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        status: PlaybackStatus = PlaybackStatus.Idle,
        media: MediaItem? = null,
        duration: Duration? = null,
        seekable: Boolean = false,
        videoSize: VideoSize? = null,
        tracks: Tracks = Tracks.Empty,
        chapters: List<Chapter> = emptyList(),
        markers: List<Marker> = emptyList(),
        metadata: Map<String, String> = emptyMap(),
        speed: Double = 1.0,
        volume: Float = 1.0f,
        muted: Boolean = false,
        loop: LoopMode = LoopMode.Off,
        videoScale: VideoScale = VideoScale.Fit,
        videoAdjustments: VideoAdjustments = VideoAdjustments.Identity,
        renderQuality: RenderQuality = RenderQuality.Off,
        videoTransform: VideoTransform = VideoTransform.Identity,
        subtitleDelay: Duration = Duration.ZERO,
        subtitleScale: Float = 1.0f,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
        subtitlePosition: Float = 1.0f,
        forcedPicturesOnly: Boolean = false,
        subtitleTypesetter: String? = null,
        audioDelay: Duration = Duration.ZERO,
        abLoopA: Duration? = null,
        abLoopB: Duration? = null,
        preservePitch: Boolean = true,
        error: PlaybackError? = null,
        generation: Generation = Generation.Initial,
        queue: List<MediaItem> = emptyList(),
        queueIndex: Int = -1,
        audioSessionId: Int? = null,
        appliedReplayGainDb: Float? = null,
        balance: Float = 0f,
        videoEnabled: Boolean = true,
        sleepTimer: SleepTimer? = null,
        equalizer: EqualizerSettings = EqualizerSettings.Flat,
        shuffle: Boolean = false,
        queueOrder: List<Int> = emptyList(),
        failedQueueItems: Set<Int> = emptySet(),
        playRequested: Boolean = false,
        preloadedIndex: Int? = null,
        hdrPolicy: HdrPolicy = HdrPolicy.Auto,
        videoDynamicRange: VideoDynamicRange = VideoDynamicRange.Standard,
        durationIsEstimate: Boolean = false,
        stereoMode: StereoMode = StereoMode.Stereo,
        lyrics: String? = null,
        nightMode: Boolean = false,
        dialogueLevelDb: Float = 0f,
        pitchSemitones: Double = 0.0,
        skipSilence: Boolean = false,
        reconnecting: Boolean = false,
        flashGuard: FlashGuard = FlashGuard.FollowSystem,
        editions: List<MediaEdition> = emptyList(),
        edition: Int? = null,
        sphericalView: SphericalView = SphericalView(),
    ) : this(
        status, media, duration, seekable, videoSize, tracks, chapters, markers, metadata, speed, volume,
        muted, loop, videoScale, videoAdjustments, renderQuality, videoTransform, subtitleDelay,
        subtitleScale, subtitleStyle, subtitlePosition, forcedPicturesOnly, subtitleTypesetter, audioDelay,
        abLoopA, abLoopB, preservePitch, error, generation, queue, queueIndex, audioSessionId,
        appliedReplayGainDb, balance, videoEnabled, sleepTimer, equalizer, shuffle, queueOrder,
        failedQueueItems, playRequested, preloadedIndex, hdrPolicy, videoDynamicRange, durationIsEstimate,
        stereoMode, lyrics, nightMode, dialogueLevelDb, pitchSemitones, skipSilence, reconnecting,
        flashGuard, editions, edition, sphericalView,
        shownAspect = null,
    )

    /**
     * True when an item follows the current one in the play order, which `next` goes to. [LoopMode.All]
     * makes the ends of the queue meet, so there it is always true. False without a queue.
     */
    public val hasNext: Boolean get() = hasNeighbour(1)

    /** True when an item comes before the current one in the play order, which `previous` goes to. As [hasNext]. */
    public val hasPrevious: Boolean get() = hasNeighbour(-1)

    private fun hasNeighbour(delta: Int): Boolean {
        val at = queueOrder.indexOf(queueIndex)
        return at >= 0 && (at + delta in queueOrder.indices || loop == LoopMode.All)
    }

    /**
     * [duration] in milliseconds, or null when it is unknown. For Java, which cannot read a
     * [Duration] (#394).
     */
    public val durationMillis: Long? get() = duration?.inWholeMilliseconds

    /**
     * What [media]'s sound is, as the audio device is told it (#446): the item's own
     * [MediaItem.audioContent], with [AudioContent.Automatic] already answered from the selected
     * video track, so never [AudioContent.Automatic] itself. [AudioContent.Music] when nothing is
     * open. An application that asks for audio focus or sets up its audio session itself reads this.
     */
    public val audioContent: AudioContent
        get() = (media?.audioContent ?: AudioContent.Automatic)
            .resolve(hasPicture = tracks.selectedTrack(TrackKind.Video)?.isCoverArt == false)

    /** [abLoopA] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val abLoopAMillis: Long? get() = abLoopA?.inWholeMilliseconds

    /** [abLoopB] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val abLoopBMillis: Long? get() = abLoopB?.inWholeMilliseconds

    /** [protectedFrom] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val protectedFromMillis: Long? get() = protectedFrom?.inWholeMilliseconds

    /** [audioDelay] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val audioDelayMillis: Long get() = audioDelay.inWholeMilliseconds

    /** [audioDelays] in milliseconds. For Java, which cannot read a [Duration]. */
    public val audioDelaysMillis: Map<String, Long>? get() = audioDelays?.mapValues { it.value.inWholeMilliseconds }

    /** [subtitleDelay] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val subtitleDelayMillis: Long get() = subtitleDelay.inWholeMilliseconds

    /** [subtitleDelay] and [subtitleStretch] together, for [SubtitleLines.indexAt] (#1762). */
    public val subtitleTiming: SubtitleTiming get() = SubtitleTiming(subtitleDelay, subtitleStretch)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerSnapshot) return false
        return status == other.status &&
            media == other.media &&
            duration == other.duration &&
            seekable == other.seekable &&
            videoSize == other.videoSize &&
            tracks == other.tracks &&
            chapters == other.chapters &&
            markers == other.markers &&
            metadata == other.metadata &&
            speed.compareTo(other.speed) == 0 &&
            volume.compareTo(other.volume) == 0 &&
            muted == other.muted &&
            loop == other.loop &&
            videoScale == other.videoScale &&
            videoAdjustments == other.videoAdjustments &&
            renderQuality == other.renderQuality &&
            videoTransform == other.videoTransform &&
            subtitleDelay == other.subtitleDelay &&
            subtitleScale.compareTo(other.subtitleScale) == 0 &&
            subtitleStyle == other.subtitleStyle &&
            subtitlePosition.compareTo(other.subtitlePosition) == 0 &&
            forcedPicturesOnly == other.forcedPicturesOnly &&
            subtitleTypesetter == other.subtitleTypesetter &&
            audioDelay == other.audioDelay &&
            abLoopA == other.abLoopA &&
            abLoopB == other.abLoopB &&
            preservePitch == other.preservePitch &&
            error == other.error &&
            generation == other.generation &&
            queue == other.queue &&
            queueIndex == other.queueIndex &&
            audioSessionId == other.audioSessionId &&
            appliedReplayGainDb == other.appliedReplayGainDb &&
            balance.compareTo(other.balance) == 0 &&
            videoEnabled == other.videoEnabled &&
            sleepTimer == other.sleepTimer &&
            equalizer == other.equalizer &&
            shuffle == other.shuffle &&
            queueOrder == other.queueOrder &&
            failedQueueItems == other.failedQueueItems &&
            playRequested == other.playRequested &&
            preloadedIndex == other.preloadedIndex &&
            hdrPolicy == other.hdrPolicy &&
            videoDynamicRange == other.videoDynamicRange &&
            durationIsEstimate == other.durationIsEstimate &&
            stereoMode == other.stereoMode &&
            lyrics == other.lyrics &&
            nightMode == other.nightMode &&
            dialogueLevelDb.compareTo(other.dialogueLevelDb) == 0 &&
            pitchSemitones.compareTo(other.pitchSemitones) == 0 &&
            skipSilence == other.skipSilence &&
            reconnecting == other.reconnecting &&
            flashGuard == other.flashGuard &&
            editions == other.editions &&
            edition == other.edition &&
            sphericalView == other.sphericalView &&
            shownAspect == other.shownAspect &&
            audioOutput == other.audioOutput &&
            stereo3dMode == other.stereo3dMode &&
            audioSettings == other.audioSettings &&
            protectedFrom == other.protectedFrom &&
            pauseAtItemEnd == other.pauseAtItemEnd &&
            stoppedAtMarker == other.stoppedAtMarker &&
            loopRounds == other.loopRounds &&
            loopRound == other.loopRound &&
            pauseReason == other.pauseReason &&
            resumesByItself == other.resumesByItself &&
            sessionData == other.sessionData &&
            subtitleStretch == other.subtitleStretch &&
            secondarySubtitleStretch == other.secondarySubtitleStretch &&
            container == other.container &&
            sizeBytes == other.sizeBytes &&
            keptTracks == other.keptTracks &&
            dialogueSource == other.dialogueSource &&
            audioRoute == other.audioRoute &&
            audioDelays == other.audioDelays &&
            asksViewer == other.asksViewer &&
            mirrorInUse == other.mirrorInUse &&
            cutsBlackBars == other.cutsBlackBars &&
            pictureCrop == other.pictureCrop &&
            cutEdges == other.cutEdges
    }

    override fun hashCode(): Int {
        var result = status.hashCode()
        result = 31 * result + media.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + seekable.hashCode()
        result = 31 * result + videoSize.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + markers.hashCode()
        result = 31 * result + metadata.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + volume.hashCode()
        result = 31 * result + muted.hashCode()
        result = 31 * result + loop.hashCode()
        result = 31 * result + videoScale.hashCode()
        result = 31 * result + videoAdjustments.hashCode()
        result = 31 * result + renderQuality.hashCode()
        result = 31 * result + videoTransform.hashCode()
        result = 31 * result + subtitleDelay.hashCode()
        result = 31 * result + subtitleScale.hashCode()
        result = 31 * result + subtitleStyle.hashCode()
        result = 31 * result + subtitlePosition.hashCode()
        result = 31 * result + forcedPicturesOnly.hashCode()
        result = 31 * result + subtitleTypesetter.hashCode()
        result = 31 * result + audioDelay.hashCode()
        result = 31 * result + abLoopA.hashCode()
        result = 31 * result + abLoopB.hashCode()
        result = 31 * result + preservePitch.hashCode()
        result = 31 * result + error.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + queue.hashCode()
        result = 31 * result + queueIndex.hashCode()
        result = 31 * result + audioSessionId.hashCode()
        result = 31 * result + appliedReplayGainDb.hashCode()
        result = 31 * result + balance.hashCode()
        result = 31 * result + videoEnabled.hashCode()
        result = 31 * result + sleepTimer.hashCode()
        result = 31 * result + equalizer.hashCode()
        result = 31 * result + shuffle.hashCode()
        result = 31 * result + queueOrder.hashCode()
        result = 31 * result + failedQueueItems.hashCode()
        result = 31 * result + playRequested.hashCode()
        result = 31 * result + preloadedIndex.hashCode()
        result = 31 * result + hdrPolicy.hashCode()
        result = 31 * result + videoDynamicRange.hashCode()
        result = 31 * result + durationIsEstimate.hashCode()
        result = 31 * result + stereoMode.hashCode()
        result = 31 * result + lyrics.hashCode()
        result = 31 * result + nightMode.hashCode()
        result = 31 * result + dialogueLevelDb.hashCode()
        result = 31 * result + pitchSemitones.hashCode()
        result = 31 * result + skipSilence.hashCode()
        result = 31 * result + reconnecting.hashCode()
        result = 31 * result + flashGuard.hashCode()
        result = 31 * result + editions.hashCode()
        result = 31 * result + edition.hashCode()
        result = 31 * result + sphericalView.hashCode()
        result = 31 * result + shownAspect.hashCode()
        result = 31 * result + audioOutput.hashCode()
        result = 31 * result + stereo3dMode.hashCode()
        result = 31 * result + audioSettings.hashCode()
        result = 31 * result + protectedFrom.hashCode()
        result = 31 * result + pauseAtItemEnd.hashCode()
        result = 31 * result + stoppedAtMarker.hashCode()
        result = 31 * result + loopRounds.hashCode()
        result = 31 * result + loopRound.hashCode()
        result = 31 * result + pauseReason.hashCode()
        result = 31 * result + resumesByItself.hashCode()
        result = 31 * result + sessionData.hashCode()
        result = 31 * result + subtitleStretch.hashCode()
        result = 31 * result + secondarySubtitleStretch.hashCode()
        result = 31 * result + container.hashCode()
        result = 31 * result + sizeBytes.hashCode()
        result = 31 * result + keptTracks.hashCode()
        result = 31 * result + dialogueSource.hashCode()
        result = 31 * result + audioRoute.hashCode()
        result = 31 * result + audioDelays.hashCode()
        result = 31 * result + asksViewer.hashCode()
        result = 31 * result + mirrorInUse.hashCode()
        result = 31 * result + cutsBlackBars.hashCode()
        result = 31 * result + pictureCrop.hashCode()
        result = 31 * result + cutEdges.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerSnapshot(status=$status, media=$media, duration=$duration, seekable=$seekable, " +
            "videoSize=$videoSize, tracks=$tracks, chapters=$chapters, markers=$markers, " +
            "metadata=$metadata, speed=$speed, volume=$volume, muted=$muted, loop=$loop, " +
            "videoScale=$videoScale, videoAdjustments=$videoAdjustments, " +
            "renderQuality=$renderQuality, videoTransform=$videoTransform, " +
            "subtitleDelay=$subtitleDelay, subtitleScale=$subtitleScale, " +
            "subtitleStyle=$subtitleStyle, subtitlePosition=$subtitlePosition, " +
            "forcedPicturesOnly=$forcedPicturesOnly, subtitleTypesetter=$subtitleTypesetter, " +
            "audioDelay=$audioDelay, abLoopA=$abLoopA, abLoopB=$abLoopB, " +
            "preservePitch=$preservePitch, error=$error, generation=$generation, queue=$queue, " +
            "queueIndex=$queueIndex, audioSessionId=$audioSessionId, " +
            "appliedReplayGainDb=$appliedReplayGainDb, balance=$balance, videoEnabled=$videoEnabled, " +
            "sleepTimer=$sleepTimer, equalizer=$equalizer, shuffle=$shuffle, queueOrder=$queueOrder, " +
            "failedQueueItems=$failedQueueItems, playRequested=$playRequested, " +
            "preloadedIndex=$preloadedIndex, hdrPolicy=$hdrPolicy, " +
            "videoDynamicRange=$videoDynamicRange, durationIsEstimate=$durationIsEstimate, " +
            "stereoMode=$stereoMode, lyrics=$lyrics, nightMode=$nightMode, " +
            "dialogueLevelDb=$dialogueLevelDb, pitchSemitones=$pitchSemitones, " +
            "skipSilence=$skipSilence, reconnecting=$reconnecting, flashGuard=$flashGuard, " +
            "editions=$editions, edition=$edition, sphericalView=$sphericalView, " +
            "shownAspect=$shownAspect, audioOutput=$audioOutput, stereo3dMode=$stereo3dMode, " +
            "audioSettings=$audioSettings, protectedFrom=$protectedFrom, pauseAtItemEnd=$pauseAtItemEnd, " +
            "stoppedAtMarker=$stoppedAtMarker, loopRounds=$loopRounds, loopRound=$loopRound, " +
            "pauseReason=$pauseReason, resumesByItself=$resumesByItself, sessionData=$sessionData, " +
            "subtitleStretch=$subtitleStretch, secondarySubtitleStretch=$secondarySubtitleStretch, " +
            "container=$container, sizeBytes=$sizeBytes, keptTracks=$keptTracks, dialogueSource=$dialogueSource, " +
            "audioRoute=$audioRoute, audioDelays=$audioDelays, asksViewer=$asksViewer, mirrorInUse=$mirrorInUse, " +
            "cutsBlackBars=$cutsBlackBars, pictureCrop=$pictureCrop, cutEdges=$cutEdges)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        status: PlaybackStatus = this.status,
        media: MediaItem? = this.media,
        duration: Duration? = this.duration,
        seekable: Boolean = this.seekable,
        videoSize: VideoSize? = this.videoSize,
        tracks: Tracks = this.tracks,
        chapters: List<Chapter> = this.chapters,
        markers: List<Marker> = this.markers,
        metadata: Map<String, String> = this.metadata,
        speed: Double = this.speed,
        volume: Float = this.volume,
        muted: Boolean = this.muted,
        loop: LoopMode = this.loop,
        videoScale: VideoScale = this.videoScale,
        videoAdjustments: VideoAdjustments = this.videoAdjustments,
        renderQuality: RenderQuality = this.renderQuality,
        videoTransform: VideoTransform = this.videoTransform,
        subtitleDelay: Duration = this.subtitleDelay,
        subtitleScale: Float = this.subtitleScale,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.subtitleStyle,
        subtitlePosition: Float = this.subtitlePosition,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        subtitleTypesetter: String? = this.subtitleTypesetter,
        audioDelay: Duration = this.audioDelay,
        abLoopA: Duration? = this.abLoopA,
        abLoopB: Duration? = this.abLoopB,
        preservePitch: Boolean = this.preservePitch,
        error: PlaybackError? = this.error,
        generation: Generation = this.generation,
        queue: List<MediaItem> = this.queue,
        queueIndex: Int = this.queueIndex,
        audioSessionId: Int? = this.audioSessionId,
        appliedReplayGainDb: Float? = this.appliedReplayGainDb,
        balance: Float = this.balance,
        videoEnabled: Boolean = this.videoEnabled,
        sleepTimer: SleepTimer? = this.sleepTimer,
        equalizer: EqualizerSettings = this.equalizer,
        shuffle: Boolean = this.shuffle,
        queueOrder: List<Int> = this.queueOrder,
        failedQueueItems: Set<Int> = this.failedQueueItems,
        playRequested: Boolean = this.playRequested,
        preloadedIndex: Int? = this.preloadedIndex,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        videoDynamicRange: VideoDynamicRange = this.videoDynamicRange,
        durationIsEstimate: Boolean = this.durationIsEstimate,
        stereoMode: StereoMode = this.stereoMode,
        lyrics: String? = this.lyrics,
        nightMode: Boolean = this.nightMode,
        dialogueLevelDb: Float = this.dialogueLevelDb,
        pitchSemitones: Double = this.pitchSemitones,
        skipSilence: Boolean = this.skipSilence,
        reconnecting: Boolean = this.reconnecting,
        flashGuard: FlashGuard = this.flashGuard,
        editions: List<MediaEdition> = this.editions,
        edition: Int? = this.edition,
        sphericalView: SphericalView = this.sphericalView,
        shownAspect: Float? = this.shownAspect,
        audioOutput: AudioOutputState? = this.audioOutput,
        stereo3dMode: Stereo3dMode = this.stereo3dMode,
        audioSettings: AudioSettings = this.audioSettings,
        protectedFrom: Duration? = this.protectedFrom,
        pauseAtItemEnd: Boolean = this.pauseAtItemEnd,
        stoppedAtMarker: Marker? = this.stoppedAtMarker,
        loopRounds: LoopRounds? = this.loopRounds,
        loopRound: Int? = this.loopRound,
        pauseReason: PauseReason? = this.pauseReason,
        resumesByItself: Boolean = this.resumesByItself,
        sessionData: List<HlsSessionData> = this.sessionData,
        subtitleStretch: Double = this.subtitleStretch,
        secondarySubtitleStretch: Double = this.secondarySubtitleStretch,
        container: MediaContainer? = this.container,
        sizeBytes: Long? = this.sizeBytes,
        keptTracks: KeptTracks? = this.keptTracks,
        dialogueSource: DialogueSource = this.dialogueSource,
        audioRoute: AudioRoute? = this.audioRoute,
        audioDelays: Map<String, Duration>? = this.audioDelays,
        asksViewer: Boolean = this.asksViewer,
        mirrorInUse: Int? = this.mirrorInUse,
        cutsBlackBars: Boolean = this.cutsBlackBars,
        pictureCrop: PictureCrop? = this.pictureCrop,
        cutEdges: PictureCrop? = this.cutEdges,
    ): PlayerSnapshot = PlayerSnapshot(
        status = status,
        media = media,
        duration = duration,
        seekable = seekable,
        videoSize = videoSize,
        tracks = tracks,
        chapters = chapters,
        markers = markers,
        metadata = metadata,
        speed = speed,
        volume = volume,
        muted = muted,
        loop = loop,
        videoScale = videoScale,
        videoAdjustments = videoAdjustments,
        renderQuality = renderQuality,
        videoTransform = videoTransform,
        subtitleDelay = subtitleDelay,
        subtitleScale = subtitleScale,
        subtitleStyle = subtitleStyle,
        subtitlePosition = subtitlePosition,
        forcedPicturesOnly = forcedPicturesOnly,
        subtitleTypesetter = subtitleTypesetter,
        audioDelay = audioDelay,
        abLoopA = abLoopA,
        abLoopB = abLoopB,
        preservePitch = preservePitch,
        error = error,
        generation = generation,
        queue = queue,
        queueIndex = queueIndex,
        audioSessionId = audioSessionId,
        appliedReplayGainDb = appliedReplayGainDb,
        balance = balance,
        videoEnabled = videoEnabled,
        sleepTimer = sleepTimer,
        equalizer = equalizer,
        shuffle = shuffle,
        queueOrder = queueOrder,
        failedQueueItems = failedQueueItems,
        playRequested = playRequested,
        preloadedIndex = preloadedIndex,
        hdrPolicy = hdrPolicy,
        videoDynamicRange = videoDynamicRange,
        durationIsEstimate = durationIsEstimate,
        stereoMode = stereoMode,
        lyrics = lyrics,
        nightMode = nightMode,
        dialogueLevelDb = dialogueLevelDb,
        pitchSemitones = pitchSemitones,
        skipSilence = skipSilence,
        reconnecting = reconnecting,
        flashGuard = flashGuard,
        editions = editions,
        edition = edition,
        sphericalView = sphericalView,
        shownAspect = shownAspect,
        audioOutput = audioOutput,
        stereo3dMode = stereo3dMode,
        audioSettings = audioSettings,
        protectedFrom = protectedFrom,
        pauseAtItemEnd = pauseAtItemEnd,
        stoppedAtMarker = stoppedAtMarker,
        loopRounds = loopRounds,
        loopRound = loopRound,
        pauseReason = pauseReason,
        resumesByItself = resumesByItself,
        sessionData = sessionData,
        subtitleStretch = subtitleStretch,
        secondarySubtitleStretch = secondarySubtitleStretch,
        container = container,
        sizeBytes = sizeBytes,
        keptTracks = keptTracks,
        dialogueSource = dialogueSource,
        audioRoute = audioRoute,
        audioDelays = audioDelays,
        asksViewer = asksViewer,
        mirrorInUse = mirrorInUse,
        cutsBlackBars = cutsBlackBars,
        pictureCrop = pictureCrop,
        cutEdges = cutEdges,
    )

    /** The copy from before [shownAspect] and [audioOutput], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        status: PlaybackStatus = this.status,
        media: MediaItem? = this.media,
        duration: Duration? = this.duration,
        seekable: Boolean = this.seekable,
        videoSize: VideoSize? = this.videoSize,
        tracks: Tracks = this.tracks,
        chapters: List<Chapter> = this.chapters,
        markers: List<Marker> = this.markers,
        metadata: Map<String, String> = this.metadata,
        speed: Double = this.speed,
        volume: Float = this.volume,
        muted: Boolean = this.muted,
        loop: LoopMode = this.loop,
        videoScale: VideoScale = this.videoScale,
        videoAdjustments: VideoAdjustments = this.videoAdjustments,
        renderQuality: RenderQuality = this.renderQuality,
        videoTransform: VideoTransform = this.videoTransform,
        subtitleDelay: Duration = this.subtitleDelay,
        subtitleScale: Float = this.subtitleScale,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.subtitleStyle,
        subtitlePosition: Float = this.subtitlePosition,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        subtitleTypesetter: String? = this.subtitleTypesetter,
        audioDelay: Duration = this.audioDelay,
        abLoopA: Duration? = this.abLoopA,
        abLoopB: Duration? = this.abLoopB,
        preservePitch: Boolean = this.preservePitch,
        error: PlaybackError? = this.error,
        generation: Generation = this.generation,
        queue: List<MediaItem> = this.queue,
        queueIndex: Int = this.queueIndex,
        audioSessionId: Int? = this.audioSessionId,
        appliedReplayGainDb: Float? = this.appliedReplayGainDb,
        balance: Float = this.balance,
        videoEnabled: Boolean = this.videoEnabled,
        sleepTimer: SleepTimer? = this.sleepTimer,
        equalizer: EqualizerSettings = this.equalizer,
        shuffle: Boolean = this.shuffle,
        queueOrder: List<Int> = this.queueOrder,
        failedQueueItems: Set<Int> = this.failedQueueItems,
        playRequested: Boolean = this.playRequested,
        preloadedIndex: Int? = this.preloadedIndex,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        videoDynamicRange: VideoDynamicRange = this.videoDynamicRange,
        durationIsEstimate: Boolean = this.durationIsEstimate,
        stereoMode: StereoMode = this.stereoMode,
        lyrics: String? = this.lyrics,
        nightMode: Boolean = this.nightMode,
        dialogueLevelDb: Float = this.dialogueLevelDb,
        pitchSemitones: Double = this.pitchSemitones,
        skipSilence: Boolean = this.skipSilence,
        reconnecting: Boolean = this.reconnecting,
        flashGuard: FlashGuard = this.flashGuard,
        editions: List<MediaEdition> = this.editions,
        edition: Int? = this.edition,
        sphericalView: SphericalView = this.sphericalView,
    ): PlayerSnapshot = copy(
        status = status,
        media = media,
        duration = duration,
        seekable = seekable,
        videoSize = videoSize,
        tracks = tracks,
        chapters = chapters,
        markers = markers,
        metadata = metadata,
        speed = speed,
        volume = volume,
        muted = muted,
        loop = loop,
        videoScale = videoScale,
        videoAdjustments = videoAdjustments,
        renderQuality = renderQuality,
        videoTransform = videoTransform,
        subtitleDelay = subtitleDelay,
        subtitleScale = subtitleScale,
        subtitleStyle = subtitleStyle,
        subtitlePosition = subtitlePosition,
        forcedPicturesOnly = forcedPicturesOnly,
        subtitleTypesetter = subtitleTypesetter,
        audioDelay = audioDelay,
        abLoopA = abLoopA,
        abLoopB = abLoopB,
        preservePitch = preservePitch,
        error = error,
        generation = generation,
        queue = queue,
        queueIndex = queueIndex,
        audioSessionId = audioSessionId,
        appliedReplayGainDb = appliedReplayGainDb,
        balance = balance,
        videoEnabled = videoEnabled,
        sleepTimer = sleepTimer,
        equalizer = equalizer,
        shuffle = shuffle,
        queueOrder = queueOrder,
        failedQueueItems = failedQueueItems,
        playRequested = playRequested,
        preloadedIndex = preloadedIndex,
        hdrPolicy = hdrPolicy,
        videoDynamicRange = videoDynamicRange,
        durationIsEstimate = durationIsEstimate,
        stereoMode = stereoMode,
        lyrics = lyrics,
        nightMode = nightMode,
        dialogueLevelDb = dialogueLevelDb,
        pitchSemitones = pitchSemitones,
        skipSilence = skipSilence,
        reconnecting = reconnecting,
        flashGuard = flashGuard,
        editions = editions,
        edition = edition,
        sphericalView = sphericalView,
    )
}

/**
 * When to stop playing on its own.
 *
 * The engine fades the sound down before it pauses, and puts the level back afterwards, so the
 * volume the user set is never touched and the next play starts at it.
 */
public sealed interface SleepTimer {
    /** Fire this long from when the timer was armed, measured in wall time while playing. */
    public data class After(val duration: Duration) : SleepTimer

    /** Fire when playback reaches this position in the media. */
    public data class At(val position: Duration) : SleepTimer

    /** Fire at the end of the current item, without advancing a queue past it. */
    public data object EndOfItem : SleepTimer
}

/**
 * What the player is doing.
 *
 * [Buffering] is a status of its own rather than a flag on [Playing], because every application
 * shows a spinner for it and every application gets the flag version wrong. The player is
 * [Buffering] when the user asked for playback and the engine cannot supply it. It is [Paused]
 * when the user asked for that. The two are never confused.
 *
 * [Ended] means that nothing follows by itself: the last item is over, or a [SleepTimer.EndOfItem] or
 * [KitePlayer.setPauseAtItemEnd] stopped the queue.
 * Between two items of a queue the player goes from [Playing] to [Opening] or [Buffering], and a repeat and an
 * ad go through [Buffering] at most. [PlayerEvent.Ended] fires for each item.
 */
public enum class PlaybackStatus {
    Idle,
    Opening,
    Buffering,
    Playing,
    Paused,
    Ended,
    Failed,
    ;

    /** True when the engine is trying to advance the timeline, whether or not it can. */
    public val isActive: Boolean get() = this == Playing || this == Buffering
}

/** Position and buffered extent, sampled on a timer. */
// Foundation has a Progress too, so Swift reads this one by another name (#1090).
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "PlayerProgress")
public class Progress(
    public val position: Duration = ZERO,
    /** How far ahead of [position] the demuxer has read, as a duration of media. */
    public val bufferedAhead: Duration = ZERO,
    /**
     * Contiguous ranges held by the engine's byte cache. One entry today: the
     * cache keeps a single window over the bytes, so one range covers the free seek-back span
     * plus what has been read ahead. Byte positions map to time PROPORTIONALLY (byte fraction
     * times duration), which is exact for constant bitrate and approximate for variable.
     *
     * Empty for opens that read through no [MediaIo] (a local file on FFmpeg's own path), when
     * the cache is disabled, or when the source declares no size or duration to map against.
     * Empty for an HLS stream too: the cached reader holds the playlist, and the segments come
     * from other addresses. [bufferedAhead] still says how far ahead the demuxer has read.
     */
    public val bufferedRanges: List<ClosedRange<Duration>> = emptyList(),
    /**
     * The time of day at which [position] was broadcast, in milliseconds since 1970 UTC, for a
     * stream that states it: HLS with `EXT-X-PROGRAM-DATE-TIME` on its segments, DASH with
     * the manifest's `availabilityStartTime` (#444), and an RTSP or RTP camera (#1305). Null for a stream that states nothing.
     * [KitePlayer.timeOfDayAt] answers for any other position.
     */
    public val timeOfDayMillis: Long? = null,
    /**
     * The earliest moment the stream lists, in milliseconds since 1970 UTC, or null when it states
     * no time. For a recording it is the time of day of its start.
     */
    public val firstTimeOfDayMillis: Long? = null,
    /**
     * The latest moment the stream lists, in milliseconds since 1970 UTC, or null when it states no
     * time. For a recording it is the time of day of its end, and for a live stream the live edge
     * as the latest playlist lists it.
     */
    public val lastTimeOfDayMillis: Long? = null,
    /**
     * The part of a live HLS or DASH stream that can be sought, from its oldest listed moment to
     * its live edge, or null for media that has no such window (#677). It moves forward at each
     * reload of the playlist or manifest. [position] lies inside it. See [LiveWindow].
     */
    public val liveWindow: LiveWindow? = null,
    /**
     * How long playback still goes on before the sleep timer pauses it, at the present speed, or null
     * while no timer runs or nobody knows, as for [SleepTimer.EndOfItem] of a live stream (#1627).
     * See [KitePlayer.setSleepTimer].
     */
    public val sleepTimeLeft: Duration? = null,
    /**
     * The furthest place of the item that played, or that a seek of the app landed at (#1810). The player keeps it for each item of
     * the queue until another queue opens, and [KitePlayer.memento] saves it. An app that knows it from
     * another device sets it with [KitePlayer.setFurthestPosition]. It is as far as the viewer may jump
     * under [ViewerSeeking.UpToFurthest].
     */
    public val furthest: Duration = ZERO,
) {
    /** The constructor from before [liveWindow], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        position: Duration = ZERO,
        bufferedAhead: Duration = ZERO,
        bufferedRanges: List<ClosedRange<Duration>> = emptyList(),
        timeOfDayMillis: Long? = null,
        firstTimeOfDayMillis: Long? = null,
        lastTimeOfDayMillis: Long? = null,
    ) : this(
        position, bufferedAhead, bufferedRanges, timeOfDayMillis, firstTimeOfDayMillis, lastTimeOfDayMillis,
        liveWindow = null, sleepTimeLeft = null, furthest = ZERO,
    )

    /** [position] in milliseconds. For Java, which cannot read a [Duration] (#394). */
    public val positionMillis: Long get() = position.inWholeMilliseconds

    /** [bufferedAhead] in milliseconds. For Java, which cannot read a [Duration] (#394). */
    public val bufferedAheadMillis: Long get() = bufferedAhead.inWholeMilliseconds

    /** [furthest] in milliseconds. For Java, which cannot read a [Duration]. */
    public val furthestMillis: Long get() = furthest.inWholeMilliseconds

    /** [sleepTimeLeft] in milliseconds, or null. For Java, which cannot read a [Duration]. */
    public val sleepTimeLeftMillis: Long? get() = sleepTimeLeft?.inWholeMilliseconds

    /** [bufferedRanges] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val bufferedRangesMillis: List<LongRange>
        get() = bufferedRanges.map { it.start.inWholeMilliseconds..it.endInclusive.inWholeMilliseconds }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Progress) return false
        return position == other.position &&
            bufferedAhead == other.bufferedAhead &&
            bufferedRanges == other.bufferedRanges &&
            timeOfDayMillis == other.timeOfDayMillis &&
            firstTimeOfDayMillis == other.firstTimeOfDayMillis &&
            lastTimeOfDayMillis == other.lastTimeOfDayMillis &&
            liveWindow == other.liveWindow &&
            sleepTimeLeft == other.sleepTimeLeft &&
            furthest == other.furthest
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + bufferedAhead.hashCode()
        result = 31 * result + bufferedRanges.hashCode()
        result = 31 * result + timeOfDayMillis.hashCode()
        result = 31 * result + firstTimeOfDayMillis.hashCode()
        result = 31 * result + lastTimeOfDayMillis.hashCode()
        result = 31 * result + liveWindow.hashCode()
        result = 31 * result + sleepTimeLeft.hashCode()
        result = 31 * result + furthest.hashCode()
        return result
    }

    override fun toString(): String =
        "Progress(position=$position, bufferedAhead=$bufferedAhead, " +
            "bufferedRanges=$bufferedRanges, timeOfDayMillis=$timeOfDayMillis, " +
            "firstTimeOfDayMillis=$firstTimeOfDayMillis, lastTimeOfDayMillis=$lastTimeOfDayMillis, " +
            "liveWindow=$liveWindow, sleepTimeLeft=$sleepTimeLeft, furthest=$furthest)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        bufferedAhead: Duration = this.bufferedAhead,
        bufferedRanges: List<ClosedRange<Duration>> = this.bufferedRanges,
        timeOfDayMillis: Long? = this.timeOfDayMillis,
        firstTimeOfDayMillis: Long? = this.firstTimeOfDayMillis,
        lastTimeOfDayMillis: Long? = this.lastTimeOfDayMillis,
        liveWindow: LiveWindow? = this.liveWindow,
        sleepTimeLeft: Duration? = this.sleepTimeLeft,
        furthest: Duration = this.furthest,
    ): Progress = Progress(
        position = position,
        bufferedAhead = bufferedAhead,
        bufferedRanges = bufferedRanges,
        timeOfDayMillis = timeOfDayMillis,
        firstTimeOfDayMillis = firstTimeOfDayMillis,
        lastTimeOfDayMillis = lastTimeOfDayMillis,
        liveWindow = liveWindow,
        sleepTimeLeft = sleepTimeLeft,
        furthest = furthest,
    )

    /** The copy from before [liveWindow], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        position: Duration = this.position,
        bufferedAhead: Duration = this.bufferedAhead,
        bufferedRanges: List<ClosedRange<Duration>> = this.bufferedRanges,
        timeOfDayMillis: Long? = this.timeOfDayMillis,
        firstTimeOfDayMillis: Long? = this.firstTimeOfDayMillis,
        lastTimeOfDayMillis: Long? = this.lastTimeOfDayMillis,
    ): Progress = copy(
        position = position,
        bufferedAhead = bufferedAhead,
        bufferedRanges = bufferedRanges,
        timeOfDayMillis = timeOfDayMillis,
        firstTimeOfDayMillis = firstTimeOfDayMillis,
        lastTimeOfDayMillis = lastTimeOfDayMillis,
        liveWindow = liveWindow,
        sleepTimeLeft = sleepTimeLeft,
        furthest = furthest,
    )
}

/**
 * The part of a live HLS or DASH stream that a seek can reach (#677): the stream lists a window of
 * its recent segments, and the player can go back to any moment of it, as a viewer rewinds a live
 * match to see a goal again.
 *
 * Both ends are positions on the item's timeline, which counts from the window's start at the
 * item's first open. So [start] grows as old segments leave the playlist, and [edge] grows as new
 * ones arrive; a reload moves both forward. [KitePlayer.seek] to a position inside the window
 * opens the stream again there, a position outside it is moved to the nearer end, and
 * [KitePlayer.seekToLiveEdge] goes back to the live edge.
 */
public class LiveWindow(
    /** The oldest position the stream still lists. */
    public val start: Duration,
    /** The live edge: the end of the newest segment the stream lists. */
    public val edge: Duration,
) {
    /** [start] in milliseconds. For Java, which cannot read a [Duration]. */
    public val startMillis: Long get() = start.inWholeMilliseconds

    /** [edge] in milliseconds. For Java, which cannot read a [Duration]. */
    public val edgeMillis: Long get() = edge.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LiveWindow) return false
        return start == other.start && edge == other.edge
    }

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + edge.hashCode()
        return result
    }

    override fun toString(): String = "LiveWindow(start=$start, edge=$edge)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        start: Duration = this.start,
        edge: Duration = this.edge,
    ): LiveWindow = LiveWindow(
        start = start,
        edge = edge,
    )
}

/**
 * Diagnostics, for an overlay or a bug report.
 *
 * The counters here are monotonic totals, not per-interval values, and that is deliberate. A
 * consumer that wants a rate diffs two snapshots. Publishing occurrences as events instead would
 * be wrong: a state feed coalesces by design, so an event stream of "a frame was dropped" is
 * exactly the kind of thing that silently loses entries. libmpv learned this the hard way and had
 * to add three logical timestamps per observer to compensate.
 *
 * ### Scheduler counters, not renderer counters
 *
 * Every frame figure here is a decision the engine's schedule made or an outcome it can see with its
 * own eyes: [submittedFrames] means a renderer accepted the frame, [headlessFrames] means there was
 * no renderer to accept it, and [droppedFramesLate] and [repeatedFrames] are the schedule's own
 * choices about pacing. None of them says that a pixel reached a display.
 *
 * What was drawn is the renderer's own count, and it is deliberately not mirrored here. A renderer
 * that takes a frame may still supersede it with a newer one or fail to draw it, and it counts those
 * outcomes itself: the Core Graphics renderer in `kiteplayer-output` publishes `presentedFrames`,
 * `supersededFrames` and `failedFrames`, whose sum is what the engine submitted to it. Read the pair
 * of numbers side by side: submitted against drawn is the difference between the engine keeping up
 * and the output keeping up. The one renderer figure here is [lostFrames], because the renderer
 * interface reports it.
 */
public class PlaybackStats(
    public val decodedVideoFrames: Long = 0,
    /**
     * Frames a renderer accepted from the schedule.
     *
     * Accepted is not drawn, and the two are different numbers. A renderer may take a frame and then
     * supersede it with a newer one, or fail to draw it at all, and it counts those outcomes itself:
     * `presentedFrames`, `supersededFrames` and `failedFrames` on the renderer are the drawing truth.
     * This is what the engine handed over, which is the only part the engine can know.
     */
    public val submittedFrames: Long = 0,
    /**
     * Frames the schedule presented with no renderer attached.
     *
     * A detached renderer must not stop playback, so these frames were paced and closed exactly like
     * the others and were simply never drawn anywhere. Counted apart so a zero picture with a healthy
     * sound is distinguishable from a broken pipeline.
     */
    public val headlessFrames: Long = 0,
    /** Frames the schedule decided were too late to show. A scheduler decision, not a renderer one. */
    public val droppedFramesLate: Long = 0,
    /**
     * Frames a renderer was handed and refused, for example because its surface is gone.
     *
     * Counted apart from [droppedFramesLate], because they are different diagnoses with different
     * fixes: a late drop says the pipeline could not keep up, and a refusal says the output could not
     * draw. A run with a healthy [decodedVideoFrames] and a rising figure here
     * is a picture problem and nothing else.
     */
    public val refusedFrames: Long = 0,
    /**
     * Packets thrown away before the decoder ever saw them.
     *
     * Zero unless [PlayerConfig.frameDrop] is [FrameDropPolicy.LateAndDecode], and zero under that
     * policy too while the decoder keeps up. It rises in groups rather than one at a time, because
     * a drop runs to the next keyframe: see [FrameDropPolicy.LateAndDecode].
     */
    public val droppedFramesDecode: Long = 0,
    /** Frames the schedule showed for longer than their own duration, counted once each. */
    public val repeatedFrames: Long = 0,
    public val audioUnderruns: Long = 0,
    public val rebuffers: Long = 0,
    /**
     * Events [KitePlayer.events] could not take because its buffer was full.
     *
     * A collector slower than the session makes this rise, and every one of those is an occurrence
     * a consumer counting on the event stream never saw. It was silent before: the engine ignored
     * the answer `tryEmit` gives it, so a lost seek completion looked exactly like one that never
     * happened. Anything above zero means the event feed is not a complete record
     * for this session, and the fix is a faster collector.
     *
     * Not the same thing as an event nobody was listening for. This flow replays nothing to a late
     * collector by design, and that case is undetectable and deliberate; it is also why every
     * warning is additionally kept in [KitePlayer.warningHistory].
     */
    public val droppedEvents: Long = 0,
    /**
     * Video clock minus the master clock at the last presented frame. Positive means video is AHEAD
     * of the master clock.
     *
     * That sign convention is the same one everywhere in this project, including
     * `VideoPlayback.drift`, which is where this figure comes from. One convention, chosen once, so
     * no reader has to work out which way round a drift number runs.
     */
    public val avDrift: Duration = ZERO,
    public val videoDecodeFps: Double = 0.0,
    public val videoQueueDepth: Duration = ZERO,
    public val audioQueueDepth: Duration = ZERO,
    /**
     * What the audio sink reports as handed over but not yet audible.
     *
     * Diagnostic, not a correction. The clock is anchored to the instant the device says a specific
     * frame became audible, so nothing needs this to keep time; it is here because it is the number
     * that explains a device holding an enormous buffer. Read [audioLatencyQuality] beside it: a
     * sink that cannot measure honestly says so rather than reporting a plausible zero.
     */
    public val audioLatency: Duration = ZERO,
    public val audioLatencyQuality: LatencyQuality = LatencyQuality.Unreliable,
    public val hardwareDecode: HwdecStatus = HwdecStatus.Software,
    /**
     * Bytes pulled from the media source since this player opened.
     *
     * Counts what came over the wire: a seek served from the engine's byte cache adds nothing, and
     * an item opened as a plain path, which the backend reads through its own protocol rather than
     * through the engine's cache, stays at zero throughout. Zero therefore means "not measurable
     * here", not "nothing was read". The segments and keys of an HLS stream count too.
     */
    public val ioBytesTotal: Long = 0,
    /** Bytes pulled over the last stats interval, per second. Same caveat as [ioBytesTotal]. */
    public val ioBytesPerSecond: Long = 0,
    /**
     * Wall time one decoded video frame took, median over the last 240 frames.
     *
     * Measured around the decoder's receive call on the video worker, which is where a decoder does
     * its work. Zero until two frames have been decoded, and zero for the whole session under a
     * decoder that does its work on the send side instead.
     */
    public val decodeTimeP50: Duration = ZERO,
    /** Wall time one decoded video frame took, 95th percentile over the last 240 frames. */
    public val decodeTimeP95: Duration = ZERO,
    /**
     * How late frames reached the renderer against the schedule's own target, 95th percentile over
     * the last 240 accepted frames. Negative is early.
     *
     * Read just after the renderer's present returns, so a renderer that blocks while it draws
     * reports its draw time here. Frames the renderer refused and frames presented with no
     * renderer attached are not counted: nothing was shown.
     */
    public val presentLatenessP95: Duration = ZERO,
    /**
     * What the container declares as its overall bit rate, in bits per second.
     *
     * The container's own claim, and deliberately not the same number as the measured throughput
     * beside it: on variable-bit-rate media the two differ, and which one a reader wants depends
     * on whether they are asking what the file says or what actually flowed.
     *
     * Null when the container declares none, which is normal for a live stream, and for a source
     * that does not report it.
     */
    public val containerBitrate: Long? = null,
    public val syncMode: SyncMode = SyncMode.Auto,
    public val masterClock: MasterClock = MasterClock.None,
    /**
     * Audio frames the output's peak limiter turned down because they would have passed full scale.
     *
     * A loud surround mix folded to stereo, or an equaliser boost, can add up past full scale, and a
     * device clamps each such sample, which squares off the wave and is heard as crackle. The player
     * lowers the gain smoothly for a few milliseconds around such a passage instead, and counts each
     * frame it lowered here. Zero for anything that never passes full scale, so a rising figure says
     * the mix is too hot for the output.
     */
    public val audioLimitedFrames: Long = 0,
    /**
     * Frames the renderer handed to the display that the display never showed, or null when the
     * renderer cannot tell (#139).
     *
     * The renderer's own total, read from the renderer that draws now. Null with no renderer, and
     * with a renderer that gets no report for each frame: Android's native video view before
     * Android 14, the Compose video, the web and Apple renderers. Null is not zero. Zero says no
     * frame was lost, and null says a loss would go unseen.
     */
    public val lostFrames: Long? = null,
    /**
     * Damaged video packets the decoders skipped or repaired, so a film with holes in it does not read as a
     * slow device (#1335). Zero from a decoder that does not count them, such as a platform codec.
     */
    public val damagedVideoInputs: Long = 0,
    /** Damaged sound packets the decoders skipped or repaired. As [damagedVideoInputs]. */
    public val damagedAudioInputs: Long = 0,
    /**
     * How good the link is, for a stream whose reader counts its packets, such as SRT (#1372). Null
     * for every other source, and with no source open.
     */
    public val transport: TransportStats? = null,
) {
    /** The constructor from before [lostFrames], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        decodedVideoFrames: Long = 0,
        submittedFrames: Long = 0,
        headlessFrames: Long = 0,
        droppedFramesLate: Long = 0,
        refusedFrames: Long = 0,
        droppedFramesDecode: Long = 0,
        repeatedFrames: Long = 0,
        audioUnderruns: Long = 0,
        rebuffers: Long = 0,
        droppedEvents: Long = 0,
        avDrift: Duration = ZERO,
        videoDecodeFps: Double = 0.0,
        videoQueueDepth: Duration = ZERO,
        audioQueueDepth: Duration = ZERO,
        audioLatency: Duration = ZERO,
        audioLatencyQuality: LatencyQuality = LatencyQuality.Unreliable,
        hardwareDecode: HwdecStatus = HwdecStatus.Software,
        ioBytesTotal: Long = 0,
        ioBytesPerSecond: Long = 0,
        decodeTimeP50: Duration = ZERO,
        decodeTimeP95: Duration = ZERO,
        presentLatenessP95: Duration = ZERO,
        containerBitrate: Long? = null,
        syncMode: SyncMode = SyncMode.Auto,
        masterClock: MasterClock = MasterClock.None,
        audioLimitedFrames: Long = 0,
    ) : this(
        decodedVideoFrames, submittedFrames, headlessFrames, droppedFramesLate, refusedFrames,
        droppedFramesDecode, repeatedFrames, audioUnderruns, rebuffers, droppedEvents, avDrift,
        videoDecodeFps, videoQueueDepth, audioQueueDepth, audioLatency, audioLatencyQuality,
        hardwareDecode, ioBytesTotal, ioBytesPerSecond, decodeTimeP50, decodeTimeP95,
        presentLatenessP95, containerBitrate, syncMode, masterClock, audioLimitedFrames,
        lostFrames = null,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlaybackStats) return false
        return decodedVideoFrames == other.decodedVideoFrames &&
            submittedFrames == other.submittedFrames &&
            headlessFrames == other.headlessFrames &&
            droppedFramesLate == other.droppedFramesLate &&
            refusedFrames == other.refusedFrames &&
            droppedFramesDecode == other.droppedFramesDecode &&
            repeatedFrames == other.repeatedFrames &&
            audioUnderruns == other.audioUnderruns &&
            rebuffers == other.rebuffers &&
            droppedEvents == other.droppedEvents &&
            avDrift == other.avDrift &&
            videoDecodeFps.compareTo(other.videoDecodeFps) == 0 &&
            videoQueueDepth == other.videoQueueDepth &&
            audioQueueDepth == other.audioQueueDepth &&
            audioLatency == other.audioLatency &&
            audioLatencyQuality == other.audioLatencyQuality &&
            hardwareDecode == other.hardwareDecode &&
            ioBytesTotal == other.ioBytesTotal &&
            ioBytesPerSecond == other.ioBytesPerSecond &&
            decodeTimeP50 == other.decodeTimeP50 &&
            decodeTimeP95 == other.decodeTimeP95 &&
            presentLatenessP95 == other.presentLatenessP95 &&
            containerBitrate == other.containerBitrate &&
            syncMode == other.syncMode &&
            masterClock == other.masterClock &&
            audioLimitedFrames == other.audioLimitedFrames &&
            lostFrames == other.lostFrames &&
            damagedVideoInputs == other.damagedVideoInputs &&
            damagedAudioInputs == other.damagedAudioInputs &&
            transport == other.transport
    }

    override fun hashCode(): Int {
        var result = decodedVideoFrames.hashCode()
        result = 31 * result + submittedFrames.hashCode()
        result = 31 * result + headlessFrames.hashCode()
        result = 31 * result + droppedFramesLate.hashCode()
        result = 31 * result + refusedFrames.hashCode()
        result = 31 * result + droppedFramesDecode.hashCode()
        result = 31 * result + repeatedFrames.hashCode()
        result = 31 * result + audioUnderruns.hashCode()
        result = 31 * result + rebuffers.hashCode()
        result = 31 * result + droppedEvents.hashCode()
        result = 31 * result + avDrift.hashCode()
        result = 31 * result + videoDecodeFps.hashCode()
        result = 31 * result + videoQueueDepth.hashCode()
        result = 31 * result + audioQueueDepth.hashCode()
        result = 31 * result + audioLatency.hashCode()
        result = 31 * result + audioLatencyQuality.hashCode()
        result = 31 * result + hardwareDecode.hashCode()
        result = 31 * result + ioBytesTotal.hashCode()
        result = 31 * result + ioBytesPerSecond.hashCode()
        result = 31 * result + decodeTimeP50.hashCode()
        result = 31 * result + decodeTimeP95.hashCode()
        result = 31 * result + presentLatenessP95.hashCode()
        result = 31 * result + containerBitrate.hashCode()
        result = 31 * result + syncMode.hashCode()
        result = 31 * result + masterClock.hashCode()
        result = 31 * result + audioLimitedFrames.hashCode()
        result = 31 * result + lostFrames.hashCode()
        result = 31 * result + damagedVideoInputs.hashCode()
        result = 31 * result + damagedAudioInputs.hashCode()
        result = 31 * result + transport.hashCode()
        return result
    }

    override fun toString(): String =
        "PlaybackStats(decodedVideoFrames=$decodedVideoFrames, submittedFrames=$submittedFrames, " +
            "headlessFrames=$headlessFrames, droppedFramesLate=$droppedFramesLate, " +
            "refusedFrames=$refusedFrames, droppedFramesDecode=$droppedFramesDecode, " +
            "repeatedFrames=$repeatedFrames, audioUnderruns=$audioUnderruns, rebuffers=$rebuffers, " +
            "droppedEvents=$droppedEvents, avDrift=$avDrift, videoDecodeFps=$videoDecodeFps, " +
            "videoQueueDepth=$videoQueueDepth, audioQueueDepth=$audioQueueDepth, " +
            "audioLatency=$audioLatency, audioLatencyQuality=$audioLatencyQuality, " +
            "hardwareDecode=$hardwareDecode, ioBytesTotal=$ioBytesTotal, " +
            "ioBytesPerSecond=$ioBytesPerSecond, decodeTimeP50=$decodeTimeP50, " +
            "decodeTimeP95=$decodeTimeP95, presentLatenessP95=$presentLatenessP95, " +
            "containerBitrate=$containerBitrate, syncMode=$syncMode, masterClock=$masterClock, " +
            "audioLimitedFrames=$audioLimitedFrames, lostFrames=$lostFrames, " +
            "damagedVideoInputs=$damagedVideoInputs, damagedAudioInputs=$damagedAudioInputs, " +
            "transport=$transport)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        decodedVideoFrames: Long = this.decodedVideoFrames,
        submittedFrames: Long = this.submittedFrames,
        headlessFrames: Long = this.headlessFrames,
        droppedFramesLate: Long = this.droppedFramesLate,
        refusedFrames: Long = this.refusedFrames,
        droppedFramesDecode: Long = this.droppedFramesDecode,
        repeatedFrames: Long = this.repeatedFrames,
        audioUnderruns: Long = this.audioUnderruns,
        rebuffers: Long = this.rebuffers,
        droppedEvents: Long = this.droppedEvents,
        avDrift: Duration = this.avDrift,
        videoDecodeFps: Double = this.videoDecodeFps,
        videoQueueDepth: Duration = this.videoQueueDepth,
        audioQueueDepth: Duration = this.audioQueueDepth,
        audioLatency: Duration = this.audioLatency,
        audioLatencyQuality: LatencyQuality = this.audioLatencyQuality,
        hardwareDecode: HwdecStatus = this.hardwareDecode,
        ioBytesTotal: Long = this.ioBytesTotal,
        ioBytesPerSecond: Long = this.ioBytesPerSecond,
        decodeTimeP50: Duration = this.decodeTimeP50,
        decodeTimeP95: Duration = this.decodeTimeP95,
        presentLatenessP95: Duration = this.presentLatenessP95,
        containerBitrate: Long? = this.containerBitrate,
        syncMode: SyncMode = this.syncMode,
        masterClock: MasterClock = this.masterClock,
        audioLimitedFrames: Long = this.audioLimitedFrames,
        lostFrames: Long? = this.lostFrames,
        damagedVideoInputs: Long = this.damagedVideoInputs,
        damagedAudioInputs: Long = this.damagedAudioInputs,
        transport: TransportStats? = this.transport,
    ): PlaybackStats = PlaybackStats(
        decodedVideoFrames = decodedVideoFrames,
        submittedFrames = submittedFrames,
        headlessFrames = headlessFrames,
        droppedFramesLate = droppedFramesLate,
        refusedFrames = refusedFrames,
        droppedFramesDecode = droppedFramesDecode,
        repeatedFrames = repeatedFrames,
        audioUnderruns = audioUnderruns,
        rebuffers = rebuffers,
        droppedEvents = droppedEvents,
        avDrift = avDrift,
        videoDecodeFps = videoDecodeFps,
        videoQueueDepth = videoQueueDepth,
        audioQueueDepth = audioQueueDepth,
        audioLatency = audioLatency,
        audioLatencyQuality = audioLatencyQuality,
        hardwareDecode = hardwareDecode,
        ioBytesTotal = ioBytesTotal,
        ioBytesPerSecond = ioBytesPerSecond,
        decodeTimeP50 = decodeTimeP50,
        decodeTimeP95 = decodeTimeP95,
        presentLatenessP95 = presentLatenessP95,
        containerBitrate = containerBitrate,
        syncMode = syncMode,
        masterClock = masterClock,
        audioLimitedFrames = audioLimitedFrames,
        lostFrames = lostFrames,
        damagedVideoInputs = damagedVideoInputs,
        damagedAudioInputs = damagedAudioInputs,
        transport = transport,
    )

    /** The copy from before [lostFrames], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        decodedVideoFrames: Long = this.decodedVideoFrames,
        submittedFrames: Long = this.submittedFrames,
        headlessFrames: Long = this.headlessFrames,
        droppedFramesLate: Long = this.droppedFramesLate,
        refusedFrames: Long = this.refusedFrames,
        droppedFramesDecode: Long = this.droppedFramesDecode,
        repeatedFrames: Long = this.repeatedFrames,
        audioUnderruns: Long = this.audioUnderruns,
        rebuffers: Long = this.rebuffers,
        droppedEvents: Long = this.droppedEvents,
        avDrift: Duration = this.avDrift,
        videoDecodeFps: Double = this.videoDecodeFps,
        videoQueueDepth: Duration = this.videoQueueDepth,
        audioQueueDepth: Duration = this.audioQueueDepth,
        audioLatency: Duration = this.audioLatency,
        audioLatencyQuality: LatencyQuality = this.audioLatencyQuality,
        hardwareDecode: HwdecStatus = this.hardwareDecode,
        ioBytesTotal: Long = this.ioBytesTotal,
        ioBytesPerSecond: Long = this.ioBytesPerSecond,
        decodeTimeP50: Duration = this.decodeTimeP50,
        decodeTimeP95: Duration = this.decodeTimeP95,
        presentLatenessP95: Duration = this.presentLatenessP95,
        containerBitrate: Long? = this.containerBitrate,
        syncMode: SyncMode = this.syncMode,
        masterClock: MasterClock = this.masterClock,
        audioLimitedFrames: Long = this.audioLimitedFrames,
    ): PlaybackStats = copy(
        decodedVideoFrames = decodedVideoFrames,
        submittedFrames = submittedFrames,
        headlessFrames = headlessFrames,
        droppedFramesLate = droppedFramesLate,
        refusedFrames = refusedFrames,
        droppedFramesDecode = droppedFramesDecode,
        repeatedFrames = repeatedFrames,
        audioUnderruns = audioUnderruns,
        rebuffers = rebuffers,
        droppedEvents = droppedEvents,
        avDrift = avDrift,
        videoDecodeFps = videoDecodeFps,
        videoQueueDepth = videoQueueDepth,
        audioQueueDepth = audioQueueDepth,
        audioLatency = audioLatency,
        audioLatencyQuality = audioLatencyQuality,
        hardwareDecode = hardwareDecode,
        ioBytesTotal = ioBytesTotal,
        ioBytesPerSecond = ioBytesPerSecond,
        decodeTimeP50 = decodeTimeP50,
        decodeTimeP95 = decodeTimeP95,
        presentLatenessP95 = presentLatenessP95,
        containerBitrate = containerBitrate,
        syncMode = syncMode,
        masterClock = masterClock,
        audioLimitedFrames = audioLimitedFrames,
        lostFrames = lostFrames,
    )
}

public data class VideoSize(
    val width: Int,
    val height: Int,
    /** Pixel aspect ratio numerator over denominator. 1 to 1 for square pixels. */
    val pixelAspectNumerator: Int = 1,
    val pixelAspectDenominator: Int = 1,
) {
    /** The size to lay out at, after applying a non-square pixel aspect. */
    public val displayWidth: Int
        get() {
            if (pixelAspectDenominator == 0) return width
            // In Long: container SAR values are unvalidated Ints, and width * numerator can wrap
            // before the divide. Clamped rather than thrown, because this is display layout of
            // hostile metadata, not an allocation.
            val scaled = width.toLong() * pixelAspectNumerator.toLong() / pixelAspectDenominator.toLong()
            return scaled.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

    public val displayAspect: Float
        get() = if (height == 0) 0f else displayWidth.toFloat() / height.toFloat()

    /**
     * What is left of this size once [crop]'s edges are taken away, with the same pixel aspect, or
     * this size when [crop] is null or does not [fit][PictureCrop.fits] it. The display aspect of
     * the result is the aspect of what is left, which is why a cropped 1920 by 1088 picture shows
     * at exactly 16:9.
     */
    public fun cropped(crop: PictureCrop?): VideoSize {
        if (crop == null || crop.isEmpty || !crop.fits(width, height)) return this
        return copy(width = width - crop.left - crop.right, height = height - crop.top - crop.bottom)
    }
}

/**
 * Rows and columns at the edges of a stored picture that are not part of the image (#497).
 *
 * A container can say so: a Matroska track's `PixelCrop` elements, or an MP4 track's clean
 * aperture. Encoders use it to show 1080 lines of a 1088-line coded picture, cameras to hide sensor
 * margins, and remuxers to hide black bars without re-encoding. FFmpeg reads it and leaves applying
 * it to the player, as mpv and the `ffmpeg` command line do. The crop inside the bitstream itself,
 * such as an H.264 sequence parameter set's, is a different thing that the decoder has already
 * applied, so a picture never carries that one.
 *
 * Each count is in stored pixels, taken from the picture as it is stored, before it is mirrored,
 * turned or stretched by its pixel aspect. The size, the display aspect, the fit, the zoom and the
 * subtitles all use what is left.
 */
public data class PictureCrop(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
) {
    /** True when the crop takes nothing away. */
    public val isEmpty: Boolean get() = top == 0 && bottom == 0 && left == 0 && right == 0

    /**
     * True when no count is negative and at least one pixel of a [width] by [height] picture is
     * left each way. A crop that does not fit is ignored rather than trusted, with
     * [PlaybackWarning.CropIgnored], because it comes from a file and a file can say anything.
     */
    public fun fits(width: Int, height: Int): Boolean =
        top >= 0 && bottom >= 0 && left >= 0 && right >= 0 &&
            top.toLong() + bottom < height && left.toLong() + right < width
}

public enum class LoopMode {
    /** Play once and stop. */
    Off,

    /**
     * Repeat the current media item. Its next pass follows its end with no gap and no change of
     * status, as a gapless queue item follows the one before it (#467); see [QueueConfig].
     */
    One,

    /**
     * Repeat the whole queue: reaching the end of the last item wraps round to the first.
     *
     * With a queue of one item, or plain opened media, this repeats the current item exactly like
     * [One], because a whole queue of one IS the current item. A source that cannot seek refuses
     * the repeat with a typed warning and stays ended, rather than failing the session.
     */
    All,
}

public enum class SyncMode {
    /** Audio drives the clock when there is audio, video otherwise. The right default. */
    Auto,
    AudioMaster,
    VideoMaster,

    /**
     * A clock the caller owns drives playback, set with [KitePlayer.setExternalClock]: the audio
     * speeds up or slows down slightly to follow it, and the picture follows the audio. See
     * [ExternalClock]. Until a clock is set, playback runs on its audio clock, as [Auto] does, and
     * [PlaybackWarning.ExternalClockSilent] says so once.
     */
    ExternalMaster,
}

/** Which clock is actually in charge right now, as opposed to which was requested. */
public enum class MasterClock { None, Audio, Video }

/**
 * The evidence behind a sink's audio presentation timing.
 *
 * Reported in playback statistics and [AudioClockSnapshot]. A measured device timestamp does not
 * certify an external wireless route or the timing of a separately rendered display.
 */
public enum class LatencyQuality {
    /** The platform reports a real measured figure. */
    Exact,

    /** Timing derived from a platform estimate or fallback rather than a measured presentation. */
    Estimated,

    /** No usable figure at all. */
    Unreliable,
}

/**
 * How the current video track is being decoded.
 *
 * This is current decoder state, not the policy requested at open. It can change from a hardware
 * value to [Software] when a recoverable decoder failure causes a runtime fallback.
 */
public sealed class HwdecStatus {
    /** Decoding in software. */
    public data object Software : HwdecStatus()

    /** Hardware decoding, with frames staying in GPU memory all the way to the screen. */
    public data class HardwareZeroCopy(val kind: HwdecKind) : HwdecStatus()

    /**
     * Hardware decoding, but frames are downloaded to main memory before presentation. The FFmpeg
     * backend reports a VideoToolbox or Direct3D 11 decoder as [HardwareZeroCopy] at open and moves
     * to this status when the first frame is downloaded, so a renderer that draws the decoder's own
     * surface keeps the zero copy status (#846).
     */
    public data class HardwareWithDownload(val kind: HwdecKind) : HwdecStatus()
}

/**
 * A hardware decoding API.
 *
 * Backends use these values for ordered preference and report the active kind through [HwdecStatus].
 * A kind unsupported on the current platform is skipped; naming one does not make its platform API
 * available.
 */
public enum class HwdecKind {
    VideoToolbox,
    MediaCodec,
    Vaapi,
    D3d11va,
    Nvdec,
    /** The browser decodes and the engine never sees pixels. */
    WebCodecs,
}

public enum class FrameDropPolicy {
    /** Never drop. The picture stays complete and sync may drift on slow hardware. */
    Never,

    /** Drop frames whose presentation time has already passed. The default. */
    LateOnly,

    /**
     * Also throw packets away before decoding them, when the decoder cannot keep up.
     *
     * Everything [LateOnly] does, plus this: when a packet's timestamp is already half a second
     * behind the clock, it and every packet after it are dropped UNDECODED until the next
     * keyframe. That is the only drop with a clean edge, because every other frame in a group of
     * pictures references its neighbours: dropping one alone would leave the decoder producing
     * garbage rather than saving work.
     *
     * The cost is visible and is the reason this is not the default: the picture holds on its
     * last decoded frame until that keyframe arrives, which on a file with distant keyframes can
     * be a second or more. The gain is that a decoder losing the race stops losing it. Worth it
     * for 4K on weak hardware, not worth it otherwise.
     *
     * A keyframe is never dropped, and neither is a packet a precise seek still needs.
     * [PlaybackStats.droppedFramesDecode] counts what went.
     */
    LateAndDecode,
}

/** What a chapter is, as a Matroska file states it in its `ChapterSkipType` (#1294) or as the app says. See [Chapter.skipType]. */
public enum class ChapterSkipType {
    /** The opening credits, which a "Skip intro" button skips. */
    OpeningCredits,

    /** The credits at the end. */
    EndCredits,

    /** What happened in the episodes before. */
    Recap,

    /** A preview of the next episode. */
    NextPreview,

    /** A preview of the episode itself. */
    Preview,

    /** An advertisement. */
    Advertisement,

    /** An intermission. */
    Intermission,
}

/**
 * One chapter of the current media item, from the file's own table or from the app's list in
 * [MediaItem.chapters], and surfaced with [io.github.yuroyami.kiteplayer.KitePlayer.chapterAt],
 * seekToChapter and [PlayerEvent.ChapterChanged].
 *
 * An app that makes one for [MediaItem.chapters] needs only a start:
 *
 * ```kotlin
 * Chapter(start = 90.seconds, title = "The bridge")
 * Chapter(start = 12.seconds, end = 55.seconds, skipType = ChapterSkipType.OpeningCredits)
 * ```
 */
public class Chapter(
    /** The place in [PlayerSnapshot.chapters]. The player numbers an app's list itself. */
    public val index: Int = 0,
    public val start: Duration,
    /** Where it ends, or null when the list does not say, as for the last one. */
    public val end: Duration? = null,
    public val title: String? = null,
    /**
     * What the file or the app says this chapter is, such as the opening credits, for a button that
     * skips it, or null when it says nothing (#1294).
     */
    public val skipType: ChapterSkipType? = null,
    /**
     * The address of a picture for this chapter, from the app's list, or null (#1682). [KitePlayer.chapterPictureAt] reads
     * it, and the picture that a file holds inside a chapter, which has no address.
     */
    public val imageUri: String? = null,
    /** The address of a page about this chapter, from the app's list or the tag of an MP3 file, or null (#1682). */
    public val link: String? = null,
) {
    /** The constructor from before [skipType], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        index: Int,
        start: Duration,
        end: Duration?,
        title: String?,
    ) : this(
        index, start, end, title, skipType = null, imageUri = null, link = null,
    )

    /**
     * True when [positionMicros] falls inside this chapter: at or after [start], and before [end].
     *
     * The half-open reading is what makes a boundary belong to exactly one chapter. A null [end]
     * means the chapter runs to the end of the media, which is what a container writes for its last
     * one and sometimes for all of them.
     */
    internal fun holds(positionMicros: Long): Boolean =
        start.inWholeMicroseconds <= positionMicros &&
            (end == null || positionMicros < end.inWholeMicroseconds)

    /** [start] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val startMillis: Long get() = start.inWholeMilliseconds

    /** [end] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val endMillis: Long? get() = end?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Chapter) return false
        return index == other.index &&
            start == other.start &&
            end == other.end &&
            title == other.title &&
            skipType == other.skipType &&
            imageUri == other.imageUri &&
            link == other.link
    }

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + start.hashCode()
        result = 31 * result + end.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + skipType.hashCode()
        result = 31 * result + imageUri.hashCode()
        result = 31 * result + link.hashCode()
        return result
    }

    override fun toString(): String =
        "Chapter(index=$index, start=$start, end=$end, title=$title, skipType=$skipType, " +
            "imageUri=${imageUri?.let(::redactUri)}, link=${link?.let(::redactUri)})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        start: Duration = this.start,
        end: Duration? = this.end,
        title: String? = this.title,
        skipType: ChapterSkipType? = this.skipType,
        imageUri: String? = this.imageUri,
        link: String? = this.link,
    ): Chapter = Chapter(
        index = index,
        start = start,
        end = end,
        title = title,
        skipType = skipType,
        imageUri = imageUri,
        link = link,
    )

    /** The copy from before [skipType], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        index: Int = this.index,
        start: Duration = this.start,
        end: Duration? = this.end,
        title: String? = this.title,
    ): Chapter = Chapter(
        index, start, end, title, skipType = this.skipType, imageUri = this.imageUri, link = this.link,
    )

    public companion object {
        /** A chapter with its times in milliseconds, for [MediaItem.chapters]. For Java, which cannot make a [Duration]. */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        public fun ofMillis(
            startMillis: Long,
            endMillis: Long? = null,
            title: String? = null,
            skipType: ChapterSkipType? = null,
            imageUri: String? = null,
            link: String? = null,
        ): Chapter = Chapter(
            start = startMillis.milliseconds,
            end = endMillis?.milliseconds,
            title = title,
            skipType = skipType,
            imageUri = imageUri,
            link = link,
        )
    }
}

/**
 * The chapter whose span holds [positionMicros], or null when none does.
 *
 * The one place this question is answered. A position in a GAP between two chapters is in neither,
 * because [Chapter.end] counts. Searched from the end, so overlapping tables resolve to the latest
 * chapter that starts at or before the position.
 */
internal fun List<Chapter>.chapterHolding(positionMicros: Long): Chapter? =
    lastOrNull { it.holds(positionMicros) }

/**
 * A position playback announces when it crosses it. Set with
 * [io.github.yuroyami.kiteplayer.KitePlayer.setMarkers], announced as [PlayerEvent.MarkerReached].
 * [id] is the application's own name for it and means nothing to the engine.
 *
 * With [stops], playback also pauses there (#1814): the sound ends at [position], the last picture before it stays,
 * and `play` goes on from there with nothing missing. [PlayerSnapshot.stoppedAtMarker] says which marker it was. A
 * seek over the marker does not stop, and neither does a start at its position. When the marker is set less
 * than about half a second ahead of the sound, playback stops a moment after it instead.
 *
 * [resumeAfter] lets playback go on by itself after that time. A pause or a seek in between ends the wait, and
 * the player then stays paused.
 */
public class Marker(
    public val position: Duration,
    public val id: String,
    public val stops: Boolean = false,
    public val resumeAfter: Duration? = null,
    /** True for a dot at [position] on the seek bar of the ready-made controls (#1619). */
    public val showsOnSeekBar: Boolean = false,
) {
    /** The constructor from before [stops], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(position: Duration, id: String) : this(position, id, false, null)

    init {
        require(resumeAfter == null || resumeAfter >= Duration.ZERO) { "resumeAfter must not be negative, was $resumeAfter" }
    }

    /** [position] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val positionMillis: Long get() = position.inWholeMilliseconds

    /** [resumeAfter] in milliseconds, or null. For Java, which cannot read a [Duration] (#1241). */
    public val resumeAfterMillis: Long? get() = resumeAfter?.inWholeMilliseconds

    public companion object {
        /** A marker [positionMillis] milliseconds into the item. For Java, which cannot make a [Duration] (#1241). */
        @kotlin.jvm.JvmStatic
        public fun ofMillis(positionMillis: Long, id: String): Marker = Marker(positionMillis.milliseconds, id)

        /**
         * A marker that stops playback [positionMillis] milliseconds into the item, for [resumeAfterMillis] or, with
         * null, until `play`. For Java, which cannot make a [Duration] (#1241).
         */
        @kotlin.jvm.JvmStatic
        public fun stopAtMillis(positionMillis: Long, id: String, resumeAfterMillis: Long?): Marker =
            Marker(positionMillis.milliseconds, id, stops = true, resumeAfter = resumeAfterMillis?.milliseconds)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Marker) return false
        return position == other.position &&
            id == other.id &&
            stops == other.stops &&
            resumeAfter == other.resumeAfter &&
            showsOnSeekBar == other.showsOnSeekBar
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + stops.hashCode()
        result = 31 * result + resumeAfter.hashCode()
        result = 31 * result + showsOnSeekBar.hashCode()
        return result
    }

    override fun toString(): String =
        "Marker(position=$position, id=$id, stops=$stops, resumeAfter=$resumeAfter, showsOnSeekBar=$showsOnSeekBar)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        id: String = this.id,
        stops: Boolean = this.stops,
        resumeAfter: Duration? = this.resumeAfter,
        showsOnSeekBar: Boolean = this.showsOnSeekBar,
    ): Marker = Marker(
        position = position,
        id = id,
        stops = stops,
        resumeAfter = resumeAfter,
        showsOnSeekBar = showsOnSeekBar,
    )

    /** The copy from before [stops], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(position: Duration = this.position, id: String = this.id): Marker =
        copy(position = position, id = id, stops = stops, resumeAfter = resumeAfter)
}
