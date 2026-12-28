package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont

/** The formats that [KitePlayer.exportSubtitles] writes (#1635). */
public enum class SubtitleFileFormat(
    /** The usual end of the name of such a file, without the dot. */
    public val extension: String,
) {
    /** The plain format that nearly every program reads. It keeps bold, italic, underlined and coloured text, and the corner. */
    SubRip("srt"),

    /** The format of the web. It also keeps where a line stands, and when each word is sung. */
    WebVtt("vtt"),

    /** The format with the most styles. A track that is ASS keeps all of them. */
    Ass("ass"),

    /** The pictures of a Blu-ray. Only a track of these can be written so, and it can be written in no other way. */
    Sup("sup"),
}

/** One subtitle track as a file, from [KitePlayer.exportSubtitles] (#1635). The app writes [bytes] where it wants them. */
public class SubtitleFile internal constructor(
    public val format: SubtitleFileFormat,
    /** The whole file, text as UTF-8. SHARED, not copied. */
    public val bytes: ByteArray,
    /** The fonts that the film brings for an ASS track, to be written beside the file. Empty for the other formats. */
    public val fonts: List<SubtitleFont>,
) {
    /** The file as text, or null for one of pictures. */
    public val text: String? get() = if (format == SubtitleFileFormat.Sup) null else bytes.decodeToString()

    override fun equals(other: Any?): Boolean =
        this === other || other is SubtitleFile && format == other.format && bytes.contentEquals(other.bytes) && fonts == other.fonts

    override fun hashCode(): Int = 31 * (31 * format.hashCode() + bytes.contentHashCode()) + fonts.hashCode()

    override fun toString(): String = "SubtitleFile(format=$format, bytes=${bytes.size}, fonts=${fonts.map { it.name }})"
}
