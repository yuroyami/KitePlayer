package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.KeptTracksText
import io.github.yuroyami.kiteplayer.internal.withoutQuery
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/**
 * Everything needed to come back to where playback was: the queue, the item, the position and
 * every setting. Taken with [KitePlayer.memento], handed back to [KitePlayer.restore]. A value
 * the application stores however it likes; no serialisation is imposed. [asProperties] is a flat
 * string form for applications that keep key-value text, and [fromProperties] reads it back.
 *
 * What the text form cannot carry: [MediaItem.io] factories, which nobody can store,
 * [MediaItem.videoFilter] and [MediaItem.audioFilter]. [asProperties] drops all three, and an item
 * that needs one is rebuilt by the application before [KitePlayer.restore]. Headers, raw open options, the format hint, the demux settings, the start position, the clip, the growth of
 * a file still being written, the title, artist and album, and whether an item runs into the
 * next are strings and travel. So do the
 * address, title and language of each [MediaItem.externalAudio] input, but not its [AudioSource.io],
 * the files of [MediaItem.parts], but not their [MediaPart.io],
 * the address of each [MediaItem.linkedFiles] file, but not its [LinkedFile.io], each value of the
 * [MediaItem.externalSubtitles] but the [SubtitleSource.io], and the address of the
 * [MediaItem.thumbnails], but not the [ThumbnailSource.io], and a [MediaItem.cover] with no [CoverSource.io]. The keys of [MediaItem.drm] travel too, and so
 * do [MediaItem.id] and [MediaItem.extras].
 *
 * These settings of the player stay behind, and the application sets them again:
 * [KitePlayer.setMarkers], [KitePlayer.setExternalClock], [KitePlayer.setKeyframeChoice],
 * [KitePlayer.setDuckLevel], [KitePlayer.setSubtitleSafeArea], [KitePlayer.setPictureCrop], [KitePlayer.setControlsInset] and
 * [KitePlayer.setSleepTimer], [KitePlayer.setReplayGain], [KitePlayer.setLoudnessTarget], [KitePlayer.setBinauralDownmix], [KitePlayer.setCrossfeed], [KitePlayer.setVocalRemoval] and
 * [KitePlayer.setOutputMode], [KitePlayer.setAudioPurpose] and [KitePlayer.setSubtitleLineFilter], as well as the [PlayerConfig] the player was built with. They belong
 * to the application or to the moment, not to what the viewer chose. Every other setting travels.
 *
 * Tracks are remembered by LANGUAGE rather than by id, because ids belong to one open of one
 * container and a memento outlives both.
 */
