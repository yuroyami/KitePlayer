package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The lost-frame count of the native video view, through a fake codec that releases frames (#139). */
class MediaCodecLostFramesTest {

    /** A MediaCodec frame whose release the test answers, as the decoder and its callbacks would. */
    private class FakeCodecFrame(override val target: MediaCodecSurfaceTarget, ptsUs: Long) : DirectSurfaceVideoFrame {
        override val pts: Pts = Pts(ptsUs)
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(4, 2)
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Opaque
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val hardwareSurface: HwSurfaceKind = HwSurfaceKind.MediaCodecBuffer
        override val generation: Generation = Generation(0)

        var report: MediaCodecDisplayReport? = null
        var released: ((Boolean) -> Unit)? = null

        override fun renderAt(
            targetNanos: Long,
            beforeRender: (renderTimestampNanos: Long) -> Unit,
            onRenderFailed: (renderTimestampNanos: Long) -> Unit,
            displayReport: MediaCodecDisplayReport?,
            onReleased: (rendered: Boolean) -> Unit,
        ): Boolean {
            report = displayReport
            released = onReleased
            return true
        }

        override fun close() {}
    }

    /** A software frame of 4 by 2 RGBA pixels. */
    private class SoftwareFrame : io.github.yuroyami.kiteplayer.spi.VideoFrame {
        override val pts: Pts = Pts(0)
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(4, 2)
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation(0)
        override fun close() {}
    }

    /** A canvas that draws nothing and a target that always lends it. */
    private class QuietTarget : CanvasTarget {
        private val canvas = object : TargetCanvas {
            override val width: Int = 4
            override val height: Int = 2
            override fun clearToBlack() {}
            override fun drawFrame(rgba: ByteArray, sourceWidth: Int, sourceHeight: Int, layout: FrameLayout) {}
            override fun drawOverlayImage(
                bitmap: io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap, left: Float, top: Float,
                drawWidth: Float, drawHeight: Float, contentHash: Long, imageIndex: Int,
            ) {}
        }
        override fun isValid(): Boolean = true
        override fun lock(): TargetCanvas = canvas
        override fun post(canvas: TargetCanvas) {}
        override fun release() {}
    }

    private fun renderer(sdkInt: Int): Pair<AndroidSurfaceVideoRenderer, MediaCodecSurfaceTarget> {
        val codec = MediaCodecSurfaceTarget()
        val renderer = AndroidSurfaceVideoRenderer(
            convert = { ByteArray(0) },
            target = SwitchingSurfaceCanvasTarget(codec),
            codecTarget = codec,
            sdkInt = sdkInt,
        )
        return renderer to codec
    }

    @Test
    fun `from Android 14 a released frame with no rendered callback counts as lost`() = runBlocking {
        val (renderer, codec) = renderer(sdkInt = 34)
        try {
            val first = FakeCodecFrame(codec, 0L)
            val second = FakeCodecFrame(codec, 41_708L)
            assertTrue(renderer.present(first, targetNanos = 0L))
            assertTrue(renderer.present(second, targetNanos = 41_708_000L))
            first.released!!(true)
            second.released!!(true)

            // The codec reports the second frame shown and never the first, as the ledger answers.
            assertNotNull(first.report, "a frame on Android 14 waits for the rendered callback").lost()
            assertNotNull(second.report).displayed(atNanos = 5L)

            assertEquals(1L, renderer.lostFrames, "the frame with no callback was lost")
            assertEquals(1L, renderer.presentedFrames)
            assertEquals(1L, renderer.failedFrames, "a lost frame still counts as failed")
        } finally {
            renderer.close()
        }
    }

    @Test
    fun `from Android 14 a software frame makes the lost count unknown`() = runBlocking {
        val renderer = AndroidSurfaceVideoRenderer(
            convert = { ByteArray(4 * 2 * 4) },
            target = QuietTarget(),
            codecTarget = MediaCodecSurfaceTarget(),
            sdkInt = 34,
        )
        try {
            assertEquals(0L, renderer.lostFrames)
            assertTrue(renderer.present(SoftwareFrame(), targetNanos = 0L))
            val startedAt = System.nanoTime()
            while (renderer.presentedFrames < 1L) {
                check(System.nanoTime() - startedAt < 5_000_000_000L) { "the software frame was never drawn" }
                Thread.sleep(1)
            }
            // A posted canvas gets no report for each frame, and the compositor can still drop it.
            assertNull(renderer.lostFrames, "unknown once a frame with no report was shown, not 0")
        } finally {
            renderer.close()
        }
    }

    @Test
    fun `below Android 14 the lost count reads unknown`() = runBlocking {
        val (renderer, codec) = renderer(sdkInt = 33)
        try {
            val frame = FakeCodecFrame(codec, 0L)
            assertTrue(renderer.present(frame, targetNanos = 0L))
            frame.released!!(true)

            assertNull(frame.report, "no callback is promised for each frame, so nothing waits for one")
            assertNull(renderer.lostFrames, "unknown, not 0")
            assertEquals(1L, renderer.presentedFrames)
        } finally {
            renderer.close()
        }
    }
}
