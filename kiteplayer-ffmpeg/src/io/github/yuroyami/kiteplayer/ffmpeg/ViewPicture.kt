package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.CapturedView
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.SphericalLens
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow

/**
 * Draws a picture as the screen showed it, on the processor (#1658). [rgba] is the whole stored picture of [size], and
 * [rotationDegrees] and [mirrored] turn it with the viewer's own turn in them.
 */
internal class ViewPicture(
    private val rgba: ByteArray,
    private val size: VideoSize,
    crop: PictureCrop?,
    rotationDegrees: Int,
    private val mirrored: Boolean,
) {
    private val cut = crop?.takeIf { !it.isEmpty && it.fits(size.width, size.height) }
    private val left = cut?.left ?: 0
    private val top = cut?.top ?: 0
    private val pictureWidth = size.width - left - (cut?.right ?: 0)
    private val pictureHeight = size.height - top - (cut?.bottom ?: 0)
    private val turn = ((rotationDegrees % 360) + 360) % 360
    private val sideways = turn == 90 || turn == 270

    /** The sum of the points read for one pixel, red, green and blue. */
    private val sum = FloatArray(3)

    fun draw(view: CapturedView): RgbaBitmap {
        val out = ByteArray(view.width * view.height * RGBA)
        if (view.projection != null) drawSphere(view, out) else drawFlat(view, out)
        adjust(out, view.adjustments)
        return RgbaBitmap(view.width, view.height, out)
    }

    private fun drawSphere(view: CapturedView, out: ByteArray) {
        val lens = SphericalLens(checkNotNull(view.projection), view.sphericalView, view.width.toFloat(), view.height.toFloat())
        // How many pixels of the picture lie under one of the view, at its centre, where they are the most.
        val steps = stepsFor(lens.scale * pictureWidth / (2 * PI * lens.pictureWidth))
        fill(view, out, steps, steps) { x, y ->
            lens.pictureAt(x, y)?.let { read(it.across * pictureWidth, it.down * pictureHeight, lens.wraps) } ?: false
        }
    }

    /** The geometry is that of every renderer: fitted, then zoomed about the centre, then moved. */
    private fun drawFlat(view: CapturedView, out: ByteArray) {
        val shown = size.cropped(cut)
        val across = shown.displayWidth.takeIf { it > 0 } ?: shown.width
        val aspect = view.transform.aspectOverride?.takeIf { it > 0f && it.isFinite() }?.toDouble()
            ?: if (sideways) shown.height.toDouble() / across else across.toDouble() / shown.height
        var width = view.width.toDouble()
        var height = view.height.toDouble()
        if (view.scale != VideoScale.Stretch) {
            val byHeight = (aspect * height <= width) == (view.scale == VideoScale.Fit)
            if (byHeight) width = height * aspect else height = width / aspect
        }
        width *= view.transform.zoom
        height *= view.transform.zoom
        val fromX = (view.width - width) / 2 + view.transform.panX * width
        val fromY = (view.height - height) / 2 + view.transform.panY * height
        val stepsX = stepsFor((if (sideways) pictureHeight else pictureWidth) / width)
        val stepsY = stepsFor((if (sideways) pictureWidth else pictureHeight) / height)
        fill(view, out, stepsX, stepsY) { x, y ->
            val u = (x - fromX) / width
            val v = (y - fromY) / height
            if (u < 0 || u > 1 || v < 0 || v > 1) return@fill false
            val flatX = when (turn) { 90 -> v; 180 -> 1 - u; 270 -> 1 - v; else -> u }
            val flatY = when (turn) { 90 -> 1 - u; 180 -> 1 - v; 270 -> u; else -> v }
            read((if (mirrored) 1 - flatX else flatX) * pictureWidth, flatY * pictureHeight, wraps = false)
        }
    }

    /** Gives each pixel of the view the mean of [stepsX] by [stepsY] points. [readAt] adds one to [sum], or answers false for black. */
    private inline fun fill(view: CapturedView, out: ByteArray, stepsX: Int, stepsY: Int, readAt: (Double, Double) -> Boolean) {
        val count = stepsX * stepsY
        for (y in 0 until view.height) for (x in 0 until view.width) {
            sum.fill(0f)
            for (sy in 0 until stepsY) for (sx in 0 until stepsX) {
                val _ = readAt(x + (sx + 0.5) / stepsX, y + (sy + 0.5) / stepsY)
            }
            val to = (y * view.width + x) * RGBA
            for (channel in 0 until 3) out[to + channel] = (sum[channel] / count + 0.5f).toInt().coerceIn(0, 255).toByte()
            out[to + 3] = -1
        }
    }

    /** Adds the bilinear reading at ([x], [y]), in pixels of the cropped picture from its corner, to [sum]. */
    private fun read(x: Double, y: Double, wraps: Boolean): Boolean {
        val atX = x - 0.5
        val atY = y - 0.5
        val x0 = floor(atX).toInt()
        val y0 = floor(atY).toInt()
        val fx = (atX - x0).toFloat()
        val fy = (atY - y0).toFloat()
        val row0 = (top + y0.coerceIn(0, pictureHeight - 1)) * size.width + left
        val row1 = (top + (y0 + 1).coerceIn(0, pictureHeight - 1)) * size.width + left
        // The left and right edges of a whole sphere join.
        val column0 = if (wraps) x0.mod(pictureWidth) else x0.coerceIn(0, pictureWidth - 1)
        val column1 = if (wraps) (x0 + 1).mod(pictureWidth) else (x0 + 1).coerceIn(0, pictureWidth - 1)
        for (channel in 0 until 3) {
            val upper = level(row0 + column0, channel) * (1 - fx) + level(row0 + column1, channel) * fx
            val lower = level(row1 + column0, channel) * (1 - fx) + level(row1 + column1, channel) * fx
            sum[channel] += upper * (1 - fy) + lower * fy
        }
        return true
    }

    private fun level(pixel: Int, channel: Int): Int = rgba[pixel * RGBA + channel].toInt() and 0xFF

    /** One point for each pixel of the picture under one of the view, within reason. */
    private fun stepsFor(ratio: Double): Int = ceil(ratio - 0.01).toInt().coerceIn(1, MOST_STEPS)

    private companion object {
        const val RGBA = 4
        const val MOST_STEPS = 8

        /** The picture controls as the renderers apply them: the matrix, and the gamma curve after it. */
        fun adjust(pixels: ByteArray, adjustments: VideoAdjustments) {
            if (adjustments.isIdentity) return
            val m = adjustments.toColorMatrix()
            val curve = IntArray(256 * CURVE_STEPS) { step ->
                val level = step.toDouble() / (256 * CURVE_STEPS - 1)
                (255 * (if (adjustments.gamma == 1f) level else level.pow(1.0 / adjustments.gamma)) + 0.5).toInt()
            }
            for (at in pixels.indices step RGBA) {
                val r = pixels[at].toInt() and 0xFF
                val g = pixels[at + 1].toInt() and 0xFF
                val b = pixels[at + 2].toInt() and 0xFF
                for (channel in 0 until 3) {
                    val row = channel * 5
                    val level = m[row] * r + m[row + 1] * g + m[row + 2] * b + m[row + 4] * 255f
                    val step = (level / 255f * (curve.size - 1) + 0.5f).toInt().coerceIn(0, curve.size - 1)
                    pixels[at + channel] = curve[step].toByte()
                }
            }
        }

        const val CURVE_STEPS = 16
    }
}
