package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PictureArea
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.text.AttributedString
import kotlin.math.ceil

/**
 * The desktop text raster engine: each active text cue becomes one image
 * through `java.awt`, the JVM's own text engine, so wrapping, bidi and shaping are AWT's and not
 * this project's. That is the same division of labour StaticLayout gets on Android and CoreText
 * gets on Apple. Bitmap cues pass their pixels through untouched.
 *
 * The placement arithmetic mirrors `AndroidSubtitleRasterizer` line for line, because the three
 * backends must put the same cue in the same place: margins carve the safe area, alignment picks
 * the corner or centre, an authored `\pos` is an ANCHOR oriented by the alignment, and the
 * implicit bottom stack rides the viewer's sub-position.
 *
 * The outline is drawn the way every subtitle renderer fakes it cheaply and well: the glyph
 * outline stroked in the outline colour first, then the text filled on top.
 *
 * **Alpha.** The pixels come out PREMULTIPLIED, which is what [RgbaBitmap] says and what the
 * other two rasterizers already produce. `TYPE_INT_ARGB_PRE` is the AWT image
 * that stores exactly that, and the raster is read directly rather than through `getRGB`, because
 * `getRGB` UN-premultiplies on the way out and would hand three downstream consumers straight
 * alpha they would premultiply a second time.
 */
internal class DesktopSubtitleRasterizer : SubtitleRasterizer {

    /** The emoji font of this system, or null for none. Looked for at the first emoji, because the list takes a while. */
    private val emojiFamily: String? by lazy {
        val here = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        EMOJI_FAMILIES.firstOrNull { it in here }
    }

    @Volatile
    private var faces = SubtitleFaces<Font>(emptyList()) { _, _ -> null }

    private val memory = CueMemory()

    override fun useFonts(fonts: List<SubtitleFont>) {
        faces = SubtitleFaces(fonts) { font, _ ->
            runCatching { Font.createFont(Font.TRUETYPE_FONT, font.data.inputStream()) }.getOrNull()
        }
    }

    /**
     * Draws the characters of [text] that the application's font has in it, from [start] on. AWT does
     * not look elsewhere for a character that a font named by itself lacks, so the others keep to the
     * family, where it does (#1382). The signs at [emoji] keep to the emoji font, because a joined one
     * comes apart between two fonts.
     */
    private fun useAppFont(styled: AttributedString, text: String, start: Int, style: CueStyle, sizePx: Float, emoji: List<IntRange>) {
        val entry = faces.find(style.fontFamily, style.bold, style.italic) ?: return
        val attributes = HashMap<TextAttribute, Any>()
        attributes[TextAttribute.SIZE] = sizePx
        // A file that is bold already is not made bolder.
        if (style.bold && !entry.face.bold) attributes[TextAttribute.WEIGHT] = TextAttribute.WEIGHT_BOLD
        if (style.italic && !entry.face.italic) attributes[TextAttribute.POSTURE] = TextAttribute.POSTURE_OBLIQUE
        if (style.underline) attributes[TextAttribute.UNDERLINE] = TextAttribute.UNDERLINE_ON
        if (style.strikeThrough) attributes[TextAttribute.STRIKETHROUGH] = TextAttribute.STRIKETHROUGH_ON
        val font = entry.font.deriveFont(attributes)
        fun shows(at: Int) = emoji.none { at in it } && font.canDisplay(text.codePointAt(at))
        var from = 0
        while (from < text.length) {
            val shown = shows(from)
            var end = from
            while (end < text.length && shows(end) == shown) {
                end += Character.charCount(text.codePointAt(end))
            }
            if (shown) styled.addAttribute(TextAttribute.FONT, font, start + from, start + end)
            from = end
        }
    }

    override fun rasterize(
        cues: List<SubtitleCue>,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        position: Float,
    ): List<OverlayImage> = rasterize(cues, viewportWidth, viewportHeight, fontScale, position, picture = null)

