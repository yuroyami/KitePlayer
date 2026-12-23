package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.toAndroidBitmap
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.coverageBitmap

/**
 * Draws the engine's sparse subtitle bitmaps in a transparent layer above the video Surface. The
 * layer covers the whole player view, so a cue can sit in the bar of a letterboxed picture.
 */
internal class SubtitleOverlayView(context: Context) : View(context) {
    private val paint = Paint().apply {
        isAntiAlias = false
        isDither = false
        isFilterBitmap = true
    }

    /** Draws coverage in its one colour, which an ALPHA_8 bitmap takes from the paint (#1378). */
    private val tintPaint = Paint(paint)
    private val destination = RectF()

    @OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
    private val pictures = OverlayPictures(::coverageBitmap, ::uploadPremultiplied)
    private var shown: PreparedOverlay<Bitmap>? = null

    init {
        setWillNotDraw(false)
    }

    /**
     * Builds the bitmaps of [overlay]. Call it off the main thread, except to clear the layer: a sign of
     * 2400x1080 is 10 MB, and one can come with nearly every picture (#1420). Show the answer with [show].
     */
    fun prepare(overlay: SubtitleOverlay?): PreparedOverlay<Bitmap>? = pictures.prepare(overlay)

    /** Must run on the main thread. */
    fun show(value: PreparedOverlay<Bitmap>?) {
        shown = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val active = shown ?: return
        active.overlay.images.forEachIndexed { index, image ->
            val bitmap = active.pictures.getOrNull(index) ?: return@forEachIndexed
            val box = overlayDestination(width, height, active.overlay, image) ?: return@forEachIndexed
            destination.set(box.left, box.top, box.right, box.bottom)
            val drawn = image.bitmap.coverage?.let { coverage -> tintPaint.apply { color = coverage.color } } ?: paint
            canvas.drawBitmap(bitmap, null, destination, drawn)
        }
    }
}

/**
 * Raw copy: the cue bytes are PREMULTIPLIED (the RgbaBitmap contract since the 2026-08-17 audit) and
 * ARGB_8888 stores premultiplied, so any conversion here is one premultiply too many. The bitmap is
 * written once, before the system draws it. Nothing recycles it: a hardware-accelerated View records
 * Bitmap references for RenderThread, and a recycle can come before that thread is done with it.
 */
private fun uploadPremultiplied(rgba: ByteArray, width: Int, height: Int): Bitmap =
    PixelBuffer.ofBytes(rgba, width, height, PixelLayout.RgbaBytes, AlphaKind.Premultiplied).toAndroidBitmap()

/** An overlay with the finished picture of each of its images, or null for one with no pixels. */
internal class PreparedOverlay<P : Any>(val overlay: SubtitleOverlay, val pictures: List<P?>)

/**
 * Turns overlays into pictures with [upload], or with [uploadCoverage] for an image of one colour,
 * once for each [SubtitleOverlay.contentHash]. A sign that stands still keeps its picture while a line
 * beside it moves (#1378). Any thread.
 */
internal class OverlayPictures<P : Any>(
    private val uploadCoverage: (ByteArray, Int, Int) -> P,
    private val upload: (ByteArray, Int, Int) -> P,
) {
    private var last: PreparedOverlay<P>? = null

    @Synchronized
    fun prepare(overlay: SubtitleOverlay?): PreparedOverlay<P>? {
        val before = last
        last = when {
            overlay == null -> null
            before != null && before.overlay.contentHash == overlay.contentHash -> PreparedOverlay(overlay, before.pictures)
            else -> {
                // RgbaBitmap compares by identity.
                val made = before?.run { this.overlay.images.map { it.bitmap }.zip(pictures).toMap() }.orEmpty()
                PreparedOverlay(overlay, overlay.images.map { image -> made[image.bitmap] ?: pictureOf(image) })
            }
        }
        return last
    }

    private fun pictureOf(image: OverlayImage): P? {
        val width = image.bitmap.width
        val height = image.bitmap.height
        if (width <= 0 || height <= 0) return null
        image.bitmap.coverage?.let { return uploadCoverage(it.bytes, width, height) }
        val rgba = image.bitmap.pixels
        // A longer array is allowed, as one from a pool is: only its first bytes are the picture.
        if (rgba.size < width.toLong() * height * RGBA_BYTES) return null
        return upload(rgba, width, height)
    }

    private companion object {
        const val RGBA_BYTES: Int = 4
    }
}

/** A rectangle of the subtitle layer, in pixels. */
internal data class OverlayBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Where [image] lands on a layer of [layerWidth] by [layerHeight] pixels, rule 1 of
 * docs/subtitle-placement.md: the overlay's viewport maps onto the whole layer, each axis on its
 * own, and nothing turns with the picture. The engine lays the text out upright for this layer,
 * because the view gives its size to the renderer, so the scale is 1 except for the moment after
 * a resize. Null when the overlay has no viewport to map from.
 */
internal fun overlayDestination(
    layerWidth: Int,
    layerHeight: Int,
    overlay: SubtitleOverlay,
    image: OverlayImage,
): OverlayBox? {
    if (overlay.viewportWidth <= 0 || overlay.viewportHeight <= 0) return null
    val scaleX = layerWidth.toFloat() / overlay.viewportWidth
    val scaleY = layerHeight.toFloat() / overlay.viewportHeight
    return OverlayBox(
        left = image.x * scaleX,
        top = image.y * scaleY,
        right = (image.x + image.bitmap.width) * scaleX,
        bottom = (image.y + image.bitmap.height) * scaleY,
    )
}
