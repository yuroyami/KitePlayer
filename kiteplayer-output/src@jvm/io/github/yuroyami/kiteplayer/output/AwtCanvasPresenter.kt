package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.toBufferedImage
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.CoverageMask
import io.github.yuroyami.kiteplayer.subtitle.coveragePalette
import java.awt.Canvas
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.math.roundToInt

/**
 * The one place a composed frame reaches an AWT canvas.
 *
 * Split out from the renderer so the drawing rules can be read and changed without the ownership
 * and counting rules around them, and so a test can compose into a plain image instead of a
 * canvas that would need a window.
 *
 * `BufferStrategy` rather than `Graphics` from `paint`: the point of this whole path is that the
 * picture is presented by a thread of its own rather than by whatever else is drawing the UI, and
 * the strategy's own loop is what makes a present safe against a buffer being restored or lost
 * underneath it.
 */
internal interface CanvasPresenter {
    /**
     * Draws and shows one composed frame, and answers true only when the strategy showed it. A null
     * [image] or [layout] composes the background and the cues alone, for a renderer whose
     * picture was taken off the screen (#530). The picture is drawn at [dim], the flash guard's
     * factor, 1 outside a flashing run (#500). [decoration] draws last, over the picture and the cues.
     */
    fun present(
        canvas: Canvas,
        image: BufferedImage?,
        layout: FrameLayout?,
        overlay: SubtitleOverlay?,
        dim: Float,
        decoration: AwtCanvasDecoration?,
    ): Boolean
}

internal class AwtCanvasPresenter : CanvasPresenter {

    /** This presenter's cue images, kept between paints of one overlay (#839). Paint thread only. */
    internal val cues = CueImageCache()

    /** The canvas size the current BufferStrategy was built for. See [strategyIsStale]. */
    private var builtWidth: Int = 0
    private var builtHeight: Int = 0

    override fun present(
        canvas: Canvas,
        image: BufferedImage?,
        layout: FrameLayout?,
        overlay: SubtitleOverlay?,
        dim: Float,
        decoration: AwtCanvasDecoration?,
    ): Boolean {
        if (canvas.width <= 0 || canvas.height <= 0) return false
        if (strategyIsStale(canvas.bufferStrategy != null, builtWidth, builtHeight, canvas.width, canvas.height)) {
            // Creating a strategy needs a peer, and the caller has already checked for one; a
            // race with the peer going away still throws, and losing a frame to that is correct.
            val _ = runCatching { canvas.createBufferStrategy(2) }
            builtWidth = canvas.width
            builtHeight = canvas.height
        }
        val strategy = canvas.bufferStrategy ?: return false
        var shown: Boolean
        do {
            do {
                val g = strategy.drawGraphics as? Graphics2D ?: return false
                try {
                    compose(g, canvas.width, canvas.height, image, layout, overlay, dim, cues)
                    decorate(g, canvas.width, canvas.height, decoration)
                } finally {
                    g.dispose()
                }
            } while (strategy.contentsRestored())
            // A show that throws reached no screen, and the caller must not report it (#290).
            shown = runCatching { strategy.show() }.isSuccess
        } while (strategy.contentsLost())
        return shown
    }

