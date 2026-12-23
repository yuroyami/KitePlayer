package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout

/** One image of an overlay, with the [layout] of its text cue, or null for an image that stays where it is. */
internal class DrawnCue(val image: OverlayImage, val layout: CueLayout?)

/**
 * The images of [drawn], in the caller's order, moved so that no text cue covers another (#1489).
 *
 * The bottom row is stacked while it is drawn. The top row grows downward from its first cue, and
 * the middle row is one group around the middle of the area. A cue with a place of its own keeps it
 * unless its box covers an earlier one, and then moves away from the nearer edge, as WebVTT asks. An
 * ASS author's `\pos` never moves, because two such events can be one drawing.
 */
internal fun separated(drawn: List<DrawnCue>, viewportHeight: Int): List<OverlayImage> {
    val images = drawn.mapTo(ArrayList(drawn.size)) { it.image }
    if (drawn.count { it.layout != null } < 2) return images

    val top = drawn.indices.filter { drawn[it].layout?.standsIn(TOP_ROW) == true }
    var offset = 0
    for (index in top) {
        val image = images[index]
        if (offset > 0) images[index] = image.copy(y = image.y + offset)
        offset += image.bitmap.height + STACK_GAP_PX
    }

    val middle = drawn.indices.filter { drawn[it].layout?.standsIn(MIDDLE_ROW) == true }
    if (middle.size > 1) {
        val total = middle.sumOf { images[it].bitmap.height + STACK_GAP_PX } - STACK_GAP_PX
        var y = (viewportHeight - total) / 2
        for (index in middle) {
            images[index] = images[index].copy(y = y)
            y += images[index].bitmap.height + STACK_GAP_PX
        }
    }

    for (index in drawn.indices) {
        if (drawn[index].layout?.mayMoveAside != true) continue
        val earlier = (0 until index).filter { drawn[it].layout?.isObstacle == true }.map { images[it] }
        images[index] = movedAside(images[index], earlier, viewportHeight)
    }
    return images
}

/** [image] away from every box of [earlier] it covers, or where it is when the area has no room. */
private fun movedAside(image: OverlayImage, earlier: List<OverlayImage>, viewportHeight: Int): OverlayImage {
    val up = image.y + image.bitmap.height / 2 >= viewportHeight / 2
    return clearOf(image, earlier, up, viewportHeight) ?: clearOf(image, earlier, !up, viewportHeight) ?: image
}

private fun clearOf(image: OverlayImage, earlier: List<OverlayImage>, up: Boolean, viewportHeight: Int): OverlayImage? {
    var moved = image
    // Each step passes one box for good, because the image only ever moves one way.
    repeat(earlier.size + 1) {
        val covered = earlier.firstOrNull { moved.covers(it) } ?: return moved
        val y = if (up) covered.y - moved.bitmap.height else covered.y + covered.bitmap.height
        if (y < 0 || y + moved.bitmap.height > viewportHeight) return null
        moved = moved.copy(y = y)
    }
    return null
}

/** Whether the two images share more than the empty edge that a line of text has above and below its letters. */
private fun OverlayImage.covers(other: OverlayImage): Boolean {
    val across = minOf(x + bitmap.width, other.x + other.bitmap.width) - maxOf(x, other.x)
    val down = minOf(y + bitmap.height, other.y + other.bitmap.height) - maxOf(y, other.y)
    return across > 0 && down > minOf(bitmap.height, other.bitmap.height) / 4
}

private fun CueLayout.standsIn(row: Set<CueAlignment>): Boolean =
    positionY == null && (lineNumber ?: 0) == 0 && alignment in row

private val CueLayout.mayMoveAside: Boolean
    get() = authoredHeight == null && (positionY != null || lineNumber != null && lineNumber != 0 && lineNumber != -1)

private val CueLayout.isObstacle: Boolean get() = authoredHeight == null || positionY == null

private val TOP_ROW = setOf(CueAlignment.TopLeft, CueAlignment.TopCenter, CueAlignment.TopRight)
private val MIDDLE_ROW = setOf(CueAlignment.MiddleLeft, CueAlignment.MiddleCenter, CueAlignment.MiddleRight)