    override fun rasterize(
        cues: List<SubtitleCue>,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        position: Float,
        picture: PictureArea?,
    ): List<OverlayImage> = memory.rasterize(
        cues, viewportWidth, viewportHeight, fontScale, position, picture, fonts = faces,
    ) { cue, stackedBottom, budget ->
        rasterizeText(cue, viewportWidth, viewportHeight, fontScale, stackedBottom, position, budget)
    }

    private fun rasterizeText(
        cue: SubtitleCue.Text,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        stackedBottom: Int,
        position: Float,
        budget: OverlayPixels,
    ): OverlayImage? {
        val whole = cue.spans.joinToString("") { it.text }
        if (whole.isEmpty()) return null
        val layoutSpec = cue.layout
        val firstStyle = cue.spans.first().style
        val metrics = CueMetrics(layoutSpec, viewportWidth, viewportHeight, fontScale)
        val safeWidth = cueSafeWidth(layoutSpec, viewportWidth)
        if (safeWidth <= 0) return null

        val styled = AttributedString(whole)
        val runs = mutableListOf<StyleRun>()
        var cursor = 0
        for (span in cue.spans) {
            if (span.text.isEmpty()) continue
            val start = cursor
            cursor += span.text.length
            val style = span.style
            runs += StyleRun(start, cursor, style)
            styled.addAttribute(TextAttribute.FAMILY, style.fontFamily ?: Font.SANS_SERIF, start, cursor)
            styled.addAttribute(TextAttribute.SIZE, metrics.fontSize(style), start, cursor)
            styled.addAttribute(TextAttribute.FOREGROUND, Color(style.primaryColor, true), start, cursor)
            if (style.bold) styled.addAttribute(TextAttribute.WEIGHT, TextAttribute.WEIGHT_BOLD, start, cursor)
            if (style.italic) styled.addAttribute(TextAttribute.POSTURE, TextAttribute.POSTURE_OBLIQUE, start, cursor)
            if (style.underline) styled.addAttribute(TextAttribute.UNDERLINE, TextAttribute.UNDERLINE_ON, start, cursor)
            if (style.strikeThrough) styled.addAttribute(TextAttribute.STRIKETHROUGH, TextAttribute.STRIKETHROUGH_ON, start, cursor)
            val emoji = emojiRuns(span.text).takeIf { it.isNotEmpty() && emojiFamily != null }.orEmpty()
            for (run in emoji) styled.addAttribute(TextAttribute.FAMILY, emojiFamily, start + run.first, start + run.last + 1)
            useAppFont(styled, span.text, start, style, metrics.fontSize(style), emoji)
        }

        // The cue's own wrap mode decides the width AWT breaks at; see wrapWidthFor.
        val wrapWidth = wrapWidthFor(layoutSpec.wrap, safeWidth) { breakInto(styled, whole, it).size }
        val laidOut = breakInto(styled, whole, wrapWidth)
        if (laidOut.isEmpty()) return null

        // The bitmap is never taller than the viewport: the lines that fit are drawn from the top,
        // as CoreText does on Apple, and the rest would be pixels nobody can see.
        var height = 0
        var widest = 0f
        var shown = 0
        for ((line, _, _) in laidOut) {
            val lineHeight = ceil((line.ascent + line.descent + line.leading).toDouble()).toInt()
            if (shown > 0 && height + lineHeight > viewportHeight) break
            height += lineHeight
            shown++
            if (line.advance > widest) widest = line.advance
        }
        val lines = if (shown < laidOut.size) laidOut.subList(0, shown) else laidOut
        height = height.coerceIn(1, viewportHeight)

        // A POSITIONED cue's bitmap is its text extent, not the whole safe width:
        // the lines still break at their own width so they read identically, but the bitmap hugs
        // the glyphs and the placement anchors that extent on the authored point. An unpositioned
        // cue keeps the full-width bitmap, whose internal alignment IS its horizontal placement.
        val positioned = layoutSpec.positionX != null || layoutSpec.positionY != null
        val textWidth = ceil(widest.toDouble()).toInt()
        // An unwrapped cue may be wider than the safe area, and the viewport is where that stops:
        // a bitmap grown past the screen is pixels nobody can see, and a centred line wider than
        // its box hangs off both ends evenly, which is what an overlong unbroken cue looks like.
        val width = if (positioned) {
            textWidth.coerceIn(1, metrics.widthLimit(safeWidth))
        } else {
            textWidth.coerceIn(safeWidth, maxOf(safeWidth, viewportWidth))
        }

        // The shadow lands outside the text box, so the bitmap grows for it and the placement
        // below subtracts the origin back off. See CueShadow.
        val shadow = metrics.shadow(firstStyle)

        // The viewer's box: drawn under everything, padded past the glyphs, and the bitmap
        // grows by the padding on every side so the box is never clipped. Transparent draws
        // nothing and costs nothing, which is every cue no override touched.
        val boxPad = metrics.boxPad(firstStyle)
        // The outline reaches past the text at both ends, inside the padding when there is a box.
        val side = maxOf(boxPad, metrics.sideRoom(cue.spans))
        val imageWidth = width + shadow.pad + 2 * side
        val imageHeight = height + shadow.pad + 2 * boxPad
        if (!budget.take(imageWidth, imageHeight)) return null

        // ARGB_PRE, read straight out of the raster: this is the whole alpha contract.
        val image = BufferedImage(imageWidth, imageHeight, BufferedImage.TYPE_INT_ARGB_PRE)
        val g = image.createGraphics()
        try {
            applyHints(g)
            val left = (shadow.origin + side).toFloat()
            val top = (shadow.origin + boxPad).toFloat()
            if (boxPad > 0) {
                drawBoxes(
                    g, lines, width, layoutSpec.alignment,
                    left, top, boxPad.toFloat(),
                    Color(firstStyle.backgroundColor, true),
                )
            }
            if (shadow.draws) {
                drawLines(
                    g, lines, runs, width, layoutSpec.alignment, left + shadow.offset, top + shadow.offset,
                    metrics::outline, Color(firstStyle.shadowColor, true),
                )
            }
            drawLines(g, lines, runs, width, layoutSpec.alignment, left, top, metrics::outline, silhouette = null)
        } finally {
            g.dispose()
        }

        // Shared by every rasterizer, so a cue lands in the same place on every platform.
        val origin = cueOrigin(layoutSpec, viewportWidth, viewportHeight, width, height, position, stackedBottom, metrics.rowHeight(firstStyle))
        // Placement above measured the TEXT box; the extra pixels of the shadow, box and outline hang
        // off it, so the words do not move when either is switched on.
        return OverlayImage(
            x = origin.x - shadow.origin - side,
            y = origin.y - shadow.origin - boxPad,
            bitmap = RgbaBitmap(image.width, image.height, premultipliedRgba(image)),
        )
    }

