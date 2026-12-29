@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KeptTrack
import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.MatchingAudioSubtitles
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import kotlin.math.abs
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.select

/**
 * The stream a choice names, and a warning when the media no longer has it.
 *
 * One function rather than three copies of the same `when`, because the three copies is how the
 * hole stayed open: [StreamChoice.None] and an [StreamChoice.At] naming a stream that is gone both
 * answered null, sitting one line apart, and neither said anything. A caller who switched
 * subtitles off and a rebuild whose subtitle stream vanished looked identical from every angle.
 *
 * The missing index is a WARNING and not a refusal. Nothing reaches here that a caller invented:
 * `selectTrack` is validated against the live track set before it can become a choice, so an
 * [StreamChoice.At] is either that validated id or an index the engine read off the session it is
 * rebuilding. When it goes missing the caller made no mistake and the media changed underneath.
 *
 * @param auto what to pick when the choice is [StreamChoice.Auto]. Its own empty answer stays
 *   silent: media with no stream of a kind is ordinary, and warning about it would fire on most
 *   files.
 * @param files the audio files of the item, which [StreamChoice.Added] finds its own among.
 */
internal fun resolveStreamChoice(
    choice: StreamChoice,
    streams: List<PlayerStreamInfo>,
    kind: TrackKind,
    warn: (PlaybackWarning) -> Unit,
    files: List<AudioSource> = emptyList(),
    auto: () -> PlayerStreamInfo?,
): PlayerStreamInfo? = when (choice) {
    StreamChoice.None -> null
    StreamChoice.Auto -> auto()
    is StreamChoice.Like -> matchingStream(choice, streams)
    is StreamChoice.Added -> {
        val number = files.lastIndexOf(choice.source)
        val own = (choice.index - EXTERNAL_AUDIO_STREAM_BASE).mod(EXTERNAL_AUDIO_STREAM_SPAN)
        val from = if (number < 0) choice.index - own else externalAudioStreamIndex(number, 0)
        streams.firstOrNull { it.kind == kind && it.index == from + own }
            ?: streams.firstOrNull { it.kind == kind && it.index in from until from + EXTERNAL_AUDIO_STREAM_SPAN } ?: resolveStreamChoice(choice.otherwise, streams, kind, warn, files, auto)
    }
    is StreamChoice.At -> streams.firstOrNull { it.index == choice.index }
        ?: run {
            warn(
                PlaybackWarning.TrackDeselected(
                    TrackId(choice.index),
                    "this media has no $kind stream at index ${choice.index} any more, " +
                        "so the selection carried into this open was dropped",
                ),
            )
            null
        }
}

/**
 * Which stream of a kind a session should use.
 *
 * Three cases and not two, because a null track id from a caller means "none" and the absence of a request
 * means "choose the default". Collapsing those two into one null is how a player ends up unable to turn its
 * own audio off.
 */
internal sealed interface StreamChoice {
    /** Pick the default: the first non-cover-art video, and audio by language then disposition. */
    data object Auto : StreamChoice

    /** Use no stream of this kind. */
    data object None : StreamChoice

    data class At(val index: Int) : StreamChoice

    /**
     * The first sound of [source], a file added while something else had the item's place (#1637). Its stream
     * was [index] by the item as it stood then. When the file cannot be opened again, [otherwise] plays.
     */
    data class Added(val source: AudioSource, val index: Int, val otherwise: StreamChoice) : StreamChoice

    /**
     * The stream of a linked file of an ordered edition that plays for [stream] of the main file,
     * which is at [position] among the main file's streams of its kind (#501). See [matchingStream].
     */
    data class Like(
        val stream: PlayerStreamInfo,
        val position: Int,
        /** True when no stream plays unless one has the language, as a subtitle of a stream run (#706). */
        val sameLanguageOnly: Boolean = false,
    ) : StreamChoice
}

/**
 * The stream of [streams] that plays for [like] (#501): of its kind, the ones in its language,
 * then of those the ones in its role (#706), then the ones with its title, and of those the one at
 * its place among the streams of its kind, or else the first. Null when [streams] has none of its
 * kind, which is silent.
 */
