package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.vector.Cap
import io.github.yuroyami.kitecanvas.vector.FillRule
import io.github.yuroyami.kitecanvas.vector.Join
import io.github.yuroyami.kitecanvas.vector.KiteColor
import io.github.yuroyami.kitecanvas.vector.KiteMatrix
import io.github.yuroyami.kitecanvas.vector.Paint
import io.github.yuroyami.kitecanvas.vector.RasterSurface
import io.github.yuroyami.kitecanvas.vector.StrokeStyle

/** Draws the control icons through KiteCanvas's `RasterSurface`, the same on every target. */
internal object ControlIconRaster {

    private val pen = StrokeStyle(ControlIconShapes.STROKE, Cap.Round, Join.Round)

    /** [icon] drawn [side] pixels square in the colour [argb], as pixels with straight alpha. */
    fun draw(icon: List<IconLayer>, side: Int, argb: Int): PixelBuffer {
        require(side > 0) { "an icon needs a side of 1 pixel or more, got $side" }
        val surface = RasterSurface(side, side)
        val scale = side / ControlIconShapes.GRID
        val matrix = KiteMatrix.scaling(scale, scale)
        val paint = Paint.Solid(KiteColor.argb(argb))
        for (layer in icon) {
            when (layer.kind) {
                IconKind.Filled -> surface.fill(layer.path, paint, matrix)
                IconKind.FilledEvenOdd -> surface.fill(layer.path, paint, matrix, FillRule.EvenOdd)
                IconKind.Stroked -> surface.stroke(layer.path, paint, pen, matrix)
            }
        }
        return surface.toPixelBuffer()
    }
}

/**
 * A small cache of drawn icons by icon, size and colour, each turned once into the image type of
 * a toolkit by [convert]. The controls use it from one thread, their UI thread.
 */
internal class ControlIconCache<T : Any>(
    private val capacity: Int = 48,
    private val convert: (PixelBuffer) -> T,
) {
    private class Key(val icon: List<IconLayer>, val side: Int, val argb: Int) {
        // The icons are fixed objects, so identity is enough and stays cheap.
        override fun equals(other: Any?): Boolean =
            other is Key && other.icon === icon && other.side == side && other.argb == argb

        // A layer has no equals of its own, so the hash of the list is one of identities too.
        override fun hashCode(): Int = (icon.hashCode() * 31 + side) * 31 + argb
    }

    private val images = LinkedHashMap<Key, T>()

    /** [icon] at [side] pixels in [argb], drawn and converted on the first request only. */
    fun get(icon: List<IconLayer>, side: Int, argb: Int): T {
        val key = Key(icon, side, argb)
        images.remove(key)?.let {
            images[key] = it
            return it
        }
        val image = convert(ControlIconRaster.draw(icon, side, argb))
        images[key] = image
        if (images.size > capacity) images.remove(images.keys.first())
        return image
    }

    /** The number of images held, for tests. */
    val size: Int get() = images.size
}
