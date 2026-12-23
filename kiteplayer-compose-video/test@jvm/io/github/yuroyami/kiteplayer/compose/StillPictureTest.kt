package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.unit.IntSize
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A cover costs about one picture of the size that is drawn (#1442). */
class StillPictureTest {
    init { useSkiaGraphics() }

    private class Cover(side: Int) : VideoFrame {
        val closes = AtomicInteger()
        override val pts: Pts = Pts(0)
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(side, side)
        override val rotationDegrees: Int = 0
        override val hardwareSurface: HwSurfaceKind? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val generation: Generation = Generation(0)
        override fun close() { closes.incrementAndGet() }
    }

    private suspend fun waitFor(what: () -> Boolean) = withTimeout(20_000) { while (!what()) delay(2) }

    @Test
    fun aCoverIsHeldAtTheSizeItIsDrawn() = runBlocking {
        val images = LiveFrames()
        val converted = AtomicInteger()
        val trims = AtomicInteger()
        val state = KiteVideoState(
            convert = { frame ->
                converted.incrementAndGet()
                ByteArray(frame.size.width * frame.size.height * 4) { -1 }
            },
            makeImage = images::imageFor,
            releaseImages = images::release,
            trimConverter = { trims.incrementAndGet() },
        )
        val cover = Cover(3000)
        try {
            state.renderer.setViewport(1000, 1000, 1f)
            assertTrue(state.renderer.present(cover, 0L))
            waitFor { state.frame.value != null && trims.get() == 1 }
            val shown = state.frame.value!!
            assertEquals(IntSize(1000, 1000), IntSize(shown.image.width, shown.image.height))
            assertEquals(VideoSize(3000, 3000), shown.size, "the layout still knows the cover's own size")
            assertFalse(images.holdsLiveImages)

            // The view grows, so the cover is made again from the frame that was kept.
            assertEquals(0, cover.closes.get())
            state.renderer.setViewport(2000, 2000, 1f)
            waitFor { state.frame.value !== shown }
            assertEquals(3000, state.frame.value!!.image.width, "two thirds of a side is most of the picture")
            assertEquals(2, converted.get())
            assertFalse(images.holdsLiveImages)
            waitFor { cover.closes.get() == 1 }
        } finally {
            state.renderer.close()
        }
        assertEquals(1, cover.closes.get())
    }

    @Test
    fun aCoverTakenOffIsClosedAndNotMadeAgain() = runBlocking {
        val images = LiveFrames()
        val converted = AtomicInteger()
        val state = KiteVideoState(
            convert = { frame ->
                converted.incrementAndGet()
                ByteArray(frame.size.width * frame.size.height * 4)
            },
            makeImage = images::imageFor,
            releaseImages = images::release,
        )
        val cover = Cover(600)
        try {
            state.renderer.setViewport(100, 100, 1f)
            assertTrue(state.renderer.present(cover, 0L))
            waitFor { state.frame.value != null }
            state.renderer.clearPicture()
            waitFor { cover.closes.get() == 1 }
            state.renderer.setViewport(600, 600, 1f)
            delay(50)
            assertEquals(null, state.frame.value)
            assertEquals(1, converted.get())
        } finally {
            state.renderer.close()
        }
        assertEquals(1, cover.closes.get())
    }

    @Test
    fun theSecondPictureOfASizeTakesTheLiveImages() {
        var now = 0L
        val images = LiveFrames { now }
        val picture = ByteArray(4 * 4 * 4) { -1 }
        images.imageFor(picture, 4, 4)
        assertFalse(images.holdsLiveImages)
        now += 40_000_000
        images.imageFor(picture, 4, 4)
        assertTrue(images.holdsLiveImages, "a video writes two images in turn")
        now += STILL_AFTER_NANOS
        images.imageFor(picture, 4, 4)
        assertFalse(images.holdsLiveImages, "the next cover of the same size is one picture again")
    }

    @Test
    fun theSizeFollowsWhatTheViewShows() {
        fun size(
            side: VideoSize = VideoSize(3000, 3000),
            turn: Int = 0,
            width: Int = 1000,
            height: Int = 1000,
            mode: VideoScale = VideoScale.Fit,
            transform: VideoTransform = VideoTransform.Identity,
        ) = stillPixelSize(side, turn, width, height, mode, transform)

        assertEquals(IntSize(1000, 1000), size())
        assertEquals(IntSize(500, 500), size(width = 500))
        assertEquals(IntSize(1000, 1000), size(width = 500, mode = VideoScale.Fill))
        assertEquals(IntSize(500, 1000), size(width = 500, mode = VideoScale.Stretch))
        assertEquals(IntSize(2000, 2000), size(transform = VideoTransform(zoom = 2f)))
        assertEquals(null, size(width = 2500, height = 2500), "most of the picture is shown")
        assertEquals(null, size(width = 0), "no view yet")
        assertEquals(IntSize(1000, 500), size(VideoSize(4000, 2000), turn = 90, width = 500, height = 1000))
        assertEquals(IntSize(1000, 500), size(VideoSize(4000, 2000), width = 500, height = 1000, transform = VideoTransform(rotationDegrees = 90)))
    }

    @Test
    fun aSmallerPictureIsTheAverageOfTheArea() {
        // Lines one pixel wide, at a third of the size and at two and a half times smaller.
        val lines = ByteArray(30 * 30 * 4) { if (it % 4 == 3 || (it / 4) % 30 % 2 == 0) -1 else 0 }
        val third = areaAveraged(lines, 30, 30, 10, 10)
        assertEquals(170, third[0].toInt() and 0xFF)
        assertEquals(85, third[4].toInt() and 0xFF)
        assertEquals(255, third[3].toInt() and 0xFF)
        val uneven = areaAveraged(lines, 30, 30, 12, 12)
        // The first pixel covers two lit columns of three, and half of the third: 1.5 of 2.5.
        assertEquals(153, uneven[0].toInt() and 0xFF)
        val flat = areaAveraged(ByteArray(31 * 17 * 4) { 77 }, 31, 17, 9, 5)
        assertTrue(flat.indices.all { it % 4 == 3 || flat[it].toInt() == 77 }, "a flat picture stays flat")
    }
}
