package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap

/**
 * What a renderer made of each bitmap of an overlay, a texture or a platform image, kept while the
 * next overlay shows the same bitmap (#1378).
 *
 * A typesetter hands over the same [RgbaBitmap] for a sign that stands still, so only the line that
 * moves is uploaded. Bitmaps are compared by identity: comparing pixels would cost what this saves.
 * Not thread-safe: a renderer uses it from the thread that draws.
 */
internal class OverlayParts<T : Any>(
    /** Gives back a part that no overlay shows now. */
    private val release: (T) -> Unit = {},
    /** Makes one part, or null for a bitmap that cannot be drawn. */
    private val build: (RgbaBitmap) -> T?,
) {
    private var bitmaps: List<RgbaBitmap> = emptyList()
    private var parts: List<T?> = emptyList()

    /** The part of each of [images], in their order. */
    fun update(images: List<OverlayImage>): List<T?> {
        val taken = BooleanArray(bitmaps.size)
        // The images keep their order from one overlay to the next, so the search goes on from the last hit.
        var from = 0
        val next = images.map { image ->
            val at = bitmaps.indices.firstNotNullOfOrNull { step ->
                val at = (from + step) % bitmaps.size
                at.takeIf { !taken[it] && bitmaps[it] === image.bitmap }
            }
            if (at == null) build(image.bitmap) else {
                taken[at] = true
                from = at + 1
                parts[at]
            }
        }
        parts.forEachIndexed { index, part -> if (!taken[index] && part != null) release(part) }
        bitmaps = images.map { it.bitmap }
        parts = next
        return next
    }

    /** Releases every part. */
    fun clear() {
        update(emptyList())
    }
}
