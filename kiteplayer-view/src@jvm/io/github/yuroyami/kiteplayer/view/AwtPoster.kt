package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoScale
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.Timer
import kotlin.time.Duration

/**
 * The poster of a [KitePlayerAwtView], painted over each frame like the controls, because nothing else shows above a native
 * canvas. [draw] runs on the event thread, and [paint] on the thread that paints the frame. [repaint] asks for one.
 */
internal class AwtPoster(private val repaint: () -> Unit) : AwtControlsPainter {
    private class Shown(val picture: Image, val scale: VideoScale)

    @Volatile private var shown: Shown? = null

    /** When the fade began on the clock of [System.nanoTime], or null while the poster stands. */
    @Volatile private var fadesSince: Long? = null

    @Volatile private var fade: Duration = Duration.ZERO
    private var timer: Timer? = null

    /** Whether a frame needs the poster drawn into it. */
    val isVisible: Boolean get() = shown != null

    fun draw(look: PosterLook<Image>, over: Duration) {
        val picture = look.picture
        if (look.shown && picture != null) {
            stopFade()
            shown = Shown(picture, look.scale)
        } else {
            if (shown == null || timer != null) return
            fade = over
            fadesSince = System.nanoTime()
            timer = Timer(FADE_STEP_MILLIS) {
                if (opacity() <= 0f) {
                    stopFade()
                    shown = null
                }
                repaint()
            }.also { it.start() }
        }
        repaint()
    }

    fun close() = stopFade()

    private fun stopFade() {
        timer?.stop()
        timer = null
        fadesSince = null
    }

    private fun opacity(): Float {
        val since = fadesSince ?: return 1f
        val length = fade.inWholeNanoseconds
        return if (length == 0L) 0f else (1f - (System.nanoTime() - since).toFloat() / length).coerceIn(0f, 1f)
    }

    override fun paint(graphics: Graphics2D, width: Int, height: Int) {
        val now = shown ?: return
        val opacity = opacity()
        if (opacity <= 0f) return
        val own = graphics.create() as Graphics2D
        try {
            if (opacity < 1f) own.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, opacity)
            own.color = Color.BLACK
            own.fillRect(0, 0, width, height)
            val storedWidth = now.picture.getWidth(null)
            val storedHeight = now.picture.getHeight(null)
            // A Toolkit image that still loads has no size yet, and a paint cannot wait for it.
            if (storedWidth <= 0 || storedHeight <= 0) return
            val across = width.toDouble() / storedWidth
            val down = height.toDouble() / storedHeight
            val even = if (now.scale == VideoScale.Fill) maxOf(across, down) else minOf(across, down)
            val wide = if (now.scale == VideoScale.Stretch) width else (storedWidth * even).toInt()
            val high = if (now.scale == VideoScale.Stretch) height else (storedHeight * even).toInt()
            own.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            own.drawImage(now.picture, (width - wide) / 2, (height - high) / 2, wide, high, null)
        } finally {
            own.dispose()
        }
    }

    private companion object {
        const val FADE_STEP_MILLIS = 16
    }
}

/** The picture in [bytes], or null for one that ImageIO cannot read. */
internal fun pictureOf(bytes: ByteArray): Image? = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
