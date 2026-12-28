package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoColorMatrix
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Compose canvas renderer says whether it applies picture controls, and what it draws must
 * agree (#722): the engine warns the viewer from that flag alone.
 */
class KiteVideoCapabilityTest {
    init { useSkiaGraphics() }

    /** A mid-grey picture drawn as the canvas path draws it, with [filter], read at its centre. */
    private fun drawnGrey(filter: ColorFilter?): Int {
        val grey = FrameImagePool().imageFor(ByteArray(4 * 4 * 4) { if (it % 4 == 3) -1 else 0x80.toByte() }, 4, 4).image
        val layout = videoLayout(40, 40, VideoSize(4, 4), 0)!!
        val target = ImageBitmap(40, 40)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(target), Size(40f, 40f)) {
            drawVideoPicture(grey, layout, false, FilterQuality.None, colorFilter = filter)
        }
        val pixels = IntArray(40 * 40)
        target.readPixels(pixels)
        return pixels[20 * 40 + 20] and 0xFF
    }

    @Test
    fun theFlagSaysWhetherABrighterPictureIsDrawnBrighter() {
        val state = KiteVideoState()
        try {
            val frame = KiteVideoFrame(ImageBitmap(4, 4), VideoSize(4, 4), 0)
            val plain = drawnGrey(state.pictureFilterFor(frame))
            state.renderer.setAdjustments(VideoAdjustments(brightness = 0.3f))
            val brighter = drawnGrey(state.pictureFilterFor(frame))
            val applies = state.renderer.appliesAdjustments
            assertEquals(applies, brighter != plain, "appliesAdjustments is $applies and the picture read $plain then $brighter")
        } finally {
            state.renderer.close()
        }
    }

    /** The colour matrix has no power curve, and the gamma was left out with nothing said (#1424). */
    @Test
    fun aGammaIsDrawnAfterTheMatrix() {
        val state = KiteVideoState()
        try {
            val frame = KiteVideoFrame(ImageBitmap(4, 4), VideoSize(4, 4), 0)
            assertTrue(state.renderer.appliesGamma)
            state.renderer.setAdjustments(VideoAdjustments(gamma = 2f))
            assertEquals(181, drawnGrey(state.pictureFilterFor(frame)), "the square root of 128 / 255, times 255")
            state.renderer.setAdjustments(VideoAdjustments(contrast = 0f, gamma = 2f))
            assertEquals(180, drawnGrey(state.pictureFilterFor(frame)), 2)
        } finally {
            state.renderer.close()
        }
    }

    @Test
    fun theColourMatrixIsDrawn() {
        val state = KiteVideoState()
        try {
            val frame = KiteVideoFrame(ImageBitmap(4, 4), VideoSize(4, 4), 0)
            state.renderer.setAdjustments(VideoAdjustments(colors = VideoColorMatrix.Inverted))
            assertEquals(127, drawnGrey(state.pictureFilterFor(frame)), 1)
            state.renderer.setAdjustments(VideoAdjustments(colors = VideoColorMatrix.Sepia))
            assertEquals(120, drawnGrey(state.pictureFilterFor(frame)), 1)
            state.renderer.setAdjustments(VideoAdjustments(colors = VideoColorMatrix.Identity))
            assertEquals(null, state.pictureFilterFor(frame))
        } finally {
            state.renderer.close()
        }
    }

    private fun assertEquals(expected: Int, actual: Int, within: Int) =
        assertTrue(abs(expected - actual) <= within, "expected $expected and read $actual")

    /** A frame is reported once, when a node has drawn it, however often it is drawn (#1423). */
    @Test
    fun aDrawnFrameIsReportedOnce() = runBlocking {
        val state = KiteVideoState(
            convert = { frame -> ByteArray(frame.size.width * frame.size.height * 4) },
            makeImage = { _, width, height -> FrameImage(ImageBitmap(width, height)) },
            releaseImages = {},
        )
        try {
            assertTrue(state.renderer.present(GreyFrame(), 0L))
            withTimeout(10_000) { while (state.frame.value == null) delay(2) }
            repeat(2) {
                val drawn = state.acquireFrameForDraw()!!
                state.frameDrawFinished(drawn, recorded = true)
            }
            val told = state.renderer.events
            assertEquals(Pts(40_000), withTimeout(10_000) { told.filterIsInstance<RendererEvent.FramePresented>().first() }.pts)
            assertEquals(null, withTimeoutOrNull(200) { told.filterIsInstance<RendererEvent.FramePresented>().drop(1).first() })
        } finally {
            state.renderer.close()
        }
    }

    private class GreyFrame : VideoFrame {
        override val pts: Pts = Pts(40_000)
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(4, 4)
        override val rotationDegrees: Int = 0
        override val hardwareSurface: HwSurfaceKind? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val generation: Generation = Generation(0)
        override fun close() = Unit
    }
}