internal fun matchingStream(like: StreamChoice.Like, streams: List<PlayerStreamInfo>): PlayerStreamInfo? {
    val wanted = like.stream
    val ofKind = streams.filter { it.kind == wanted.kind }
    val candidates = ofKind.filter { it.isCoverArt == wanted.isCoverArt }.ifEmpty { ofKind }
    if (candidates.isEmpty()) return null
    var pool = candidates
    if (like.sameLanguageOnly && wanted.language != null && candidates.none { it.language == wanted.language }) return null
    wanted.language?.let { language -> pool.filter { it.language == language }.takeIf { it.isNotEmpty() }?.let { pool = it } }
    // A described or commentary track, or forced subtitles, keeps its role when no title tells them apart.
    pool.filter { it.isAccessibility == wanted.isAccessibility && it.isCommentary == wanted.isCommentary && it.isForced == wanted.isForced }
        .takeIf { it.isNotEmpty() }?.let { pool = it }
    wanted.title?.let { title -> pool.filter { it.title == title }.takeIf { it.isNotEmpty() }?.let { pool = it } }
    val atPlace = candidates.getOrNull(like.position)
    return if (atPlace != null && atPlace in pool) atPlace else pool.first()
}

/**
 * These tracks with the source's streams and programmes as they stand after the open (#509), when
 * [listed] and [programs] give them. The rows of external files stay, after the container's, and so
 * does every selection.
 */
internal fun Tracks.withLayout(listed: List<PlayerStreamInfo>?, programs: List<MediaProgram>?): Tracks = copy(
    all = if (listed == null) all else listed.toTracks().all + all.filter { it.id.value < 0 },
    programs = programs ?: this.programs,
)

/** The track table of this source, with its variants and programmes. */
internal fun io.github.yuroyami.kiteplayer.spi.PlayerMediaSource.toTracks(): Tracks =
    streams.toTracks().copy(programs = programs, thumbnails = thumbnails?.set).withVariantsOf(this)

/** These tracks with the qualities of the camera that [source] reads now, and its cameras (#1592). */
internal fun Tracks.withVariantsOf(source: io.github.yuroyami.kiteplayer.spi.PlayerMediaSource): Tracks {
    val all = source.variants
    val selected = source.selectedVariant
    val angle = (all.firstOrNull { it.index == selected } ?: all.firstOrNull())?.angle
    return copy(variants = all.filter { it.angle == angle }, selectedVariant = selected, streamAngles = source.angles)
}

/**
 * The variant of [angle], or of no camera when it is null, among [all] that is most like [plays] (#1592): in the same codec and range where there is one, then
 * of the nearest size, then of the nearest bitrate.
 */
internal fun variantLike(plays: io.github.yuroyami.kiteplayer.StreamVariant?, all: List<io.github.yuroyami.kiteplayer.StreamVariant>, angle: Int?): io.github.yuroyami.kiteplayer.StreamVariant? {
    val there = all.filter { it.angle == angle }
    if (plays == null) return there.minByOrNull { it.bitrate }
    fun pixels(of: io.github.yuroyami.kiteplayer.StreamVariant) = (of.width ?: 0).toLong() * (of.height ?: 0)
    return there.minWithOrNull(
        compareBy(
            { CodecChoice.familyOf(it) != CodecChoice.familyOf(plays) },
            { it.hdr != plays.hdr },
            { kotlin.math.abs(pixels(it) - pixels(plays)) },
            { kotlin.math.abs(it.bitrate - plays.bitrate) },
        ),
    )
}

/**
 * The programme an open picks its tracks from (#505): the one [asked] names when the media has it,
 * otherwise the first whose tracks hold a picture that is not cover art, otherwise the first with
 * any track. Null when the media has no programme with a track.
 */
internal fun chooseProgram(programs: List<MediaProgram>, streams: List<PlayerStreamInfo>, asked: Int?): MediaProgram? {
    programs.firstOrNull { it.number == asked }?.let { return it }
    val pictures = streams.filter { it.kind == TrackKind.Video && !it.isCoverArt }.mapTo(HashSet()) { it.index }
    return programs.firstOrNull { program -> program.tracks.any { it.value in pictures } }
        ?: programs.firstOrNull { it.tracks.isNotEmpty() }
}

/**
 * The streams the automatic choices pick from (#505). With two or more [programs], those are the
 * streams of [program] and, for a kind it has none of, the streams that sit in no programme, which
 * is how FFmpeg lists a stream it found by its packets rather than in a programme table. A stream
 * that only another programme holds is never one, so a multiplex never plays one channel's picture
 * with another channel's sound. FFmpeg's own player keeps its sound to its picture's programme the
 * same way, through `av_find_best_stream`. With one programme or none, every stream is one, as
 * before.
 */
