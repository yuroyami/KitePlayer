package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.unit.IntSize
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform

/** A picture this long after the one before it is a still, such as a cover, and not a video frame (#1442). */
internal const val STILL_AFTER_NANOS: Long = 1_000_000_000L

/**
 * The size to hold a still picture in: the pixels of it that the view shows, or null to keep it
 * whole (#1442). A cover of 3000x3000 pixels in a view of 1000x1000 needs a ninth of its pixels.
 *
 * Null too when that saves less than half, because a second resampling costs a little sharpness.
 * [headroom] makes the picture larger than the view needs now, for a view that is growing.
 */
internal fun stillPixelSize(
    size: VideoSize,
    rotationDegrees: Int,
    viewWidth: Int,
    viewHeight: Int,
    mode: VideoScale,
    transform: VideoTransform,
    headroom: Float = 1f,
): IntSize? {
    if (viewWidth <= 0 || viewHeight <= 0 || size.width <= 0 || size.height <= 0) return null
    val turned = quarterTurn(rotationDegrees + transform.rotationDegrees) % 180 != 0
    val displayWidth = (size.displayWidth.takeIf { it > 0 } ?: size.width).toFloat()
    val aspect = transform.aspectOverride ?: if (turned) size.height / displayWidth else displayWidth / size.height
    val fitted = viewWidth / aspect <= viewHeight
    var width = viewWidth.toFloat()
    var height = viewHeight.toFloat()
    when (mode) {
        VideoScale.Fit -> if (fitted) height = width / aspect else width = height * aspect
        VideoScale.Fill -> if (fitted) width = height * aspect else height = width / aspect
        VideoScale.Stretch -> Unit
    }
    val scale = maxOf(1f, transform.zoom) * headroom
    fun axis(stored: Int, shown: Float) = (shown * scale).coerceIn(1f, stored.toFloat()).let { kotlin.math.ceil(it - 0.01f).toInt() }
    val wanted = if (turned) IntSize(axis(size.width, height), axis(size.height, width))
    else IntSize(axis(size.width, width), axis(size.height, height))
    return wanted.takeIf { it.width.toLong() * it.height * 2 <= size.width.toLong() * size.height }
}

/**
 * [rgba] made smaller, each new pixel the average of the area it covers, so that fine lines do not
 * turn into false patterns. The picture is opaque.
 */
internal fun areaAveraged(rgba: ByteArray, width: Int, height: Int, toWidth: Int, toHeight: Int): ByteArray {
    val result = ByteArray(toWidth * toHeight * 4) { -1 }
    val line = FloatArray(toWidth * 3)
    val sum = FloatArray(toWidth * 3)
    val across = width.toDouble() / toWidth
    val down = height.toDouble() / toHeight
    val area = (across * down).toFloat()
    var held = -1
    for (y in 0 until toHeight) {
        sum.fill(0f)
        val top = y * down
        val bottom = minOf(height.toDouble(), top + down)
        var row = top.toInt()
        while (row < height && row < bottom) {
            if (held != row) averageLine(rgba, row * width * 4, width, across, line, toWidth)
            held = row
            val share = (minOf(bottom, row + 1.0) - maxOf(top, row.toDouble())).toFloat()
            for (i in sum.indices) sum[i] += line[i] * share
            row++
        }
        var at = y * toWidth * 4
        for (x in 0 until toWidth) {
            for (c in 0 until 3) result[at + c] = (sum[x * 3 + c] / area + 0.5f).toInt().coerceIn(0, 255).toByte()
            at += 4
        }
    }
    return result
}

/** One source line, added up into the areas of [toWidth] pixels. */
private fun averageLine(rgba: ByteArray, offset: Int, width: Int, across: Double, line: FloatArray, toWidth: Int) {
    for (x in 0 until toWidth) {
        val left = x * across
        val right = minOf(width.toDouble(), left + across)
        var red = 0f
        var green = 0f
        var blue = 0f
        var column = left.toInt()
        while (column < width && column < right) {
            val share = (minOf(right, column + 1.0) - maxOf(left, column.toDouble())).toFloat()
            val at = offset + column * 4
            red += (rgba[at].toInt() and 0xFF) * share
            green += (rgba[at + 1].toInt() and 0xFF) * share
            blue += (rgba[at + 2].toInt() and 0xFF) * share
            column++
        }
        line[x * 3] = red
        line[x * 3 + 1] = green
        line[x * 3 + 2] = blue
    }
}
