package io.github.yuroyami.kiteplayer.subtitle

/**
 * The viewer's word over the author's: fields set here replace the authored style on every span
 * of every text cue, and null fields keep the authored value. Bitmap subtitles are authored
 * pixels, not text, and pass through untouched.
 *
 * ASS scripts keep their authored look unless a field is named. That is by design: the person
 * who cannot read yellow-on-white outranks the person who typeset it.
 *
 * The outline, the shadow and the box padding are pixels of the size the cue was made for, or of a
 * 1080 line picture when it names none, and they grow with the text (#1492).
 *
 * libass draws an ASS track when `kiteplayer-libass` is present, and there the override reaches the
 * dialogue and leaves the signs that the script places itself (#1350). libass replaces a whole group
 * at once: with one of the colours set, the other colours come from the script's default style, and
 * so do the outline and the shadow with one of those set. Its box takes the colour of the shadow, so
 * a [backgroundColor] replaces [shadowColor].
 */
public class SubtitleStyleOverride(
    /**
     * A font family of `SubtitleConfig.fonts`, or one that the platform knows: a system font, and on
     * Apple, the desktop and a web page also one that the application registered itself. A name that
     * nothing knows draws in the platform's default font.
     */
    public val fontFamily: String? = null,
    public val fontSizePx: Float? = null,
    public val primaryColor: Int? = null,
    public val outlineColor: Int? = null,
    public val outlineWidthPx: Float? = null,
    public val shadowColor: Int? = null,
    public val shadowOffsetPx: Float? = null,
    /** ARGB. A box drawn behind each line, padded by [backgroundPaddingPx]. Transparent draws nothing. */
    public val backgroundColor: Int? = null,
    public val backgroundPaddingPx: Float = 4f,
    public val bold: Boolean? = null,
    public val italic: Boolean? = null,
) {
    init {
        require(backgroundPaddingPx.isFinite() && backgroundPaddingPx >= 0f) {
            "backgroundPaddingPx must be finite and at least zero, was $backgroundPaddingPx"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleStyleOverride) return false
        return fontFamily == other.fontFamily &&
            fontSizePx == other.fontSizePx &&
            primaryColor == other.primaryColor &&
            outlineColor == other.outlineColor &&
            outlineWidthPx == other.outlineWidthPx &&
            shadowColor == other.shadowColor &&
            shadowOffsetPx == other.shadowOffsetPx &&
            backgroundColor == other.backgroundColor &&
            backgroundPaddingPx.compareTo(other.backgroundPaddingPx) == 0 &&
            bold == other.bold &&
            italic == other.italic
    }

    override fun hashCode(): Int {
        var result = fontFamily.hashCode()
        result = 31 * result + fontSizePx.hashCode()
        result = 31 * result + primaryColor.hashCode()
        result = 31 * result + outlineColor.hashCode()
        result = 31 * result + outlineWidthPx.hashCode()
        result = 31 * result + shadowColor.hashCode()
        result = 31 * result + shadowOffsetPx.hashCode()
        result = 31 * result + backgroundColor.hashCode()
        result = 31 * result + backgroundPaddingPx.hashCode()
        result = 31 * result + bold.hashCode()
        result = 31 * result + italic.hashCode()
        return result
    }

    override fun toString(): String =
        "SubtitleStyleOverride(fontFamily=$fontFamily, fontSizePx=$fontSizePx, " +
            "primaryColor=$primaryColor, outlineColor=$outlineColor, outlineWidthPx=$outlineWidthPx, " +
            "shadowColor=$shadowColor, shadowOffsetPx=$shadowOffsetPx, " +
            "backgroundColor=$backgroundColor, backgroundPaddingPx=$backgroundPaddingPx, bold=$bold, " +
            "italic=$italic)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        fontFamily: String? = this.fontFamily,
        fontSizePx: Float? = this.fontSizePx,
        primaryColor: Int? = this.primaryColor,
        outlineColor: Int? = this.outlineColor,
        outlineWidthPx: Float? = this.outlineWidthPx,
        shadowColor: Int? = this.shadowColor,
        shadowOffsetPx: Float? = this.shadowOffsetPx,
        backgroundColor: Int? = this.backgroundColor,
        backgroundPaddingPx: Float = this.backgroundPaddingPx,
        bold: Boolean? = this.bold,
        italic: Boolean? = this.italic,
    ): SubtitleStyleOverride = SubtitleStyleOverride(
        fontFamily = fontFamily,
        fontSizePx = fontSizePx,
        primaryColor = primaryColor,
        outlineColor = outlineColor,
        outlineWidthPx = outlineWidthPx,
        shadowColor = shadowColor,
        shadowOffsetPx = shadowOffsetPx,
        backgroundColor = backgroundColor,
        backgroundPaddingPx = backgroundPaddingPx,
        bold = bold,
        italic = italic,
    )
}
