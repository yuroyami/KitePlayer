package io.github.yuroyami.kiteplayer.subtitle

/**
 * One font file an application brings for subtitles, by name and bytes.
 *
 * Both ways of drawing read it: libass for ASS tracks, and the platform's own text drawing for every
 * other text track (#1382). A cue or a `SubtitleStyleOverride.fontFamily` names the font by the
 * family that the file gives itself, for example `Noto Sans`. Two files of one family, a regular and
 * a bold one, serve the two weights. The bytes are shared, not copied, and read when the first text
 * is drawn, so an application may keep one instance for the life of the process. A font that the
 * platform cannot read is left out. A browser takes a font in the background, so the first cue on a
 * page can come in the browser's own font.
 *
 * Where fonts come from otherwise: Apple and Windows builds of libass find system fonts on their
 * own. Android and Linux have no such provider, so those builds load a small set of the system's
 * sans-serif faces, the fonts a container attaches, and whatever is listed here.
 */
public class SubtitleFont(
    /** The file name, for example `NotoSans-Regular.ttf`. */
    public val name: String,
    public val data: ByteArray,
) {
    init {
        require(name.isNotBlank()) { "a subtitle font needs a name" }
        require(data.isNotEmpty()) { "subtitle font $name carries no bytes" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is SubtitleFont && name == other.name && data.contentEquals(other.data))

    override fun hashCode(): Int = 31 * name.hashCode() + data.contentHashCode()

    override fun toString(): String = "SubtitleFont($name, ${data.size} bytes)"
}