internal fun programCandidates(
    streams: List<PlayerStreamInfo>,
    programs: List<MediaProgram>,
    program: MediaProgram?,
): List<PlayerStreamInfo> {
    if (program == null || programs.size < 2) return streams
    val inside = program.tracks.mapTo(HashSet()) { it.value }
    val placed = programs.flatMapTo(HashSet()) { other -> other.tracks.map { it.value } }
    val kindsInside = streams.filter { it.index in inside }.mapTo(HashSet()) { it.kind }
    return streams.filter { it.index in inside || (it.kind !in kindsInside && it.index !in placed) }
}

/** A projection's shape in words, for a warning (#460). */
internal fun ProjectionKind.described(): String = when (this) {
    ProjectionKind.Equirectangular -> "an equirectangular picture"
    is ProjectionKind.EquirectangularTile -> "a tile of an equirectangular picture"
    is ProjectionKind.Cubemap -> "a cube map"
    is ProjectionKind.Other -> "a $name picture"
}

/** The tracks a source declares, as the player's own value type. */
internal fun List<PlayerStreamInfo>.toTracks(): Tracks = Tracks(
    all = map { stream ->
        TrackInfo(
            id = TrackId(stream.index),
            kind = stream.kind,
            codec = stream.codec,
            language = stream.language,
            title = stream.title,
            isDefault = stream.isDefault,
            isForced = stream.isForced,
            isAccessibility = stream.isAccessibility,
            isCommentary = stream.isCommentary,
            isHearingImpaired = stream.isHearingImpaired,
            isVisualImpaired = stream.isVisualImpaired,
            isKaraoke = stream.isKaraoke,
            dynamicRange = stream.dynamicRange,
            bitDepth = stream.bitDepth,
            channelLayout = stream.channelLayout,
            objectAudio = stream.objectAudio,
            codecProfileName = stream.codecProfileName,
            bitrate = stream.bitrate,
            videoSize = stream.visibleVideoSize.takeIf { stream.kind == TrackKind.Video },
            frameRate = stream.frameRate,
            sampleRate = stream.sampleRate,
            channels = stream.channels,
            isCoverArt = stream.isCoverArt,
            metadata = stream.metadata,
            dolbyVision = stream.dolbyVision,
            projection = stream.projection,
            rotationDegrees = stream.rotationDegrees,
            mirrored = stream.mirrored,
            stereo3d = stream.stereo3d,
        )
    },
)

/**
 * The audio stream an open picks when nothing was chosen, shared with audio scans.
 *
 * Ordinary tracks outrank descriptive/accessibility ones at every tier: a described track is
 * opt-in listening, not the default face of the media. The sort is stable, so container order
 * still decides inside each rank, and an accessibility track remains reachable when it is the only
 * candidate. A language preference still outranks everything, ordinary-first within the language,
 * and then the track the container marks as the default. A commentary is never picked while the
 * media has another sound, whatever its language: a viewer who asked for English wants the film
 * (#1109).
 */
internal fun pickAudioStream(
    streams: List<PlayerStreamInfo>,
    preferredLanguages: List<String>,
    outputChannels: Int? = null,
): PlayerStreamInfo? {
    val audio = streams.filter { it.kind == TrackKind.Audio }
    if (audio.isEmpty()) return null
    val chosen = pickAudioByLanguage(audio, preferredLanguages)
    return if (outputChannels == null) chosen else closerMixOf(chosen, audio, outputChannels)
}

/**
 * [chosen], or a track that is the same language and accessibility as it and whose channel count is
 * closer to [outputChannels] (#466). The first closest in container order wins, and [chosen] wins any
 * tie, so a file with one mix per language plays as before. A commentary never stands in for the
 * main mix, and a track that does not say how many channels it has is never one.
 */
internal fun closerMixOf(chosen: PlayerStreamInfo, audio: List<PlayerStreamInfo>, outputChannels: Int): PlayerStreamInfo {
    val chosenChannels = chosen.channels ?: return chosen
    fun distance(channels: Int) = kotlin.math.abs(channels - outputChannels)
    if (standsAside(chosen)) return chosen
    val sameLanguage: (PlayerStreamInfo) -> Boolean = if (chosen.language.isNullOrBlank()) {
        { it.language.isNullOrBlank() }
    } else {
        { sameLanguage(it.language, chosen.language) }
    }
    return audio
        .filter { it !== chosen && it.isAccessibility == chosen.isAccessibility && !standsAside(it) && sameLanguage(it) }
        .mapNotNull { stream -> stream.channels?.let { stream to distance(it) } }
        .filter { it.second < distance(chosenChannels) }
        .minByOrNull { it.second }
        ?.first ?: chosen
}

