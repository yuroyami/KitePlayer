package io.github.yuroyami.kiteplayer

/** When the viewer wants captions, as set once for every app in the system's settings (#1333). */
public enum class CaptionsWanted {
    /** Under any sound. */
    Always,

    /** Only when the sound is in a language the viewer did not choose. */
    OtherLanguage,

    /** Not by themselves. */
    No,
}

/**
 * The viewer's own answer about captions, from the system's accessibility settings (#1333).
 * `systemCaptionsWanted` reads it on Android and Apple, and [SubtitleConfig.withSystemCaptions]
 * applies it to the tracks that an open chooses.
 */
public class SystemCaptions(
    /** When the viewer wants them. */
    public val wanted: CaptionsWanted,
    /** The languages the viewer reads captions in, best first, as BCP 47 tags. */
    public val languages: List<String> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SystemCaptions && wanted == other.wanted && languages == other.languages)

    override fun hashCode(): Int = 31 * wanted.hashCode() + languages.hashCode()

    override fun toString(): String = "SystemCaptions(wanted=$wanted, languages=$languages)"
}

/**
 * This configuration with the track choice that the viewer asked the system for (#1333). Null, from a
 * system that cannot say, changes nothing.
 *
 * - [CaptionsWanted.Always] chooses a track in one of the viewer's languages, then in one of
 *   [SubtitleConfig.preferredLanguages], then the default one, under any sound.
 * - [CaptionsWanted.OtherLanguage] does the same while the sound is in none of those languages, and
 *   under the others takes only a forced track.
 * - [CaptionsWanted.No] chooses none but a forced track made for the sound.
 *
 * ```kotlin
 * val player = KitePlayer(PlayerConfig(subtitles = SubtitleConfig().withSystemCaptions(systemCaptionsWanted(context))))
 * ```
 *
 * An app that lets the viewer change the setting while it runs gives the new answer to
 * [KitePlayer.reconfigure], and the next item follows it. A subtitle chosen by hand always stays.
 */
public fun SubtitleConfig.withSystemCaptions(captions: SystemCaptions?): SubtitleConfig = when (captions?.wanted) {
    null -> this
    CaptionsWanted.No -> copy(preferredLanguages = emptyList(), autoSelect = false)
    CaptionsWanted.Always -> copy(
        preferredLanguages = (captions.languages + preferredLanguages).distinct(),
        autoSelect = true,
        withMatchingAudio = MatchingAudioSubtitles.All,
    )
    CaptionsWanted.OtherLanguage -> copy(
        preferredLanguages = (captions.languages + preferredLanguages).distinct(),
        autoSelect = true,
        withMatchingAudio = MatchingAudioSubtitles.ForcedOnly,
    )
}