    /**
     * The viewer's box, one padded rectangle per line, unioned before the fill so a translucent
     * box does not double-blend where the paddings of two lines overlap.
     */
    private fun drawBoxes(
        g: Graphics2D,
        lines: List<Line>,
        boxWidth: Int,
        alignment: CueAlignment,
        dx: Float,
        dy: Float,
        pad: Float,
        color: Color,
    ) {
        val area = java.awt.geom.Area()
        var baseline = dy
        for (line in lines) {
            baseline += line.layout.ascent
            val x = alignedX(line.layout.advance, boxWidth, alignment) + dx
            area.add(
                java.awt.geom.Area(
                    Rectangle2D.Double(
                        (x - pad).toDouble(),
                        (baseline - line.layout.ascent - pad).toDouble(),
                        (line.layout.advance + 2 * pad).toDouble(),
                        (line.layout.ascent + line.layout.descent + 2 * pad).toDouble(),
                    ),
                ),
            )
            baseline += line.layout.descent + line.layout.leading
        }
        g.color = color
        g.fill(area)
    }

    /** One span's character range and the style it carries, in the joined cue text. */
    private data class StyleRun(val start: Int, val end: Int, val style: CueStyle)

    /** One broken line and where it sits in that same text, so a span can be found inside it. */
    private data class Line(val layout: TextLayout, val start: Int, val end: Int)

