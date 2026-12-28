@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.sample

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.mobile.kiteFFmpegPictureResolver
import io.github.yuroyami.kiteplayer.output.MetalVideoRenderer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGSizeMake
import platform.QuartzCore.CAMetalLayer

// The Metal example of docs/without-a-view.md. scripts/check-doc-examples.py compares the marked part with the page.

// example: metal layer
class FilmLayer(private val player: KitePlayer) : AutoCloseable {
    /** Put it into the tree of your window with `addSublayer`. */
    val layer = CAMetalLayer()
    private val renderer = MetalVideoRenderer(layer, kiteFFmpegPictureResolver())

    init {
        player.attachRenderer(renderer)
    }

    /** Call it when the window changes, in points, with the scale of its screen. */
    fun resize(width: Double, height: Double, scale: Double) {
        layer.contentsScale = scale
        layer.drawableSize = CGSizeMake(width * scale, height * scale)
        renderer.setViewport(width.toInt(), height.toInt(), scale.toFloat())
    }

    override fun close() {
        player.detachRenderer(renderer)
        renderer.close()
    }
}
// end