/** Marked as commentary by the container, or by its name, as many files that set no flag do. */
internal fun isCommentary(stream: PlayerStreamInfo): Boolean = stream.isCommentary || namesCommentary(stream.title)

/** A sound that never plays by itself while the media has another: a commentary, or a song without its singer (#1735). */
private fun standsAside(stream: PlayerStreamInfo): Boolean = isCommentary(stream) || stream.isKaraoke

private fun namesCommentary(title: String?): Boolean = title?.contains("comment", ignoreCase = true) == true

/** What of [stream] a later item can be matched by (#1727). */
internal fun keptTrackOf(stream: PlayerStreamInfo): KeptTrack =
    KeptTrack(stream.language?.ifBlank { null }, isCommentary(stream), stream.isAccessibility, stream.isForced)

/** The same for an external subtitle file. */
internal fun keptTrackOf(track: TrackInfo): KeptTrack =
    KeptTrack(track.language?.ifBlank { null }, namesCommentary(track.title), track.isAccessibility, track.isForced)

/**
 * The one of these tracks that a viewer who chose [kept] in an item before wants here, or null when none is
 * like it (#1727). The language has to match, and so does the role of a commentary and of forced lines, because
 * neither can stand in for the whole. A track for impaired viewers and a plain one can stand in for each other.
 * A track with no language is matched by its role alone, and a plain one by nothing.
 */
internal fun <T> List<T>.likeKept(kept: KeptTrack, title: (T) -> String?, traits: (T) -> KeptTrack): T? {
    val role = filter { track -> traits(track).let { it.isCommentary == kept.isCommentary && it.isForced == kept.isForced } }
    val language = kept.language ?: return role.firstOrNull { track ->
        (kept.isCommentary || kept.isAccessibility) && traits(track).let { it.language == null && it.isAccessibility == kept.isAccessibility }
    }
    val wanted = LanguagePreferences(listOf(language))
    return role.mapNotNull { track -> wanted.match(traits(track).language, title(track))?.let { track to it.closeness } }
        .sortedWith(compareBy({ traits(it.first).isAccessibility != kept.isAccessibility }, { -it.second }))
        .firstOrNull()?.first
}

internal fun pickAudioByLanguage(audio: List<PlayerStreamInfo>, preferredLanguages: List<String>): PlayerStreamInfo {
    val ranked = audio.filterNot(::standsAside).ifEmpty { audio }.sortedBy { it.isAccessibility }
    // Codes are compared as languages, not as spellings, so `ja` finds a `jpn` track (#435). The
    // first preference that any track matches decides; ordinary tracks still come first inside it,
    // and then the track whose script and region agree with the preference, and the default one.
    val preferences = LanguagePreferences(preferredLanguages)
    if (!preferences.isEmpty) {
        ranked.mapNotNull { stream -> preferences.match(stream.language, stream.title)?.let { stream to it } }
            .sortedWith(compareBy({ it.second.preference }, { it.first.isAccessibility }, { -it.second.closeness }, { !it.first.isDefault }))
            .firstOrNull()?.let { return it.first }
    }
    return ranked.firstOrNull { it.isDefault && !it.isAccessibility }
        ?: ranked.firstOrNull { !it.isAccessibility }
        ?: ranked.firstOrNull { it.isDefault }
        ?: ranked.first()
}

/**
 * The subtitle stream an open picks when nothing was chosen, per [config] and the container's
 * dispositions: an accessibility track in a preferred language wins, then any preferred-language
 * track, closest to the preference, then one with all the lines before a forced one (#1380), and then
 * default-flagged first; then, when the audio is not in a
 * preferred language and the config allows it, a forced track in a preferred language, and a forced
 * track in the audio's own language whatever the preferences. Then, when [SubtitleConfig.autoSelect]
 * asks for it, the plain default. Under audio in a preferred language,
 * [SubtitleConfig.withMatchingAudio] may leave only the forced tracks to choose from, or none.
 *
 * Languages are compared as languages, so `ja` finds a `jpn` track and `en` audio pairs with an
 * `eng` forced track, and one rule serves the preference, the audio and the forced pairing (#435).
 */
