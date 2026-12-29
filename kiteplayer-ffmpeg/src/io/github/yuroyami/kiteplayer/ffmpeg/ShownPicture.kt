package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.CapturedFrame
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap

/**
 * The picture of this capture as a renderer shows it, for an app that draws it itself (#1229): the
 * crop comes off, the pixels become square, the mirror and the turn apply, and HDR is brought down
 * to standard range. [withSubtitles] draws [CapturedFrame.overlay] on top, when the capture took
 * one. The bitmap is opaque. Runs on the calling thread, and leaves the capture as it is.
 *
 * A picture from `KitePlayer.captureView` is drawn as the view it took, at the size it was asked for (#1658).
 *
 * To save the picture instead, use [encodeImage].
 *
 * @throws UnsupportedOperationException for a frame with no readable pixels
 */
public fun CapturedFrame.toRgba(withSubtitles: Boolean = true): RgbaBitmap =
    shownRgba(overlay.takeIf { withSubtitles })

/** This frame as a renderer shows it, in RGBA, with [overlay] drawn on it. */
internal fun SoftwareReadableFrame.shownRgba(overlay: SubtitleOverlay?): RgbaBitmap {
    if (planeFormat == PlayerPixelFormat.Opaque) {
        throw UnsupportedOperationException("a $planeFormat frame has no pixels to convert")
    }
    val stored = tightlyPackedToRgba(tightlyPackedPlanes(), size.width, size.height, planeFormat, colorSpace)
    (this as? CapturedFrame)?.view?.let { view ->
        val drawn = ViewPicture(stored, size, crop, rotationDegrees, mirrored).draw(view)
        if (overlay != null) drawOverlay(drawn.pixels, drawn.width, drawn.height, RGBA_PIXEL, overlay)
        return drawn
    }
    val shown = shownPixels(
        stored, size.width, size.height, size.pixelAspectNumerator, size.pixelAspectDenominator,
        crop, rotationDegrees, mirrored,
    )
    if (overlay != null) drawOverlay(shown.pixels, shown.width, shown.height, RGBA_PIXEL, overlay)
    return shown
}

/** What `shownGeometry` asks of FFmpeg's filters, done on [rgba]: crop, square pixels, mirror, turn. */
internal fun shownPixels(
    rgba: ByteArray,
    width: Int,
    height: Int,
    sarNum: Int,
    sarDen: Int,
    crop: PictureCrop?,
    rotationDegrees: Int,
    mirrored: Boolean,
): RgbaBitmap {
    val shown = shownGeometry(width, height, sarNum, sarDen, crop, rotationDegrees, mirrored)
    if (shown.filter == null) return RgbaBitmap(width, height, rgba)
    val cut = crop?.takeIf { !it.isEmpty && it.fits(width, height) }
    val left = cut?.left ?: 0
    val top = cut?.top ?: 0
    val cutWidth = width - left - (cut?.right ?: 0)
    val turn = ((rotationDegrees % 360) + 360) % 360
    val sideways = turn == 90 || turn == 270
    // The picture before its turn, with square pixels.
    val flatWidth = if (sideways) shown.height else shown.width
    val flatHeight = if (sideways) shown.width else shown.height
    val out = ByteArray(shown.width * shown.height * RGBA_PIXEL)
    for (y in 0 until shown.height) {
        for (x in 0 until shown.width) {
            var fx = when (turn) {
                90 -> y
                180 -> flatWidth - 1 - x
                270 -> flatWidth - 1 - y
                else -> x
            }
            val fy = when (turn) {
                90 -> flatHeight - 1 - x
                180 -> flatHeight - 1 - y
                270 -> x
                else -> y
            }
            if (mirrored) fx = flatWidth - 1 - fx
            val row = ((top + fy) * width + left) * RGBA_PIXEL
            val to = (y * shown.width + x) * RGBA_PIXEL
            if (flatWidth == cutWidth) {
                rgba.copyInto(out, to, row + fx * RGBA_PIXEL, row + (fx + 1) * RGBA_PIXEL)
            } else {
                // Only the width changes when pixels become square, so two neighbours are enough.
                val at = ((fx + 0.5f) * cutWidth / flatWidth - 0.5f).coerceIn(0f, (cutWidth - 1).toFloat())
                val first = at.toInt()
                val second = minOf(first + 1, cutWidth - 1)
                val part = at - first
                for (channel in 0 until RGBA_PIXEL) {
                    val a = rgba[row + first * RGBA_PIXEL + channel].toInt() and 0xFF
                    val b = rgba[row + second * RGBA_PIXEL + channel].toInt() and 0xFF
                    out[to + channel] = (a + (b - a) * part + 0.5f).toInt().toByte()
                }
            }
        }
    }
    return RgbaBitmap(shown.width, shown.height, out)
}

