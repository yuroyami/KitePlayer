package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * The buffer behind the video Surface (#1001). A buffer that followed the Surface's layout was
 * resized on a switch from Fit to Fill, and Android showed the last picture at its old size in the
 * top left corner until the next frame. The buffer now follows the picture alone.
 */
class SurfaceBufferSizeTest {

    @Test
    fun fitAndFillMoveTheSurfaceButKeepItsBuffer() {
        // The case of the report: a 16:9 video in a portrait view.
        val picture = VideoSize(1920, 1080)
        val fit = videoBounds(1080, 2400, picture.displayAspect, VideoScale.Fit)!!
        val fill = videoBounds(1080, 2400, picture.displayAspect, VideoScale.Fill)!!
        assertNotEquals(fit.width, fill.width, "the layout changes between the two modes")
        assertEquals(VideoSize(1920, 1080), surfaceBufferSize(picture, 0))
    }

    @Test
    fun theBufferHasTheShapeOfTheLaidOutSurface() {
        // The compositor scales the buffer to the Surface, so the two must have the same shape, or
        // the picture is stretched.
        val picture = VideoSize(1920, 1080)
        val buffer = surfaceBufferSize(picture, 0)!!
        for (mode in listOf(VideoScale.Fit, VideoScale.Fill)) {
            val bounds = videoBounds(1080, 2400, picture.displayAspect, mode)!!
            assertEquals(
                bounds.width.toFloat() / bounds.height,
                buffer.width.toFloat() / buffer.height,
                0.01f,
                "$mode",
            )
        }
    }

    @Test
    fun anAnamorphicPictureTakesItsShownWidth() {
        // 720 stored columns shown 1024 wide.
        assertEquals(VideoSize(1024, 576), surfaceBufferSize(VideoSize(720, 576, 64, 45), 0))
    }

    @Test
    fun aQuarterTurnSwapsTheSides() {
        assertEquals(VideoSize(1080, 1920), surfaceBufferSize(VideoSize(1920, 1080), 90))
        assertEquals(VideoSize(1080, 1920), surfaceBufferSize(VideoSize(1920, 1080), 270))
        assertEquals(VideoSize(1920, 1080), surfaceBufferSize(VideoSize(1920, 1080), 180))
    }

    @Test
    fun aPictureLargerThanTheLimitKeepsItsShape() {
        assertEquals(VideoSize(4096, 2304), surfaceBufferSize(VideoSize(7680, 4320), 0))
        assertEquals(VideoSize(4096, 2160), surfaceBufferSize(VideoSize(4096, 2160), 0))
    }

    @Test
    fun noPictureGivesNoBuffer() {
        assertNull(surfaceBufferSize(VideoSize(0, 1080), 0))
        assertNull(surfaceBufferSize(VideoSize(1920, 0), 0))
        assertNull(surfaceBufferSize(VideoSize(1920, 1080, 0, 1), 0))
    }
}
