@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLPixelFormatRGBA8Unorm
import platform.Metal.MTLRegionMake2D
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a cropped picture shows at its edges (#1440) and a shrunk one of its lines (#1441), with real Metal. */
class MetalScalingTest {

    private class TestFrame(override val size: VideoSize, override val crop: PictureCrop?) : VideoFrame {
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Nv12
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo(
            matrix = ColorMatrix.Bt709,
            primaries = ColorPrimaries.Bt709,
            transfer = ColorTransfer.Bt709,
            fullRange = true,
        )
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation.Initial
        override fun close() = Unit
    }

    private val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")

    private fun picture(width: Int, height: Int, luma: (x: Int, y: Int) -> Int, cr: (row: Int) -> Int = { 128 }) =
        MetalPicture.SoftwarePlanes(
            width = width,
            height = height,
            format = PlayerPixelFormat.Nv12,
            planes = listOf(
                MetalPicture.SoftwarePlanes.Plane(ByteArray(width * height) { luma(it % width, it / width).toByte() }, width, height),
                MetalPicture.SoftwarePlanes.Plane(
                    ByteArray(width * height / 2) { if (it % 2 == 0) 128.toByte() else cr(it / width).toByte() }, width, height / 2,
                ),
            ),
        )

    private fun render(picture: MetalPicture.SoftwarePlanes, crop: PictureCrop?, width: Int, height: Int): ByteArray {
        val target = device.makeTargetTexture(width, height, MTLPixelFormatRGBA8Unorm)
        MetalFrameComposer(device, MTLPixelFormatRGBA8Unorm).encode(
            target, TestFrame(VideoSize(picture.width, picture.height, 1, 1), crop), picture, null, width, height,
        ).waitUntilCompleted()
        return ByteArray(width * height * 4).also { bytes ->
            bytes.usePinned { pinned ->
                target.getBytes(
                    pinned.addressOf(0),
                    bytesPerRow = (width * 4).toULong(),
                    fromRegion = MTLRegionMake2D(0u, 0u, width.toULong(), height.toULong()),
                    mipmapLevel = 0u,
                )
            }
        }
    }

    @Test
    fun anEnlargedCropShowsNothingOfTheHiddenRows() {
        // Grey, with eight red rows under the crop, as an encoder pads 1080 rows to 1088.
        val padded = picture(64, 48, luma = { _, _ -> 128 }, cr = { row -> if (row >= 20) 255 else 128 })
        val shown = render(padded, PictureCrop(bottom = 8), 256, 160)
        for (pixel in 0 until 256 * 160) {
            val (red, green, blue) = List(3) { shown[pixel * 4 + it].toInt() and 0xFF }
            assertTrue(
                abs(red - green) <= 1 && abs(blue - green) <= 1,
                "row ${pixel / 256} shows the hidden red: $red, $green, $blue",
            )
        }
    }

    @Test
    fun aPictureDrawnSmallHasTheAverageOfItsLines() {
        // One white column in every six, drawn at a sixth of the size: each pixel covers one whole
        // period, so all of them have about the same light. Four texels alone give black stripes.
        val lines = picture(1536, 96, luma = { x, _ -> if (x % 6 == 0) 255 else 0 })
        val shown = render(lines, null, 256, 16)
        val row = List(256) { shown[(8 * 256 + it) * 4].toInt() and 0xFF }.subList(8, 248)
        assertTrue(row.max() - row.min() <= 40, "the lines alias: ${row.min()} to ${row.max()}")
        // The first halving averages the signal, as the sampler does on a screen, so a white column
        // beside a black one becomes half of the signal, which is 0.21 of the light.
        val light = row.map { ((it / 255.0 + 0.055) / 1.055).pow(2.4) }.average()
        assertTrue(abs(light - 0.212 / 3) < 0.03, "the picture's light is $light")
    }

    @Test
    fun onlyACropBoundsTheReads() {
        assertContentEquals(FloatArray(4), packVisible(TestFrame(VideoSize(64, 48, 1, 1), null)))
        assertContentEquals(floatArrayOf(0f, 0f, 1f, 0.75f), packVisible(TestFrame(VideoSize(64, 48, 1, 1), PictureCrop(bottom = 12))))
        val whole = floatArrayOf(1f, 1f, 1f, 0f, 0f, 1f, 0f, 0f)
        assertEquals(6f, texelsPerPixel(whole, 1536, 96, 256, 16))
        assertEquals(1f, texelsPerPixel(whole, 1536, 96, 1536, 96))
    }
}