internal fun pickSubtitleStream(
    streams: List<PlayerStreamInfo>,
    audio: PlayerStreamInfo?,
    config: SubtitleConfig,
): PlayerStreamInfo? {
    val preferences = LanguagePreferences(config.preferredLanguages)
    val subtitles = streams.filter { it.kind == TrackKind.Subtitle }
        .choosableWith(audio, config, preferences) { it.isForced }
    if (subtitles.isEmpty()) return null
    fun best(candidates: List<PlayerStreamInfo>): PlayerStreamInfo? =
        candidates.mapNotNull { stream -> preferences.match(stream.language, stream.title)?.let { stream to it } }
            .sortedWith(compareBy({ it.second.preference }, { -it.second.closeness }, { it.first.isForced }, { !it.first.isDefault }))
            .firstOrNull()?.first
    if (!preferences.isEmpty) {
        best(subtitles.filter { it.isAccessibility })?.let { return it }
        best(subtitles)?.let { return it }
    }
    if (config.autoSelectForced) {
        val audioLanguage = audio?.language
        val audioPreferred = preferences.matches(audioLanguage)
        if (!preferences.isEmpty && !audioPreferred) {
            best(subtitles.filter { it.isForced })?.let { return it }
        }
        // A forced track is authored for the viewers of this audio: foreign lines inside
        // audio they otherwise understand. That pairing holds with no language preference
        // configured at all, so it must not hide behind preferredLanguages.
        if (audioLanguage != null) {
            subtitles.firstOrNull { it.isForced && sameLanguage(it.language, audioLanguage) }
                ?.let { return it }
        }
    }
    // The plain default: subtitled media shows its subtitles. Default-flagged first, and a
    // forced-only track never wins here, because forced tracks exist for foreign lines
    // inside otherwise-understood audio, not as the default face of the media.
    if (config.autoSelect) {
        // The captions inside a picture are not the container's (#236): like a television, the
        // player shows them when the viewer's preferences ask, not by default.
        subtitles.filter { !it.isForced && !isCaptionTrack(it.index) }.sortedByDescending { it.isDefault }.firstOrNull()
            ?.let { return it }
    }
    return null
}

/** The codec name a listed external file has by the end of its name, until its bytes say (#1386). */
internal fun externalSubtitleCodecNamed(uri: String): String =
    when (uri.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()) {
        "vtt" -> "external/webvtt"
        "ass", "ssa" -> "external/ass"
        "lrc" -> "external/lrc"
        "srt" -> "external/subrip"
        else -> "external"
    }

/** The subtitle formats whose pictures each carry a forced mark: Blu-ray (PGS) and DVD (#513). */
internal val FORCED_PICTURE_CODECS: Set<String> = setOf("hdmv_pgs_subtitle", "dvd_subtitle")

/**
 * The external subtitle track to select at open over [container], the container's own choice, or
 * null to keep that (#514). An external file wins when it matches the language preferences and the
 * container's choice matches a later one, matches the same one no more closely, or matches none: a
 * file the caller added for this item in the language the viewer prefers was added to be seen. A file
 * of forced lines alone does not replace a full track that matches as well. With
 * no preferences, the container's choice stands.
 */
internal fun preferredExternalSubtitle(
    container: PlayerStreamInfo?,
    externals: List<TrackInfo>,
    audio: PlayerStreamInfo?,
    config: SubtitleConfig,
): TrackInfo? {
    val preferences = LanguagePreferences(config.preferredLanguages)
    if (preferences.isEmpty) return null
    val (track, match) = externals.choosableWith(audio, config, preferences) { it.isForced }.mapNotNull { track -> preferences.match(track.language, track.title)?.let { track to it } }
        .sortedWith(compareBy({ it.second.preference }, { -it.second.closeness }, { it.first.isForced }))
        .firstOrNull() ?: return null
    val ours = container?.let { preferences.match(it.language, it.title) } ?: return track
    return when {
        match.preference < ours.preference -> track
        match.preference > ours.preference || match.closeness < ours.closeness -> null
        match.closeness > ours.closeness -> track
        // A file with only the forced lines does not take the place of a track with all of them (#1380).
        !track.isForced || container.isForced -> track
        else -> null
    }
}

/**
 * The subtitle tracks the player may choose by itself under [audio] (#506). Audio in a preferred
 * language is audio the viewer understands, and under it [SubtitleConfig.withMatchingAudio] keeps
 * only the forced tracks, or none, as mpv's `subs-with-matching-audio` does. Under any other audio
 * every track stays.
 */
internal inline fun <T> List<T>.choosableWith(
    audio: PlayerStreamInfo?,
    config: SubtitleConfig,
    preferences: LanguagePreferences,
    isForced: (T) -> Boolean,
): List<T> = when {
    config.withMatchingAudio == MatchingAudioSubtitles.All || !preferences.matches(audio?.language) -> this
    config.withMatchingAudio == MatchingAudioSubtitles.ForcedOnly -> filter(isForced)
    else -> emptyList()
}
