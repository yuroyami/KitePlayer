@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * One subtitle event with a time window.
 *
 * Text subtitles and bitmap subtitles are genuinely different things. A text cue carries words and
 * styling and must be laid out for the current viewport. A bitmap cue carries pixels that were
 * authored for a fixed video size and must be placed and scaled. Unifying them at this level, and
 * not inside a renderer, is what keeps a plain SRT file from needing a font engine.
 */
public sealed interface SubtitleCue {
    /** When the cue becomes visible, in microseconds on the media timeline. */
    public val startMicros: Long

    /**
     * When the cue stops being visible. The cue shows from [startMicros] up to, but not including,
     * this time.
     *
     * The built-in sources give a text cue with no end one before it reaches the engine. The SubRip
     * and WebVTT parsers close it at the next cue's start, or 3 seconds later when no cue follows.
     * The FFmpeg backend holds a text cue from a packet with no duration for 10 seconds, and an ASS
     * event for 5 seconds. A cue from a stream that gives no end, as Blu-ray subtitles and teletext
     * pages do, arrives as [OPEN_END], and the engine closes it at the start of the next cue of its
     * track. A custom source sets its own end.
     */
    public val endMicros: Long

    /** Ordering hint from the source. Higher values are drawn on top. */
    public val layer: Int

    public companion object {
        /**
         * The end of a cue that lasts until the next cue of its track starts. A decoder uses it for
         * a stream that states no end, such as a Blu-ray subtitle or a teletext page, which stays on
         * screen until the next one replaces or clears it.
         */
        public const val OPEN_END: Long = Long.MAX_VALUE
    }

    public class Text(
        override val startMicros: Long,
        override val endMicros: Long,
        public val spans: List<StyledSpan>,
        public val layout: CueLayout = CueLayout(),
        override val layer: Int = 0,
        /**
         * Who speaks the line, or null when nothing says: the `Name` of an ASS event, the `<v Name>` of a
         * WebVTT cue, or what an app gives (#1637). The player does not draw it.
         */
        public val voice: String? = null,
    ) : SubtitleCue {
        /** The constructor from before [voice], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public constructor(
            startMicros: Long,
            endMicros: Long,
            spans: List<StyledSpan>,
            layout: CueLayout = CueLayout(),
            layer: Int = 0,
        ) : this(startMicros, endMicros, spans, layout, layer, voice = null)

        /**
         * A line of one style that shows from [start] up to [end], both times of the item. A line break in
         * [text] starts a new row.
         */
        public constructor(
            text: String,
            start: Duration,
            end: Duration,
            style: CueStyle = CueStyle(),
            layout: CueLayout = CueLayout(),
            voice: String? = null,
        ) : this(
            startMicros = start.inWholeMicroseconds,
            endMicros = if (end == Duration.INFINITE) OPEN_END else end.inWholeMicroseconds,
            spans = listOf(StyledSpan(text, style)),
            layout = layout,
            voice = voice,
        )

        /** The cue's text with all styling removed. Useful for accessibility and for logging. */
        public val plainText: String get() = spans.joinToString("") { it.text }

        /**
         * This line with [change] made to its words, and its times, look and place as they were. Each part
         * of one style comes on its own, so a word that is half italic comes in two calls.
         */
        public fun mapText(change: (String) -> String): Text = copy(spans = spans.map { it.copy(text = change(it.text)) })

        /** This line with [text] in place of its words, in the style of its first part, and its times and place as they were. */
        public fun withText(text: String): Text = copy(spans = listOf(StyledSpan(text, spans.firstOrNull()?.style ?: CueStyle())))

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Text) return false
            return startMicros == other.startMicros &&
                endMicros == other.endMicros &&
                spans == other.spans &&
                layout == other.layout &&
                layer == other.layer &&
                voice == other.voice
        }

        override fun hashCode(): Int {
            var result = startMicros.hashCode()
            result = 31 * result + endMicros.hashCode()
            result = 31 * result + spans.hashCode()
            result = 31 * result + layout.hashCode()
            result = 31 * result + layer.hashCode()
            result = 31 * result + voice.hashCode()
            return result
        }

        override fun toString(): String =
            "Text(startMicros=$startMicros, endMicros=$endMicros, spans=$spans, layout=$layout, " +
                "layer=$layer, voice=$voice)"

        /** Returns a copy of this value with the given properties replaced. */
        public fun copy(
            startMicros: Long = this.startMicros,
            endMicros: Long = this.endMicros,
            spans: List<StyledSpan> = this.spans,
            layout: CueLayout = this.layout,
            layer: Int = this.layer,
            voice: String? = this.voice,
        ): Text = Text(
            startMicros = startMicros,
            endMicros = endMicros,
            spans = spans,
            layout = layout,
            layer = layer,
            voice = voice,
        )

        /** The copy from before [voice], kept for compiled callers. */
        @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
        public fun copy(
            startMicros: Long = this.startMicros,
            endMicros: Long = this.endMicros,
            spans: List<StyledSpan> = this.spans,
            layout: CueLayout = this.layout,
            layer: Int = this.layer,
        ): Text = Text(startMicros, endMicros, spans, layout, layer, voice = this.voice)
    }

    public class Bitmap(
        override val startMicros: Long,
        override val endMicros: Long,
        public val regions: List<BitmapRegion>,
        override val layer: Int = 0,
    ) : SubtitleCue {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bitmap) return false
            return startMicros == other.startMicros &&
                endMicros == other.endMicros &&
                regions == other.regions &&
                layer == other.layer
        }

        override fun hashCode(): Int {
            var result = startMicros.hashCode()
            result = 31 * result + endMicros.hashCode()
            result = 31 * result + regions.hashCode()
            result = 31 * result + layer.hashCode()
            return result
        }

        override fun toString(): String =
            "Bitmap(startMicros=$startMicros, endMicros=$endMicros, regions=$regions, " +
                "layer=$layer)"

        /** Returns a copy of this value with the given properties replaced. */
        public fun copy(
            startMicros: Long = this.startMicros,
            endMicros: Long = this.endMicros,
            regions: List<BitmapRegion> = this.regions,
            layer: Int = this.layer,
        ): Bitmap = Bitmap(
            startMicros = startMicros,
            endMicros = endMicros,
            regions = regions,
            layer = layer,
        )
    }
}

