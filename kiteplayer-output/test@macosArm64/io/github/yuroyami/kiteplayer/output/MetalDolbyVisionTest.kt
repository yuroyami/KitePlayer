@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping
import io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.Curve
import io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping.Piece
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLRegionMake2D
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Metal shader composes a Dolby Vision profile 5 picture as [DolbyVisionReshaping.compose]
 * does (#459), on this Mac's GPU. The reference picture is the same composition done in Kotlin
 * and drawn as RGBA, so the two differ only by the 8-bit rounding of the reference.
 */
class MetalDolbyVisionTest {

    private class TestFrame(
        override val pixelFormat: PlayerPixelFormat,
        override val dolbyVision: DolbyVisionReshaping?,
    ) : VideoFrame {
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(SIZE, SIZE, 1, 1)
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation.Initial
        override fun close() = Unit
    }

    /** A reshaping with every kind of piece: two polynomial spans on I, an order 2 MMR on P, a curve on T. */
    private val reshaping = DolbyVisionReshaping(
        curves = listOf(
            Curve(floatArrayOf(0f, 0.5f, 1f), listOf(Piece.Polynomial(0f, 1f, 0f), Piece.Polynomial(0.05f, 0.85f, 0.05f))),
            Curve(
                floatArrayOf(0f, 1f),
                listOf(
                    Piece.Mmr(
                        order = 2,
                        constant = 0.02f,
                        coefficients = floatArrayOf(
                            0.01f, 0.95f, 0.02f, 0.03f, -0.02f, 0.01f, 0.005f,
                            -0.01f, 0.02f, 0f, 0.01f, 0f, -0.01f, 0f,
                        ),
                    ),
                ),
            ),
            Curve(floatArrayOf(0.02f, 0.98f), listOf(Piece.Polynomial(0.01f, 0.97f, 0.02f))),
        ),
        offset = floatArrayOf(0f, 0.5f, 0.5f),
        // ICtCp to L'M'S', and LMS to BT.2020 RGB, which is what a profile 5 RPU carries in effect.
        nonlinear = floatArrayOf(1f, 0.0086090f, 0.1110296f, 1f, -0.0086090f, -0.1110296f, 1f, 0.5600313f, -0.3206272f),
        linear = floatArrayOf(3.4366066f, -2.5064522f, 0.0698455f, -0.7913302f, 1.9836004f, -0.1922702f, -0.0259499f, -0.0989137f, 1.1248636f),
    )

    /** The base layer's I, P and T at a luma pixel, as 10-bit codes. Chroma is the same across each 8 by 8 block. */
    private fun codes(x: Int, y: Int): Triple<Int, Int, Int> {
        val i = (100 + 820.0 * (x + y * SIZE) / (SIZE * SIZE - 1)).roundToInt()
        val p = (64 + 896 * ((x / BLOCK) + 0.5) / (SIZE / BLOCK)).roundToInt()
        val t = (960 - 896 * ((y / BLOCK) + 0.5) / (SIZE / BLOCK)).roundToInt()
        return Triple(i, p, t)
    }

    private fun basePicture(): MetalPicture.SoftwarePlanes {
        fun plane(width: Int, height: Int, code: (x: Int, y: Int) -> Int): MetalPicture.SoftwarePlanes.Plane {
            val bytes = ByteArray(width * height * 2)
            for (y in 0 until height) for (x in 0 until width) {
                val value = code(x, y)
                bytes[(y * width + x) * 2] = value.toByte()
                bytes[(y * width + x) * 2 + 1] = (value shr 8).toByte()
            }
            return MetalPicture.SoftwarePlanes.Plane(bytes, width * 2, height)
        }
        val half = SIZE / 2
        return MetalPicture.SoftwarePlanes(
            SIZE, SIZE, PlayerPixelFormat.Yuv420p10le,
            listOf(
                plane(SIZE, SIZE) { x, y -> codes(x, y).first },
                plane(half, half) { x, y -> codes(x * 2, y * 2).second },
                plane(half, half) { x, y -> codes(x * 2, y * 2).third },
            ),
        )
    }

    private fun referencePicture(): MetalPicture.SoftwarePlanes {
        val bytes = ByteArray(SIZE * SIZE * 4)
        for (y in 0 until SIZE) for (x in 0 until SIZE) {
            val (i, p, t) = codes(x, y)
            val rgb = reshaping.compose(i / 1023f, p / 1023f, t / 1023f)
            for (c in 0 until 3) bytes[(y * SIZE + x) * 4 + c] = (rgb[c] * 255f).roundToInt().toByte()
            bytes[(y * SIZE + x) * 4 + 3] = -1
        }
        return MetalPicture.SoftwarePlanes(SIZE, SIZE, PlayerPixelFormat.Rgba, listOf(MetalPicture.SoftwarePlanes.Plane(bytes, SIZE * 4, SIZE)))
    }

    /** Draws [picture] at its own size, no tone map, and reads back red, green and blue, top row first. */
    private fun render(composer: MetalFrameComposer, frame: VideoFrame, picture: MetalPicture): IntArray {
        val target = composer.device.makeTargetTexture(SIZE, SIZE)
        composer.encode(target, frame, picture, null, SIZE, SIZE).waitUntilCompleted()
        val bgra = ByteArray(SIZE * SIZE * 4)
        bgra.usePinned { pinned ->
            target.getBytes(
                pinned.addressOf(0),
                bytesPerRow = (SIZE * 4).toULong(),
                fromRegion = MTLRegionMake2D(0u, 0u, SIZE.toULong(), SIZE.toULong()),
                mipmapLevel = 0u,
            )
        }
        return IntArray(SIZE * SIZE * 3) { n ->
            val pixel = n / 3
            bgra[pixel * 4 + 2 - n % 3].toInt() and 0xFF
        }
    }

    @Test
    fun theShaderComposesAsTheReferenceDoes() {
        val composer = MetalFrameComposer(checkNotNull(MTLCreateSystemDefaultDevice()) { "no Metal device" })
        try {
            val got = render(composer, TestFrame(PlayerPixelFormat.Yuv420p10le, reshaping), basePicture())
            val want = render(composer, TestFrame(PlayerPixelFormat.Rgba, null), referencePicture())
            var worst = 0
            val seen = HashSet<Int>()
            // Inside each block only, where the chroma the sampler blends is the block's own.
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                if (x % BLOCK !in 2..5 || y % BLOCK !in 2..5) continue
                for (c in 0 until 3) {
                    val at = (y * SIZE + x) * 3 + c
                    worst = maxOf(worst, abs(got[at] - want[at]))
                    seen += want[at]
                }
            }
            assertTrue(seen.size > 40, "the fixture spans the range rather than clipping: ${seen.size} levels")
            assertTrue(worst <= 1, "the shader's composition differs from the reference by $worst levels")
        } finally {
            composer.close()
        }
    }

    @Test
    fun aPictureThatIsNotDolbyVisionDrawsAsBefore() {
        val composer = MetalFrameComposer(checkNotNull(MTLCreateSystemDefaultDevice()) { "no Metal device" })
        try {
            val picture = basePicture()
            val before = render(composer, TestFrame(PlayerPixelFormat.Yuv420p10le, null), picture)
            render(composer, TestFrame(PlayerPixelFormat.Yuv420p10le, reshaping), picture)
            val after = render(composer, TestFrame(PlayerPixelFormat.Yuv420p10le, null), picture)
            assertTrue(before.contentEquals(after), "a composed frame leaves nothing behind for the next")
        } finally {
            composer.close()
        }
    }

    private companion object {
        const val SIZE = 64
        const val BLOCK = 8
    }
}