/**
 * Draws [overlay] on [pixels], an opaque picture [width] by [height] with [stride] bytes for each
 * pixel, red first. The images are premultiplied, so each adds its own colour and only the picture
 * below is multiplied, once. An overlay laid out for another size is scaled to this one.
 */
internal fun drawOverlay(pixels: ByteArray, width: Int, height: Int, stride: Int, overlay: SubtitleOverlay) {
    if (overlay.viewportWidth <= 0 || overlay.viewportHeight <= 0) return
    val scaleX = width.toFloat() / overlay.viewportWidth
    val scaleY = height.toFloat() / overlay.viewportHeight
    val exact = width == overlay.viewportWidth && height == overlay.viewportHeight
    val sample = FloatArray(RGBA_PIXEL)
    for (image in overlay.images) {
        val bitmap = image.bitmap
        if (bitmap.width <= 0 || bitmap.height <= 0) continue
        val source = bitmap.pixels
        val left = floorOf(image.x * scaleX).coerceAtLeast(0)
        val top = floorOf(image.y * scaleY).coerceAtLeast(0)
        val right = ceilOf((image.x + bitmap.width) * scaleX).coerceAtMost(width)
        val bottom = ceilOf((image.y + bitmap.height) * scaleY).coerceAtMost(height)
        for (y in top until bottom) {
            for (x in left until right) {
                if (exact) {
                    val from = ((y - image.y) * bitmap.width + (x - image.x)) * RGBA_PIXEL
                    for (channel in 0 until RGBA_PIXEL) sample[channel] = (source[from + channel].toInt() and 0xFF).toFloat()
                } else {
                    sampleBitmap(source, bitmap.width, bitmap.height, (x + 0.5f) / scaleX - image.x - 0.5f, (y + 0.5f) / scaleY - image.y - 0.5f, sample)
                }
                val alpha = sample[3]
                if (alpha <= 0f) continue
                val to = (y * width + x) * stride
                for (channel in 0 until 3) {
                    val below = pixels[to + channel].toInt() and 0xFF
                    pixels[to + channel] = (sample[channel] + below * (255f - alpha) / 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
    }
}

/** The bilinear reading of [source] at ([x], [y]) into [into]. Outside the bitmap is transparent. */
private fun sampleBitmap(source: ByteArray, width: Int, height: Int, x: Float, y: Float, into: FloatArray) {
    val x0 = floorOf(x)
    val y0 = floorOf(y)
    into.fill(0f)
    for (dy in 0..1) for (dx in 0..1) {
        val px = x0 + dx
        val py = y0 + dy
        if (px !in 0 until width || py !in 0 until height) continue
        val weight = (if (dx == 0) 1f - (x - x0) else x - x0) * (if (dy == 0) 1f - (y - y0) else y - y0)
        val from = (py * width + px) * RGBA_PIXEL
        for (channel in 0 until RGBA_PIXEL) into[channel] += weight * (source[from + channel].toInt() and 0xFF)
    }
}

private fun floorOf(value: Float): Int = kotlin.math.floor(value).toInt()

private fun ceilOf(value: Float): Int = kotlin.math.ceil(value).toInt()

private const val RGBA_PIXEL = 4