    companion object {

    /**
     * Whether the canvas needs a fresh BufferStrategy before this paint.
     *
     * A strategy owns real buffers of a fixed size. Resizing the canvas does not resize them, so
     * a strategy built for the old size draws the new frame into the old buffers: the picture is
     * clipped or stretched and stays that way until something else rebuilds it. AWT does not
     * report that as an error, which is why this is a size comparison rather than a check of the
     * strategy's own state.
     */
    fun strategyIsStale(
        hasStrategy: Boolean,
        builtWidth: Int,
        builtHeight: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ): Boolean = !hasStrategy || builtWidth != canvasWidth || builtHeight != canvasHeight

    /**
     * Draws one composed frame: the letterbox, the picture, then the cues on top. With no [image]
     * or no [layout] the whole canvas is the letterbox, under the cues. Below 1, [dim] darkens the
     * picture to that share of each encoded value, and the cues stay as they are (#500).
     *
     * Visible for testing, and tested against a plain image rather than a canvas, because the
     * geometry and the overlay placement are the parts worth pinning and neither needs a window.
     */
    fun compose(
        g: Graphics2D,
        canvasWidth: Int,
        canvasHeight: Int,
        image: BufferedImage?,
        layout: FrameLayout?,
        overlay: SubtitleOverlay?,
        dim: Float = 1f,
        cues: CueImageCache? = null,
    ) {
        // The letterbox is painted every time rather than only when the geometry changes: a
        // narrower frame after a wider one would otherwise leave the old picture's edges on screen.
        g.color = Color.BLACK
        g.fillRect(0, 0, canvasWidth, canvasHeight)
        if (image == null || layout == null) {
            drawOverlay(g, overlay, canvasWidth, canvasHeight, cues)
            return
        }
        g.setRenderingHint(
            RenderingHints.KEY_INTERPOLATION,
            RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
        val turn = layout.rotationDegrees
        val area: java.awt.Shape
        if (turn == 0 && !layout.mirrored) {
            g.drawImage(image, layout.left, layout.top, layout.width, layout.height, null)
            area = java.awt.Rectangle(layout.left, layout.top, layout.width, layout.height)
        } else {
            // Scaled into the rectangle before the turn and turned about the centre of where the
            // picture lands, in one transform, so a half-pixel edge stays a half pixel. The graphics'
            // own transform is untouched, which keeps the cues drawn next upright.
            val place = AffineTransform.getRotateInstance(
                Math.toRadians(turn.toDouble()),
                layout.centerX.toDouble(),
                layout.centerY.toDouble(),
            )
            if (layout.mirrored) {
                // Concatenated after the turn, so it mirrors the picture before the turn does.
                place.translate(layout.centerX.toDouble(), layout.centerY.toDouble())
                place.scale(-1.0, 1.0)
                place.translate(-layout.centerX.toDouble(), -layout.centerY.toDouble())
            }
            place.translate(layout.drawLeft.toDouble(), layout.drawTop.toDouble())
            place.scale(layout.drawWidth.toDouble() / image.width, layout.drawHeight.toDouble() / image.height)
            g.drawImage(image, place, null)
            area = place.createTransformedShape(java.awt.Rectangle(0, 0, image.width, image.height))
        }
        if (dim < 1f) {
            // Black over the picture at 1 - dim leaves dim of each value under it: the flash guard's
            // scale, with no picture controls on this renderer to fold it into.
            g.color = Color(0f, 0f, 0f, (1f - dim).coerceIn(0f, 1f))
            g.fill(area)
        }
        drawOverlay(g, overlay, canvasWidth, canvasHeight, cues)
    }

    /**
     * Draws [decoration] over a composed frame, on a copy of [g] so that what it sets stays its own.
     * A decoration that throws is dropped for this frame: it must not cost the picture.
     */
    fun decorate(g: Graphics2D, canvasWidth: Int, canvasHeight: Int, decoration: AwtCanvasDecoration?) {
        val painter = decoration ?: return
        val own = g.create() as? Graphics2D ?: return
        try {
            painter.paint(own, canvasWidth, canvasHeight)
        } catch (_: RuntimeException) {
        } finally {
            own.dispose()
        }
    }

    /**
     * Cues cover the whole canvas, rule 1 of docs/subtitle-placement.md: the overlay's viewport
     * maps onto the canvas, each axis on its own, whatever the picture's fit.
     *
     * The engine lays the overlay out for the canvas in device pixels, which is what
     * [AwtCanvasVideoRenderer.outputSize] reports, so the scale here undoes the screen's own scale
     * and each overlay pixel lands on one device pixel. An overlay laid out for an older size is
     * stretched until the engine lays it out again.
     */
    private fun drawOverlay(g: Graphics2D, overlay: SubtitleOverlay?, canvasWidth: Int, canvasHeight: Int, cues: CueImageCache?) {
        val active = overlay ?: return
        if (active.viewportWidth <= 0 || active.viewportHeight <= 0) return
        val scaleX = canvasWidth.toDouble() / active.viewportWidth
        val scaleY = canvasHeight.toDouble() / active.viewportHeight
        // A compose with no cache, as the placement tests make, builds the images for this paint only.
        val images = (cues ?: CueImageCache()).imagesFor(active)
        active.images.forEachIndexed { index, cue ->
            val bitmap = cue.bitmap
            val premultiplied = images[index] ?: return@forEachIndexed
            val left = (cue.x * scaleX).roundToInt()
            val top = (cue.y * scaleY).roundToInt()
            val right = ((cue.x + bitmap.width) * scaleX).roundToInt()
            val bottom = ((cue.y + bitmap.height) * scaleY).roundToInt()
            g.drawImage(premultiplied, left, top, right - left, bottom - top, null)
        }
    }

    }
}

/**
 * The cue images of one presenter, built from an overlay's bitmaps and kept while the overlay
 * stays the same (#839). One per presenter, used only by the thread that paints for it.
 */
internal class CueImageCache {
    /** The overlay [cueImages] were built for, and its content hash. Paint thread only. */
    private var cueSource: List<io.github.yuroyami.kiteplayer.spi.OverlayImage>? = null
    private var cueHash: Long = 0L
    private var cueImages: List<BufferedImage?> = emptyList()