/** A run of text sharing one style. A cue is a list of these so that inline styling works. */
public data class StyledSpan(
    val text: String,
    val style: CueStyle = CueStyle(),
    /**
     * How long after the start of its cue this part is sung or said, in microseconds, or null when nothing says
     * (#1639). LRC lyrics, WebVTT, ASS and TTML can time each word or syllable. The time of a part on the timeline
     * is [SubtitleCue.startMicros] plus this. The built-in drawing gives the part [CueStyle.unsungColor] until then.
     */
    val wordOffsetMicros: Long? = null,
) {
    /** The constructor from before [wordOffsetMicros], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(text: String, style: CueStyle = CueStyle()) : this(text, style, wordOffsetMicros = null)

    /** The copy from before [wordOffsetMicros], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(text: String = this.text, style: CueStyle = this.style): StyledSpan = StyledSpan(text, style, wordOffsetMicros)
}

/**
 * Visual style for a run of text.
 *
 * Sizes are in the authoring resolution's pixels when [CueLayout.authoredHeight] is set, and in
 * points otherwise. Colours are ARGB with a non-premultiplied alpha, which is the form every
 * subtitle format uses.
 *
 * ## What the built-in rasterizers actually apply
 *
 * A parser fills every field it can read. The built-in rasterizers of the desktop, Apple, Android
 * and the web all apply them the same way, so this is what a consumer can rely on.
 *
 * | Field | Applied |
 * |---|---|
 * | [primaryColor], [unsungColor], [bold], [italic], [underline], [strikeThrough] | per span |
 * | [fontFamily], [fontSizePx], [relativeSize], [outlineColor], [outlineWidthPx] | per span |
 * | [shadowColor], [shadowOffsetPx] | first span, whole cue |
 * | [backgroundColor], [backgroundPaddingPx] | first span, whole cue |
 *
 * "First span, whole cue" means a cue whose spans disagree renders with the FIRST span's value
 * everywhere. The shadow and the box change the cue's bitmap SIZE, so two spans asking for
 * different ones would be asking for two different layouts of one cue.
 *
 * The outline, the shadow and the box grow with the text (#1492): their widths are pixels of the
 * authoring resolution, times the viewer's subtitle scale. In a cue with no authoring resolution and
 * no [fontSizePx] they are pixels of a 1080 line picture, where such text is 54 pixels tall.
 *
 * The optional libass renderer is not covered by this table: it does its own ASS styling and reads
 * the original script rather than this type.
 */
public class CueStyle(
    /**
     * The face to use. A family this system does not have falls back to the platform default,
     * so a script naming a font only its author had still reads.
     */
    public val fontFamily: String? = null,
    public val fontSizePx: Float? = null,
    public val bold: Boolean = false,
    public val italic: Boolean = false,
    public val underline: Boolean = false,
    public val strikeThrough: Boolean = false,
    public val primaryColor: Int = 0xFFFFFFFF.toInt(),
    public val outlineColor: Int = 0xFF000000.toInt(),
    /**
     * The drop shadow's colour. A fully transparent one turns the shadow off, and costs nothing.
     *
     * Taken from the cue's FIRST span and applied to all of them.
     */
    public val shadowColor: Int = 0x80000000.toInt(),
    public val outlineWidthPx: Float = 5f,
    /**
     * How far down and right the shadow falls. Negative reaches up and left; zero turns it off.
     *
     * The cue's bitmap grows by this much to hold the shadow, and the placement still measures
     * the TEXT, so turning a shadow on never moves the words. Taken from the cue's FIRST span.
     */
    public val shadowOffsetPx: Float = 1f,
    /**
     * ARGB box behind each line of text, padded by [backgroundPaddingPx]. The default is fully
     * transparent, which draws nothing and costs nothing. WebVTT authors it with its `bg_` colour
     * classes and its stylesheets, and the viewer's [SubtitleStyleOverride] sets it. Taken from
     * the cue's FIRST span.
     */
    public val backgroundColor: Int = 0x00000000,
    public val backgroundPaddingPx: Float = 4f,
    /**
     * A factor on the size the text would otherwise have, from [fontSizePx] or the renderer's
     * default, as a WebVTT stylesheet's `font-size: 120%` gives one. 1 leaves the size alone.
     */
    public val relativeSize: Float = 1f,
    /**
     * The colour of a part before its [StyledSpan.wordOffsetMicros], from when [primaryColor] takes over, or null when
     * the time changes nothing (#1639). ASS names it as the secondary colour of a karaoke line.
     */
    public val unsungColor: Int? = null,
) {
    /** The constructor from before [unsungColor], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        fontFamily: String? = null,
        fontSizePx: Float? = null,
        bold: Boolean = false,
        italic: Boolean = false,
        underline: Boolean = false,
        strikeThrough: Boolean = false,
        primaryColor: Int = 0xFFFFFFFF.toInt(),
        outlineColor: Int = 0xFF000000.toInt(),
        shadowColor: Int = 0x80000000.toInt(),
        outlineWidthPx: Float = 5f,
        shadowOffsetPx: Float = 1f,
        backgroundColor: Int = 0x00000000,
        backgroundPaddingPx: Float = 4f,
        relativeSize: Float = 1f,
    ) : this(
        fontFamily, fontSizePx, bold, italic, underline, strikeThrough, primaryColor, outlineColor, shadowColor,
        outlineWidthPx, shadowOffsetPx, backgroundColor, backgroundPaddingPx, relativeSize, unsungColor = null,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CueStyle) return false
        return fontFamily == other.fontFamily &&
            fontSizePx == other.fontSizePx &&
            bold == other.bold &&
            italic == other.italic &&
            underline == other.underline &&
            strikeThrough == other.strikeThrough &&
            primaryColor == other.primaryColor &&
            outlineColor == other.outlineColor &&
            shadowColor == other.shadowColor &&
            outlineWidthPx.compareTo(other.outlineWidthPx) == 0 &&
            shadowOffsetPx.compareTo(other.shadowOffsetPx) == 0 &&
            backgroundColor == other.backgroundColor &&
            backgroundPaddingPx.compareTo(other.backgroundPaddingPx) == 0 &&
            relativeSize.compareTo(other.relativeSize) == 0 &&
            unsungColor == other.unsungColor
    }

    override fun hashCode(): Int {
        var result = fontFamily.hashCode()
        result = 31 * result + fontSizePx.hashCode()
        result = 31 * result + bold.hashCode()
        result = 31 * result + italic.hashCode()
        result = 31 * result + underline.hashCode()
        result = 31 * result + strikeThrough.hashCode()
        result = 31 * result + primaryColor.hashCode()
        result = 31 * result + outlineColor.hashCode()
        result = 31 * result + shadowColor.hashCode()
        result = 31 * result + outlineWidthPx.hashCode()
        result = 31 * result + shadowOffsetPx.hashCode()
        result = 31 * result + backgroundColor.hashCode()
        result = 31 * result + backgroundPaddingPx.hashCode()
        result = 31 * result + relativeSize.hashCode()
        result = 31 * result + unsungColor.hashCode()
        return result
    }

    override fun toString(): String =
        "CueStyle(fontFamily=$fontFamily, fontSizePx=$fontSizePx, bold=$bold, italic=$italic, " +
            "underline=$underline, strikeThrough=$strikeThrough, primaryColor=$primaryColor, " +
            "outlineColor=$outlineColor, shadowColor=$shadowColor, outlineWidthPx=$outlineWidthPx, " +
            "shadowOffsetPx=$shadowOffsetPx, backgroundColor=$backgroundColor, " +
            "backgroundPaddingPx=$backgroundPaddingPx, relativeSize=$relativeSize, unsungColor=$unsungColor)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        fontFamily: String? = this.fontFamily,
        fontSizePx: Float? = this.fontSizePx,
        bold: Boolean = this.bold,
        italic: Boolean = this.italic,
        underline: Boolean = this.underline,
        strikeThrough: Boolean = this.strikeThrough,
        primaryColor: Int = this.primaryColor,
        outlineColor: Int = this.outlineColor,
        shadowColor: Int = this.shadowColor,
        outlineWidthPx: Float = this.outlineWidthPx,
        shadowOffsetPx: Float = this.shadowOffsetPx,
        backgroundColor: Int = this.backgroundColor,
        backgroundPaddingPx: Float = this.backgroundPaddingPx,
        relativeSize: Float = this.relativeSize,
        unsungColor: Int? = this.unsungColor,
    ): CueStyle = CueStyle(
        fontFamily = fontFamily,
        fontSizePx = fontSizePx,
        bold = bold,
        italic = italic,
        underline = underline,
        strikeThrough = strikeThrough,
        primaryColor = primaryColor,
        outlineColor = outlineColor,
        shadowColor = shadowColor,
        outlineWidthPx = outlineWidthPx,
        shadowOffsetPx = shadowOffsetPx,
        backgroundColor = backgroundColor,
        backgroundPaddingPx = backgroundPaddingPx,
        relativeSize = relativeSize,
        unsungColor = unsungColor,
    )

    /** The copy from before [unsungColor], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        fontFamily: String? = this.fontFamily,
        fontSizePx: Float? = this.fontSizePx,
        bold: Boolean = this.bold,
        italic: Boolean = this.italic,
        underline: Boolean = this.underline,
        strikeThrough: Boolean = this.strikeThrough,
        primaryColor: Int = this.primaryColor,
        outlineColor: Int = this.outlineColor,
        shadowColor: Int = this.shadowColor,
        outlineWidthPx: Float = this.outlineWidthPx,
        shadowOffsetPx: Float = this.shadowOffsetPx,
        backgroundColor: Int = this.backgroundColor,
        backgroundPaddingPx: Float = this.backgroundPaddingPx,
        relativeSize: Float = this.relativeSize,
    ): CueStyle = CueStyle(
        fontFamily, fontSizePx, bold, italic, underline, strikeThrough, primaryColor, outlineColor, shadowColor,
        outlineWidthPx, shadowOffsetPx, backgroundColor, backgroundPaddingPx, relativeSize, unsungColor,
    )
}

/** Where a cue goes. */
public class CueLayout(
    public val alignment: CueAlignment = CueAlignment.BottomCenter,
    /** Fraction of the video width to keep clear on the left. */
    public val marginLeft: Float = 0.05f,
    public val marginRight: Float = 0.05f,
    /** Fraction of the video height to keep clear at the bottom, or top for top alignments. */
    public val marginVertical: Float = 0.05f,
    /**
     * Explicit position as a fraction of the video size, from an ASS `\pos` tag or a WebVTT
     * setting. Overrides [alignment] when set.
     */
    public val positionX: Float? = null,
    public val positionY: Float? = null,
    /**
     * The video height the cue's pixel sizes were authored against, when the format declares one.
     * Layout scales by the ratio of the current viewport to this, so a subtitle authored for 720p
     * looks the same on a 4K display.
     */
    public val authoredHeight: Int? = null,
    /**
     * How lines break. Every built-in rasterizer honours it.
     *
     * Each of them still uses its own platform line breaker, so shaping and bidi stay the
     * platform's; this only decides the WIDTH that breaker is given. See [CueWrap].
     */
    public val wrap: CueWrap = CueWrap.Balanced,
    /**
     * Which cue sits at the bottom when several show at once. See [CueStacking].
     *
     * A script-wide property carried on every cue, the same way [authoredHeight] is. When cues
     * on screen together disagree, the FIRST stacking cue decides for all of them.
     */
    public val stacking: CueStacking = CueStacking.FirstAtBottom,
    /**
     * Linear fade lengths from an ASS `\fad` tag, in microseconds from the cue's edges.
     * Renderers that cannot animate ignore them; the cue still shows and hides on time.
     */
    public val fadeInMicros: Long = 0,
    public val fadeOutMicros: Long = 0,
    /**
     * The colour matrix an ASS script's `YCbCr Matrix` header names, which the player matches the
     * cue's colours to the video through (#499). The engine converts the colours of the cues it
     * publishes, so a cue arriving at a rasterizer is already matched. Null for every other format,
     * which names none.
     */
    public val scriptColorMatrix: ScriptColorMatrix? = null,
    /**
     * The box this cue flows in, as a TTML region places a paragraph (#492), or null for a cue that
     * is placed by [alignment], the margins and an authored position, as every other format's is.
     *
     * With a region, the cue's lines break at the width inside the region's padding and are aligned
     * there by the horizontal part of [alignment]; its vertical part, the margins, [positionX] and
     * [positionY] mean nothing. The cues on screen that share a region stack in [regionOrder] as one
     * block, which the region places, and none of them stands in the implicit bottom stack or moves
     * with the viewer's subtitle position. docs/subtitle-regions.md has the whole rule.
     */
    public val region: CueRegion? = null,
    /** This cue's place among the paragraphs of its [region], in document order. */
    public val regionOrder: Int = 0,
    /**
     * The row of text that a WebVTT `line:` number names, or null. 0 is the first row, counted down
     * from the top margin, and -1 is the last, counted up from the bottom one. The rasterizer
     * measures a row from the size of the cue's text. [positionY] wins over it.
     */
    public val lineNumber: Int? = null,
    /**
     * How much of this cue has moved up into its [region], from 0, still under the edge, to 1, there. The
     * player sets it below 1 for a moment when a line comes to a [CueRegion.scrollsUp] region that has
     * lines already (#1641).
     */
    public val regionRise: Float = 1f,
) {
    /** The constructor from before [lineNumber], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        alignment: CueAlignment = CueAlignment.BottomCenter,
        marginLeft: Float = 0.05f,
        marginRight: Float = 0.05f,
        marginVertical: Float = 0.05f,
        positionX: Float? = null,
        positionY: Float? = null,
        authoredHeight: Int? = null,
        wrap: CueWrap = CueWrap.Balanced,
        stacking: CueStacking = CueStacking.FirstAtBottom,
        fadeInMicros: Long = 0,
        fadeOutMicros: Long = 0,
        scriptColorMatrix: ScriptColorMatrix? = null,
        region: CueRegion? = null,
        regionOrder: Int = 0,
    ) : this(
        alignment, marginLeft, marginRight, marginVertical, positionX, positionY, authoredHeight,
        wrap, stacking, fadeInMicros, fadeOutMicros, scriptColorMatrix, region, regionOrder,
        lineNumber = null,
        regionRise = 1f,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CueLayout) return false
        return alignment == other.alignment &&
            marginLeft.compareTo(other.marginLeft) == 0 &&
            marginRight.compareTo(other.marginRight) == 0 &&
            marginVertical.compareTo(other.marginVertical) == 0 &&
            positionX == other.positionX &&
            positionY == other.positionY &&
            authoredHeight == other.authoredHeight &&
            wrap == other.wrap &&
            stacking == other.stacking &&
            fadeInMicros == other.fadeInMicros &&
            fadeOutMicros == other.fadeOutMicros &&
            scriptColorMatrix == other.scriptColorMatrix &&
            region == other.region &&
            regionOrder == other.regionOrder &&
            lineNumber == other.lineNumber &&
            regionRise.compareTo(other.regionRise) == 0
    }

    override fun hashCode(): Int {
        var result = alignment.hashCode()
        result = 31 * result + marginLeft.hashCode()
        result = 31 * result + marginRight.hashCode()
        result = 31 * result + marginVertical.hashCode()
        result = 31 * result + positionX.hashCode()
        result = 31 * result + positionY.hashCode()
        result = 31 * result + authoredHeight.hashCode()
        result = 31 * result + wrap.hashCode()
        result = 31 * result + stacking.hashCode()
        result = 31 * result + fadeInMicros.hashCode()
        result = 31 * result + fadeOutMicros.hashCode()
        result = 31 * result + scriptColorMatrix.hashCode()
        result = 31 * result + region.hashCode()
        result = 31 * result + regionOrder.hashCode()
        result = 31 * result + lineNumber.hashCode()
        result = 31 * result + regionRise.hashCode()
        return result
    }

    override fun toString(): String =
        "CueLayout(alignment=$alignment, marginLeft=$marginLeft, marginRight=$marginRight, " +
            "marginVertical=$marginVertical, positionX=$positionX, positionY=$positionY, " +
            "authoredHeight=$authoredHeight, wrap=$wrap, stacking=$stacking, " +
            "fadeInMicros=$fadeInMicros, fadeOutMicros=$fadeOutMicros, " +
            "scriptColorMatrix=$scriptColorMatrix, region=$region, regionOrder=$regionOrder, " +
            "lineNumber=$lineNumber, regionRise=$regionRise)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        alignment: CueAlignment = this.alignment,
        marginLeft: Float = this.marginLeft,
        marginRight: Float = this.marginRight,
        marginVertical: Float = this.marginVertical,
        positionX: Float? = this.positionX,
        positionY: Float? = this.positionY,
        authoredHeight: Int? = this.authoredHeight,
        wrap: CueWrap = this.wrap,
        stacking: CueStacking = this.stacking,
        fadeInMicros: Long = this.fadeInMicros,
        fadeOutMicros: Long = this.fadeOutMicros,
        scriptColorMatrix: ScriptColorMatrix? = this.scriptColorMatrix,
        region: CueRegion? = this.region,
        regionOrder: Int = this.regionOrder,
        lineNumber: Int? = this.lineNumber,
        regionRise: Float = this.regionRise,
    ): CueLayout = CueLayout(
        alignment = alignment,
        marginLeft = marginLeft,
        marginRight = marginRight,
        marginVertical = marginVertical,
        positionX = positionX,
        positionY = positionY,
        authoredHeight = authoredHeight,
        wrap = wrap,
        stacking = stacking,
        fadeInMicros = fadeInMicros,
        fadeOutMicros = fadeOutMicros,
        scriptColorMatrix = scriptColorMatrix,
        region = region,
        regionOrder = regionOrder,
        lineNumber = lineNumber,
        regionRise = regionRise,
    )

    /** The copy from before [lineNumber], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        alignment: CueAlignment = this.alignment,
        marginLeft: Float = this.marginLeft,
        marginRight: Float = this.marginRight,
        marginVertical: Float = this.marginVertical,
        positionX: Float? = this.positionX,
        positionY: Float? = this.positionY,
        authoredHeight: Int? = this.authoredHeight,
        wrap: CueWrap = this.wrap,
        stacking: CueStacking = this.stacking,
        fadeInMicros: Long = this.fadeInMicros,
        fadeOutMicros: Long = this.fadeOutMicros,
        scriptColorMatrix: ScriptColorMatrix? = this.scriptColorMatrix,
        region: CueRegion? = this.region,
        regionOrder: Int = this.regionOrder,
    ): CueLayout = CueLayout(
        alignment, marginLeft, marginRight, marginVertical, positionX, positionY, authoredHeight,
        wrap, stacking, fadeInMicros, fadeOutMicros, scriptColorMatrix, region, regionOrder,
        lineNumber = this.lineNumber,
        regionRise = this.regionRise,
    )
}

/**
 * A box on the screen that cues flow in, as a TTML region is (#492). A value: two cues are in the
 * same region when their regions are equal, and [id] keeps two regions with the same box apart.
 *
 * [left], [top], [width] and [height] are fractions of the area subtitles lay out in, the output
 * less the safe area, as an authored position is.
 */
public class CueRegion(
    /** The region's name in its document. */
    public val id: String,
    public val left: Float,
    public val top: Float,
    public val width: Float,
    public val height: Float,
    /** Space inside the edges: [CueInsets.left] and [CueInsets.right] as fractions of [width], the others of [height]. */
    public val padding: CueInsets = CueInsets.None,
    /** Where the block of cues sits between the padded top and bottom. */
    public val displayAlign: CueDisplayAlign = CueDisplayAlign.Before,
    /** ARGB with a straight alpha, drawn under the region's text. Fully transparent draws nothing. */
    public val backgroundColor: Int = 0x00000000,
    /** When [backgroundColor] shows. */
    public val showBackground: CueShowBackground = CueShowBackground.Always,
    /** Whether what flows past the region's edges is cut off, TTML's `overflow="hidden"`, its default. */
    public val clip: Boolean = true,
    /**
     * The height in rows of text, as a WebVTT region has it, or 0 for a region that is [height] high. The
     * region then grows and shrinks with the text, around the place that [anchorY] names (#1641).
     */
    public val lines: Int = 0,
    /** The part of the height, from the top, that stays where it is when [lines] make the region higher or lower. */
    public val anchorY: Float = 0f,
    /** Whether a new line pushes the ones before it up, WebVTT's `scroll:up`. */
    public val scrollsUp: Boolean = false,
) {
    /** The constructor from before [lines], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        id: String,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        padding: CueInsets = CueInsets.None,
        displayAlign: CueDisplayAlign = CueDisplayAlign.Before,
        backgroundColor: Int = 0x00000000,
        showBackground: CueShowBackground = CueShowBackground.Always,
        clip: Boolean = true,
    ) : this(id, left, top, width, height, padding, displayAlign, backgroundColor, showBackground, clip, lines = 0)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CueRegion) return false
        return id == other.id &&
            left.compareTo(other.left) == 0 &&
            top.compareTo(other.top) == 0 &&
            width.compareTo(other.width) == 0 &&
            height.compareTo(other.height) == 0 &&
            padding == other.padding &&
            displayAlign == other.displayAlign &&
            backgroundColor == other.backgroundColor &&
            showBackground == other.showBackground &&
            clip == other.clip &&
            lines == other.lines &&
            anchorY.compareTo(other.anchorY) == 0 &&
            scrollsUp == other.scrollsUp
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + left.hashCode()
        result = 31 * result + top.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + padding.hashCode()
        result = 31 * result + displayAlign.hashCode()
        result = 31 * result + backgroundColor.hashCode()
        result = 31 * result + showBackground.hashCode()
        result = 31 * result + clip.hashCode()
        result = 31 * result + lines
        result = 31 * result + anchorY.hashCode()
        result = 31 * result + scrollsUp.hashCode()
        return result
    }

    override fun toString(): String =
        "CueRegion(id=$id, left=$left, top=$top, width=$width, height=$height, padding=$padding, " +
            "displayAlign=$displayAlign, backgroundColor=$backgroundColor, " +
            "showBackground=$showBackground, clip=$clip, lines=$lines, anchorY=$anchorY, scrollsUp=$scrollsUp)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        left: Float = this.left,
        top: Float = this.top,
        width: Float = this.width,
        height: Float = this.height,
        padding: CueInsets = this.padding,
        displayAlign: CueDisplayAlign = this.displayAlign,
        backgroundColor: Int = this.backgroundColor,
        showBackground: CueShowBackground = this.showBackground,
        clip: Boolean = this.clip,
        lines: Int = this.lines,
        anchorY: Float = this.anchorY,
        scrollsUp: Boolean = this.scrollsUp,
    ): CueRegion = CueRegion(
        id = id,
        left = left,
        top = top,
        width = width,
        height = height,
        padding = padding,
        displayAlign = displayAlign,
        backgroundColor = backgroundColor,
        showBackground = showBackground,
        clip = clip,
        lines = lines,
        anchorY = anchorY,
        scrollsUp = scrollsUp,
    )

    /** The copy from before [lines], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        id: String = this.id,
        left: Float = this.left,
        top: Float = this.top,
        width: Float = this.width,
        height: Float = this.height,
        padding: CueInsets = this.padding,
        displayAlign: CueDisplayAlign = this.displayAlign,
        backgroundColor: Int = this.backgroundColor,
        showBackground: CueShowBackground = this.showBackground,
        clip: Boolean = this.clip,
    ): CueRegion = CueRegion(id, left, top, width, height, padding, displayAlign, backgroundColor, showBackground, clip, lines, anchorY, scrollsUp)
}

/** Four insets, each a fraction of the dimension it runs along. */
public data class CueInsets(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    public companion object {
        /** No inset on any side. */
        public val None: CueInsets = CueInsets()
    }
}

/** Where a region's block of cues sits between its padded top and bottom. */
public enum class CueDisplayAlign {
    /** At the top. */
    Before,

    /** In the middle. */
    Center,

    /** At the bottom. */
    After,
}

/** When a region's background shows. */
public enum class CueShowBackground {
    /**
     * Whenever a cue of the region is on screen, one with no text included: a TTML reader gives a
     * region's active time a cue of its own with no text, so the background shows alone then.
     */
    Always,

    /** Only while a cue of the region shows text. */
    WhenActive,
}

/**
 * The value of an ASS script's `YCbCr Matrix` header (#499): the matrix and range its colours went
 * through on the way into the video they were picked from, as libass reads it. `Tv` is studio range,
 * 16 to 235, and `Pc` full range, 0 to 255. See [SubtitleConfig.assColorMatching][io.github.yuroyami.kiteplayer.SubtitleConfig.assColorMatching].
 */
public enum class ScriptColorMatrix {
    /** No header, as in a script from before it existed, which VSFilter drew through BT.601 at studio range. */
    Default,

    /** A header whose value cannot be read, which converts nothing. */
    Unknown,

    /** `None`: the colours are meant as they stand, and nothing converts them. */
    None,

    /** `TV.601`. */
    Bt601Tv,

    /** `PC.601`. */
    Bt601Pc,

    /** `TV.709`. */
    Bt709Tv,

    /** `PC.709`. */
    Bt709Pc,

    /** `TV.240M`. */
    Smpte240mTv,

    /** `PC.240M`. */
    Smpte240mPc,

    /** `TV.FCC`. */
    FccTv,

    /** `PC.FCC`. */
    FccPc,
}

/**
 * The order cues pile up in when more than one is on screen.
 *
 * This only touches the implicit bottom stack. A cue the author PLACED with `\pos` sits where
 * it was placed and neither takes part in nor moves with the pile.
 */
public enum class CueStacking {
    /**
     * The cue that came FIRST keeps the bottom and later ones pile above it. ASS
     * `Collisions: Normal`, and what every plain SRT or WebVTT file gets.
     */
    FirstAtBottom,

    /**
     * The cue that came LAST takes the bottom and pushes the earlier ones up, so a block of
     * overlapping cues reads top down. ASS `Collisions: Reverse`.
     */
    LastAtBottom,
}

public enum class CueAlignment {
    BottomLeft, BottomCenter, BottomRight,
    MiddleLeft, MiddleCenter, MiddleRight,
    TopLeft, TopCenter, TopRight,
}

public enum class CueWrap {
    /**
     * Break at the safe width, greedily.
     *
     * Every line is filled before the next one starts, so a cue that spills by one word reads as
     * a full line and a lonely word under it.
     */
    None,

    /**
     * Break at the narrowest width that still uses the same number of lines, so they come out
     * near-equal. The default, and what viewers expect.
     */
    Balanced,

    /**
     * Never break automatically. Only the author's own line breaks apply.
     *
     * A cue wider than the picture is drawn centred and clipped at both edges rather than
     * shrunk: not breaking is what was asked for.
     */
    Never,
}

/** A pre-rendered subtitle image, positioned in the video's own coordinate space. */
public class BitmapRegion(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    /** The size the coordinates above are relative to. */
    public val canvasWidth: Int,
    public val canvasHeight: Int,
    public val bitmap: RgbaBitmap,
    /**
     * True when the stream marks this picture as forced: a caption for a line in another language
     * or a sign the viewer must read, which a disc player shows even with subtitles off (#513).
     * Blu-ray (PGS) and DVD tracks can mix forced pictures with the ordinary ones in one track.
     * [io.github.yuroyami.kiteplayer.SubtitleConfig.forcedPicturesOnly] draws only these.
     */
    public val forced: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BitmapRegion) return false
        return x == other.x &&
            y == other.y &&
            width == other.width &&
            height == other.height &&
            canvasWidth == other.canvasWidth &&
            canvasHeight == other.canvasHeight &&
            bitmap == other.bitmap &&
            forced == other.forced
    }

    override fun hashCode(): Int {
        var result = x.hashCode()
        result = 31 * result + y.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + canvasWidth.hashCode()
        result = 31 * result + canvasHeight.hashCode()
        result = 31 * result + bitmap.hashCode()
        result = 31 * result + forced.hashCode()
        return result
    }

    override fun toString(): String =
        "BitmapRegion(x=$x, y=$y, width=$width, height=$height, canvasWidth=$canvasWidth, " +
            "canvasHeight=$canvasHeight, bitmap=$bitmap, forced=$forced)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        x: Int = this.x,
        y: Int = this.y,
        width: Int = this.width,
        height: Int = this.height,
        canvasWidth: Int = this.canvasWidth,
        canvasHeight: Int = this.canvasHeight,
        bitmap: RgbaBitmap = this.bitmap,
        forced: Boolean = this.forced,
    ): BitmapRegion = BitmapRegion(
        x = x,
        y = y,
        width = width,
        height = height,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        bitmap = bitmap,
        forced = forced,
    )
}

/**
 * PREMULTIPLIED RGBA8888, row major, no padding.
 *
 * Premultiplied is what the platform rasterizers produce and what the renderers upload without a
 * conversion, so do not multiply these pixels by their alpha again: white text at half opacity would
 * turn grey. A producer that computes straight colour premultiplies once, when it makes the bitmap.
 *
 * A bitmap of one colour can hold a [coverage] in place of its pixels (#1378).
 */
@OptIn(KitePlayerInternalApi::class)
public class RgbaBitmap internal constructor(
    public val width: Int,
    public val height: Int,
    built: ByteArray?,
    /**
     * Where the pixels come from when they live outside the Kotlin heap, or null when they were
     * handed over as an array. A renderer that reads the source itself, as the web renderers read
     * a JavaScript array, never builds [pixels] (#898).
     */
    @property:HiddenFromObjC
    @get:JvmSynthetic
    @property:KitePlayerInternalApi
    public val source: RgbaPixelSource?,
) {
    public constructor(width: Int, height: Int, pixels: ByteArray) : this(width, height, pixels, null)

    /** A bitmap of one colour, which takes a quarter of the memory while nothing reads its [pixels] (#1378). */
    public constructor(width: Int, height: Int, coverage: CoverageMask) :
        this(width, height, null, CoverageSource(coverage)) {
        val needed = width.toLong() * height.toLong()
        require(coverage.bytes.size >= needed) {
            "coverage needs $needed bytes for ${width}x$height, got ${coverage.bytes.size}"
        }
    }

    /**
     * The one colour of this bitmap and how much of it each pixel gets, or null for a bitmap that has
     * pixels of its own. A typesetter gives these for ASS subtitles (#1378).
     *
     * A renderer that can tint a texture of one channel uploads these bytes, a quarter of the size, and
     * draws them in [CoverageMask.color]. Any other renderer reads [pixels] and needs no change. On the
     * web, a typeset picture stays in JavaScript, and this is null.
     */
    public val coverage: CoverageMask?
        get() = (source as? CoverageSource)?.mask

    @Volatile
    private var built: ByteArray? = built

    /**
     * SHARED, not copied. A renderer reads these bytes once per frame, and copying a bitmap that
     * often to protect against a caller who mutates it is the wrong trade. Treat it as read-only:
     * writing to it changes what every other consumer of the same cue draws.
     *
     * A bitmap made from a [source] or a [coverage] builds this array on the first read and keeps it,
     * unless the source shares an array of its own.
     */
    public val pixels: ByteArray
        get() = built ?: source?.sharedPixels() ?: buildFromSource()

    init {
        require(width > 0 && height > 0) { "bitmap must have positive dimensions, got ${width}x$height" }
        // In Long: width * height * 4 wraps Int at 23170x23170, and a wrapped requirement admits
        // a short array that every consumer then reads past.
        val needed = width.toLong() * height.toLong() * 4L
        val given = built
        if (given != null) {
            require(given.size.toLong() >= needed) {
                "bitmap needs $needed bytes for ${width}x$height, got ${given.size}"
            }
        } else {
            requireNotNull(source) { "bitmap needs pixels or a source" }
            require(needed <= Int.MAX_VALUE) { "bitmap of ${width}x$height is too large for one array" }
        }
    }

    // Two readers that race may each build a copy; both hold the same bytes, and one is kept.
    private fun buildFromSource(): ByteArray {
        val array = ByteArray(width * height * 4)
        checkNotNull(source).copyInto(array, 0)
        built = array
        return array
    }
}

/**
 * One byte of coverage for each pixel, row major with no padding, and the one [color] they are drawn in
 * (#1378). This is what an ASS image is: a glyph, an outline or a drawing in a single colour.
 */
public class CoverageMask(
    /** 0 for a pixel that gets nothing of [color], 255 for one that gets all of it. Shared, not copied: treat it as read-only. */
    public val bytes: ByteArray,
    /** The colour as `0xAARRGGBB`. It is straight: its red, green and blue are not multiplied by its alpha. */
    public val color: Int,
)

@OptIn(KitePlayerInternalApi::class)
private class CoverageSource(val mask: CoverageMask) : RgbaPixelSource {
    override fun copyInto(destination: ByteArray, destinationOffset: Int) {
        val palette = coveragePalette(mask.color)
        val count = minOf(mask.bytes.size, (destination.size - destinationOffset) / RGBA_BYTES)
        for (pixel in 0 until count) {
            val from = (mask.bytes[pixel].toInt() and 0xFF) * RGBA_BYTES
            val to = destinationOffset + pixel * RGBA_BYTES
            destination[to] = palette[from]
            destination[to + 1] = palette[from + 1]
            destination[to + 2] = palette[from + 2]
            destination[to + 3] = palette[from + 3]
        }
    }
}

/**
 * The premultiplied RGBA of [color], `0xAARRGGBB` and straight, at each of the 256 coverages, back to
 * back (#1378). Every conversion of a [CoverageMask] to pixels looks up in this, so all give the same bytes.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun coveragePalette(color: Int): ByteArray {
    val opacity = color ushr 24
    val palette = ByteArray(COVERAGES * RGBA_BYTES)
    for (coverage in 0 until COVERAGES) {
        val alpha = coverage * opacity / 255
        val at = coverage * RGBA_BYTES
        palette[at] = ((color ushr 16 and 0xFF) * alpha / 255).toByte()
        palette[at + 1] = ((color ushr 8 and 0xFF) * alpha / 255).toByte()
        palette[at + 2] = ((color and 0xFF) * alpha / 255).toByte()
        palette[at + 3] = alpha.toByte()
    }
    return palette
}

private const val COVERAGES = 256
private const val RGBA_BYTES = 4

/**
 * Fills an [RgbaBitmap]'s pixels on demand, for pixels that live outside the Kotlin heap (#898).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public fun interface RgbaPixelSource {
    /** Copies all `width * height * 4` premultiplied RGBA bytes into [destination] from [destinationOffset]. */
    public fun copyInto(destination: ByteArray, destinationOffset: Int)

    /**
     * The pixels in an array that this source looks after, for a source that decides itself how long
     * they stay in memory, or null for the bitmap to build and keep one (#1094).
     */
    public fun sharedPixels(): ByteArray? = null
}

/** A bitmap whose [RgbaBitmap.pixels] are built from [source] when something first reads them (#898). */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun rgbaBitmapFromSource(width: Int, height: Int, source: RgbaPixelSource): RgbaBitmap =
    RgbaBitmap(width, height, null, source)
