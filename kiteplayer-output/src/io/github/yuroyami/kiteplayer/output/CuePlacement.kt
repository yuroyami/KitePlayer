package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout

/** The top-left corner of a cue's text box, in viewport pixels. */
internal class CueOrigin(val x: Int, val y: Int)

/**
 * Where a cue's text box goes. Every built-in rasterizer places through this, so a cue lands in the
 * same place on every platform.
 *
 * An authored position is the anchor point that the alignment names: an ASS `\pos` with `\an2`
 * puts the bottom centre of the text on the point, not its top-left corner. Without a position,
 * the alignment picks a margin, and the bottom row stacks upward from the viewer's sub-position.
 * A positioned box is kept inside the viewport.
 *
 * [width] and [height] are the text box, without the pixels that a shadow or a background box adds.
 * [position] is the viewer's sub-position, where 1 is the bottom edge. [stackedBottom] is how far
 * the cues already stacked below this one reach. [rowHeight] is the height of a row of text, which a
 * [CueLayout.lineNumber] counts from the top margin or, below zero, from the bottom one (#1488).
 */
internal fun cueOrigin(
    layout: CueLayout,
    viewportWidth: Int,
    viewportHeight: Int,
    width: Int,
    height: Int,
    position: Float,
    stackedBottom: Int,
    rowHeight: Float = 0f,
): CueOrigin {
    val marginLeftPx = (viewportWidth * layout.marginLeft).toInt()
    val marginRightPx = (viewportWidth * layout.marginRight).toInt()
    val marginYPx = (viewportHeight * layout.marginVertical).toInt()
    val x = layout.positionX?.let { fraction ->
        val anchor = (fraction * viewportWidth).toInt()
        when (layout.alignment) {
            CueAlignment.BottomLeft, CueAlignment.MiddleLeft, CueAlignment.TopLeft -> anchor
            CueAlignment.BottomRight, CueAlignment.MiddleRight, CueAlignment.TopRight -> anchor - width
            else -> anchor - width / 2
        }
    } ?: when (layout.alignment) {
        CueAlignment.BottomLeft, CueAlignment.MiddleLeft, CueAlignment.TopLeft -> marginLeftPx
        CueAlignment.BottomRight, CueAlignment.MiddleRight, CueAlignment.TopRight -> viewportWidth - marginRightPx - width
        // The middle of what the margins leave.
        else -> (viewportWidth - width + marginLeftPx - marginRightPx) / 2
    }
    val row = layout.lineNumber
    val bottomEdge = (viewportHeight * position).toInt() - marginYPx
    val y = layout.positionY?.let { fraction ->
        val anchor = (fraction * viewportHeight).toInt()
        when (layout.alignment) {
            CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight -> anchor
            CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight -> anchor - height / 2
            else -> anchor - height
        }
    } ?: row?.takeIf { it != 0 && it != -1 }?.let {
        if (it > 0) marginYPx + (it * rowHeight).toInt() else bottomEdge - maxOf(height, (-it * rowHeight).toInt())
    } ?: when (layout.alignment) {
        CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight -> marginYPx
        CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight -> (viewportHeight - height) / 2
        // The implicit bottom stack anchors at the viewer's sub-position: 1.0 is the plain bottom
        // edge, and a smaller value lifts the stack. Explicit positions above are the author's word
        // and never move with it, which is mpv's sub-pos rule.
        else -> bottomEdge - height - stackedBottom
    }
    // A positioned box stays inside the picture, as the WebVTT processing model requires: a line
    // at 100 percent would otherwise hang the box below the video. The stack is left alone,
    // because the viewer's sub-position may move it on purpose.
    return CueOrigin(
        x = if (layout.positionX != null) x.coerceIn(0, maxOf(0, viewportWidth - width)) else x,
        y = if (layout.positionY != null || row != null && row != 0 && row != -1) y.coerceIn(0, maxOf(0, viewportHeight - height)) else y,
    )
}
