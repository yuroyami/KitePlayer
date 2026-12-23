package io.github.yuroyami.kiteplayer.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The desktop renderer's last step, which had no test at all.
 *
 * On the JVM the pure-Compose path is not the experimental sibling it is on Android and iOS, it is
 * the ONLY path that draws: `KitePlayerSurface` on this target is an empty box, because there is no
 * desktop equivalent of a SurfaceView to hand a native renderer. Synkplay's desktop build ships one
 * engine now and it renders through here, so this seam carries the whole picture.
 *
 * Decoding is proven elsewhere (`DesktopPlaybackTest` opens a real device and plays). What this
 * suite covers is the hand-off nothing else touches: RGBA bytes to a live image to a Compose
 * `ImageBitmap`, at the exact sizes and strides the renderer uses.
 */
class DesktopFrameImageTest {
    init { useSkiaGraphics() }

    private fun rgba(width: Int, height: Int, tint: Int): ByteArray =
        ByteArray(width * height * 4) { i ->
            when (i % 4) {
                0 -> tint.toByte()
                1 -> (255 - tint).toByte()
                2 -> ((i / 4) % 256).toByte()
                else -> 0xFF.toByte()
            }
        }

    @Test
    fun `a frame becomes an image bitmap of exactly the frame's size`() {
        val pool = FrameImagePool()
        try {
            val image = pool.imageFor(rgba(320, 180, 64), 320, 180)
            assertEquals(320, image.image.width)
            assertEquals(180, image.image.height)
        } finally {
            pool.release()
        }
    }

    @Test
    fun `a full 1080p frame survives the raster, which is the size that actually plays`() {
        val pool = FrameImagePool()
        try {
            val image = pool.imageFor(rgba(1920, 1080, 200), 1920, 1080)
            assertEquals(1920, image.image.width)
            assertEquals(1080, image.image.height)
        } finally {
            pool.release()
        }
    }

    @Test
    fun `two frames in a row are two images`() {
        // The pool writes two live images in turn. If two frames in a row shared one, the picture
        // would show the newest frame under the facts of the frame before it.
        val pool = FrameImagePool()
        try {
            val first = pool.imageFor(rgba(64, 64, 10), 64, 64)
            val second = pool.imageFor(rgba(64, 64, 250), 64, 64)
            assertTrue(first.image !== second.image, "two frames must not share one bitmap")
        } finally {
            pool.release()
        }
    }

    @Test
    fun `a subtitle overlay rasterises at its own size, independently of the video frame`() {
        val overlay = overlayImageBitmap(rgba(200, 40, 128), 200, 40)
        assertEquals(200, overlay.width)
        assertEquals(40, overlay.height)
    }

    @Test
    fun `a published frame keeps its own pixels after the next frame is written`() {
        val pool = FrameImagePool()
        try {
            // The first picture of a size is a plain image, and playback starts with the next.
            pool.imageFor(rgba(4, 4, 1), 4, 4)
            val first = pool.imageFor(rgba(4, 4, 10), 4, 4)
            val second = pool.imageFor(rgba(4, 4, 250), 4, 4)
            assertEquals(10, red(first.image), "the first frame draws its own pixels, not the newest")
            assertEquals(250, red(second.image))
            // The third frame goes into the first image again, so no frame allocates.
            val third = pool.imageFor(rgba(4, 4, 99), 4, 4)
            assertTrue(third.image === first.image, "the pool writes its two images in turn")
            assertEquals(99, red(third.image))
        } finally {
            pool.release()
        }
    }

    @Test
    fun `an overlay keeps its premultiplied pixels and is not premultiplied again`() {
        // White at half alpha, premultiplied: every byte is 0x80.
        val overlay = overlayImageBitmap(ByteArray(2 * 2 * 4) { 0x80.toByte() }, 2, 2)
        val target = androidx.compose.ui.graphics.ImageBitmap(2, 2)
        androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
            androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr,
            androidx.compose.ui.graphics.Canvas(target), androidx.compose.ui.geometry.Size(2f, 2f),
        ) {
            drawRect(androidx.compose.ui.graphics.Color.Black)
            drawImage(overlay)
        }
        val pixels = IntArray(4)
        target.readPixels(pixels)
        val grey = (pixels[0] shr 16) and 0xFF
        assertTrue(grey in 127..129, "half-alpha white over black is mid grey, got $grey")
    }

    private fun red(image: androidx.compose.ui.graphics.ImageBitmap): Int {
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        return (pixels[0] shr 16) and 0xFF
    }

    @Test
    fun `releasing an empty pool is safe, which is the teardown path after a failed open`() {
        FrameImagePool().release()
    }
}
