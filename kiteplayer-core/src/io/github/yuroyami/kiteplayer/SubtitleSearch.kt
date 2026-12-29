package io.github.yuroyami.kiteplayer

/**
 * What says which film a file is, whatever its name (#1633): the hash that subtitle sites such as OpenSubtitles
 * match by, and the size. See [KitePlayer.fingerprint].
 */
public class MediaFingerprint(
    /** 16 small hexadecimal digits: the size of the file plus the sum of its first and its last 64 KiB as 64 bit numbers. */
    public val hash: String,
    /** The size of the file in bytes. Sites ask for it beside the hash. */
    public val size: Long,
) {
    override fun equals(other: Any?): Boolean = this === other || other is MediaFingerprint && hash == other.hash && size == other.size

    override fun hashCode(): Int = 31 * hash.hashCode() + size.hashCode()

    override fun toString(): String = "MediaFingerprint(hash=$hash, size=$size)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(hash: String = this.hash, size: Long = this.size): MediaFingerprint = MediaFingerprint(hash, size)
}

/** What a [SubtitleProvider] looks for (#1633). */
public class SubtitleQuery(
    /** Which file it is, or null when the player cannot tell, as for a live stream. */
    public val fingerprint: MediaFingerprint? = null,
    /** The title of the item, else of the file's own tags, else the file name without its ending. */
    public val title: String? = null,
    /** The season of a series, or null for a film. */
    public val season: Int? = null,
    /** The episode in the season, or null for a film. */
    public val episode: Int? = null,
    /** The languages that the viewer wants, best first. Empty for any language. */
    public val languages: List<String> = emptyList(),
) {
    override fun equals(other: Any?): Boolean = this === other || other is SubtitleQuery &&
        fingerprint == other.fingerprint && title == other.title && season == other.season && episode == other.episode &&
        languages == other.languages

    override fun hashCode(): Int =
        31 * (31 * (31 * (31 * fingerprint.hashCode() + title.hashCode()) + season.hashCode()) + episode.hashCode()) + languages.hashCode()

    override fun toString(): String =
        "SubtitleQuery(fingerprint=$fingerprint, title=$title, season=$season, episode=$episode, languages=$languages)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        fingerprint: MediaFingerprint? = this.fingerprint,
        title: String? = this.title,
        season: Int? = this.season,
        episode: Int? = this.episode,
        languages: List<String> = this.languages,
    ): SubtitleQuery = SubtitleQuery(fingerprint, title, season, episode, languages)
}

/** One subtitle file that a [SubtitleProvider] found (#1633). */
public class SubtitleChoice(
    /**
     * The file, for [KitePlayer.addExternalSubtitle]. Its [SubtitleSource.title] and [SubtitleSource.language] are what a
     * menu shows. A site that gives the address of a file only when it is downloaded gets asked in [SubtitleSource.io],
     * which runs when the viewer chose the file.
     */
    public val source: SubtitleSource,
    /** True when the site found it by the hash, so its times fit this very file. */
    public val matchesFile: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is SubtitleChoice && source == other.source && matchesFile == other.matchesFile

    override fun hashCode(): Int = 31 * source.hashCode() + matchesFile.hashCode()

    override fun toString(): String = "SubtitleChoice(source=$source, matchesFile=$matchesFile)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(source: SubtitleSource = this.source, matchesFile: Boolean = this.matchesFile): SubtitleChoice =
        SubtitleChoice(source, matchesFile)
}

/**
 * Asks a subtitle site for the files that fit a film (#1633). The library ships none, because each site wants an account
 * of the app. `docs/subtitles.md` shows one.
 *
 * Pass it to [KitePlayer.findSubtitles].
 */
public fun interface SubtitleProvider {
    /** The files that fit [query], best first. Empty when there are none. It runs away from the main thread. */
    public suspend fun find(query: SubtitleQuery): List<SubtitleChoice>
}
