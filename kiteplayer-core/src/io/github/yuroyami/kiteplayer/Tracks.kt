package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.sameLanguage
import kotlin.jvm.JvmInline

/**
 * Identifies one track for the life of one opened media item.
 *
 * This is the stream index inside the container for tracks that came from the container, and a
 * negative value for tracks the application added, for example an external subtitle file. A
 * teletext stream lists one track per subtitle page (#510): its first page keeps the stream's
 * index and each further page has an id of its own above every stream index. All of them are
 * opaque to callers: pass back what [Tracks] gave you.
 */
@JvmInline
public value class TrackId(public val value: Int) {
    public val isExternal: Boolean get() = value < 0
    override fun toString(): String = if (isExternal) "external${-value}" else "stream$value"
}

public enum class TrackKind { Video, Audio, Subtitle }

/**
 * One selectable track.
 *
 * Everything here comes from the container, so every field can be missing or wrong. The engine
 * does not repair the metadata, it reports it, because an application showing a track list wants
 * to show what the file claims.
 */
public class TrackInfo(
    public val id: TrackId,
    public val kind: TrackKind,
    public val codec: String,
    /**
     * BCP 47 where the container gives one, otherwise the raw three-letter code, otherwise null.
     *
     * One language arrives in several spellings, so French can read `fr`, `fra` or `fre`. Compare
     * with [isLanguage] rather than with `==`.
     */
    public val language: String? = null,
    public val title: String? = null,
    public val isDefault: Boolean = false,
    public val isForced: Boolean = false,
    /** The container marks this track as impaired-audience or hearing-impaired. */
    public val isAccessibility: Boolean = false,
    public val bitrate: Long? = null,
    // Video only.
    /** The size of the picture as it is shown, after any crop its container states. See [PictureCrop]. */
    public val videoSize: VideoSize? = null,
    public val frameRate: Double? = null,
    // Audio only.
    public val sampleRate: Int? = null,
    public val channels: Int? = null,
    /**
     * True when this "video" track is a single still image, for example album art in an audio
     * file. Such a track is never the sync master and never carries the timeline.
     */
    public val isCoverArt: Boolean = false,
    /**
     * The track's own container tags, verbatim.
     *
     * `language` and `title` above are the parsed, normalized readings of two of these; this is
     * everything the container wrote, including the keys this type has no field for. Empty when
     * the container carried none, which is common.
     */
    public val metadata: Map<String, String> = emptyMap(),
    /**
     * What this video track is in Dolby Vision terms, or null when it is not Dolby Vision. See
     * [DolbyVisionInfo.baseLayerPlaysAlone] for what playing it costs.
     */
    public val dolbyVision: DolbyVisionInfo? = null,
    /**
     * How the track's pictures cover the sphere, for a 360 degree video, or null for a flat one
     * (#460). An application offers its view controls only when the selected video track has one.
     * See [KitePlayer.setSphericalView].
     */
    public val projection: VideoProjection? = null,
    /**
     * The clockwise turn the container asks for, in degrees, from its display matrix (#936). A phone
     * that recorded upright stores a landscape picture with 90 here. Zero for a track that is not
     * turned, and for anything but video.
     */
    public val rotationDegrees: Int = 0,
    /** True when the container's display matrix also mirrors the picture, before the turn (#936). */
    public val mirrored: Boolean = false,
    /**
     * How the track's pictures hold the views of two eyes, for a stereo 3D video, or null for one
     * with a single view (#697). [videoSize] is the whole stored picture, both views included. See
     * [KitePlayer.setStereo3dMode].
     */
    public val stereo3d: Stereo3dLayout? = null,
    /**
     * The container marks this track as commentary, such as a director talking over the film. The
     * player never picks one for its language while the film has another sound (#1109).
     */
    public val isCommentary: Boolean = false,
    /**
     * The track is made for hearing impaired viewers, such as subtitles that name each sound.
     * [isAccessibility] is true for it too.
     */
    public val isHearingImpaired: Boolean = false,
    /**
     * The track is made for visually impaired viewers, such as a sound with audio description.
     * [isAccessibility] is true for it too.
     */
    public val isVisualImpaired: Boolean = false,
    /**
     * The container marks this sound as karaoke, such as a song without its lead voice (#1735). The player never
     * picks one by itself while the song has another sound.
     */
    public val isKaraoke: Boolean = false,
    /**
     * The range of brightness this video is made for, or null when the file does not say (#1777). HDR10+ is known only from
     * the first pictures of a file, so a track can go from [TrackDynamicRange.Hdr10] to [TrackDynamicRange.Hdr10Plus] just after the open.
     */
    public val dynamicRange: TrackDynamicRange? = null,
    /**
     * How many bits a colour of this video has, such as 8 or 10, or how many bits a sample of this sound has, such as 16 or
     * 24 (#1777). Null when the file does not say, and for a lossy sound, which has no such number.
     */
    public val bitDepth: Int? = null,
    /**
     * The layout of the channels by its FFmpeg name, such as `stereo`, `5.1` or `5.1(side)`, or null when the file states
     * none (#1777). A layout with no name reads as a list of its channels.
     */
    public val channelLayout: String? = null,
    /** Whether this sound carries Dolby Atmos or DTS:X. Null when it carries neither or the file does not say (#1777). */
    public val objectAudio: ObjectAudio? = null,
    /**
     * FFmpeg's name for the profile of the codec, such as `Main 10` or `DTS-HD MA`, or null when it has none (#1777). It is a
     * text to show, and a new version can change it.
     */
    public val codecProfileName: String? = null,
) {
    /** The constructor from before [rotationDegrees] and [mirrored], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        id: TrackId,
        kind: TrackKind,
        codec: String,
        language: String? = null,
        title: String? = null,
        isDefault: Boolean = false,
        isForced: Boolean = false,
        isAccessibility: Boolean = false,
        bitrate: Long? = null,
        videoSize: VideoSize? = null,
        frameRate: Double? = null,
        sampleRate: Int? = null,
        channels: Int? = null,
        isCoverArt: Boolean = false,
        metadata: Map<String, String> = emptyMap(),
        dolbyVision: DolbyVisionInfo? = null,
        projection: VideoProjection? = null,
    ) : this(
        id, kind, codec, language, title, isDefault, isForced, isAccessibility, bitrate, videoSize,
        frameRate, sampleRate, channels, isCoverArt, metadata, dolbyVision, projection,
        rotationDegrees = 0,
        mirrored = false,
    )

    /** A label suitable for a track menu, built from whatever the container actually provided. */
    public val label: String
        get() = buildString {
            title?.let { append(it) }
            if (isEmpty()) {
                language?.let { append(it) }
            } else {
                language?.let { append(" (").append(it).append(")") }
            }
            if (isEmpty()) append(codec)
            if (isForced) append(" [forced]")
            if (isCommentary && title?.contains("comment", ignoreCase = true) != true) append(" [commentary]")
            if (isHearingImpaired) append(" [hearing impaired]")
            if (isVisualImpaired) append(" [audio description]")
            if (isKaraoke) append(" [karaoke]")
        }

    /**
     * Whether this track is in the language [tag] names, in any spelling of it (#633).
     *
     * `fr`, `fra`, `fre` and `fr-CA` are one language here, and `ja` matches a Matroska `jpn` as
     * well as an HLS `ja-JP`, so `tracks.audio.firstOrNull { it.isLanguage("fr") }` finds French
     * whatever the container wrote. A region or script in [tag] does not narrow the match. A track
     * with no language matches no tag, and one marked with a code that names no language, such as
     * `und`, matches only that same code, never a language.
     */
    public fun isLanguage(tag: String): Boolean = sameLanguage(language, tag)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrackInfo) return false
        return id == other.id &&
            kind == other.kind &&
            codec == other.codec &&
            language == other.language &&
            title == other.title &&
            isDefault == other.isDefault &&
            isForced == other.isForced &&
            isAccessibility == other.isAccessibility &&
            bitrate == other.bitrate &&
            videoSize == other.videoSize &&
            frameRate == other.frameRate &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            isCoverArt == other.isCoverArt &&
            metadata == other.metadata &&
            dolbyVision == other.dolbyVision &&
            projection == other.projection &&
            rotationDegrees == other.rotationDegrees &&
            mirrored == other.mirrored &&
            stereo3d == other.stereo3d &&
            isCommentary == other.isCommentary &&
            isHearingImpaired == other.isHearingImpaired &&
            isVisualImpaired == other.isVisualImpaired &&
            isKaraoke == other.isKaraoke &&
            dynamicRange == other.dynamicRange &&
            bitDepth == other.bitDepth &&
            channelLayout == other.channelLayout &&
            objectAudio == other.objectAudio &&
            codecProfileName == other.codecProfileName
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + codec.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + isForced.hashCode()
        result = 31 * result + isAccessibility.hashCode()
        result = 31 * result + bitrate.hashCode()
        result = 31 * result + videoSize.hashCode()
        result = 31 * result + frameRate.hashCode()
        result = 31 * result + sampleRate.hashCode()
        result = 31 * result + channels.hashCode()
        result = 31 * result + isCoverArt.hashCode()
        result = 31 * result + metadata.hashCode()
        result = 31 * result + dolbyVision.hashCode()
        result = 31 * result + projection.hashCode()
        result = 31 * result + rotationDegrees
        result = 31 * result + mirrored.hashCode()
        result = 31 * result + stereo3d.hashCode()
        result = 31 * result + isCommentary.hashCode()
        result = 31 * result + isHearingImpaired.hashCode()
        result = 31 * result + isVisualImpaired.hashCode()
        result = 31 * result + isKaraoke.hashCode()
        result = 31 * result + dynamicRange.hashCode()
        result = 31 * result + bitDepth.hashCode()
        result = 31 * result + channelLayout.hashCode()
        result = 31 * result + objectAudio.hashCode()
        result = 31 * result + codecProfileName.hashCode()
        return result
    }

    override fun toString(): String =
        "TrackInfo(id=$id, kind=$kind, codec=$codec, language=$language, title=$title, " +
            "isDefault=$isDefault, isForced=$isForced, isAccessibility=$isAccessibility, " +
            "bitrate=$bitrate, videoSize=$videoSize, frameRate=$frameRate, sampleRate=$sampleRate, " +
            "channels=$channels, isCoverArt=$isCoverArt, metadata=$metadata, " +
            "dolbyVision=$dolbyVision, projection=$projection, rotationDegrees=$rotationDegrees, " +
            "mirrored=$mirrored, stereo3d=$stereo3d, isCommentary=$isCommentary, " +
            "isHearingImpaired=$isHearingImpaired, isVisualImpaired=$isVisualImpaired, isKaraoke=$isKaraoke, " +
            "dynamicRange=$dynamicRange, bitDepth=$bitDepth, channelLayout=$channelLayout, objectAudio=$objectAudio, codecProfileName=$codecProfileName)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: TrackId = this.id,
        kind: TrackKind = this.kind,
        codec: String = this.codec,
        language: String? = this.language,
        title: String? = this.title,
        isDefault: Boolean = this.isDefault,
        isForced: Boolean = this.isForced,
        isAccessibility: Boolean = this.isAccessibility,
        bitrate: Long? = this.bitrate,
        videoSize: VideoSize? = this.videoSize,
        frameRate: Double? = this.frameRate,
        sampleRate: Int? = this.sampleRate,
        channels: Int? = this.channels,
        isCoverArt: Boolean = this.isCoverArt,
        metadata: Map<String, String> = this.metadata,
        dolbyVision: DolbyVisionInfo? = this.dolbyVision,
        projection: VideoProjection? = this.projection,
        rotationDegrees: Int = this.rotationDegrees,
        mirrored: Boolean = this.mirrored,
        stereo3d: Stereo3dLayout? = this.stereo3d,
        isCommentary: Boolean = this.isCommentary,
        isHearingImpaired: Boolean = this.isHearingImpaired,
        isVisualImpaired: Boolean = this.isVisualImpaired,
        isKaraoke: Boolean = this.isKaraoke,
        dynamicRange: TrackDynamicRange? = this.dynamicRange,
        bitDepth: Int? = this.bitDepth,
        channelLayout: String? = this.channelLayout,
        objectAudio: ObjectAudio? = this.objectAudio,
        codecProfileName: String? = this.codecProfileName,
    ): TrackInfo = TrackInfo(
        id = id,
        kind = kind,
        codec = codec,
        language = language,
        title = title,
        isDefault = isDefault,
        isForced = isForced,
        isAccessibility = isAccessibility,
        bitrate = bitrate,
        videoSize = videoSize,
        frameRate = frameRate,
        sampleRate = sampleRate,
        channels = channels,
        isCoverArt = isCoverArt,
        metadata = metadata,
        dolbyVision = dolbyVision,
        projection = projection,
        rotationDegrees = rotationDegrees,
        mirrored = mirrored,
        stereo3d = stereo3d,
        isCommentary = isCommentary,
        isHearingImpaired = isHearingImpaired,
        isVisualImpaired = isVisualImpaired,
        isKaraoke = isKaraoke,
        dynamicRange = dynamicRange,
        bitDepth = bitDepth,
        channelLayout = channelLayout,
        objectAudio = objectAudio,
        codecProfileName = codecProfileName,
    )

    /** The copy from before [rotationDegrees] and [mirrored], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        id: TrackId = this.id,
        kind: TrackKind = this.kind,
        codec: String = this.codec,
        language: String? = this.language,
        title: String? = this.title,
        isDefault: Boolean = this.isDefault,
        isForced: Boolean = this.isForced,
        isAccessibility: Boolean = this.isAccessibility,
        bitrate: Long? = this.bitrate,
        videoSize: VideoSize? = this.videoSize,
        frameRate: Double? = this.frameRate,
        sampleRate: Int? = this.sampleRate,
        channels: Int? = this.channels,
        isCoverArt: Boolean = this.isCoverArt,
        metadata: Map<String, String> = this.metadata,
        dolbyVision: DolbyVisionInfo? = this.dolbyVision,
        projection: VideoProjection? = this.projection,
    ): TrackInfo = copy(
        id = id, kind = kind, codec = codec, language = language, title = title, isDefault = isDefault,
        isForced = isForced, isAccessibility = isAccessibility, bitrate = bitrate, videoSize = videoSize,
        frameRate = frameRate, sampleRate = sampleRate, channels = channels, isCoverArt = isCoverArt,
        metadata = metadata, dolbyVision = dolbyVision, projection = projection,
    )
}

/** The tracks of the current media item, and which of them are selected. */
public class Tracks(
    public val all: List<TrackInfo> = emptyList(),
    public val selectedVideo: TrackId? = null,
    public val selectedAudio: TrackId? = null,
    /**
     * The selected subtitle track: a container stream, or a negative id for an external file.
     *
     * Null means no subtitles are showing. Text cues and external subtitle files both count; a
     * container subtitle stream whose format no decoder in this build reads
     * is still refused with a typed error rather than selected and left silent.
     */
    public val selectedSubtitle: TrackId? = null,
    /**
     * The secondary subtitle track, drawn where [SubtitleConfig.secondaryPlacement] says, at the top
     * of the picture by default, or null when off.
     */
    public val selectedSecondarySubtitle: TrackId? = null,
    /**
     * The versions of the media at other qualities, such as the variants of an HLS master
     * playlist, or empty for media with one version. Select one with [KitePlayer.selectVariant]. With
     * several cameras they are those of the one that plays, as [selectedAngle] says.
     */
    public val variants: List<StreamVariant> = emptyList(),
    /** The [StreamVariant.index] of the variant that plays, or null for media with one version. */
    public val selectedVariant: Int? = null,
    /**
     * The channels of a multiplex, such as a DVB recording or an IPTV transport stream, each with
     * the tracks that play together, or empty for media that declares none, as MP4 and Matroska do
     * not. Switch with [KitePlayer.selectProgram] (#505).
     */
    public val programs: List<MediaProgram> = emptyList(),
    /**
     * The [MediaProgram.number] of the channel the player chose its tracks from, or null when the
     * media declares no programme.
     */
    public val selectedProgram: Int? = null,
    /**
     * The pictures the item carries for a seek bar's preview, or null when it carries none (#433).
     * [KitePlayer.thumbnailAt] gives the one for a position. See [ThumbnailSet].
     */
    public val thumbnails: ThumbnailSet? = null,
    /**
     * The cameras that an HLS or DASH stream offers, or empty for a stream with one and for a file. [angles] has these
     * and those of a file (#1592).
     */
    public val streamAngles: List<CameraAngle> = emptyList(),
) {
    /** The constructor from before [streamAngles], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        all: List<TrackInfo> = emptyList(),
        selectedVideo: TrackId? = null,
        selectedAudio: TrackId? = null,
        selectedSubtitle: TrackId? = null,
        selectedSecondarySubtitle: TrackId? = null,
        variants: List<StreamVariant> = emptyList(),
        selectedVariant: Int? = null,
        programs: List<MediaProgram> = emptyList(),
        selectedProgram: Int? = null,
        thumbnails: ThumbnailSet? = null,
    ) : this(all, selectedVideo, selectedAudio, selectedSubtitle, selectedSecondarySubtitle, variants, selectedVariant,
        programs, selectedProgram, thumbnails, streamAngles = emptyList())

    /**
     * The cameras to choose from, or empty when there is only one (#1592). In a stream they are what its playlist or
     * manifest lists, and [variants] then holds the qualities of the one that plays. In a file each video track is one, and
     * so it is among the tracks of the [selectedProgram] of a multiplex. Show another one with [KitePlayer.selectAngle].
     */
    public val angles: List<CameraAngle>
        get() = streamAngles.ifEmpty {
            angleTracks().mapIndexed { index, track -> CameraAngle(index, track.title, track.language) }
        }

    /** The [CameraAngle.index] of the camera that shows, or null when there is one only, or no picture plays (#1592). */
    public val selectedAngle: Int?
        get() = if (streamAngles.isEmpty()) {
            angleTracks().indexOfFirst { it.id == selectedVideo }.takeIf { it >= 0 }
        } else {
            variants.firstOrNull { it.index == selectedVariant }?.angle
        }

    /** The video tracks of a file that show the same moment from different sides, or empty when there is only one. */
    internal fun angleTracks(): List<TrackInfo> {
        val program = programs.firstOrNull { it.number == selectedProgram }?.tracks
        val pictures = video.filter { !it.isCoverArt && (program == null || it.id in program) }
        // The second track of a disc with Dolby Vision holds what the first one lacks, and is no picture of its own.
        if (pictures.size < 2 || pictures.any { it.dolbyVision?.hasEnhancementLayer == true }) return emptyList()
        return pictures
    }

    public val video: List<TrackInfo> get() = all.filter { it.kind == TrackKind.Video }
    public val audio: List<TrackInfo> get() = all.filter { it.kind == TrackKind.Audio }
    public val subtitles: List<TrackInfo> get() = all.filter { it.kind == TrackKind.Subtitle }

    public fun selected(kind: TrackKind): TrackId? = when (kind) {
        TrackKind.Video -> selectedVideo
        TrackKind.Audio -> selectedAudio
        TrackKind.Subtitle -> selectedSubtitle
    }

    public fun find(id: TrackId): TrackInfo? = all.firstOrNull { it.id == id }

    /** The programmes [id] belongs to, which is none for media without programmes or an external file. */
    public fun programsOf(id: TrackId): List<MediaProgram> = programs.filter { id in it.tracks }

    /**
     * The track of [kind] that plays, or null when none does. The same answer as [selected], as
     * the track itself, which Java can read where it cannot read a [TrackId] (#394).
     */
    public fun selectedTrack(kind: TrackKind): TrackInfo? = selected(kind)?.let(::find)

    internal fun withSelection(kind: TrackKind, id: TrackId?): Tracks = when (kind) {
        TrackKind.Video -> copy(selectedVideo = id)
        TrackKind.Audio -> copy(selectedAudio = id)
        TrackKind.Subtitle -> copy(selectedSubtitle = id)
    }

    public companion object {
        public val Empty: Tracks = Tracks()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Tracks) return false
        return all == other.all &&
            selectedVideo == other.selectedVideo &&
            selectedAudio == other.selectedAudio &&
            selectedSubtitle == other.selectedSubtitle &&
            selectedSecondarySubtitle == other.selectedSecondarySubtitle &&
            variants == other.variants &&
            selectedVariant == other.selectedVariant &&
            programs == other.programs &&
            selectedProgram == other.selectedProgram &&
            thumbnails == other.thumbnails &&
            streamAngles == other.streamAngles
    }

    override fun hashCode(): Int {
        var result = all.hashCode()
        result = 31 * result + selectedVideo.hashCode()
        result = 31 * result + selectedAudio.hashCode()
        result = 31 * result + selectedSubtitle.hashCode()
        result = 31 * result + selectedSecondarySubtitle.hashCode()
        result = 31 * result + variants.hashCode()
        result = 31 * result + selectedVariant.hashCode()
        result = 31 * result + programs.hashCode()
        result = 31 * result + selectedProgram.hashCode()
        result = 31 * result + thumbnails.hashCode()
        result = 31 * result + streamAngles.hashCode()
        return result
    }

    override fun toString(): String =
        "Tracks(all=$all, selectedVideo=$selectedVideo, selectedAudio=$selectedAudio, " +
            "selectedSubtitle=$selectedSubtitle, " +
            "selectedSecondarySubtitle=$selectedSecondarySubtitle, variants=$variants, " +
            "selectedVariant=$selectedVariant, programs=$programs, selectedProgram=$selectedProgram, " +
            "thumbnails=$thumbnails, streamAngles=$streamAngles)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        all: List<TrackInfo> = this.all,
        selectedVideo: TrackId? = this.selectedVideo,
        selectedAudio: TrackId? = this.selectedAudio,
        selectedSubtitle: TrackId? = this.selectedSubtitle,
        selectedSecondarySubtitle: TrackId? = this.selectedSecondarySubtitle,
        variants: List<StreamVariant> = this.variants,
        selectedVariant: Int? = this.selectedVariant,
        programs: List<MediaProgram> = this.programs,
        selectedProgram: Int? = this.selectedProgram,
        thumbnails: ThumbnailSet? = this.thumbnails,
        streamAngles: List<CameraAngle> = this.streamAngles,
    ): Tracks = Tracks(
        all = all,
        selectedVideo = selectedVideo,
        selectedAudio = selectedAudio,
        selectedSubtitle = selectedSubtitle,
        selectedSecondarySubtitle = selectedSecondarySubtitle,
        variants = variants,
        selectedVariant = selectedVariant,
        programs = programs,
        selectedProgram = selectedProgram,
        thumbnails = thumbnails,
        streamAngles = streamAngles,
    )

    /** The copy from before [streamAngles], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        all: List<TrackInfo> = this.all,
        selectedVideo: TrackId? = this.selectedVideo,
        selectedAudio: TrackId? = this.selectedAudio,
        selectedSubtitle: TrackId? = this.selectedSubtitle,
        selectedSecondarySubtitle: TrackId? = this.selectedSecondarySubtitle,
        variants: List<StreamVariant> = this.variants,
        selectedVariant: Int? = this.selectedVariant,
        programs: List<MediaProgram> = this.programs,
        selectedProgram: Int? = this.selectedProgram,
        thumbnails: ThumbnailSet? = this.thumbnails,
    ): Tracks = copy(all, selectedVideo, selectedAudio, selectedSubtitle, selectedSecondarySubtitle, variants, selectedVariant,
        programs, selectedProgram, thumbnails, streamAngles = this.streamAngles)
}

/**
 * What happened to one [KitePlayer.selectTrack] call.
 *
 * There is a result type here because the answer is genuinely not a boolean and genuinely not
 * always success. Only one selection of a kind can be pending at a time, so two callers asking for
 * two different audio tracks at once means one of them does not get what it asked for. A stop, a
 * close or a new open can also end a request first. Each of those has its own answer.
 *
 * A selection that fails because the media or the device failed still throws [PlaybackException],
 * and one made with a track id of the wrong kind, on an unseekable source, or for a format no
 * decoder reads still throws, because those are mistakes in the calling code. This type is for the
 * outcomes that are nobody's mistake.
 */
public sealed interface TrackChange {

    /** This request is the live selection: [track] of [kind] is what the player is using now. */
    public data class Applied(val kind: TrackKind, val track: TrackId?) : TrackChange

    /**
     * A later [KitePlayer.selectTrack] replaced this request before it ran, and [by] is what the
     * player applied instead. Nothing of this request is live.
     */
    public data class Superseded(val kind: TrackKind, val by: TrackId?) : TrackChange

    /**
     * The request ended without applying and without being replaced: a stop or a close arrived
     * first, or there was no longer an open media item to apply it to. [reason] says which.
     */
    public data class Discarded(val reason: String) : TrackChange
}
