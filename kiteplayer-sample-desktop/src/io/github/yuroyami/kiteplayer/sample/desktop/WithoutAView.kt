package io.github.yuroyami.kiteplayer.sample.desktop

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.SoftwareConverter
import io.github.yuroyami.kiteplayer.mobile.DesktopAwtPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import java.awt.Canvas
import java.awt.Color
import java.awt.Dimension
import javax.swing.JFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

// The desktop examples of docs/without-a-view.md. scripts/check-doc-examples.py compares each marked part with the page.

// example: swing window
/** Call it on the event thread, as every call of Swing. */
fun filmWindow(player: KitePlayer): JFrame {
    val canvas = object : Canvas() {
        val renderer = DesktopAwtPlayerViewRendererFactory.create { size, turn -> println("the film is $size, turned by $turn") }

        // The canvas has a surface between these two calls only.
        override fun addNotify() {
            super.addNotify()
            renderer.setCanvas(this)
            player.attachRenderer(renderer)
        }

        override fun removeNotify() {
            player.detachRenderer(renderer)
            renderer.setCanvas(null)
            renderer.close()
            super.removeNotify()
        }
    }
    canvas.background = Color.BLACK
    canvas.preferredSize = Dimension(960, 540)
    return JFrame("Film").apply {
        add(canvas)
        pack()
        isVisible = true
    }
}
// end

// example: plain pixels
/** Gives each picture as rows of red, green, blue and alpha, with the subtitles drawn on it. */
class PixelRenderer(private val onPicture: (rgba: ByteArray, width: Int, height: Int) -> Unit) : VideoRenderer {
    private val buffers = SoftwareConverter.Buffers()

    @Volatile
    private var subtitles: SubtitleOverlay? = null

    /** The size that the player lays the subtitles out for. */
    @Volatile
    override var outputSize: VideoSize? = null
        private set

    override fun supports(format: PlayerPixelFormat): Boolean = format != PlayerPixelFormat.Opaque
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

    // Called at the time of the picture. The frame belongs to the renderer, which closes it once.
    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean = frame.use {
        val size = frame.size
        outputSize = VideoSize(size.width, size.height)
        val rgba = SoftwareConverter.toRgba(frame as KiteFFmpegVideoFrame, buffers)
        subtitles?.let { draw(it, rgba, size.width, size.height) }
        onPicture(rgba, size.width, size.height)
        true
    }

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        subtitles = overlay
    }

    override fun setViewport(width: Int, height: Int, scale: Float) = Unit
    override fun vsyncIntervalNanos(): Long? = null
    override val events: Flow<RendererEvent> = emptyFlow()
    override fun close() = Unit

    /** The colours of a subtitle image are multiplied by its alpha already. */
    private fun draw(overlay: SubtitleOverlay, rgba: ByteArray, width: Int, height: Int) {
        if (overlay.viewportWidth != width || overlay.viewportHeight != height) return
        for (image in overlay.images) {
            val text = image.bitmap.pixels
            for (y in 0 until image.bitmap.height) for (x in 0 until image.bitmap.width) {
                if (image.x + x !in 0 until width || image.y + y !in 0 until height) continue
                val from = (y * image.bitmap.width + x) * 4
                val to = ((image.y + y) * width + image.x + x) * 4
                val behind = 255 - (text[from + 3].toInt() and 0xFF)
                for (part in 0..2) {
                    val mixed = (text[from + part].toInt() and 0xFF) + (rgba[to + part].toInt() and 0xFF) * behind / 255
                    rgba[to + part] = mixed.coerceAtMost(255).toByte()
                }
            }
        }
    }
}
// end