    /** Cue images built from overlay bitmaps, in all. Tests only. */
    internal var cueImagesBuilt: Long = 0L
        private set

    /**
     * One image for each cue of [overlay], null for one that cannot be drawn, built again only when
     * its bitmap changes (#839, #1378). A paused picture or a long cue paints the same overlay many times, and each
     * paint converted and allocated every cue again. The same overlay, or one with the same content
     * hash and number of cues, keeps the images.
     */
    fun imagesFor(overlay: SubtitleOverlay): List<BufferedImage?> {
        val images = overlay.images
        if (images === cueSource || (overlay.contentHash == cueHash && images.size == cueImages.size && cueSource != null)) {
            cueSource = images
            return cueImages
        }
        cueSource = images
        cueHash = overlay.contentHash
        cueImages = parts.update(images)
        return cueImages
    }

    private val parts = OverlayParts<BufferedImage> { bitmap ->
        // The cue contract is PREMULTIPLIED rgba bytes, so the image is TYPE_INT_ARGB_PRE and
        // the bytes are reordered, not premultiplied a second time. A short array draws nothing.
        runCatching {
            bitmap.coverage?.let { coverageImage(it, bitmap.width, bitmap.height) }
                ?: PixelBuffer.ofBytes(bitmap.pixels, bitmap.width, bitmap.height, PixelLayout.RgbaBytes, AlphaKind.Premultiplied)
                    .toBufferedImage()
        }.getOrNull()?.also { cueImagesBuilt++ }
    }
}

/**
 * [mask] as the image that its RGBA pixels make, in one step (#1378). Java2D draws no image of one
 * channel in a colour, so this is where the desktop's canvas gets its colour.
 */
@OptIn(KitePlayerInternalApi::class)
private fun coverageImage(mask: CoverageMask, width: Int, height: Int): BufferedImage {
    val rgba = coveragePalette(mask.color)
    val palette = IntArray(rgba.size / 4) { at ->
        fun channel(index: Int) = rgba[at * 4 + index].toInt() and 0xFF
        (channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
    }
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
    // Through the raster: taking the image's own array stops Java2D from keeping it on the GPU.
    val coverage = mask.bytes
    val pixels = IntArray(width * height) { palette[coverage[it].toInt() and 0xFF] }
    image.raster.setDataElements(0, 0, width, height, pixels)
    return image
}
