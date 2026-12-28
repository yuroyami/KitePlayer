package io.github.yuroyami.kiteplayer

/**
 * What a viewer chose to hear and to read, for the items that follow (#1727). The player fills it in from
 * [KitePlayer.selectTrack] while [QueueConfig.keepTrackChoice] is on, and [PlayerSnapshot.keptTracks] has it.
 *
 * It stands before the preferred languages of the configuration. An item without such a track is played by the
 * normal rules, and the choice counts again for the item after it.
 */
public class KeptTracks @Throws(IllegalArgumentException::class) constructor(
    /** The kind of sound, or null when the viewer chose none. */
    public val audio: KeptTrack? = null,
    /** The kind of subtitles, or null when the viewer chose none. */
    public val subtitle: KeptTrack? = null,
    /** True when the viewer turned the subtitles off. The forced lines of a film still show. */
    public val subtitlesOff: Boolean = false,
) {
    init {
        require(subtitle == null || !subtitlesOff) { "subtitles cannot be off and chosen at once" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is KeptTracks &&
            audio == other.audio && subtitle == other.subtitle && subtitlesOff == other.subtitlesOff

    override fun hashCode(): Int = 31 * (31 * audio.hashCode() + subtitle.hashCode()) + subtitlesOff.hashCode()

    override fun toString(): String = "KeptTracks(audio=$audio, subtitle=$subtitle, subtitlesOff=$subtitlesOff)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        audio: KeptTrack? = this.audio,
        subtitle: KeptTrack? = this.subtitle,
        subtitlesOff: Boolean = this.subtitlesOff,
    ): KeptTracks = KeptTracks(audio, subtitle, subtitlesOff)
}

/** The language and the role of a track that a viewer chose, see [KeptTracks]. */
public class KeptTrack(
    /** The language tag of the track, or null when it has none. */
    public val language: String? = null,
    /** True for a commentary. An item with no commentary is played by the normal rules. */
    public val isCommentary: Boolean = false,
    /** True for a track for impaired viewers. An item with only the plain track of that language plays that one. */
    public val isAccessibility: Boolean = false,
    /** True for subtitles of the foreign lines only. */
    public val isForced: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is KeptTrack &&
            language == other.language &&
            isCommentary == other.isCommentary &&
            isAccessibility == other.isAccessibility &&
            isForced == other.isForced

    override fun hashCode(): Int {
        var result = language.hashCode()
        result = 31 * result + isCommentary.hashCode()
        result = 31 * result + isAccessibility.hashCode()
        result = 31 * result + isForced.hashCode()
        return result
    }

    override fun toString(): String =
        "KeptTrack(language=$language, isCommentary=$isCommentary, isAccessibility=$isAccessibility, isForced=$isForced)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        language: String? = this.language,
        isCommentary: Boolean = this.isCommentary,
        isAccessibility: Boolean = this.isAccessibility,
        isForced: Boolean = this.isForced,
    ): KeptTrack = KeptTrack(language, isCommentary, isAccessibility, isForced)
}
