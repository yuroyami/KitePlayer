package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.CueWrap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import kotlin.math.ceil

/**
 * The sizes of one cue in a [viewportWidth] by [viewportHeight] area, in pixels. Every built-in
 * rasterizer reads them here, so the text, its outline, its shadow and its box grow together and
 * a cue looks the same at every size and on every platform (#1492).
 */
internal class CueMetrics(
    private val layout: CueLayout,
    private val viewportWidth: Int,
    viewportHeight: Int,
    private val fontScale: Float,
) {
    private val referenceHeight = cueReferenceHeight(viewportWidth, viewportHeight)

    fun fontSize(style: CueStyle): Float = cueFontSizePx(style, layout, referenceHeight, fontScale)

    fun outline(style: CueStyle): Float = cueOutlinePx(style, scale(style), fontSize(style))

    fun shadow(style: CueStyle): CueShadow = cueShadow(style, scale(style))

    fun boxPad(style: CueStyle): Int = cueBoxPadPx(style, scale(style))

    /** The height of one row of text, which a WebVTT line number counts (#1488). */
    fun rowHeight(style: CueStyle): Float = fontSize(style) * ROW_HEIGHT

    /**
     * The room to leave at the left and the right of the text: half of the widest outline stands
     * outside the letters, and a slanted letter leans out of its own width (#1354). A letter larger
     * than the area must not grow its image without end.
     */
    fun sideRoom(spans: List<StyledSpan>): Int = spans.maxOfOrNull { span ->
        val slant = if (span.style.italic) fontSize(span.style) * SLANT else 0f
        ceil(outline(span.style) / 2f + slant).toInt().coerceAtMost(MAX_SIDE_ROOM)
    } ?: 0

    /**
     * The widest that the text of a positioned cue may be. A cue that never wraps may pass its
     * margins, and stops at the area (#1354).
     */
    fun widthLimit(safeWidth: Int): Int = if (layout.wrap == CueWrap.Never) maxOf(safeWidth, viewportWidth) else safeWidth

    /**
     * What one authored pixel of [style] is here. A style with no size of its own was drawn for a
     * [DEFAULT_LINES] high picture, so its outline and shadow are a part of its text size. A size
     * with no authoring resolution is in the area's own pixels.
     */
    private fun scale(style: CueStyle): Float = when {
        (layout.authoredHeight ?: 0) > 0 -> referenceHeight.toFloat() / layout.authoredHeight!! * fontScale
        style.fontSizePx == null -> fontSize(style) / (DEFAULT_LINES / 20f)
        else -> fontScale
    }

    private companion object {
        const val DEFAULT_LINES = 1080f
        const val ROW_HEIGHT = 1.2f
        const val SLANT = 0.2f
        const val MAX_SIDE_ROOM = 64
    }
}

/**
 * The height that text is sized against: the height of the area, or of a 16:9 picture as wide as
 * the area when that is less. In a tall output, a twentieth of the whole height is a letter far too
 * large for a line of that width (#1490).
 */
internal fun cueReferenceHeight(viewportWidth: Int, viewportHeight: Int): Int =
    minOf(viewportHeight.toLong(), (viewportWidth.toLong() * 9 + 15) / 16).toInt().coerceAtLeast(1)