public class PlayerMemento(
    public val queue: List<MediaItem>,
    public val queueIndex: Int,
    public val position: Duration,
    public val speed: Double,
    public val preservePitch: Boolean,
    public val volume: Float,
    public val muted: Boolean,
    public val loop: LoopMode,
    public val shuffle: Boolean,
    public val subtitleDelay: Duration,
    public val audioDelay: Duration,
    /** The language of the audio track that was playing, or null when unknown or none. */
    public val audioLanguage: String?,
    /** The language of the subtitle track that was showing, or null when unknown or none. */
    public val subtitleLanguage: String?,
    /** True when the media had subtitle tracks and none was selected: the viewer turned them off. */
    public val subtitlesOff: Boolean,
    /** The language of the second subtitle track that was showing, or null when none was. */
    public val secondarySubtitleLanguage: String? = null,
    /** Stereo balance. An accessibility setting, so it travels. */
    public val balance: Float = 0f,
    public val equalizer: EqualizerSettings = EqualizerSettings.Flat,
    /** Subtitle size, place and styling. Accessibility settings, so they travel. */
    public val subtitleScale: Float = 1f,
    public val subtitlePosition: Float = 1f,
    /** Whether only the forced pictures of an image subtitle track drew (#513). */
    public val forcedPicturesOnly: Boolean = false,
    public val subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
    public val videoScale: VideoScale = VideoScale.Fit,
    public val videoTransform: VideoTransform = VideoTransform.Identity,
    public val videoAdjustments: VideoAdjustments = VideoAdjustments.Identity,
    public val renderQuality: RenderQuality = RenderQuality.Off,
    /** False when the viewer was playing sound only. */
    public val videoEnabled: Boolean = true,
    /**
     * The shuffled play order, as positions into [queue], when [shuffle] was on. Empty when shuffle
     * was off. [KitePlayer.restore] continues this order rather than drawing a new one, so the
     * items already heard do not come round again.
     */
    public val queueOrder: List<Int> = emptyList(),
    public val hdrPolicy: HdrPolicy = HdrPolicy.Auto,
    /** What the two front speakers played. An accessibility setting, so it travels (#462). */
    public val stereoMode: StereoMode = StereoMode.Stereo,
    /** Whether the night mode was on (#442). A listening setting, so it travels. */
    public val nightMode: Boolean = false,
    /** How far the dialogue was raised or lowered in a downmix, in decibels (#442). It travels. */
    public val dialogueLevelDb: Float = 0f,
    /** How far the pitch was moved, in semitones (#465). It travels with the speed. */
    public val pitchSemitones: Double = 0.0,
    /** Whether the silent stretches were shortened (#429). A listening setting, so it travels. */
    public val skipSilence: Boolean = false,
    /** Where the viewer looked into a 360 degree video (#460), so a restore looks there again. */
    public val sphericalView: SphericalView = SphericalView(),
    /** Whether flashing video was dimmed. An accessibility setting, so it travels (#914). */
    public val flashGuard: FlashGuard = FlashGuard.FollowSystem,
    /** The A of the A-B loop, or null when none was armed. It belongs to the player, so it travels (#914). */
    public val abLoopA: Duration? = null,
    /** The B of the A-B loop, or null when it ran to the end of the media or none was armed. */
    public val abLoopB: Duration? = null,
    /** What the player showed of a stereo 3D video (#1217). A viewing setting, so it travels. */
    public val stereo3dMode: Stereo3dMode = Stereo3dMode.PrimaryEye,
    /** Which track of [audioLanguage] played, or null when the memento names only the language (#1160). */
    public val audioTrack: TrackMemento? = null,
    /** Which track of [subtitleLanguage] showed, or null when the memento names only the language. */
    public val subtitleTrack: TrackMemento? = null,
    /** Which track of [secondarySubtitleLanguage] showed, or null when the memento names only the language. */
    public val secondarySubtitleTrack: TrackMemento? = null,
    /** The bitrate limit of [KitePlayer.setVariantLimits], or null for none (#1175). */
    public val maxBitrate: Long? = null,
    /** The picture height limit of [KitePlayer.setVariantLimits], or null for none. */
    public val maxVideoHeight: Int? = null,
    /** The id of the output device the app chose, or null for the default one (#1182). */
    public val audioOutputDevice: String? = null,
    /**
     * Which picture track played, for a film that holds more than one, or null (#1848). Its place counts
     * all pictures of the film.
     */
    public val videoTrack: TrackMemento? = null,
    /** Whether the queue stopped at the end of each item (#1757). It belongs to the viewer, so it travels. */
    public val pauseAtItemEnd: Boolean = false,
    /**
     * When playback stopped, in milliseconds since 1970, or null when [PlayerConfig.resumeRewind] is empty or nothing
     * played. For a player that played, it is the time of the memento (#1809).
     */
    public val stoppedAtMillis: Long? = null,
    /** What the times of the subtitle lines were multiplied by (#1762). It travels with [subtitleDelay]. */
    public val subtitleStretch: Double = 1.0,
    /** The same for the second subtitle track. */
    public val secondarySubtitleStretch: Double = 1.0,
    /**
     * The furthest place that was seen of each item of [queue], in its order, as [Progress.furthest] says it
     * (#1810). Empty when nothing was seen yet.
     */
    public val furthestPositions: List<Duration> = emptyList(),
    /** The sound delay of each output, as [PlayerSnapshot.audioDelays] says it, or null for one that counts for all (#1753). */
    public val audioDelays: Map<String, Duration>? = null,
    /** Whether black bars are cut (#1649). [KitePlayer.setPictureCrop] stays behind, because it fits one film only. */
    public val cutsBlackBars: Boolean = false,
    /** Which camera of a stream showed, by its number and its name, or null for a film with one (#1592). */
    public val cameraAngle: TrackMemento? = null,
    /** The choice of tracks that the next items play too, or null when there was none. See [KitePlayer.setKeptTracks]. */
    public val keptTracks: KeptTracks? = null,
) {
    /** The constructor from before [stereo3dMode] and what follows it, kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        queue: List<MediaItem>,
        queueIndex: Int,
        position: Duration,
        speed: Double,
        preservePitch: Boolean,
        volume: Float,
        muted: Boolean,
        loop: LoopMode,
        shuffle: Boolean,
        subtitleDelay: Duration,
        audioDelay: Duration,
        audioLanguage: String?,
        subtitleLanguage: String?,
        subtitlesOff: Boolean,
        secondarySubtitleLanguage: String? = null,
        balance: Float = 0f,
        equalizer: EqualizerSettings = EqualizerSettings.Flat,
        subtitleScale: Float = 1f,
        subtitlePosition: Float = 1f,
        forcedPicturesOnly: Boolean = false,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = null,
        videoScale: VideoScale = VideoScale.Fit,
        videoTransform: VideoTransform = VideoTransform.Identity,
        videoAdjustments: VideoAdjustments = VideoAdjustments.Identity,
        renderQuality: RenderQuality = RenderQuality.Off,
        videoEnabled: Boolean = true,
        queueOrder: List<Int> = emptyList(),
        hdrPolicy: HdrPolicy = HdrPolicy.Auto,
        stereoMode: StereoMode = StereoMode.Stereo,
        nightMode: Boolean = false,
        dialogueLevelDb: Float = 0f,
        pitchSemitones: Double = 0.0,
        skipSilence: Boolean = false,
        sphericalView: SphericalView = SphericalView(),
        flashGuard: FlashGuard = FlashGuard.FollowSystem,
        abLoopA: Duration? = null,
        abLoopB: Duration? = null,
    ) : this(
        queue, queueIndex, position, speed, preservePitch, volume, muted, loop, shuffle,
        subtitleDelay, audioDelay, audioLanguage, subtitleLanguage, subtitlesOff,
        secondarySubtitleLanguage, balance, equalizer, subtitleScale, subtitlePosition,
        forcedPicturesOnly, subtitleStyle, videoScale, videoTransform, videoAdjustments,
        renderQuality, videoEnabled, queueOrder, hdrPolicy, stereoMode, nightMode, dialogueLevelDb,
        pitchSemitones, skipSilence, sphericalView, flashGuard, abLoopA, abLoopB,
        stereo3dMode = Stereo3dMode.PrimaryEye,
    )

    /**
     * Flat string pairs, version-stamped. Keys: `version`, `queue.size`, then per item
     * `queue.N.uri`, `queue.N.formatHint`, `queue.N.startPosition` (microseconds),
     * `queue.N.clipStart` and `queue.N.clipEnd` (microseconds) for a clipped item,
     * `queue.N.growth` (microseconds) for a file still being written,
     * `queue.N.title`, `queue.N.artist`, `queue.N.album`, `queue.N.id`, `queue.N.extra.<name>` for each
     * of [MediaItem.extras], `queue.N.audioContent` when it is not
     * automatic, `queue.N.isLive` when the item says it, `queue.N.replayGainDb` when the item has one, `queue.N.loudness.lufs` and
     * `queue.N.loudness.peak` when its loudness is known, `queue.N.header.<name>`,
     * `queue.N.drm.key.<key id>` for each key of [DrmConfig.keys],
     * `queue.N.option.<key>`, `queue.N.demux.<field>`, for each external audio input
     * `queue.N.mirror.M.uri`, `.formatHint`, `.header.<name>` and `.option.<name>` for each of [MediaItem.mirrors],
     * `queue.N.part.M.uri`, `.clipStart`, `.clipEnd` and `.title` for each of [MediaItem.parts],
     * `queue.N.externalAudio.M.uri`, `.title` and `.language`, for each external subtitle
     * `queue.N.externalSubtitle.M.uri`, `.title`, `.language`, `.encoding`, `.delay`, `.stretch`,
     * `.selectImmediately` and `.added` for one that was added while the item played,
     * for each linked file `queue.N.linkedFile.M.uri`, `queue.N.thumbnails.uri` and
     * `queue.N.thumbnailsFromVideo`, `queue.N.cover.uri`, `queue.N.cover.preferFile`, `queue.N.keepsFileChapters`, `queue.N.chaptersUri`,
     * `queue.N.stillDuration`, `queue.N.viewerRules.seeking`, `queue.N.viewerRules.fasterSpeed`,
     * for each chapter `queue.N.chapter.M.start`, `end`, `title`, `skipType`, `imageUri` and `link`, and for each interstitial `queue.N.interstitial.M.at`,
     * `.skippable`, `.once`, `.resumeOffset`, `.playoutLimit`, `.skipAfter`,
     * `.assetSkipAfter.K` and `.link.K`, with the keys of each asset after
     * `queue.N.interstitial.M.asset.K.`; then `queueOrder` as space-separated
     * positions when there is one, one key per setting, durations in microseconds, and
     * `audioLanguage`, `subtitleLanguage` and `audioOutputDevice` only when known, and for each of
     * the three tracks
     * that was selected its `.place`, `.title` and `.channels`, as `audioTrack.place` or `videoTrack.place`,
     * and the same for `cameraAngle`. `keptTracks` says what the next items play too.
     *
     * The text carries credentials by default (#915): each address whole, its query string and any
     * login in it included, each request header's value, an `Authorization` header among them, and
     * each key of [DrmConfig.keys], because [fromProperties] needs them to play the queue again.
     * Store it as you would store a password. With `asProperties(includeSecrets = false)` the
     * addresses lose their query strings and logins, and the headers, the keys and the open options are left out, so
     * the text can be kept or backed up as it is. The app supplies them again on restore.
     */
    public fun asProperties(): Map<String, String> = asProperties(includeSecrets = true)

    /** [asProperties], with the credentials it carries kept only when [includeSecrets] is true (#915). */
    @OptIn(KitePlayerLowLevelApi::class)
    public fun asProperties(includeSecrets: Boolean): Map<String, String> = buildMap {
        put("version", FORMAT_VERSION.toString())
        put("queue.size", queue.size.toString())
        queue.forEachIndexed { n, item -> putItem("queue.$n.", item, includeSecrets) }
        put("queueIndex", queueIndex.toString())
        if (queueOrder.isNotEmpty()) put("queueOrder", queueOrder.joinToString(" "))
        put("position", position.inWholeMicroseconds.toString())
        put("speed", speed.toString())
        put("preservePitch", preservePitch.toString())
        put("volume", volume.toString())
        put("muted", muted.toString())
        put("loop", loop.name)
        put("shuffle", shuffle.toString())
        put("subtitleDelay", subtitleDelay.inWholeMicroseconds.toString())
        put("subtitleStretch", subtitleStretch.toString())
        put("secondarySubtitleStretch", secondarySubtitleStretch.toString())
        if (furthestPositions.isNotEmpty()) put("furthestPositions", furthestPositions.joinToString(" ") { it.inWholeMicroseconds.toString() })
        put("cutsBlackBars", cutsBlackBars.toString())
        audioDelays?.let { delays ->
            put("audioDelays.size", delays.size.toString())
            delays.entries.forEachIndexed { at, (output, delay) ->
                put("audioDelays.$at.output", output)
                put("audioDelays.$at.delay", delay.inWholeMicroseconds.toString())
            }
        }
        put("audioDelay", audioDelay.inWholeMicroseconds.toString())
        audioLanguage?.let { put("audioLanguage", it) }
        subtitleLanguage?.let { put("subtitleLanguage", it) }
        putTrack("videoTrack.", videoTrack)
        putTrack("cameraAngle.", cameraAngle)
        keptTracks?.let { put("keptTracks", KeptTracksText.write(it)) }
        put("pauseAtItemEnd", pauseAtItemEnd.toString())
        stoppedAtMillis?.let { put("stoppedAtMillis", it.toString()) }
        putTrack("audioTrack.", audioTrack)
        putTrack("subtitleTrack.", subtitleTrack)
        putTrack("secondarySubtitleTrack.", secondarySubtitleTrack)
        put("subtitlesOff", subtitlesOff.toString())
        secondarySubtitleLanguage?.let { put("secondarySubtitleLanguage", it) }
        put("balance", balance.toString())
        put("stereoMode", stereoMode.name)
        put("nightMode", nightMode.toString())
        put("dialogueLevelDb", dialogueLevelDb.toString())
        put("pitchSemitones", pitchSemitones.toString())
        put("skipSilence", skipSilence.toString())
        put("equalizer.preampDb", equalizer.preampDb.toString())
        put("equalizer.gainsDb", equalizer.gainsDb.joinToString(" "))
        if (equalizer.filters.isNotEmpty()) {
            put("equalizer.filters", equalizer.filters.joinToString(";") { "${it.kind.name} ${it.frequencyHz} ${it.gainDb} ${it.q}" })
        }
        put("subtitleScale", subtitleScale.toString())
        put("subtitlePosition", subtitlePosition.toString())
        put("forcedPicturesOnly", forcedPicturesOnly.toString())
        put("videoScale", videoScale.name)
        put("videoEnabled", videoEnabled.toString())
        put("transform.zoom", videoTransform.zoom.toString())
        put("transform.panX", videoTransform.panX.toString())
        put("transform.panY", videoTransform.panY.toString())
        videoTransform.aspectOverride?.let { put("transform.aspectOverride", it.toString()) }
        put("transform.rotation", videoTransform.rotationDegrees.toString())
        put("transform.mirrorHorizontal", videoTransform.mirrorHorizontal.toString())
        put("transform.mirrorVertical", videoTransform.mirrorVertical.toString())
        put("view.yaw", sphericalView.yaw.toString())
        put("view.pitch", sphericalView.pitch.toString())
        put("view.roll", sphericalView.roll.toString())
        put("view.fieldOfView", sphericalView.fieldOfView.toString())
        put("view.projected", sphericalView.projected.toString())
        put("adjust.brightness", videoAdjustments.brightness.toString())
        put("adjust.contrast", videoAdjustments.contrast.toString())
        put("adjust.saturation", videoAdjustments.saturation.toString())
        put("adjust.hueDegrees", videoAdjustments.hueDegrees.toString())
        put("adjust.gamma", videoAdjustments.gamma.toString())
        if (!videoAdjustments.colors.isIdentity) put("adjust.colors", videoAdjustments.colors.values.joinToString(","))
        put("quality.dither", renderQuality.dither.toString())
        put("quality.deband", renderQuality.deband.toString())
        put("quality.debandThreshold", renderQuality.debandThreshold.toString())
        put("quality.debandRange", renderQuality.debandRange.toString())
        put("quality.debandGrain", renderQuality.debandGrain.toString())
        put("quality.scaler", renderQuality.scaler.name)
        put("quality.linearLight", renderQuality.linearLight.toString())
        put("quality.animationUpscaler", renderQuality.animationUpscaler.name)
        put("quality.smoothMotion", renderQuality.smoothMotion.toString())
        put("hdrPolicy", hdrPolicy.name)
        put("flashGuard", flashGuard.name)
        maxBitrate?.let { put("maxBitrate", it.toString()) }
        maxVideoHeight?.let { put("maxVideoHeight", it.toString()) }
        put("stereo3dMode", stereo3dMode.name)
        abLoopA?.let { put("abLoopA", it.inWholeMicroseconds.toString()) }
        abLoopB?.let { put("abLoopB", it.inWholeMicroseconds.toString()) }
        audioOutputDevice?.let { put("audioOutputDevice", it) }
        subtitleStyle?.let { style ->
            put("subtitleStyle.present", "true")
            put("subtitleStyle.backgroundPaddingPx", style.backgroundPaddingPx.toString())
            style.fontFamily?.let { put("subtitleStyle.fontFamily", it) }
            style.fontSizePx?.let { put("subtitleStyle.fontSizePx", it.toString()) }
            style.primaryColor?.let { put("subtitleStyle.primaryColor", it.toString()) }
            style.outlineColor?.let { put("subtitleStyle.outlineColor", it.toString()) }
            style.outlineWidthPx?.let { put("subtitleStyle.outlineWidthPx", it.toString()) }
            style.shadowColor?.let { put("subtitleStyle.shadowColor", it.toString()) }
            style.shadowOffsetPx?.let { put("subtitleStyle.shadowOffsetPx", it.toString()) }
            style.backgroundColor?.let { put("subtitleStyle.backgroundColor", it.toString()) }
            style.bold?.let { put("subtitleStyle.bold", it.toString()) }
            style.italic?.let { put("subtitleStyle.italic", it.toString()) }
        }
    }

    public companion object {
        /** The version [asProperties] stamps. [fromProperties] also reads every older one. */
        public const val FORMAT_VERSION: Int = 14

        /**
         * Reads what [asProperties] wrote.
         *
         * Declared for Swift and Objective-C, where an undeclared exception ends the app (#652): a
         * memento written by a newer build, as after going back from a test build, is refused here
         * at every launch until the stored text changes.
         *
         * @throws IllegalArgumentException when the version is missing or outside 1 to
         *         [FORMAT_VERSION], when a required key is missing, or when a value does not parse.
         */
        @Throws(IllegalArgumentException::class)
        public fun fromProperties(properties: Map<String, String>): PlayerMemento {
            val version = properties["version"]?.toIntOrNull()
            // Version 1 knew nothing about balance, the equaliser or any picture and subtitle
            // setting, version 2 nothing about the demux settings, version 3 nothing about the
            // item titles or the shuffle order, version 4 nothing about the variant limits or the
            // HDR policy, version 5 nothing about an item's audio content, version 6 nothing
            // about the programme an item plays, version 7 nothing about an item's clip,
            // version 8 nothing about an item that runs into the next, version 9 nothing
            // about an item's external audio, version 10 nothing about an item's linked files
            // or the edition it plays, version 11 nothing about the view into a 360 degree
            // video, version 12 nothing about a growing item, the flash guard or the A-B loop,
            // and version 13 nothing about an item's subtitle and thumbnail files, its interstitials,
            // the pictures made from its video, the keys of a protected item, the app's own id, texts,
            // cover and chapters of an item, how long a photo stays or the 3D mode.
            // Each reads back with the defaults for those, which is what a player that had never
            // been told about them would have had anyway.
            require(version != null && version in 1..FORMAT_VERSION) {
                "unsupported memento format version $version; this build reads 1 to $FORMAT_VERSION"
            }
            fun need(key: String): String = requireNotNull(properties[key]) { "memento is missing $key" }
            // The headers, open options, DRM keys and extras of every item, from one walk through the keys: a walk
            // for each item took seconds for a queue of thousands (#1205). Each map is kept under what
            // its keys start with, `queue.0.` or `queue.0.interstitial.0.asset.0.`.
            val headers = HashMap<String, MutableMap<String, String>>()
            val options = HashMap<String, MutableMap<String, String>>()
            val drmKeys = HashMap<String, MutableMap<String, String>>()
            val extras = HashMap<String, MutableMap<String, String>>()
            for ((key, value) in properties) {
                if (!key.startsWith(QUEUE_PREFIX)) continue
                val header = key.indexOf(".header.").let { if (it < 0) Int.MAX_VALUE else it }
                val option = key.indexOf(".option.").let { if (it < 0) Int.MAX_VALUE else it }
                val drmKey = key.indexOf(".drm.key.").let { if (it < 0) Int.MAX_VALUE else it }
                val extra = key.indexOf(".extra.").let { if (it < 0) Int.MAX_VALUE else it }
                // The first marker counts, because the name of a header can hold the text of another.
                val dot = minOf(minOf(header, option), minOf(drmKey, extra))
                if (dot == Int.MAX_VALUE) continue
                val (into, marker) = when (dot) {
                    header -> headers to "header."
                    option -> options to "option."
                    extra -> extras to "extra."
                    else -> drmKeys to "drm.key."
                }
                into.getOrPut(key.substring(0, dot + 1)) { LinkedHashMap() }[key.substring(dot + 1 + marker.length)] = value
            }

            fun itemAt(at: String): MediaItem = MediaItem(
                uri = need("${at}uri"),
                headers = headers[at].orEmpty(),
                startPosition = properties["${at}startPosition"]?.toLong()?.microseconds,
                formatHint = properties["${at}formatHint"],
                openOptions = options[at].orEmpty(),
                demux = demuxFrom(properties, "${at}demux."),
                title = properties["${at}title"],
                artist = properties["${at}artist"],
                album = properties["${at}album"],
                audioContent = properties["${at}audioContent"]?.let(AudioContent::valueOf) ?: AudioContent.Automatic,
                clip = properties["${at}clipStart"]?.let { start ->
                    MediaClip(start.toLong().microseconds, properties["${at}clipEnd"]?.toLong()?.microseconds)
                },
                runsIntoNext = properties["${at}runsIntoNext"]?.toBooleanStrict() ?: false,
                growth = properties["${at}growth"]?.let { FileGrowth(it.toLong().microseconds) },
                // One uri key for each input, so the keys bound the count as they bound the queue.
                externalAudio = generateSequence(0) { it + 1 }
                    .map { m -> "${at}externalAudio.$m." }
                    .takeWhile { prefix -> "${prefix}uri" in properties }
                    .map { prefix ->
                        AudioSource(
                            uri = properties.getValue("${prefix}uri"),
                            title = properties["${prefix}title"],
                            language = properties["${prefix}language"],
                        )
                    }
                    .toList(),
                externalSubtitles = generateSequence(0) { it + 1 }
                    .map { m -> "${at}externalSubtitle.$m." }
                    .takeWhile { prefix -> "${prefix}uri" in properties }
                    .map { prefix ->
                        SubtitleSource(
                            uri = properties.getValue("${prefix}uri"),
                            title = properties["${prefix}title"],
                            language = properties["${prefix}language"],
                            selectImmediately = properties["${prefix}selectImmediately"]?.toBooleanStrict() ?: false,
                            encoding = properties["${prefix}encoding"],
                            timing = SubtitleTiming(
                                delay = properties["${prefix}delay"]?.toLong()?.microseconds ?: Duration.ZERO,
                                stretch = properties["${prefix}stretch"]?.toDouble() ?: 1.0,
                            ),
                        ).let { if (properties["${prefix}added"] == "true") it.asAdded(it.selectImmediately) else it }
                    }
                    .toList(),
                mirrors = generateSequence(0) { it + 1 }
                    .map { m -> "${at}mirror.$m." }
                    .takeWhile { prefix -> "${prefix}uri" in properties }
                    .map { prefix ->
                        MediaMirror(
                            uri = properties.getValue("${prefix}uri"),
                            headers = headers[prefix].orEmpty(),
                            formatHint = properties["${prefix}formatHint"],
                            openOptions = options[prefix].orEmpty(),
                        )
                    }
                    .toList(),
                isLive = properties["${at}isLive"]?.toBooleanStrict(),
                chaptersUri = properties["${at}chaptersUri"],
                parts = generateSequence(0) { it + 1 }
                    .map { m -> "${at}part.$m." }
                    .takeWhile { "${it}uri" in properties }
                    .map { from ->
                        MediaPart(
                            uri = properties.getValue("${from}uri"),
                            clip = properties["${from}clipStart"]?.let { start -> MediaClip(start.toLong().microseconds, properties["${from}clipEnd"]?.toLong()?.microseconds) },
                            title = properties["${from}title"],
                        )
                    }
                    .toList(),
                thumbnails = properties["${at}thumbnails.uri"]?.let { ThumbnailSource(it) },
                linkedFiles = generateSequence(0) { it + 1 }
                    .map { m -> "${at}linkedFile.$m.uri" }
                    .takeWhile { it in properties }
                    .map { LinkedFile(properties.getValue(it)) }
                    .toList(),
                interstitials = generateSequence(0) { it + 1 }
                    .map { m -> "${at}interstitial.$m." }
                    .takeWhile { prefix -> "${prefix}at" in properties }
                    .map { prefix ->
                        Interstitial(
                            at = durationFromMemento(properties.getValue("${prefix}at")),
                            assets = generateSequence(0) { it + 1 }
                                .map { k -> "${prefix}asset.$k." }
                                .takeWhile { "${it}uri" in properties }
                                .map(::itemAt)
                                .toList(),
                            skippable = properties["${prefix}skippable"]?.toBooleanStrict() ?: true,
                            once = properties["${prefix}once"]?.toBooleanStrict() ?: false,
                            resumeOffset = need("${prefix}resumeOffset").takeIf { it != "played" }?.let(::durationFromMemento),
                            playoutLimit = properties["${prefix}playoutLimit"]?.let(::durationFromMemento),
                            skipAfter = properties["${prefix}skipAfter"]?.let(::durationFromMemento) ?: Duration.ZERO,
                            assetSkipAfter = generateSequence(0) { it + 1 }
                                .map { k -> properties["${prefix}assetSkipAfter.$k"] }
                                .takeWhile { it != null }
                                .map { durationFromMemento(checkNotNull(it)) }
                                .toList(),
                            // An asset without a link has an empty one, so the list ends at the first that is not there.
                            links = generateSequence(0) { it + 1 }
                                .map { k -> properties["${prefix}link.$k"] }
                                .takeWhile { it != null }
                                .map { it?.ifEmpty { null } }
                                .toList(),
                        )
                    }
                    .toList(),
                chapters = generateSequence(0) { it + 1 }
                    .map { m -> "${at}chapter.$m." }
                    .takeWhile { properties["${it}start"] != null }
                    .mapIndexed { m, into ->
                        Chapter(
                            index = m,
                            start = need("${into}start").toLong().microseconds,
                            end = properties["${into}end"]?.toLong()?.microseconds,
                            title = properties["${into}title"],
                            skipType = properties["${into}skipType"]?.let(ChapterSkipType::valueOf),
                            imageUri = properties["${into}imageUri"],
                            link = properties["${into}link"],
                        )
                    }.toList(),
                stillDuration = properties["${at}stillDuration"]?.let(::durationFromMemento),
                keepsFileChapters = properties["${at}keepsFileChapters"]?.toBooleanStrict() ?: false,
                viewerRules = ViewerRules(
                    seeking = properties["${at}viewerRules.seeking"]?.let(ViewerSeeking::valueOf) ?: ViewerSeeking.Anywhere,
                    fasterSpeed = properties["${at}viewerRules.fasterSpeed"]?.toBooleanStrict() ?: true,
                ),
                thumbnailsFromVideo = properties["${at}thumbnailsFromVideo"]?.toBooleanStrict(),
                replayGainDb = properties["${at}replayGainDb"]?.toFloat(),
                loudness = properties["${at}loudness.lufs"]?.let {
                    MeasuredLoudness(it.toFloat(), properties["${at}loudness.peak"]?.toFloat() ?: 1f)
                },
                drm = drmKeys[at]?.let { DrmConfig(keys = it) },
                id = properties["${at}id"],
                extras = extras[at].orEmpty(),
                cover = properties["${at}cover.uri"]?.let {
                    CoverSource(it, preferFile = properties["${at}cover.preferFile"]?.toBooleanStrict() ?: false)
                },
            )

            val size = need("queue.size").toInt()
            require(size >= 0) { "queue.size must not be negative, was $size" }
            // Checked before anything is allocated: every item needs its own uri key, so a size
            // above the number of keys is a lie, and trusting it ran out of memory (#214).
            require(size <= properties.size) { "queue.size $size is more than the ${properties.size} keys hold" }
            val queue = List(size) { n -> itemAt("queue.$n.") }
            return PlayerMemento(
                queue = queue,
                queueIndex = need("queueIndex").toInt(),
                position = need("position").toLong().microseconds,
                speed = need("speed").toDouble(),
                preservePitch = need("preservePitch").toBooleanStrict(),
                volume = need("volume").toFloat(),
                muted = need("muted").toBooleanStrict(),
                loop = LoopMode.valueOf(need("loop")),
                shuffle = need("shuffle").toBooleanStrict(),
                subtitleDelay = need("subtitleDelay").toLong().microseconds,
                subtitleStretch = properties["subtitleStretch"]?.toDouble() ?: 1.0,
                secondarySubtitleStretch = properties["secondarySubtitleStretch"]?.toDouble() ?: 1.0,
                furthestPositions = properties["furthestPositions"]
                    ?.split(" ")?.filter { it.isNotBlank() }?.map { it.toLong().microseconds }.orEmpty(),
                cutsBlackBars = properties["cutsBlackBars"]?.toBooleanStrict() ?: false,
                audioDelays = properties["audioDelays.size"]?.toInt()?.let { size ->
                    (0 until size).associate { need("audioDelays.$it.output") to need("audioDelays.$it.delay").toLong().microseconds }
                },
                audioDelay = need("audioDelay").toLong().microseconds,
                audioLanguage = properties["audioLanguage"],
                subtitleLanguage = properties["subtitleLanguage"],
                subtitlesOff = need("subtitlesOff").toBooleanStrict(),
                secondarySubtitleLanguage = properties["secondarySubtitleLanguage"],
                videoTrack = properties.track("videoTrack."),
                cameraAngle = properties.track("cameraAngle."),
                keptTracks = properties["keptTracks"]?.let(KeptTracksText::read),
                pauseAtItemEnd = properties["pauseAtItemEnd"]?.toBooleanStrict() ?: false,
                stoppedAtMillis = properties["stoppedAtMillis"]?.toLong(),
                audioTrack = properties.track("audioTrack."),
                subtitleTrack = properties.track("subtitleTrack."),
                secondarySubtitleTrack = properties.track("secondarySubtitleTrack."),
                balance = properties["balance"]?.toFloat() ?: 0f,
                stereoMode = properties["stereoMode"]?.let { StereoMode.valueOf(it) } ?: StereoMode.Stereo,
                nightMode = properties["nightMode"]?.toBooleanStrict() ?: false,
                dialogueLevelDb = properties["dialogueLevelDb"]?.toFloat() ?: 0f,
                pitchSemitones = properties["pitchSemitones"]?.toDouble() ?: 0.0,
                skipSilence = properties["skipSilence"]?.toBooleanStrict() ?: false,
                equalizer = EqualizerSettings(
                    gainsDb = properties["equalizer.gainsDb"]
                        ?.split(" ")?.filter { it.isNotBlank() }?.map { it.toFloat() }
                        ?: EqualizerSettings.Flat.gainsDb,
                    preampDb = properties["equalizer.preampDb"]?.toFloat() ?: 0f,
                    filters = properties["equalizer.filters"]?.split(";")?.map { filter ->
                        val (kind, hertz, gain, q) = filter.split(" ")
                        EqualizerFilter(EqualizerFilterKind.valueOf(kind), hertz.toFloat(), gain.toFloat(), q.toFloat())
                    } ?: emptyList(),
                ),
                subtitleScale = properties["subtitleScale"]?.toFloat() ?: 1f,
                subtitlePosition = properties["subtitlePosition"]?.toFloat() ?: 1f,
                forcedPicturesOnly = properties["forcedPicturesOnly"]?.toBooleanStrict() ?: false,
                subtitleStyle = subtitleStyleFrom(properties),
                videoScale = properties["videoScale"]?.let { VideoScale.valueOf(it) } ?: VideoScale.Fit,
                videoTransform = VideoTransform(
                    aspectOverride = properties["transform.aspectOverride"]?.toFloat(),
                    zoom = properties["transform.zoom"]?.toFloat() ?: 1f,
                    panX = properties["transform.panX"]?.toFloat() ?: 0f,
                    panY = properties["transform.panY"]?.toFloat() ?: 0f,
                    rotationDegrees = properties["transform.rotation"]?.toInt() ?: 0,
                    mirrorHorizontal = properties["transform.mirrorHorizontal"]?.toBooleanStrict() ?: false,
                    mirrorVertical = properties["transform.mirrorVertical"]?.toBooleanStrict() ?: false,
                ),
                sphericalView = SphericalView(
                    yaw = properties["view.yaw"]?.toFloat() ?: 0f,
                    pitch = properties["view.pitch"]?.toFloat() ?: 0f,
                    roll = properties["view.roll"]?.toFloat() ?: 0f,
                    fieldOfView = properties["view.fieldOfView"]?.toFloat() ?: 80f,
                    projected = properties["view.projected"]?.toBooleanStrict() ?: true,
                ),
                videoAdjustments = VideoAdjustments(
                    brightness = properties["adjust.brightness"]?.toFloat() ?: 0f,
                    contrast = properties["adjust.contrast"]?.toFloat() ?: 1f,
                    saturation = properties["adjust.saturation"]?.toFloat() ?: 1f,
                    hueDegrees = properties["adjust.hueDegrees"]?.toFloat() ?: 0f,
                    gamma = properties["adjust.gamma"]?.toFloat() ?: 1f,
                    colors = properties["adjust.colors"]?.let { VideoColorMatrix(it.split(",").map(String::toFloat)) }
                        ?: VideoColorMatrix.Identity,
                ),
                renderQuality = RenderQuality(
                    dither = properties["quality.dither"]?.toBooleanStrict() ?: false,
                    deband = properties["quality.deband"]?.toBooleanStrict() ?: false,
                    debandThreshold = properties["quality.debandThreshold"]?.toFloat() ?: 48f,
                    debandRange = properties["quality.debandRange"]?.toFloat() ?: 16f,
                    debandGrain = properties["quality.debandGrain"]?.toFloat() ?: 48f,
                    scaler = properties["quality.scaler"]?.let { VideoScaler.valueOf(it) } ?: VideoScaler.Bilinear,
                    linearLight = properties["quality.linearLight"]?.toBooleanStrict() ?: false,
                    animationUpscaler = properties["quality.animationUpscaler"]
                        ?.let { AnimationUpscaler.valueOf(it) } ?: AnimationUpscaler.Off,
                    smoothMotion = properties["quality.smoothMotion"]?.toBooleanStrict() ?: false,
                ),
                hdrPolicy = properties["hdrPolicy"]?.let { HdrPolicy.valueOf(it) } ?: HdrPolicy.Auto,
                flashGuard = properties["flashGuard"]?.let { FlashGuard.valueOf(it) } ?: FlashGuard.FollowSystem,
                stereo3dMode = properties["stereo3dMode"]?.let { Stereo3dMode.valueOf(it) } ?: Stereo3dMode.PrimaryEye,
                maxBitrate = properties["maxBitrate"]?.toLong(),
                maxVideoHeight = properties["maxVideoHeight"]?.toInt(),
                abLoopA = properties["abLoopA"]?.toLong()?.microseconds,
                abLoopB = properties["abLoopB"]?.toLong()?.microseconds,
                audioOutputDevice = properties["audioOutputDevice"],
                videoEnabled = properties["videoEnabled"]?.toBooleanStrict() ?: true,
                queueOrder = properties["queueOrder"]
                    ?.split(" ")?.filter { it.isNotBlank() }?.map { it.toInt() }
                    ?: emptyList(),
            )
        }

        /** Null unless a style was actually stored, so an absent one stays absent. */
        private fun subtitleStyleFrom(
            properties: Map<String, String>,
        ): io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? {
            if (properties["subtitleStyle.present"]?.toBooleanStrictOrNull() != true) return null
            return io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride(
                fontFamily = properties["subtitleStyle.fontFamily"],
                fontSizePx = properties["subtitleStyle.fontSizePx"]?.toFloat(),
                primaryColor = properties["subtitleStyle.primaryColor"]?.toInt(),
                outlineColor = properties["subtitleStyle.outlineColor"]?.toInt(),
                outlineWidthPx = properties["subtitleStyle.outlineWidthPx"]?.toFloat(),
                shadowColor = properties["subtitleStyle.shadowColor"]?.toInt(),
                shadowOffsetPx = properties["subtitleStyle.shadowOffsetPx"]?.toFloat(),
                backgroundColor = properties["subtitleStyle.backgroundColor"]?.toInt(),
                backgroundPaddingPx = properties["subtitleStyle.backgroundPaddingPx"]?.toFloat() ?: 4f,
                bold = properties["subtitleStyle.bold"]?.toBooleanStrict(),
                italic = properties["subtitleStyle.italic"]?.toBooleanStrict(),
            )
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerMemento) return false
        return queue == other.queue &&
            queueIndex == other.queueIndex &&
            position == other.position &&
            speed.compareTo(other.speed) == 0 &&
            preservePitch == other.preservePitch &&
            volume.compareTo(other.volume) == 0 &&
            muted == other.muted &&
            loop == other.loop &&
            shuffle == other.shuffle &&
            subtitleDelay == other.subtitleDelay &&
            subtitleStretch == other.subtitleStretch &&
            secondarySubtitleStretch == other.secondarySubtitleStretch &&
            furthestPositions == other.furthestPositions &&
            audioDelays == other.audioDelays &&
            cutsBlackBars == other.cutsBlackBars &&
            cameraAngle == other.cameraAngle &&
            keptTracks == other.keptTracks &&
            audioDelay == other.audioDelay &&
            audioLanguage == other.audioLanguage &&
            audioTrack == other.audioTrack &&
            videoTrack == other.videoTrack &&
            pauseAtItemEnd == other.pauseAtItemEnd &&
            stoppedAtMillis == other.stoppedAtMillis &&
            subtitleTrack == other.subtitleTrack &&
            secondarySubtitleTrack == other.secondarySubtitleTrack &&
            subtitleLanguage == other.subtitleLanguage &&
            subtitlesOff == other.subtitlesOff &&
            secondarySubtitleLanguage == other.secondarySubtitleLanguage &&
            balance.compareTo(other.balance) == 0 &&
            equalizer == other.equalizer &&
            subtitleScale.compareTo(other.subtitleScale) == 0 &&
            subtitlePosition.compareTo(other.subtitlePosition) == 0 &&
            forcedPicturesOnly == other.forcedPicturesOnly &&
            subtitleStyle == other.subtitleStyle &&
            videoScale == other.videoScale &&
            videoTransform == other.videoTransform &&
            videoAdjustments == other.videoAdjustments &&
            renderQuality == other.renderQuality &&
            videoEnabled == other.videoEnabled &&
            queueOrder == other.queueOrder &&
            hdrPolicy == other.hdrPolicy &&
            stereoMode == other.stereoMode &&
            nightMode == other.nightMode &&
            dialogueLevelDb.compareTo(other.dialogueLevelDb) == 0 &&
            pitchSemitones.compareTo(other.pitchSemitones) == 0 &&
            skipSilence == other.skipSilence &&
            sphericalView == other.sphericalView &&
            flashGuard == other.flashGuard &&
            abLoopA == other.abLoopA &&
            abLoopB == other.abLoopB &&
            stereo3dMode == other.stereo3dMode &&
            maxBitrate == other.maxBitrate &&
            maxVideoHeight == other.maxVideoHeight &&
            audioOutputDevice == other.audioOutputDevice
    }

    override fun hashCode(): Int {
        var result = queue.hashCode()
        result = 31 * result + queueIndex.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + preservePitch.hashCode()
        result = 31 * result + volume.hashCode()
        result = 31 * result + muted.hashCode()
        result = 31 * result + loop.hashCode()
        result = 31 * result + shuffle.hashCode()
        result = 31 * result + subtitleDelay.hashCode()
        result = 31 * result + subtitleStretch.hashCode()
        result = 31 * result + secondarySubtitleStretch.hashCode()
        result = 31 * result + furthestPositions.hashCode()
        result = 31 * result + audioDelays.hashCode()
        result = 31 * result + cutsBlackBars.hashCode()
        result = 31 * result + cameraAngle.hashCode()
        result = 31 * result + keptTracks.hashCode()
        result = 31 * result + audioDelay.hashCode()
        result = 31 * result + audioLanguage.hashCode()
        result = 31 * result + audioTrack.hashCode()
        result = 31 * result + subtitleTrack.hashCode()
        result = 31 * result + secondarySubtitleTrack.hashCode()
        result = 31 * result + subtitleLanguage.hashCode()
        result = 31 * result + subtitlesOff.hashCode()
        result = 31 * result + secondarySubtitleLanguage.hashCode()
        result = 31 * result + balance.hashCode()
        result = 31 * result + equalizer.hashCode()
        result = 31 * result + subtitleScale.hashCode()
        result = 31 * result + subtitlePosition.hashCode()
        result = 31 * result + forcedPicturesOnly.hashCode()
        result = 31 * result + subtitleStyle.hashCode()
        result = 31 * result + videoScale.hashCode()
        result = 31 * result + videoTransform.hashCode()
        result = 31 * result + videoAdjustments.hashCode()
        result = 31 * result + renderQuality.hashCode()
        result = 31 * result + videoEnabled.hashCode()
        result = 31 * result + queueOrder.hashCode()
        result = 31 * result + hdrPolicy.hashCode()
        result = 31 * result + stereoMode.hashCode()
        result = 31 * result + nightMode.hashCode()
        result = 31 * result + dialogueLevelDb.hashCode()
        result = 31 * result + pitchSemitones.hashCode()
        result = 31 * result + skipSilence.hashCode()
        result = 31 * result + sphericalView.hashCode()
        result = 31 * result + flashGuard.hashCode()
        result = 31 * result + abLoopA.hashCode()
        result = 31 * result + abLoopB.hashCode()
        result = 31 * result + stereo3dMode.hashCode()
        result = 31 * result + maxBitrate.hashCode()
        result = 31 * result + maxVideoHeight.hashCode()
        result = 31 * result + audioOutputDevice.hashCode()
        result = 31 * result + videoTrack.hashCode()
        result = 31 * result + pauseAtItemEnd.hashCode()
        result = 31 * result + stoppedAtMillis.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerMemento(queue=$queue, queueIndex=$queueIndex, position=$position, speed=$speed, " +
            "preservePitch=$preservePitch, volume=$volume, muted=$muted, loop=$loop, " +
            "shuffle=$shuffle, subtitleDelay=$subtitleDelay, audioDelay=$audioDelay, " +
            "audioLanguage=$audioLanguage, subtitleLanguage=$subtitleLanguage, " +
            "subtitlesOff=$subtitlesOff, secondarySubtitleLanguage=$secondarySubtitleLanguage, " +
            "balance=$balance, equalizer=$equalizer, subtitleScale=$subtitleScale, " +
            "subtitlePosition=$subtitlePosition, forcedPicturesOnly=$forcedPicturesOnly, " +
            "subtitleStyle=$subtitleStyle, videoScale=$videoScale, videoTransform=$videoTransform, " +
            "videoAdjustments=$videoAdjustments, renderQuality=$renderQuality, " +
            "videoEnabled=$videoEnabled, queueOrder=$queueOrder, hdrPolicy=$hdrPolicy, " +
            "stereoMode=$stereoMode, nightMode=$nightMode, dialogueLevelDb=$dialogueLevelDb, " +
            "pitchSemitones=$pitchSemitones, skipSilence=$skipSilence, sphericalView=$sphericalView, " +
            "flashGuard=$flashGuard, abLoopA=$abLoopA, abLoopB=$abLoopB, " +
            "stereo3dMode=$stereo3dMode, audioTrack=$audioTrack, subtitleTrack=$subtitleTrack, " +
            "secondarySubtitleTrack=$secondarySubtitleTrack, maxBitrate=$maxBitrate, maxVideoHeight=$maxVideoHeight, " +
            "audioOutputDevice=$audioOutputDevice, videoTrack=$videoTrack, pauseAtItemEnd=$pauseAtItemEnd, stoppedAtMillis=$stoppedAtMillis, " +
            "subtitleStretch=$subtitleStretch, secondarySubtitleStretch=$secondarySubtitleStretch, furthestPositions=$furthestPositions, " +
            "audioDelays=$audioDelays, cutsBlackBars=$cutsBlackBars, cameraAngle=$cameraAngle, keptTracks=$keptTracks)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        queue: List<MediaItem> = this.queue,
        queueIndex: Int = this.queueIndex,
        position: Duration = this.position,
        speed: Double = this.speed,
        preservePitch: Boolean = this.preservePitch,
        volume: Float = this.volume,
        muted: Boolean = this.muted,
        loop: LoopMode = this.loop,
        shuffle: Boolean = this.shuffle,
        subtitleDelay: Duration = this.subtitleDelay,
        audioDelay: Duration = this.audioDelay,
        audioLanguage: String? = this.audioLanguage,
        subtitleLanguage: String? = this.subtitleLanguage,
        subtitlesOff: Boolean = this.subtitlesOff,
        secondarySubtitleLanguage: String? = this.secondarySubtitleLanguage,
        balance: Float = this.balance,
        equalizer: EqualizerSettings = this.equalizer,
        subtitleScale: Float = this.subtitleScale,
        subtitlePosition: Float = this.subtitlePosition,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.subtitleStyle,
        videoScale: VideoScale = this.videoScale,
        videoTransform: VideoTransform = this.videoTransform,
        videoAdjustments: VideoAdjustments = this.videoAdjustments,
        renderQuality: RenderQuality = this.renderQuality,
        videoEnabled: Boolean = this.videoEnabled,
        queueOrder: List<Int> = this.queueOrder,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        stereoMode: StereoMode = this.stereoMode,
        nightMode: Boolean = this.nightMode,
        dialogueLevelDb: Float = this.dialogueLevelDb,
        pitchSemitones: Double = this.pitchSemitones,
        skipSilence: Boolean = this.skipSilence,
        sphericalView: SphericalView = this.sphericalView,
        flashGuard: FlashGuard = this.flashGuard,
        abLoopA: Duration? = this.abLoopA,
        abLoopB: Duration? = this.abLoopB,
        stereo3dMode: Stereo3dMode = this.stereo3dMode,
        audioTrack: TrackMemento? = this.audioTrack,
        subtitleTrack: TrackMemento? = this.subtitleTrack,
        secondarySubtitleTrack: TrackMemento? = this.secondarySubtitleTrack,
        maxBitrate: Long? = this.maxBitrate,
        maxVideoHeight: Int? = this.maxVideoHeight,
        audioOutputDevice: String? = this.audioOutputDevice,
        videoTrack: TrackMemento? = this.videoTrack,
        pauseAtItemEnd: Boolean = this.pauseAtItemEnd,
        stoppedAtMillis: Long? = this.stoppedAtMillis,
        subtitleStretch: Double = this.subtitleStretch,
        secondarySubtitleStretch: Double = this.secondarySubtitleStretch,
        furthestPositions: List<Duration> = this.furthestPositions,
        audioDelays: Map<String, Duration>? = this.audioDelays,
        cutsBlackBars: Boolean = this.cutsBlackBars,
        cameraAngle: TrackMemento? = this.cameraAngle,
        keptTracks: KeptTracks? = this.keptTracks,
    ): PlayerMemento = PlayerMemento(
        queue = queue,
        queueIndex = queueIndex,
        position = position,
        speed = speed,
        preservePitch = preservePitch,
        volume = volume,
        muted = muted,
        loop = loop,
        shuffle = shuffle,
        subtitleDelay = subtitleDelay,
        audioDelay = audioDelay,
        audioLanguage = audioLanguage,
        subtitleLanguage = subtitleLanguage,
        subtitlesOff = subtitlesOff,
        secondarySubtitleLanguage = secondarySubtitleLanguage,
        balance = balance,
        equalizer = equalizer,
        subtitleScale = subtitleScale,
        subtitlePosition = subtitlePosition,
        forcedPicturesOnly = forcedPicturesOnly,
        subtitleStyle = subtitleStyle,
        videoScale = videoScale,
        videoTransform = videoTransform,
        videoAdjustments = videoAdjustments,
        renderQuality = renderQuality,
        videoEnabled = videoEnabled,
        queueOrder = queueOrder,
        hdrPolicy = hdrPolicy,
        stereoMode = stereoMode,
        nightMode = nightMode,
        dialogueLevelDb = dialogueLevelDb,
        pitchSemitones = pitchSemitones,
        skipSilence = skipSilence,
        sphericalView = sphericalView,
        flashGuard = flashGuard,
        abLoopA = abLoopA,
        abLoopB = abLoopB,
        stereo3dMode = stereo3dMode,
        audioTrack = audioTrack,
        subtitleTrack = subtitleTrack,
        secondarySubtitleTrack = secondarySubtitleTrack,
        maxBitrate = maxBitrate,
        maxVideoHeight = maxVideoHeight,
        audioOutputDevice = audioOutputDevice,
        videoTrack = videoTrack,
        pauseAtItemEnd = pauseAtItemEnd,
        stoppedAtMillis = stoppedAtMillis,
        subtitleStretch = subtitleStretch,
        secondarySubtitleStretch = secondarySubtitleStretch,
        furthestPositions = furthestPositions,
        audioDelays = audioDelays,
        cutsBlackBars = cutsBlackBars,
        cameraAngle = cameraAngle,
        keptTracks = keptTracks,
    )

    /** The copy from before [stereo3dMode], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        queue: List<MediaItem> = this.queue,
        queueIndex: Int = this.queueIndex,
        position: Duration = this.position,
        speed: Double = this.speed,
        preservePitch: Boolean = this.preservePitch,
        volume: Float = this.volume,
        muted: Boolean = this.muted,
        loop: LoopMode = this.loop,
        shuffle: Boolean = this.shuffle,
        subtitleDelay: Duration = this.subtitleDelay,
        audioDelay: Duration = this.audioDelay,
        audioLanguage: String? = this.audioLanguage,
        subtitleLanguage: String? = this.subtitleLanguage,
        subtitlesOff: Boolean = this.subtitlesOff,
        secondarySubtitleLanguage: String? = this.secondarySubtitleLanguage,
        balance: Float = this.balance,
        equalizer: EqualizerSettings = this.equalizer,
        subtitleScale: Float = this.subtitleScale,
        subtitlePosition: Float = this.subtitlePosition,
        forcedPicturesOnly: Boolean = this.forcedPicturesOnly,
        subtitleStyle: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride? = this.subtitleStyle,
        videoScale: VideoScale = this.videoScale,
        videoTransform: VideoTransform = this.videoTransform,
        videoAdjustments: VideoAdjustments = this.videoAdjustments,
        renderQuality: RenderQuality = this.renderQuality,
        videoEnabled: Boolean = this.videoEnabled,
        queueOrder: List<Int> = this.queueOrder,
        hdrPolicy: HdrPolicy = this.hdrPolicy,
        stereoMode: StereoMode = this.stereoMode,
        nightMode: Boolean = this.nightMode,
        dialogueLevelDb: Float = this.dialogueLevelDb,
        pitchSemitones: Double = this.pitchSemitones,
        skipSilence: Boolean = this.skipSilence,
        sphericalView: SphericalView = this.sphericalView,
        flashGuard: FlashGuard = this.flashGuard,
        abLoopA: Duration? = this.abLoopA,
        abLoopB: Duration? = this.abLoopB,
    ): PlayerMemento = PlayerMemento(
        queue, queueIndex, position, speed, preservePitch, volume, muted, loop, shuffle,
        subtitleDelay, audioDelay, audioLanguage, subtitleLanguage, subtitlesOff,
        secondarySubtitleLanguage, balance, equalizer, subtitleScale, subtitlePosition,
        forcedPicturesOnly, subtitleStyle, videoScale, videoTransform, videoAdjustments,
        renderQuality, videoEnabled, queueOrder, hdrPolicy, stereoMode, nightMode, dialogueLevelDb,
        pitchSemitones, skipSilence, sphericalView, flashGuard, abLoopA, abLoopB,
        stereo3dMode = this.stereo3dMode,
        audioTrack = this.audioTrack,
        subtitleTrack = this.subtitleTrack,
        secondarySubtitleTrack = this.secondarySubtitleTrack,
        maxBitrate = this.maxBitrate,
        maxVideoHeight = this.maxVideoHeight,
        audioOutputDevice = this.audioOutputDevice,
        videoTrack = this.videoTrack,
        pauseAtItemEnd = this.pauseAtItemEnd,
        stoppedAtMillis = this.stoppedAtMillis,
        subtitleStretch = this.subtitleStretch,
        secondarySubtitleStretch = this.secondarySubtitleStretch,
        furthestPositions = this.furthestPositions,
        audioDelays = this.audioDelays,
        cutsBlackBars = this.cutsBlackBars,
        cameraAngle = this.cameraAngle,
        keptTracks = this.keptTracks,
    )
}

/**
 * Which one of the tracks of a language was selected (#1160). [place] counts from 0 among the tracks
 * of that kind and language, in the order of [Tracks.all]. [title] and [channels] are what the
 * container says of the track, or null.
 */
public class TrackMemento(
    public val place: Int,
    public val title: String? = null,
    public val channels: Int? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TrackMemento && place == other.place && title == other.title && channels == other.channels)

    override fun hashCode(): Int = (place * 31 + title.hashCode()) * 31 + channels.hashCode()

    override fun toString(): String = "TrackMemento(place=$place, title=$title, channels=$channels)"

    internal companion object {
        /** What tells [track] from the others of its language in [tracks]. */
        fun of(track: TrackInfo, tracks: List<TrackInfo>): TrackMemento = TrackMemento(
            place = tracks.filter { it.language == track.language }.indexOfFirst { it.id == track.id }.coerceAtLeast(0),
            title = track.title,
            channels = track.channels,
        )
    }

    /** The track of [candidates], all of one language, that is most like this one, or null when there is none. */
    internal fun bestOf(candidates: List<TrackInfo>): TrackInfo? = candidates.withIndex().maxByOrNull { (at, track) ->
        (if (track.title == title) 4 else 0) + (if (track.channels == channels) 2 else 0) + (if (at == place) 1 else 0)
    }?.value
}

private fun MutableMap<String, String>.putTrack(prefix: String, track: TrackMemento?) {
    if (track == null) return
    put("${prefix}place", track.place.toString())
    track.title?.let { put("${prefix}title", it) }
    track.channels?.let { put("${prefix}channels", it.toString()) }
}

private fun Map<String, String>.track(prefix: String): TrackMemento? =
    this["${prefix}place"]?.let { TrackMemento(it.toInt(), this["${prefix}title"], this["${prefix}channels"]?.toInt()) }

/** Writes only what differs from the default policy, so an item with the default adds no keys. */
private fun MutableMap<String, String>.putDemux(prefix: String, demux: DemuxPolicy) {
    when (val probe = demux.probe) {
        ProbeDepth.Default -> Unit
        ProbeDepth.Fast -> put("${prefix}probe", "Fast")
        ProbeDepth.Thorough -> put("${prefix}probe", "Thorough")
        is ProbeDepth.Custom -> {
            put("${prefix}probe", "Custom")
            put("${prefix}probeBytes", probe.bytes.toString())
            // ISO text keeps every duration exact, even one finer than a microsecond.
            put("${prefix}probeDuration", probe.duration.toIsoString())
        }
    }
    if (demux.corruptPackets != CorruptPackets.Keep) put("${prefix}corruptPackets", demux.corruptPackets.name)
    if (demux.generateTimestamps) put("${prefix}generateTimestamps", "true")
    if (demux.lowLatency) put("${prefix}lowLatency", "true")
    if (demux.skipInitialBytes != 0L) put("${prefix}skipInitialBytes", demux.skipInitialBytes.toString())
    demux.maxBitrate?.let { put("${prefix}maxBitrate", it.toString()) }
    demux.maxVideoHeight?.let { put("${prefix}maxVideoHeight", it.toString()) }
    demux.variant?.let { put("${prefix}variant", it.toString()) }
    demux.program?.let { put("${prefix}program", it.toString()) }
    demux.edition?.let { put("${prefix}edition", it.toString()) }
    if (!demux.orderedEditions) put("${prefix}orderedEditions", "false")
    demux.tagEncoding?.let { put("${prefix}tagEncoding", it) }
}

/** What the keys of the queue's items start with, before the item's number. */
private const val QUEUE_PREFIX: String = "queue."

/** Reads what [putDemux] wrote. A missing key is the default for its field. */
private fun demuxFrom(properties: Map<String, String>, prefix: String): DemuxPolicy {
    fun need(key: String): String = requireNotNull(properties[prefix + key]) { "memento is missing $prefix$key" }
    val probe = when (val name = properties["${prefix}probe"]) {
        null, "Default" -> ProbeDepth.Default
        "Fast" -> ProbeDepth.Fast
        "Thorough" -> ProbeDepth.Thorough
        "Custom" -> ProbeDepth.Custom(need("probeBytes").toLong(), Duration.parseIsoString(need("probeDuration")))
        else -> throw IllegalArgumentException("unknown probe depth $name at ${prefix}probe")
    }
    return DemuxPolicy(
        probe = probe,
        corruptPackets = properties["${prefix}corruptPackets"]?.let { CorruptPackets.valueOf(it) } ?: CorruptPackets.Keep,
        generateTimestamps = properties["${prefix}generateTimestamps"]?.toBooleanStrict() ?: false,
        lowLatency = properties["${prefix}lowLatency"]?.toBooleanStrict() ?: false,
        skipInitialBytes = properties["${prefix}skipInitialBytes"]?.toLong() ?: 0,
        maxBitrate = properties["${prefix}maxBitrate"]?.toLong(),
        maxVideoHeight = properties["${prefix}maxVideoHeight"]?.toInt(),
        variant = properties["${prefix}variant"]?.toInt(),
        program = properties["${prefix}program"]?.toInt(),
        edition = properties["${prefix}edition"]?.toInt(),
        orderedEditions = properties["${prefix}orderedEditions"]?.toBooleanStrict() ?: true,
        tagEncoding = properties["${prefix}tagEncoding"],
    )
}

/** [uri] without its query string, its fragment and any login before its host (#915). */
internal fun withoutSecrets(uri: String): String {
    val bare = withoutQuery(uri)
    val scheme = bare.indexOf("://")
    if (scheme < 0) return bare
    val authorityStart = scheme + 3
    val authorityEnd = bare.indexOf('/', authorityStart).let { if (it < 0) bare.length else it }
    val login = bare.lastIndexOf('@', authorityEnd - 1)
    return if (login >= authorityStart) bare.substring(0, authorityStart) + bare.substring(login + 1) else bare
}

/** The keys of [item], each one after [at]. */
@OptIn(KitePlayerLowLevelApi::class)
private fun MutableMap<String, String>.putItem(at: String, item: MediaItem, includeSecrets: Boolean) {
    fun address(uri: String) = if (includeSecrets) uri else withoutSecrets(uri)
    put("${at}uri", address(item.uri))
    item.formatHint?.let { put("${at}formatHint", it) }
    item.startPosition?.let { put("${at}startPosition", it.inWholeMicroseconds.toString()) }
    item.clip?.let { clip ->
        put("${at}clipStart", clip.start.inWholeMicroseconds.toString())
        clip.end?.let { put("${at}clipEnd", it.inWholeMicroseconds.toString()) }
    }
    item.growth?.let { put("${at}growth", it.endsAfter.inWholeMicroseconds.toString()) }
    item.title?.let { put("${at}title", it) }
    item.artist?.let { put("${at}artist", it) }
    item.album?.let { put("${at}album", it) }
    item.id?.let { put("${at}id", it) }
    item.extras.forEach { (name, value) -> put("${at}extra.$name", value) }
    if (item.audioContent != AudioContent.Automatic) put("${at}audioContent", item.audioContent.name)
    if (item.runsIntoNext) put("${at}runsIntoNext", "true")
    if (includeSecrets) item.headers.forEach { (name, value) -> put("${at}header.$name", value) }
    if (includeSecrets) item.drm?.keys?.forEach { (id, key) -> put("${at}drm.key.$id", key) }
    // An option can hold a cookie, a key or the login of a proxy, and nothing says which does.
    if (includeSecrets) item.openOptions.forEach { (key, value) -> put("${at}option.$key", value) }
    putDemux("${at}demux.", item.demux)
    item.externalAudio.forEachIndexed { m, audio ->
        put("${at}externalAudio.$m.uri", address(audio.uri))
        audio.title?.let { put("${at}externalAudio.$m.title", it) }
        audio.language?.let { put("${at}externalAudio.$m.language", it) }
    }
    // The lines of an app's own track are the app's, with nothing to read them from again (#1637).
    item.externalSubtitles.filter { it.lines == null }.forEachIndexed { m, subtitle ->
        put("${at}externalSubtitle.$m.uri", address(subtitle.uri))
        subtitle.title?.let { put("${at}externalSubtitle.$m.title", it) }
        subtitle.language?.let { put("${at}externalSubtitle.$m.language", it) }
        subtitle.encoding?.let { put("${at}externalSubtitle.$m.encoding", it) }
        if (subtitle.timing.delay != Duration.ZERO) put("${at}externalSubtitle.$m.delay", subtitle.timing.delay.inWholeMicroseconds.toString())
        if (subtitle.timing.stretch != 1.0) put("${at}externalSubtitle.$m.stretch", subtitle.timing.stretch.toString())
        if (subtitle.selectImmediately) put("${at}externalSubtitle.$m.selectImmediately", "true")
        if (subtitle.isAdded) put("${at}externalSubtitle.$m.added", "true")
    }
    item.linkedFiles.forEachIndexed { m, file -> put("${at}linkedFile.$m.uri", address(file.uri)) }
    item.thumbnails?.let { put("${at}thumbnails.uri", address(it.uri)) }
    // A picture that came from a reader has no address to come back from.
    item.cover?.takeIf { it.io == null }?.let { cover ->
        put("${at}cover.uri", address(cover.uri))
        if (cover.preferFile) put("${at}cover.preferFile", "true")
    }
    item.interstitials.forEachIndexed { m, asked ->
        val into = "${at}interstitial.$m."
        put("${into}at", asked.at.asMemento())
        if (!asked.skippable) put("${into}skippable", "false")
        if (asked.once) put("${into}once", "true")
        put("${into}resumeOffset", asked.resumeOffset?.asMemento() ?: "played")
        asked.playoutLimit?.let { put("${into}playoutLimit", it.asMemento()) }
        if (asked.skipAfter > Duration.ZERO) put("${into}skipAfter", asked.skipAfter.asMemento())
        asked.assetSkipAfter.forEachIndexed { k, after -> put("${into}assetSkipAfter.$k", after.asMemento()) }
        asked.links.forEachIndexed { k, link -> put("${into}link.$k", link?.let(::address).orEmpty()) }
        asked.assets.forEachIndexed { k, asset -> putItem("${into}asset.$k.", asset, includeSecrets) }
    }
    // The places come back as the app gave them, and the player numbers them again as it shows them.
    item.chapters.forEachIndexed { m, chapter ->
        val into = "${at}chapter.$m."
        put("${into}start", chapter.start.inWholeMicroseconds.toString())
        chapter.end?.let { put("${into}end", it.inWholeMicroseconds.toString()) }
        chapter.title?.let { put("${into}title", it) }
        chapter.skipType?.let { put("${into}skipType", it.name) }
        chapter.imageUri?.let { put("${into}imageUri", address(it)) }
        chapter.link?.let { put("${into}link", address(it)) }
    }
    item.stillDuration?.let { put("${at}stillDuration", it.asMemento()) }
    item.loudness?.let {
        put("${at}loudness.lufs", it.lufs.toString())
        put("${at}loudness.peak", it.peak.toString())
    }
    item.mirrors.forEachIndexed { m, mirror ->
        val into = "${at}mirror.$m."
        put("${into}uri", address(mirror.uri))
        mirror.formatHint?.let { put("${into}formatHint", it) }
        if (includeSecrets) mirror.headers.forEach { (name, value) -> put("${into}header.$name", value) }
        if (includeSecrets) mirror.openOptions.forEach { (key, value) -> put("${into}option.$key", value) }
    }
    item.isLive?.let { put("${at}isLive", it.toString()) }
    item.chaptersUri?.let { put("${at}chaptersUri", address(it)) }
    item.parts.forEachIndexed { m, part ->
        val into = "${at}part.$m."
        put("${into}uri", address(part.uri))
        part.clip?.let { clip ->
            put("${into}clipStart", clip.start.inWholeMicroseconds.toString())
            clip.end?.let { put("${into}clipEnd", it.inWholeMicroseconds.toString()) }
        }
        part.title?.let { put("${into}title", it) }
    }
    if (item.keepsFileChapters) put("${at}keepsFileChapters", "true")
    if (item.viewerRules.seeking != ViewerSeeking.Anywhere) put("${at}viewerRules.seeking", item.viewerRules.seeking.name)
    if (!item.viewerRules.fasterSpeed) put("${at}viewerRules.fasterSpeed", "false")
    item.thumbnailsFromVideo?.let { put("${at}thumbnailsFromVideo", it.toString()) }
    item.replayGainDb?.let { put("${at}replayGainDb", it.toString()) }
}

/** This time as the memento writes it: microseconds, or a word for the end of an item of any length. */
private fun Duration.asMemento(): String = if (this == Duration.INFINITE) "end" else inWholeMicroseconds.toString()

private fun durationFromMemento(text: String): Duration = if (text == "end") Duration.INFINITE else text.toLong().microseconds