    /**
     * Draws the laid-out lines once, at [dx]/[dy] inside the bitmap.
     *
     * [silhouette] is the shadow pass: the same glyphs and the same strokes, but flat in one
     * colour so the copy reads as a shadow rather than as a second, offset subtitle. Null draws
     * the real text: stroke in the outline colour, then the spans' own colours over it, which is
     * the cheap universal legibility trick.
     *
     * The stroke is per SPAN. AWT has no per-run stroke attribute, so each run's stroke is drawn
     * from the whole line's outline under a clip cut to that run's own columns. A line with one
     * run skips the clip entirely, which is nearly every line.
     */
    private fun drawLines(
        g: Graphics2D,
        lines: List<Line>,
        runs: List<StyleRun>,
        boxWidth: Int,
        alignment: CueAlignment,
        dx: Float,
        dy: Float,
        strokeOf: (CueStyle) -> Float,
        silhouette: Color?,
    ) {
        var baseline = dy
        for (line in lines) {
            baseline += line.layout.ascent
            val x = alignedX(line.layout.advance, boxWidth, alignment) + dx
            val shape = line.layout.getOutline(
                AffineTransform.getTranslateInstance(x.toDouble(), baseline.toDouble()),
            )
            val onLine = runs.filter { it.start < line.end && it.end > line.start }
            for (run in onLine) {
                val stroke = strokeOf(run.style)
                if (stroke <= 0f) continue
                val saved = g.clip
                if (onLine.size > 1) g.clip(runClip(line, run, x, baseline, stroke))
                g.color = silhouette ?: Color(run.style.outlineColor, true)
                g.stroke = BasicStroke(stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g.draw(shape)
                g.clip = saved
            }
            if (silhouette != null) {
                g.color = silhouette
                g.fill(shape)
            } else {
                line.layout.draw(g, x, baseline)
            }
            baseline += line.layout.descent + line.layout.leading
        }
    }

    /**
     * The columns one span occupies on one line, tall enough that its stroke is not shaved off.
     *
     * Only the OUTER edges of the line grow sideways: between two spans the cut is exact, so
     * neither one's stroke is painted twice over the other's.
     */
    private fun runClip(line: Line, run: StyleRun, x: Float, baseline: Float, stroke: Float): Rectangle2D {
        val from = maxOf(run.start, line.start) - line.start
        val to = minOf(run.end, line.end) - line.start
        val span = line.layout.getLogicalHighlightShape(from, to).bounds2D
        val left = if (from == 0) stroke else 0f
        val right = if (to >= line.end - line.start) stroke else 0f
        return Rectangle2D.Double(
            x + span.minX - left,
            (baseline - line.layout.ascent - stroke).toDouble(),
            span.width + left + right,
            (line.layout.ascent + line.layout.descent + 2 * stroke).toDouble(),
        )
    }

    /**
     * AWT's own line breaker at [width], one measurer run per authored paragraph so an explicit
     * newline breaks exactly where the author put it and everything else breaks at the width.
     *
     * Each paragraph's end is found once, not once per line: a search per line reads the rest of
     * a long paragraph again for every line it breaks into.
     */
    private fun breakInto(styled: AttributedString, whole: String, width: Int): List<Line> {
        val lines = mutableListOf<Line>()
        val measurer = LineBreakMeasurer(styled.iterator, RENDER_CONTEXT)
        var limit = 0
        while (measurer.position < whole.length) {
            val start = measurer.position
            if (start >= limit) {
                val newline = whole.indexOf('\n', start)
                limit = if (newline < 0) whole.length else newline + 1
            }
            val layout = measurer.nextLayout(width.toFloat(), limit, false) ?: break
            // Without requireNextWord the measurer always moves; a stall would otherwise loop for ever.
            if (measurer.position <= start) break
            lines += Line(layout, start, measurer.position)
        }
        return lines
    }

    /** Where one laid-out line starts inside a [boxWidth]-wide bitmap. */
    private fun alignedX(lineWidth: Float, boxWidth: Int, alignment: CueAlignment): Float =
        when (alignment) {
            CueAlignment.BottomLeft, CueAlignment.MiddleLeft, CueAlignment.TopLeft -> 0f
            CueAlignment.BottomRight, CueAlignment.MiddleRight, CueAlignment.TopRight -> boxWidth - lineWidth
            else -> (boxWidth - lineWidth) / 2f
        }

    /**
     * The raster's own premultiplied ARGB ints, repacked to the RGBA byte order every consumer
     * reads. `getRGB` is deliberately not used: it un-premultiplies.
     */
    private fun premultipliedRgba(image: BufferedImage): ByteArray {
        val argb = (image.raster.dataBuffer as DataBufferInt).data
        val out = ByteArray(argb.size * 4)
        for (i in argb.indices) {
            val pixel = argb[i]
            val at = i * 4
            out[at] = (pixel ushr 16).toByte()
            out[at + 1] = (pixel ushr 8).toByte()
            out[at + 2] = pixel.toByte()
            out[at + 3] = (pixel ushr 24).toByte()
        }
        return out
    }


    private companion object {
        private fun applyHints(g: Graphics2D) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        }

        /** Measuring and drawing must agree, so the measurer gets the drawing hints. */
        private val RENDER_CONTEXT = FontRenderContext(null, true, true)
    }
}

