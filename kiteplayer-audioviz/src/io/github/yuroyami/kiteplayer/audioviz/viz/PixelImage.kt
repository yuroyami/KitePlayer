package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.ExperimentalKiteCanvasApi
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.compose.LiveImage

/**
 * A small picture whose pixels are written one by one, for drawings worked out on the processor a
 * cell at a time, such as the fluids.
 *
 * Fill [pixels] with opaque ARGB colours, row by row, call [upload], then draw [image].
 */
@OptIn(ExperimentalKiteCanvasApi::class)
internal class PixelImage(val width: Int, val height: Int) {
    val pixels: IntArray = IntArray(width * height)
    private val buffer = PixelBuffer.ofInts(pixels, width, height, AlphaKind.Opaque)
    private val live = LiveImage(opaque = true)

    /** The picture with the last upload. Read it in each draw: the read installs that upload. */
    val image: ImageBitmap get() = checkNotNull(live.withFrame { image, _ -> image })

    init {
        // A live image has no picture before its first write.
        upload()
    }

    fun upload() {
        live.write(buffer)
    }
}
