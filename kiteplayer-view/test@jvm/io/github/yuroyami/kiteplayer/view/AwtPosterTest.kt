package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoScale
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The poster as the desktop view paints it over a frame (#1728). */
class AwtPosterTest {
    private val red = BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB).also { image ->
        image.createGraphics().run { color = Color.RED; fillRect(0, 0, 10, 10); dispose() }
    }
    private val repaints = AtomicInteger()
    private val poster = AwtPoster { repaints.incrementAndGet() }

    /** The colours at the left edge and in the middle of a white frame twice as wide as high, with the poster over it. */
    private fun frame(): Pair<Color, Color> {
        val frame = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
        frame.createGraphics().run { color = Color.WHITE; fillRect(0, 0, 200, 100); poster.paint(this, 200, 100); dispose() }
        return Color(frame.getRGB(5, 50)) to Color(frame.getRGB(100, 50))
    }

    private fun show(scale: VideoScale) = poster.draw(PosterLook(red, scale, true), 100.milliseconds)

    @Test
    fun thePosterFitsAsTheFilmDoes() {
        assertEquals(Color.WHITE to Color.WHITE, frame())
        show(VideoScale.Fit)
        assertEquals(Color.BLACK to Color.RED, frame())
        show(VideoScale.Fill)
        assertEquals(Color.RED to Color.RED, frame())
        show(VideoScale.Stretch)
        assertEquals(Color.RED to Color.RED, frame())
    }

    @Test
    fun itFadesAwayAndAPosterThatComesBackStopsTheFade() {
        show(VideoScale.Fit)
        poster.draw(PosterLook(red, VideoScale.Fit, false), 400.milliseconds)
        Thread.sleep(150)
        val half = frame().first.red
        assertTrue(half in 1..254, "no fade at $half")
        show(VideoScale.Fit)
        Thread.sleep(500)
        assertEquals(Color.BLACK to Color.RED, frame())
        poster.draw(PosterLook(null, VideoScale.Fit, false), Duration.ZERO)
        repeat(100) { if (poster.isVisible) Thread.sleep(20) }
        assertTrue(!poster.isVisible)
        assertEquals(Color.WHITE to Color.WHITE, frame())
        val settled = repaints.get()
        Thread.sleep(100)
        assertEquals(settled, repaints.get(), "the fade goes on for nobody")
    }

    @Test
    fun aCoverIsReadFromItsBytes() {
        val bytes = ByteArrayOutputStream().also { ImageIO.write(red, "png", it) }.toByteArray()
        assertEquals(10, assertNotNull(pictureOf(bytes)).getWidth(null))
        assertNull(pictureOf(byteArrayOf(1, 2, 3)))
    }
}
