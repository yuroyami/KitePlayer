@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreGraphics.CGSizeMake
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLPixelFormatBGRA8Unorm_sRGB
import platform.Metal.MTLPixelFormatRGBA16Float
import platform.QuartzCore.CAMetalLayer

/**
 * One layer, two renderers (#689). A view keeps its Metal layer across a detach or a change of
 * player and makes a new renderer for it, and a renderer that closed in extended range left the
 * layer half-float with its extended-range flag, so the next one inherited HDR state it never asked
 * for and took that format as its standard one.
 */
class MetalLayerReuseTest {

    private class TestFrame(override val colorSpace: ColorSpaceInfo) : VideoFrame {
        override val pts = Pts.Zero
        override val duration: Pts? = null
        override val size = VideoSize(SIZE, SIZE, 1, 1)
        override val pixelFormat = PlayerPixelFormat.Nv12
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation = Generation.Initial
        override fun close() = Unit
    }

    /** A display that goes four times beyond standard white. */
    private class BrightDisplay : HeadroomSource {
        override val potential = 4f
        override val current = 4f
        override val known = true
        override fun refresh() = Unit
        override fun close() = Unit
    }

    private fun grey(): MetalPicture.SoftwarePlanes = MetalPicture.SoftwarePlanes(
        width = SIZE,
        height = SIZE,
        format = PlayerPixelFormat.Nv12,
        planes = listOf(
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE) { 180.toByte() }, SIZE, SIZE),
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE / 2) { 128.toByte() }, SIZE, SIZE / 2),
        ),
    )

    private val pq = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq, fullRange = true)

    private suspend fun MetalVideoRenderer.showOne(frame: VideoFrame) {
        val before = presentedFrames + failedFrames
        present(frame, 0L)
        withTimeoutOrNull(10.seconds) { while (presentedFrames + failedFrames == before) delay(5) }
    }

    @Test
    fun aClosedRendererGivesTheLayerBackAsItFoundIt() = runBlocking {
        val layer = CAMetalLayer()
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        val format = layer.pixelFormat
        val first = MetalVideoRenderer(layer, MetalPictureResolver { grey() }) { BrightDisplay() }
        try {
            first.showOne(TestFrame(pq))
            assertEquals(MTLPixelFormatRGBA16Float, layer.pixelFormat, "the HDR frame did not put the layer in extended range")
        } finally {
            first.close()
        }
        assertEquals(format, layer.pixelFormat, "the layer stayed half-float after its renderer closed")
        assertFalse(layer.wantsExtendedDynamicRangeContent, "the layer kept asking for extended range")

        // The next renderer of the same layer starts from the layer's own standard settings.
        val second = MetalVideoRenderer(layer, MetalPictureResolver { grey() }) { BrightDisplay() }
        try {
            second.setHdrPolicy(io.github.yuroyami.kiteplayer.HdrPolicy.ToneMap)
            second.showOne(TestFrame(pq))
            assertEquals(format, layer.pixelFormat, "a tone mapping renderer drew into a half-float layer")
        } finally {
            second.close()
        }
        assertEquals(format, layer.pixelFormat)
    }

    /** A view with no size filled the warnings with one entry for each frame (#1434). */
    @Test
    fun aLayerWithNoSizeIsSaidOnceAndItsReturnOnce() = runBlocking {
        val layer = CAMetalLayer()
        val renderer = MetalVideoRenderer(layer, MetalPictureResolver { grey() }) { BrightDisplay() }
        val events = mutableListOf<RendererEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        try {
            repeat(10) { renderer.showOne(TestFrame(sdr)) }
            layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
            renderer.showOne(TestFrame(sdr))
            delay(50)
            assertEquals(1, events.count { it is RendererEvent.SurfaceLost }, "$events")
            assertEquals(1, events.count { it is RendererEvent.SurfaceAvailable }, "$events")
        } finally {
            collector.cancel()
            renderer.close()
        }
    }

    /** An sRGB layer would encode the picture twice, and its pipelines did not match (#1434). */
    @Test
    fun aLayerOfAnSrgbFormatIsDrawnAsAPlainOneAndGivenBack() = runBlocking {
        val layer = CAMetalLayer()
        layer.pixelFormat = MTLPixelFormatBGRA8Unorm_sRGB
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        val renderer = MetalVideoRenderer(layer, MetalPictureResolver { grey() }) { BrightDisplay() }
        try {
            renderer.showOne(TestFrame(sdr))
            assertEquals(1L, renderer.presentedFrames)
            assertEquals(MTLPixelFormatBGRA8Unorm, layer.pixelFormat)
        } finally {
            renderer.close()
        }
        assertEquals(MTLPixelFormatBGRA8Unorm_sRGB, layer.pixelFormat)
    }

    /** A paused HDR film stayed as dark as the display was at its first picture (#1433). */
    @Test
    fun aHeldHdrPictureIsDrawnAgainWhenTheDisplayGetsBrighter() = runBlocking {
        val layer = CAMetalLayer()
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        val start = TimeSource.Monotonic.markNow()
        val shown = Channel<Float>(Channel.UNLIMITED)
        val display = object : HeadroomSource {
            var said = 1f
            var changed: () -> Unit = {}
            override val potential = 4f
            override val current: Float get() = said
            override val known = true
            override fun refresh() {
                if (said == 1f && start.elapsedNow() > 300.milliseconds) {
                    said = 4f
                    shown.trySend(said)
                    changed()
                }
            }
            override fun close() = Unit
        }
        val renderer = MetalVideoRenderer(layer, MetalPictureResolver { grey() }) { change -> display.also { it.changed = change } }
        try {
            renderer.showOne(TestFrame(pq))
            assertEquals(4f, withTimeoutOrNull(5.seconds) { shown.receive() }, "nobody read the display while the picture was held")
        } finally {
            renderer.close()
        }
    }

    /** A window that went to another monitor kept the refresh of the first one (#1431). */
    @Test
    fun aChangeOfTheDisplayIsSaidOnce() = runBlocking {
        val layer = CAMetalLayer()
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        val refresh = atomic(16_666_667L)
        val renderer = MetalVideoRenderer(
            layer, MetalPictureResolver { grey() }, dimFlashingLights = { false }, refreshSource = { refresh.value }, headroomSource = { BrightDisplay() },
        )
        val events = mutableListOf<RendererEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        try {
            assertEquals(16_666_667L, renderer.vsyncIntervalNanos())
            renderer.showOne(TestFrame(sdr))
            refresh.value = 8_333_333L
            repeat(3) { renderer.showOne(TestFrame(sdr)) }
            delay(50)
            assertEquals(listOf<RendererEvent>(RendererEvent.VsyncChanged(8_333_333L)), events.filterIsInstance<RendererEvent.VsyncChanged>())
        } finally {
            collector.cancel()
            renderer.close()
        }
    }

    private val sdr = ColorSpaceInfo(ColorMatrix.Bt709, ColorPrimaries.Bt709, ColorTransfer.Bt709, fullRange = true)

    private companion object {
        const val SIZE = 64
    }
}