private val EMOJI_FAMILIES = listOf("Apple Color Emoji", "Segoe UI Emoji", "Noto Color Emoji")

/**
 * Where the emoji of [text] stand, joined ones as one run. Java looks for a font one character at a time,
 * so a family came out as three faces and a red heart as the white one of a text font (#1867).
 */
internal fun emojiRuns(text: String): List<IntRange> {
    val runs = ArrayList<IntRange>()
    var at = 0
    while (at < text.length) {
        val end = emojiEnd(text, at)
        if (end == at) {
            at += Character.charCount(text.codePointAt(at))
            continue
        }
        val last = runs.lastOrNull()
        if (last != null && last.last + 1 == at) runs[runs.lastIndex] = last.first until end else runs += at until end
        at = end
    }
    return runs
}

/** The end of the one emoji at [start], or [start] when none is there. */
private fun emojiEnd(text: String, start: Int): Int {
    fun codeAt(index: Int): Int = if (index < text.length) text.codePointAt(index) else -1
    var at = start
    while (true) {
        val base = codeAt(at)
        if (base < 0) return at
        val after = at + Character.charCount(base)
        val next = codeAt(after)
        // A character that is text by itself is an emoji with the colour mark, and no emoji with the text mark.
        if (next == TEXT_MARK || base !in PICTOGRAPHS && next != COLOUR_MARK) return at
        at = after
        while (codeAt(at).let { it == COLOUR_MARK || it == KEYCAP || it in SKIN_TONES || it in TAGS }) at += Character.charCount(codeAt(at))
        if (codeAt(at) in FLAG_LETTERS && base in FLAG_LETTERS) at += Character.charCount(codeAt(at))
        // A joiner makes one sign with the emoji after it, which can lack the colour mark.
        if (codeAt(at) != JOINER) return at
        val joined = codeAt(at + 1)
        if (joined < 0 || joined !in PICTOGRAPHS && joined !in SYMBOLS) return at
        if (joined in SYMBOLS && codeAt(at + 2) != COLOUR_MARK) return at + 2
        at++
    }
}

private const val COLOUR_MARK = 0xFE0F
private const val TEXT_MARK = 0xFE0E
private const val JOINER = 0x200D
private const val KEYCAP = 0x20E3
private val PICTOGRAPHS = 0x1F000..0x1FAFF
private val SYMBOLS = 0x2190..0x2BFF
private val SKIN_TONES = 0x1F3FB..0x1F3FF
private val FLAG_LETTERS = 0x1F1E6..0x1F1FF
private val TAGS = 0xE0020..0xE007F
