@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.RenderQuality
import io.github.yuroyami.kiteplayer.VideoScaler
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.subtitle.CoverageMask
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLRegionMake2D
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The composer proved offscreen with REAL Metal on the host: known YUV values render to
 * known sRGB within tolerance, the colour matrix uniform is demonstrably live, the letterbox
 * clears what it does not cover, and an overlay draws above the picture. This suite is the seed
 * the colour instrument grows from.
 */
class MetalFrameComposerTest {

    private class TestFrame(
        width: Int,
        height: Int,
        override val colorSpace: ColorSpaceInfo,
        override val rotationDegrees: Int = 0,
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Nv12,
    ) : VideoFrame {
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(width, height, 1, 1)
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation.Initial
        override fun close() = Unit
    }

    private fun solidNv12(width: Int, height: Int, y: Int, cb: Int, cr: Int): MetalPicture.SoftwarePlanes {
        val luma = ByteArray(width * height) { y.toByte() }
        val chroma = ByteArray(width * height / 2)
        var i = 0
        while (i < chroma.size) {
            chroma[i] = cb.toByte()
            chroma[i + 1] = cr.toByte()
            i += 2
        }
        return MetalPicture.SoftwarePlanes(
            width = width,
            height = height,
            format = PlayerPixelFormat.Nv12,
            planes = listOf(
                MetalPicture.SoftwarePlanes.Plane(luma, width, height),
                MetalPicture.SoftwarePlanes.Plane(chroma, width, height / 2),
            ),
        )
    }

    /** A P010 picture: each ten-bit value in the high bits of a little-endian sixteen-bit sample. */
    private fun solidP010(width: Int, height: Int, y: Int, cb: Int, cr: Int): MetalPicture.SoftwarePlanes {
        fun put(bytes: ByteArray, at: Int, value: Int) {
            val sample = value shl 6
            bytes[at] = (sample and 0xFF).toByte()
            bytes[at + 1] = (sample shr 8).toByte()
        }
        val luma = ByteArray(width * height * 2)
        for (i in 0 until width * height) put(luma, i * 2, y)
        // Half the width in Cb and Cr pairs, two bytes each, on half the rows.
        val chroma = ByteArray(width * height)
        var i = 0
        while (i < chroma.size) {
            put(chroma, i, cb)
            put(chroma, i + 2, cr)
            i += 4
        }
        return MetalPicture.SoftwarePlanes(
            width = width,
            height = height,
            format = PlayerPixelFormat.P010le,
            planes = listOf(
                MetalPicture.SoftwarePlanes.Plane(luma, width * 2, height),
                MetalPicture.SoftwarePlanes.Plane(chroma, width * 2, height / 2),
            ),
        )
    }

    /** A luma plane the caller paints, so a test can build a band or an edge. Flat grey chroma. */
    private fun lumaNv12(width: Int, height: Int, luma: (x: Int, y: Int) -> Int): MetalPicture.SoftwarePlanes {
        val plane = ByteArray(width * height) { luma(it % width, it / width).toByte() }
        val chroma = ByteArray(width * height / 2)
        var i = 0
        while (i < chroma.size) {
            chroma[i] = 128.toByte()
            chroma[i + 1] = 128.toByte()
            i += 2
        }
        return MetalPicture.SoftwarePlanes(
            width = width,
            height = height,
            format = PlayerPixelFormat.Nv12,
            planes = listOf(
                MetalPicture.SoftwarePlanes.Plane(plane, width, height),
                MetalPicture.SoftwarePlanes.Plane(chroma, width, height / 2),
            ),
        )
    }

    private fun bt(matrix: ColorMatrix) = ColorSpaceInfo(
        matrix = matrix,
        primaries = ColorPrimaries.Bt709,
        transfer = ColorTransfer.Bt709,
        fullRange = false,
    )

    /** Renders and reads back BGRA bytes. */
    private fun render(
        composer: MetalFrameComposer,
        frame: VideoFrame,
        picture: MetalPicture,
        overlay: SubtitleOverlay? = null,
        targetWidth: Int = 64,
        targetHeight: Int = 64,
        adjustUniforms: FloatArray = DISABLED_ADJUST_UNIFORMS,
        toneMapped: Boolean = false,
        qualityUniforms: FloatArray = DISABLED_QUALITY_UNIFORMS,
    ): ByteArray {
        val target = composer.device.makeTargetTexture(targetWidth, targetHeight)
        val commands = composer.encode(
            target, frame, picture, overlay, targetWidth, targetHeight,
            adjustUniforms = adjustUniforms,
            toneMapped = toneMapped,
            qualityUniforms = qualityUniforms,
        )
        commands.waitUntilCompleted()
        val bytes = ByteArray(targetWidth * targetHeight * 4)
        bytes.usePinned { pinned ->
            target.getBytes(
                pinned.addressOf(0),
                bytesPerRow = (targetWidth * 4).toULong(),
                fromRegion = MTLRegionMake2D(0u, 0u, targetWidth.toULong(), targetHeight.toULong()),
                mipmapLevel = 0u,
            )
        }
        return bytes
    }

    private fun bgraAt(bytes: ByteArray, width: Int, x: Int, y: Int): IntArray {
        val at = (y * width + x) * 4
        return intArrayOf(
            bytes[at].toInt() and 0xFF,      // B
            bytes[at + 1].toInt() and 0xFF,  // G
            bytes[at + 2].toInt() and 0xFF,  // R
            bytes[at + 3].toInt() and 0xFF,  // A
        )
    }

    /** The same arithmetic as the shader and SoftwareConverter, for the expected value. */
    private fun expectedRgb(y: Int, cb: Int, cr: Int, rCr: Double, gCb: Double, gCr: Double, bCb: Double): IntArray {
        val luma = (y - 16) * (255.0 / 219.0)
        val cbv = (cb - 128) * (255.0 / 224.0)
        val crv = (cr - 128) * (255.0 / 224.0)
        fun clamp(v: Double) = v.coerceIn(0.0, 255.0).toInt()
        return intArrayOf(
            clamp(luma + rCr * crv),
            clamp(luma - gCb * cbv - gCr * crv),
            clamp(luma + bCb * cbv),
        )
    }

    @Test
    fun knownYuvRendersToTheExpectedSrgbWithinTolerance() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        // The classic saturated studio-range red: Y=63 Cb=102 Cr=240 in BT.709.
        val bytes = render(
            composer,
            TestFrame(64, 64, bt(ColorMatrix.Bt709)),
            solidNv12(64, 64, y = 63, cb = 102, cr = 240),
        )
        val (b, g, r, a) = bgraAt(bytes, 64, 32, 32)
        val expected = expectedRgb(63, 102, 240, rCr = 1.5748, gCb = 0.187324, gCr = 0.468124, bCb = 1.8556)
        assertTrue(a == 255, "the picture must be opaque, alpha was $a")
        assertTrue(
            abs(r - expected[0]) <= 2 && abs(g - expected[1]) <= 2 && abs(b - expected[2]) <= 2,
            "got rgb($r,$g,$b), expected rgb(${expected[0]},${expected[1]},${expected[2]}) within 2",
        )
    }

    @Test
    fun anFccFrameIsConvertedWithTheFccMatrix() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        // A saturated studio-range green. ITU-T H.273 FCC: KR 0.30, KB 0.11. BT.709 gives about 216.
        val bytes = render(composer, TestFrame(64, 64, bt(ColorMatrix.Fcc)), solidNv12(64, 64, y = 145, cb = 54, cr = 34))
        val (b, g, r, _) = bgraAt(bytes, 64, 32, 32)
        val expected = expectedRgb(145, 54, 34, rCr = 1.4, gCb = 0.331864, gCr = 0.711864, bCb = 1.78)
        assertTrue(
            abs(r - expected[0]) <= 2 && abs(g - expected[1]) <= 2 && abs(b - expected[2]) <= 2,
            "got rgb($r,$g,$b), expected rgb(${expected[0]},${expected[1]},${expected[2]}) within 2",
        )
    }

    // Studio levels scale by four between eight and ten bits: 64, 940 and 512 are 16, 235 and 128.
    @Test
    fun theTenBitRecipesPutStudioCodesOnTheirEightBitValues() {
        fun eightBit(code: Int, highAligned: Boolean, scale: Float): Float =
            (if (highAligned) code shl 6 else code) / 65535f * scale * 255f
        for (format in listOf(PlayerPixelFormat.Yuv420p10le, PlayerPixelFormat.Yuv422p10le, PlayerPixelFormat.P010le)) {
            val recipe = checkNotNull(planeRecipeFor(format))
            val high = format == PlayerPixelFormat.P010le
            for ((code, expected) in listOf(64 to 16f, 940 to 235f, 512 to 128f)) {
                assertEquals(expected, eightBit(code, high, recipe.sampleScale), 0.01f, "$format code $code")
            }
        }
        // VideoToolbox's ten-bit buffers are high-aligned too, and share the scale.
        assertEquals(235f, eightBit(940, true, TEN_BIT_HIGH_SCALE), 0.01f)
    }

    /** A song's PNG cover had no recipe and ended all video after it (#1392). */
    @Test
    fun everySoftwareFormatHasARecipe() {
        for (format in PlayerPixelFormat.entries - PlayerPixelFormat.Opaque) assertNotNull(planeRecipeFor(format), format.name)
    }

    @Test
    fun aPackedPictureWithThreeBytesAPixelIsDrawn() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val bytes = ByteArray(64 * 64 * 3) { listOf(200, 100, 50)[it % 3].toByte() }
        val picture = MetalPicture.SoftwarePlanes(64, 64, PlayerPixelFormat.Rgb24, listOf(MetalPicture.SoftwarePlanes.Plane(bytes, 64 * 3, 64)))
        val shown = bgraAt(render(composer, TestFrame(64, 64, bt(ColorMatrix.Identity), pixelFormat = PlayerPixelFormat.Rgb24), picture), 64, 32, 32)
        assertEquals(listOf(200, 100, 50), listOf(shown[2], shown[1], shown[0]))
    }

    /** A camera's 4:2:2 and 4:4:4 from VideoToolbox had sound and no picture (#1395). */
    @Test
    fun aPictureInAChipsBufferKeepsItsChroma() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        for ((format, planes) in listOf(PlayerPixelFormat.Yuv422p to 32, PlayerPixelFormat.Yuv444p to 64)) {
            fun flat(width: Int, value: Int) = MetalPicture.SoftwarePlanes.Plane(ByteArray(width * 64) { value.toByte() }, width, 64)
            val software = MetalPicture.SoftwarePlanes(64, 64, format, listOf(flat(64, 63), flat(planes, 102), flat(planes, 240)))
            val buffer = assertNotNull(copyIntoPixelBuffer(software, fullRange = false))
            try {
                val chip = MetalPicture.CorePixelBuffer(buffer)
                assertTrue(composer.canEncode(chip), format.name)
                val frame = TestFrame(64, 64, bt(ColorMatrix.Bt709))
                val expected = bgraAt(render(composer, frame, software), 64, 32, 32).toList()
                assertEquals(expected, bgraAt(render(composer, frame, chip), 64, 32, 32).toList(), format.name)
            } finally {
                platform.CoreVideo.CVPixelBufferRelease(buffer)
            }
        }
    }

    @Test
    fun tenBitStudioWhiteRendersWhiteAndChromaZeroStaysNeutral() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val frame = TestFrame(64, 64, bt(ColorMatrix.Bt709), pixelFormat = PlayerPixelFormat.P010le)
        val white = bgraAt(render(composer, frame, solidP010(64, 64, y = 940, cb = 512, cr = 512)), 64, 32, 32)
        assertEquals(listOf(255, 255, 255), listOf(white[2], white[1], white[0]), "ten-bit studio white")
        val grey = bgraAt(render(composer, frame, solidP010(64, 64, y = 480, cb = 512, cr = 512)), 64, 32, 32)
        assertTrue(grey[0] == grey[1] && grey[1] == grey[2], "ten-bit chroma zero must be neutral, got bgr ${grey.toList()}")
    }

    @Test
    fun theColourMatrixUniformIsLive() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val picture = solidNv12(64, 64, y = 100, cb = 80, cr = 200)
        val as709 = render(composer, TestFrame(64, 64, bt(ColorMatrix.Bt709)), picture)
        val as601 = render(composer, TestFrame(64, 64, bt(ColorMatrix.Bt601)), picture)
        val p709 = bgraAt(as709, 64, 32, 32)
        val p601 = bgraAt(as601, 64, 32, 32)
        val distance = abs(p709[0] - p601[0]) + abs(p709[1] - p601[1]) + abs(p709[2] - p601[2])
        assertTrue(
            distance >= 6,
            "BT.709 and BT.601 rendered the same pixel (${p709.toList()} vs ${p601.toList()}); the matrix uniform is dead",
        )
    }

    /**
     * The zero-copy path proved with a REAL CVPixelBuffer: a biplanar buffer is filled by hand,
     * wrapped through CVMetalTextureCache with no copy, and renders the same red as the software
     * path. This is the exact surface a VideoToolbox frame hands over in production.
     */
    @Test
    fun aCvPixelBufferWrapsWithoutACopyAndRendersTheSameRed() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        memScoped {
            // CVMetalTextureCache wraps only IOSurface-backed buffers, which is also what
            // VideoToolbox produces; a malloc-backed buffer answers kCVReturnInvalidArgument.
            // CoreVideo COPIES the attribute dictionary, so it must carry the CFType callbacks;
            // a null-callback dictionary crashed inside CVPixelBufferCreate.
            val emptySurfaceProps = platform.CoreFoundation.CFDictionaryCreate(
                null, null, null, 0,
                platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks.ptr,
                platform.CoreFoundation.kCFTypeDictionaryValueCallBacks.ptr,
            )
            val keys = allocArrayOf(platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey)
            val values = allocArrayOf(emptySurfaceProps)
            val attributes = platform.CoreFoundation.CFDictionaryCreate(
                null,
                keys.reinterpret(),
                values.reinterpret(),
                1,
                platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks.ptr,
                platform.CoreFoundation.kCFTypeDictionaryValueCallBacks.ptr,
            )
            val bufferOut = alloc<platform.CoreVideo.CVPixelBufferRefVar>()
            val rc = platform.CoreVideo.CVPixelBufferCreate(
                allocator = null,
                width = 64u,
                height = 64u,
                pixelFormatType = platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                pixelBufferAttributes = attributes,
                pixelBufferOut = bufferOut.ptr,
            )
            check(rc == platform.CoreVideo.kCVReturnSuccess) { "CVPixelBufferCreate failed: $rc" }
            val buffer = checkNotNull(bufferOut.value)
            platform.CoreVideo.CVPixelBufferLockBaseAddress(buffer, 0uL)
            try {
                val luma = platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane(buffer, 0u)!!
                    .reinterpret<ByteVar>()
                val lumaStride = platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane(buffer, 0u).toInt()
                for (row in 0 until 64) {
                    for (column in 0 until 64) luma[row * lumaStride + column] = 63
                }
                val chroma = platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane(buffer, 1u)!!
                    .reinterpret<ByteVar>()
                val chromaStride = platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane(buffer, 1u).toInt()
                for (row in 0 until 32) {
                    for (column in 0 until 32) {
                        chroma[row * chromaStride + column * 2] = 102.toByte()
                        chroma[row * chromaStride + column * 2 + 1] = 240.toByte()
                    }
                }
            } finally {
                platform.CoreVideo.CVPixelBufferUnlockBaseAddress(buffer, 0uL)
            }

            val bytes = render(
                composer,
                TestFrame(64, 64, bt(ColorMatrix.Bt709)),
                MetalPicture.CorePixelBuffer(buffer as COpaquePointer),
            )
            platform.CoreFoundation.CFRelease(buffer)
            val (b, g, r, _) = bgraAt(bytes, 64, 32, 32)
            val expected = expectedRgb(63, 102, 240, rCr = 1.5748, gCb = 0.187324, gCr = 0.468124, bCb = 1.8556)
            assertTrue(
                abs(r - expected[0]) <= 2 && abs(g - expected[1]) <= 2 && abs(b - expected[2]) <= 2,
                "hardware wrap got rgb($r,$g,$b), expected rgb(${expected[0]},${expected[1]},${expected[2]}) within 2",
            )
        }
    }

    @Test
    fun letterboxClearsTheUncoveredRowsAndOverlaysDrawAboveThePicture() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        // A 64x32 picture into a 64x64 viewport: 16 clear rows above and below.
        val whiteOverlay = SubtitleOverlay(
            images = listOf(
                OverlayImage(
                    x = 28,
                    y = 28,
                    bitmap = RgbaBitmap(8, 8, ByteArray(8 * 8 * 4) { 0xFF.toByte() }),
                ),
            ),
            viewportWidth = 64,
            viewportHeight = 64,
            contentHash = 42L,
        )
        val bytes = render(
            composer,
            TestFrame(64, 32, bt(ColorMatrix.Bt709)),
            solidNv12(64, 32, y = 63, cb = 102, cr = 240),
            overlay = whiteOverlay,
        )
        val bar = bgraAt(bytes, 64, 32, 4)
        assertTrue(
            bar[0] == 0 && bar[1] == 0 && bar[2] == 0,
            "the letterbox bar must be cleared, got ${bar.toList()}",
        )
        val picture = bgraAt(bytes, 64, 8, 32)
        assertTrue(picture[2] > 150, "the picture row must be red, got ${picture.toList()}")
        val overlay = bgraAt(bytes, 64, 32, 32)
        assertTrue(
            overlay[0] > 200 && overlay[1] > 200 && overlay[2] > 200,
            "the overlay pixel must be white above the red picture, got ${overlay.toList()}",
        )
    }

    /** Coverage that the shader tints draws what the same image draws as RGBA, within two steps (#1378). */
    @Test
    fun anOverlayOfCoverageDrawsAsItsPixelsDo() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val mask = CoverageMask(ByteArray(64 * 64) { it.toByte() }, 0xC0F08020.toInt())
        val drawn = listOf(RgbaBitmap(64, 64, mask), RgbaBitmap(64, 64, RgbaBitmap(64, 64, mask).pixels)).mapIndexed { index, bitmap ->
            val target = device.makeTargetTexture(64, 64)
            val overlay = SubtitleOverlay(listOf(OverlayImage(0, 0, bitmap)), 64, 64, contentHash = 50L + index)
            composer.encodeBackground(target, overlay, 64, 64).waitUntilCompleted()
            ByteArray(64 * 64 * 4).also { bytes ->
                bytes.usePinned { pinned ->
                    target.getBytes(
                        pinned.addressOf(0),
                        bytesPerRow = (64 * 4).toULong(),
                        fromRegion = MTLRegionMake2D(0u, 0u, 64u, 64u),
                        mipmapLevel = 0u,
                    )
                }
            }
        }
        composer.close()
        assertTrue(drawn[0].any { (it.toInt() and 0xFF) > 100 }, "the coverage drew nothing")
        drawn[0].forEachIndexed { at, value ->
            val difference = (value.toInt() and 0xFF) - (drawn[1][at].toInt() and 0xFF)
            assertTrue(difference in -2..2, "byte $at differs by $difference")
        }
    }

    @Test
    fun aBackgroundTakesThePictureOffAndKeepsTheOverlay() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val target = device.makeTargetTexture(64, 64)
        composer.encode(
            target, TestFrame(64, 64, bt(ColorMatrix.Bt709)), solidNv12(64, 64, y = 63, cb = 102, cr = 240), null, 64, 64,
        ).waitUntilCompleted()
        val whiteOverlay = SubtitleOverlay(
            images = listOf(OverlayImage(x = 28, y = 28, bitmap = RgbaBitmap(8, 8, ByteArray(8 * 8 * 4) { 0xFF.toByte() }))),
            viewportWidth = 64,
            viewportHeight = 64,
            contentHash = 43L,
        )
        composer.encodeBackground(target, whiteOverlay, 64, 64).waitUntilCompleted()
        val bytes = ByteArray(64 * 64 * 4)
        bytes.usePinned { pinned ->
            target.getBytes(
                pinned.addressOf(0),
                bytesPerRow = (64 * 4).toULong(),
                fromRegion = MTLRegionMake2D(0u, 0u, 64u, 64u),
                mipmapLevel = 0u,
            )
        }
        val background = bgraAt(bytes, 64, 8, 32)
        assertTrue(
            background[0] == 0 && background[1] == 0 && background[2] == 0,
            "the red picture must be gone, got ${background.toList()}",
        )
        val overlay = bgraAt(bytes, 64, 32, 32)
        assertTrue(
            overlay[0] > 200 && overlay[1] > 200 && overlay[2] > 200,
            "the overlay must still be drawn, got ${overlay.toList()}",
        )
    }

    @Test
    fun theAdjustUniformsAreLiveAndDisabledIsBitExact() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val frame = TestFrame(64, 64, bt(ColorMatrix.Bt709))
        // Mid-grey: limited-range Y=126 with neutral chroma is 128-ish sRGB on every channel.
        val grey = { solidNv12(64, 64, y = 126, cb = 128, cr = 128) }

        val plain = render(composer, frame, grey())
        val disabled = render(composer, frame, grey(), adjustUniforms = DISABLED_ADJUST_UNIFORMS)
        assertTrue(
            plain.contentEquals(disabled),
            "a disabled adjust uniform must not change one bit: the instrument depends on it",
        )

        val lifted = render(
            composer, frame, grey(),
            adjustUniforms = packAdjustUniforms(
                io.github.yuroyami.kiteplayer.VideoAdjustments(brightness = 0.25f),
            ),
        )
        val base = bgraAt(plain, 64, 32, 32)
        val bright = bgraAt(lifted, 64, 32, 32)
        for (channel in 0..2) {
            val gain = bright[channel] - base[channel]
            assertTrue(
                gain in 56..72,
                "brightness 0.25 lifts each channel by about 64, channel $channel moved $gain " +
                    "(${base.toList()} -> ${bright.toList()})",
            )
        }

        val greyscale = render(
            composer, frame, solidNv12(64, 64, y = 81, cb = 90, cr = 240),
            adjustUniforms = packAdjustUniforms(
                io.github.yuroyami.kiteplayer.VideoAdjustments(saturation = 0f),
            ),
        )
        val desaturated = bgraAt(greyscale, 64, 32, 32)
        assertTrue(
            abs(desaturated[0] - desaturated[1]) <= 2 && abs(desaturated[1] - desaturated[2]) <= 2,
            "saturation 0 must land red on grey, got ${desaturated.toList()}",
        )
    }

    /** Full range, so a luma byte of v renders as v on every channel before any adjustment. */
    private fun fullRange709() = ColorSpaceInfo(
        matrix = ColorMatrix.Bt709,
        primaries = ColorPrimaries.Bt709,
        transfer = ColorTransfer.Bt709,
        fullRange = true,
    )

    @Test
    fun gammaTwoLiftsMidGreyTo180AndGammaOneIsBitExact() {
        // The golden for the power curve. Full-range grey 128 is 0.502 on every channel, and
        // 0.502 to the power 1/2 is 0.708, which is 180.7 of 255. A curve that compiles and is
        // never applied leaves 128 here, which is the failure this test exists to catch.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val frame = TestFrame(64, 64, fullRange709())
        val grey = { solidNv12(64, 64, y = 128, cb = 128, cr = 128) }

        val plain = render(composer, frame, grey())
        assertEquals(128, bgraAt(plain, 64, 32, 32)[1], "the untouched full-range grey must be 128")

        val curved = render(
            composer, frame, grey(),
            adjustUniforms = packAdjustUniforms(io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 2f)),
        )
        val pixel = bgraAt(curved, 64, 32, 32)
        for (channel in 0..2) {
            assertTrue(
                abs(pixel[channel] - 180) <= 1,
                "gamma 2 must lift grey 128 to 180 within 1, channel $channel was ${pixel.toList()}",
            )
        }

        val neutral = render(
            composer, frame, grey(),
            adjustUniforms = packAdjustUniforms(io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 1f)),
        )
        assertTrue(plain.contentEquals(neutral), "gamma 1 must write the untouched picture byte for byte")
    }

    @Test
    fun gammaPacksItsOwnExponentAndFlagBesideTheMatrix() {
        // The layout the shader reads: nine matrix words, three offsets, the matrix flag, then the
        // exponent and the gamma flag. Each step has its own flag, so a gamma of 1 skips the curve
        // even while the matrix runs, and a gamma alone skips the matrix.
        val curveOnly = packAdjustUniforms(io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 2f))
        assertEquals(15, curveOnly.size, "the adjust block must carry the gamma words")
        assertEquals(0, curveOnly[12].toRawBits(), "a gamma alone must leave the matrix step off")
        assertEquals(0.5f, curveOnly[13], "the exponent is one over gamma")
        assertEquals(1, curveOnly[14].toRawBits(), "a gamma of 2 must turn the curve on")

        val matrixOnly = packAdjustUniforms(io.github.yuroyami.kiteplayer.VideoAdjustments(brightness = 0.25f))
        assertEquals(1, matrixOnly[12].toRawBits(), "brightness must turn the matrix step on")
        assertEquals(0, matrixOnly[14].toRawBits(), "a gamma of 1 must leave the curve off")
        assertEquals(15, DISABLED_ADJUST_UNIFORMS.size, "the disabled block must match the shader's struct")
    }

    @Test
    fun metalGammaAgreesWithTheCoreGraphicsFallback() {
        // The Core Graphics fallback is the correctness reference, so the GPU curve is checked
        // against it over every 8-bit grey: the plain Metal render of a ramp goes through the CPU
        // law, and must land within one level of what the shader writes for the same settings.
        // The contrast case also pins the ORDER: the matrix first, then the curve on its output.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val width = 256
        val frame = TestFrame(width, 2, fullRange709())
        val ramp = { lumaNv12(width, 2) { x, _ -> x } }
        val plain = render(composer, frame, ramp(), targetWidth = width, targetHeight = 2)
        for (x in 0 until width) {
            assertEquals(x, bgraAt(plain, width, x, 0)[1], "the plain ramp must be the identity at $x")
        }

        for (adjustments in listOf(
            io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 2f),
            io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 0.5f),
            io.github.yuroyami.kiteplayer.VideoAdjustments(contrast = 1.3f, gamma = 1.5f),
        )) {
            val gpu = render(
                composer, frame, ramp(), targetWidth = width, targetHeight = 2,
                adjustUniforms = packAdjustUniforms(adjustments),
            )
            // Grey, so the BGRA and RGBA orders hold the same three values.
            val cpu = adjustRgba(plain, adjustments)
            val misses = (0 until width).filter { x ->
                abs(bgraAt(gpu, width, x, 0)[1] - bgraAt(cpu, width, x, 0)[1]) > 1
            }
            assertEquals(
                emptyList(),
                misses,
                "Metal and the CPU fallback disagree by more than one level for $adjustments at " +
                    misses.take(8).joinToString { x ->
                        "$x: gpu ${bgraAt(gpu, width, x, 0)[1]} cpu ${bgraAt(cpu, width, x, 0)[1]}"
                    },
            )
        }
        // The CPU golden on its own, for the same grey the GPU golden uses.
        val cpuGrey = adjustRgba(
            byteArrayOf(128.toByte(), 128.toByte(), 128.toByte(), -1),
            io.github.yuroyami.kiteplayer.VideoAdjustments(gamma = 2f),
        )
        for (channel in 0..2) {
            assertTrue(
                abs((cpuGrey[channel].toInt() and 0xFF) - 180) <= 1,
                "the CPU curve must lift 128 to 180 within 1, got ${cpuGrey.map { it.toInt() and 0xFF }}",
            )
        }
    }

    /** One code value as the light sRGB's curve says it stands for, 0 to 1. */
    private fun toLight(code: Int): Double {
        val v = code / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    /** Light back to the nearest code value. */
    private fun toCode(light: Double): Int {
        val v = light.coerceIn(0.0, 1.0)
        val encoded = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055
        return (encoded * 255.0).roundToInt()
    }

    /**
     * The reference scaler: bilinear along one row, at the sampler's own texel centres, averaging
     * either light or code values. Clamped at the edges, as the sampler is.
     */
    private fun referenceRow(source: IntArray, outWidth: Int, inLight: Boolean): List<Int> =
        (0 until outWidth).map { x ->
            val u = (x + 0.5) * source.size / outWidth - 0.5
            val left = kotlin.math.floor(u).toInt()
            val f = u - left
            val a = source[left.coerceIn(0, source.size - 1)]
            val b = source[(left + 1).coerceIn(0, source.size - 1)]
            if (inLight) {
                toCode((1 - f) * toLight(a) + f * toLight(b))
            } else {
                ((1 - f) * a + f * b).roundToInt()
            }
        }

    private fun linearLight(size: Int, scaler: VideoScaler = VideoScaler.Bilinear) = packQualityUniforms(
        RenderQuality(linearLight = true, scaler = scaler),
        sourceWidth = size, sourceHeight = size,
    )

    @Test
    fun linearLightScalesAThinBrightLineAsLight() {
        // The golden for linear-light scaling: one white column on black, enlarged four times, and
        // a reference scaler that averages LIGHT. Averaging code values puts the line's shoulders
        // at 32 and 96 of 255; averaging light puts them near 99 and 170, which is why thin bright
        // detail looks dimmer after an ordinary scale. The row is compared pixel by pixel.
        //
        // Four times keeps every sampler weight a multiple of an eighth, which the hardware holds
        // exactly, so the only rounding left is the final write.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 8
        val big = size * 4
        val source = IntArray(size) { if (it == 3) 255 else 0 }
        val frame = TestFrame(size, size, fullRange709())
        val picture = { lumaNv12(size, size) { x, _ -> source[x] } }

        fun row(bytes: ByteArray) = (0 until big).map { bgraAt(bytes, big, it, big / 2)[1] }
        val plain = row(render(composer, frame, picture(), targetWidth = big, targetHeight = big))
        val light = row(
            render(
                composer, frame, picture(), targetWidth = big, targetHeight = big,
                qualityUniforms = linearLight(size),
            ),
        )

        fun misses(got: List<Int>, want: List<Int>) = got.indices.filter { abs(got[it] - want[it]) > 1 }
        val codeReference = referenceRow(source, big, inLight = false)
        assertEquals(
            emptyList(),
            misses(plain, codeReference),
            "the plain scale must match the reference averaging code values, or the reference is " +
                "wrong: got $plain, want $codeReference",
        )
        val lightReference = referenceRow(source, big, inLight = true)
        assertEquals(
            emptyList(),
            misses(light, lightReference),
            "linear light must match the reference averaging light: got $light, want $lightReference",
        )
        assertTrue(
            plain.indices.any { light[it] - plain[it] >= 30 },
            "linear light left the shoulders where code values put them, so it did nothing: $light",
        )
    }

    @Test
    fun linearLightAveragesAlternatingLinesAsLightWhenHalved() {
        // The downscale half. Alternating black and white columns, halved, put every output pixel
        // exactly between one black and one white texel. Code values average to 128. Light
        // averages to half the white's light, which is 188 once written back as a code value.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 16
        val frame = TestFrame(size, size, fullRange709())
        val picture = { lumaNv12(size, size) { x, _ -> if (x % 2 == 0) 0 else 255 } }
        val half = size / 2

        val plain = render(composer, frame, picture(), targetWidth = half, targetHeight = size)
        val light = render(
            composer, frame, picture(), targetWidth = half, targetHeight = size,
            qualityUniforms = linearLight(size),
        )
        val expected = toCode(0.5)
        for (x in 0 until half) {
            val plainGreen = bgraAt(plain, half, x, size / 2)[1]
            val lightGreen = bgraAt(light, half, x, size / 2)[1]
            assertTrue(abs(plainGreen - 128) <= 1, "code values average to 128, got $plainGreen at $x")
            assertTrue(
                abs(lightGreen - expected) <= 1,
                "light averages to $expected, got $lightGreen at $x",
            )
        }
    }

    @Test
    fun linearLightAtNativeSizeKeepsEveryLevel() {
        // Nothing is scaled at 1:1, so the trip into half-float light and back must not move a
        // single level by more than one: every grey from 0 to 255, side by side.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val width = 256
        val frame = TestFrame(width, 2, fullRange709())
        val ramp = { lumaNv12(width, 2) { x, _ -> x } }
        val plain = render(composer, frame, ramp(), targetWidth = width, targetHeight = 2)
        val light = render(
            composer, frame, ramp(), targetWidth = width, targetHeight = 2,
            qualityUniforms = packQualityUniforms(
                RenderQuality(linearLight = true), sourceWidth = width, sourceHeight = 2,
            ),
        )
        val moved = (0 until width).filter { x ->
            abs(bgraAt(plain, width, x, 0)[1] - bgraAt(light, width, x, 0)[1]) > 1
        }
        assertEquals(emptyList(), moved, "the round trip through light moved these levels")
    }

    @Test
    fun theKernelRunsOverLightWhenBothAreAsked() {
        // With both switches on, the Catmull-Rom kernel must run in the second pass, over light.
        // Two things show it: the result differs from the same kernel over code values, and it is
        // still steeper than plain bilinear over light.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 16
        val big = size * 4
        val frame = TestFrame(size, size, fullRange709())
        val picture = { lumaNv12(size, size) { x, _ -> if (x < size / 2) 40 else 210 } }
        fun row(quality: FloatArray) = render(
            composer, frame, picture(), targetWidth = big, targetHeight = big, qualityUniforms = quality,
        ).let { bytes -> (0 until big).map { bgraAt(bytes, big, it, big / 2)[1] } }

        val cubicInCode = row(
            packQualityUniforms(
                RenderQuality(scaler = VideoScaler.CatmullRom),
                sourceWidth = size, sourceHeight = size,
            ),
        )
        val bilinearInLight = row(linearLight(size))
        val cubicInLight = row(linearLight(size, VideoScaler.CatmullRom))
        assertTrue(cubicInLight != cubicInCode, "the kernel over light wrote what it writes over code values")
        fun steepest(r: List<Int>) = r.zipWithNext().maxOf { (a, b) -> abs(b - a) }
        assertTrue(
            steepest(cubicInLight) > steepest(bilinearInLight),
            "the kernel over light was no steeper than bilinear over light: " +
                "${steepest(cubicInLight)} against ${steepest(bilinearInLight)}",
        )
    }

    // The Kotlin mirror of the shader's tone-mapping law, for expected values.
    @Test
    fun `dithering off writes exactly the pixels it always did`() {
        // The ladder's first law: a build that turns nothing on must be bit-exact against
        // the pipeline that existed before the pass was written. Same picture, both uniform blocks.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val picture = solidNv12(8, 8, y = 120, cb = 128, cr = 128)
        val frame = TestFrame(8, 8, bt(ColorMatrix.Bt709))
        val before = render(composer, frame, picture, qualityUniforms = DISABLED_QUALITY_UNIFORMS)
        val after = render(
            composer, frame, picture,
            qualityUniforms = packQualityUniforms(RenderQuality.Off),
        )
        assertTrue(
            before.contentEquals(after),
            "the neutral RenderQuality changed the write, so nothing below it can be measured alone",
        )
    }

    @Test
    fun `dithering spreads one flat value across the two steps it sits between`() {
        // A flat field is the whole test. Undithered, every pixel quantises to the SAME output step,
        // which is exactly what makes a smooth ramp band. Dithered, the ordered pattern must push
        // part of the field onto the neighbouring step while leaving the average where it was.
        //
        // The target is the picture's own size so the 8x8 pattern maps one-to-one onto the 8x8 field
        // and every one of its 64 offsets is exercised. Y=124 is chosen because it lands about
        // three quarters of the way between two output steps, so the split is wide and the test does
        // not sit on a rounding knife edge.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val picture = solidNv12(8, 8, y = 124, cb = 128, cr = 128)
        val frame = TestFrame(8, 8, bt(ColorMatrix.Bt709))

        val plain = render(composer, frame, picture, targetWidth = 8, targetHeight = 8)
        val dithered = render(
            composer, frame, picture, targetWidth = 8, targetHeight = 8,
            qualityUniforms = packQualityUniforms(RenderQuality(dither = true)),
        )

        val plainGreens = (0 until 64).map { bgraAt(plain, 8, it % 8, it / 8)[1] }
        val ditherGreens = (0 until 64).map { bgraAt(dithered, 8, it % 8, it / 8)[1] }
        val flat = plainGreens.first()

        assertEquals(1, plainGreens.toSet().size, "the undithered flat field must be a single value")
        assertTrue(
            ditherGreens.toSet().size > 1,
            "dithering left the whole field on one step, so it did nothing: $ditherGreens",
        )
        assertTrue(
            ditherGreens.all { kotlin.math.abs(it - flat) <= 1 },
            "dithering moved a pixel by more than one output step: $ditherGreens",
        )
        // A pattern that only ever brightens would pass everything above and still be wrong, because
        // it would lift the whole picture. Centring is the property that stops that.
        val drift = ditherGreens.average() - plainGreens.average()
        assertTrue(
            kotlin.math.abs(drift) < 0.6,
            "dithering shifted the average by $drift steps, so the pattern is not centred on zero",
        )
    }

    @Test
    fun `debanding flattens a band and leaves a real edge alone`() {
        // The two halves of the pass, in one picture, because a deband that only does the first is
        // a blur. The left half is a one-step BAND, the kind quantisation leaves in a gradient; the
        // right half is a hard EDGE of many steps, the kind real detail is made of.
        //
        // Grain is off here on purpose: it is a separate decision from the smoothing, and leaving
        // it on would make the assertions probabilistic for no gain.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 32
        val picture = lumaNv12(size, size) { x, _ ->
            when {
                x < size / 2 -> if (x < size / 4) 120 else 121   // a one-step band
                else -> if (x < 3 * size / 4) 80 else 200        // a hard edge
            }
        }
        val frame = TestFrame(size, size, bt(ColorMatrix.Bt709))
        val quality = RenderQuality(deband = true, debandGrain = 0f, debandRange = 3f)

        val plain = render(composer, frame, picture, targetWidth = size, targetHeight = size)
        val debanded = render(
            composer, frame, picture, targetWidth = size, targetHeight = size,
            qualityUniforms = packQualityUniforms(quality, sourceWidth = size, sourceHeight = size),
        )

        // The edge must survive: sample well clear of it so the ring cannot legitimately reach across.
        val darkPlain = bgraAt(plain, size, size / 2 + 2, size / 2)[1]
        val darkDeband = bgraAt(debanded, size, size / 2 + 2, size / 2)[1]
        val brightPlain = bgraAt(plain, size, size - 2, size / 2)[1]
        val brightDeband = bgraAt(debanded, size, size - 2, size / 2)[1]
        assertTrue(
            kotlin.math.abs(darkDeband - darkPlain) <= 1 && kotlin.math.abs(brightDeband - brightPlain) <= 1,
            "debanding moved a hard edge: dark $darkPlain to $darkDeband, bright $brightPlain to $brightDeband",
        )

        // The band must SOFTEN. What that can mean in an 8-bit target is worth being exact about,
        // because the obvious assertion is wrong: an 8-bit write cannot hold a value between two
        // adjacent 8-bit levels, so debanding can never invent a third one here. What it does is
        // break the hard step into a mixed transition, which is why this rung pairs with dithering.
        //
        // So the property is ORDER, not value: undebanded, the row is a clean step, every low
        // sample before every high one. Debanded, that monotonicity is broken.
        val bandRow = (2 until size / 2 - 2).map { bgraAt(debanded, size, it, size / 2)[1] }
        val plainRow = (2 until size / 2 - 2).map { bgraAt(plain, size, it, size / 2)[1] }
        fun nonDecreasing(row: List<Int>) = row.zipWithNext().all { (a, b) -> b >= a }
        assertTrue(nonDecreasing(plainRow), "the undebanded band must be a clean step: $plainRow")
        assertTrue(
            !nonDecreasing(bandRow),
            "debanding left the step exactly as it was, so it did nothing: $bandRow",
        )
        assertTrue(
            bandRow.toSet() == plainRow.toSet(),
            "debanding moved a sample outside the band's own two levels: $bandRow",
        )
    }

    @Test
    fun debandingAndTheKernelBothRunWhenBothAreAsked() {
        // #845: a band on the left, a hard edge on the right, stretched four times. With both on,
        // the band must differ from the kernel alone (the deband ran) and the edge must be steeper
        // than the deband with bilinear (the kernel ran). A pass that does nothing fails one of them.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 32
        val big = size * 4
        val picture = {
            lumaNv12(size, size) { x, _ ->
                when {
                    x < size / 2 -> if (x < size / 4) 120 else 121
                    else -> if (x < 3 * size / 4) 80 else 200
                }
            }
        }
        val frame = TestFrame(size, size, bt(ColorMatrix.Bt709))
        fun row(quality: RenderQuality) = render(
            composer, frame, picture(), targetWidth = big, targetHeight = big,
            qualityUniforms = packQualityUniforms(quality, sourceWidth = size, sourceHeight = size),
        ).let { bytes -> (0 until big).map { bgraAt(bytes, big, it, big / 2)[1] } }

        val both = row(RenderQuality(deband = true, debandGrain = 0f, debandRange = 3f, scaler = VideoScaler.CatmullRom))
        val kernelOnly = row(RenderQuality(scaler = VideoScaler.CatmullRom, linearLight = true))
        val debandOnly = row(RenderQuality(deband = true, debandGrain = 0f, debandRange = 3f, linearLight = true))

        val band = 8 until big / 2 - 8
        assertTrue(
            band.map { both[it] } != band.map { kernelOnly[it] },
            "the band came out as the kernel alone draws it, so the deband did not run: ${band.map { both[it] }}",
        )
        val edge = big / 2 + 8 until big - 8
        fun steepest(r: List<Int>) = r.zipWithNext().maxOf { (a, b) -> abs(b - a) }
        val bothEdge = edge.map { both[it] }
        val debandEdge = edge.map { debandOnly[it] }
        assertTrue(
            steepest(bothEdge) > steepest(debandEdge),
            "the edge was no steeper than the deband with bilinear, so the kernel did not run: " +
                "${steepest(bothEdge)} against ${steepest(debandEdge)}",
        )
    }

    @Test
    fun `debanding off leaves the write untouched`() {
        // The ladder's first law again, for the second rung: asking for nothing must change nothing,
        // including the chroma coordinate, which this rung also shifts.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val picture = solidNv12(16, 16, y = 120, cb = 100, cr = 150)
        val frame = TestFrame(16, 16, bt(ColorMatrix.Bt709))
        val before = render(composer, frame, picture, targetWidth = 16, targetHeight = 16)
        val after = render(
            composer, frame, picture, targetWidth = 16, targetHeight = 16,
            qualityUniforms = packQualityUniforms(
                RenderQuality.Off, sourceWidth = 16, sourceHeight = 16,
            ),
        )
        assertTrue(before.contentEquals(after), "the neutral value changed the write")
    }

    @Test
    fun `the bicubic kernel interpolates at one to one and sharpens an upscale`() {
        // Two properties, and the first is the reason Catmull-Rom was chosen over B-spline.
        //
        // At its own size the kernel must return the texel itself, because Catmull-Rom
        // INTERPOLATES: a picture drawn 1:1 must be untouched, or every unscaled playback would be
        // quietly filtered. A B-spline kernel would blur it and still pass a "looks smoother" eye
        // test, which is exactly the trap.
        //
        // On an upscale it must be SHARPER than bilinear, which is measurable without eyeballs: a
        // hard edge stretched by bilinear becomes a long linear ramp, while a cubic kernel keeps the
        // transition tighter. Counting how many samples sit strictly between the two levels is that
        // difference, and fewer is sharper.
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)
        val size = 16
        val picture = lumaNv12(size, size) { x, _ -> if (x < size / 2) 60 else 200 }
        val frame = TestFrame(size, size, bt(ColorMatrix.Bt709))
        val cubic = packQualityUniforms(
            RenderQuality(scaler = VideoScaler.CatmullRom),
            sourceWidth = size, sourceHeight = size,
        )

        val oneToOnePlain = render(composer, frame, picture, targetWidth = size, targetHeight = size)
        val oneToOneCubic = render(
            composer, frame, picture, targetWidth = size, targetHeight = size,
            qualityUniforms = cubic,
        )
        assertTrue(
            oneToOnePlain.contentEquals(oneToOneCubic),
            "the kernel changed a picture drawn at its own size, so it is not interpolating",
        )

        // Now the same picture stretched four times, where a kernel can actually show itself.
        val big = size * 4
        val stretchedPlain = render(composer, frame, picture, targetWidth = big, targetHeight = big)
        val stretchedCubic = render(
            composer, frame, picture, targetWidth = big, targetHeight = big,
            qualityUniforms = cubic,
        )
        fun row(bytes: ByteArray) = (0 until big).map { bgraAt(bytes, big, it, big / 2)[1] }
        val bilinearRow = row(stretchedPlain)
        val cubicRow = row(stretchedCubic)

        // The steepest single step across the transition. A sharper kernel concentrates the change
        // into fewer output pixels, so its largest neighbour-to-neighbour jump is bigger. Counting
        // how many samples lie between the two levels does NOT separate them, because both spread
        // the edge over the same four output pixels; what differs is the SHAPE inside those four.
        fun steepest(r: List<Int>) = r.zipWithNext().maxOf { (a, b) -> kotlin.math.abs(b - a) }
        assertTrue(
            steepest(cubicRow) > steepest(bilinearRow),
            "the kernel was no steeper than bilinear on a 4x upscale: cubic ${steepest(cubicRow)}, " +
                "bilinear ${steepest(bilinearRow)}",
        )

        // The signature of a cubic with negative lobes, and the thing bilinear can never do: it
        // overshoots past the two levels it is interpolating between. Asserting it pins that the
        // kernel really is Catmull-Rom and not a smoother in disguise.
        val low = bilinearRow.first()
        val high = bilinearRow.last()
        assertTrue(
            bilinearRow.all { it in low..high },
            "bilinear overshot its endpoints, so this picture cannot separate the two kernels",
        )
        assertTrue(
            cubicRow.any { it < low || it > high },
            "the kernel never overshot, so it is not a cubic with negative lobes: $cubicRow",
        )
    }

    private fun pqEncode1(y: Double): Double {
        val p = y.coerceAtLeast(0.0).pow(0.1593017578125)
        return ((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p)).pow(78.84375)
    }

    private fun pqDecode1(e: Double): Double {
        val p = e.coerceAtLeast(0.0).pow(1.0 / 78.84375)
        return ((p - 0.8359375).coerceAtLeast(0.0) / (18.8515625 - 18.6875 * p)).pow(1.0 / 0.1593017578125)
    }

    /** BT.2390 EETF at srcPeak 1000 on a PQ grey, exactly the shader's arithmetic. */
    private fun expectedToneMappedGrey(electrical: Double): Int {
        val nits = pqDecode1(electrical) * 10000.0
        val srcPq = pqEncode1(1000.0 / 10000.0)
        val dstPq = pqEncode1(203.0 / 10000.0)
        val e1 = (pqEncode1(nits / 10000.0) / srcPq).coerceIn(0.0, 1.0)
        val maxLum = dstPq / srcPq
        val ks = 1.5 * maxLum - 0.5
        val e2 = if (e1 <= ks) e1 else {
            val t = (e1 - ks) / (1.0 - ks)
            val t2 = t * t
            val t3 = t2 * t
            (2 * t3 - 3 * t2 + 1) * ks + (t3 - 2 * t2 + t) * (1 - ks) + (-2 * t3 + 3 * t2) * maxLum
        }
        val mapped = pqDecode1(e2 * srcPq) * 10000.0
        val ratio = if (nits > 1e-4) mapped / nits else 1.0
        val sdr = (nits * ratio / 203.0).coerceIn(0.0, 1.0)
        return (sdr.pow(1.0 / 2.2) * 255.0).roundToInt()
    }

    private fun hdrPq() = ColorSpaceInfo(
        matrix = ColorMatrix.Bt2020Ncl,
        primaries = ColorPrimaries.Bt2020,
        transfer = ColorTransfer.Pq,
        fullRange = true,
    )

    @Test
    fun aPqFrameToneMapsToTheExpectedSdrAndSdrStaysBitExact() {
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        val composer = MetalFrameComposer(device)

        // Full-range PQ grey: Y=160, neutral chroma. Electrical 160/255 is about 314 nits,
        // above the EETF knee but below peak, so the spline shape is what renders.
        val pqFrame = TestFrame(64, 64, hdrPq())
        val pqGrey = { solidNv12(64, 64, y = 160, cb = 128, cr = 128) }

        val raw = render(composer, pqFrame, pqGrey())
        val mapped = render(composer, pqFrame, pqGrey(), toneMapped = true)
        assertTrue(
            !raw.contentEquals(mapped),
            "tone mapping a 314-nit PQ grey must change the picture; identical bytes mean the uniform is dead",
        )

        val got = bgraAt(mapped, 64, 32, 32)
        val expected = expectedToneMappedGrey(160.0 / 255.0)
        for (channel in 0..2) {
            assertTrue(
                abs(got[channel] - expected) <= 3,
                "tone-mapped grey expected about $expected on every channel, got ${got.toList()}",
            )
        }

        // An SDR frame through the tone-mapped path packs mode 0 and must stay bit-exact.
        val sdrFrame = TestFrame(64, 64, bt(ColorMatrix.Bt709))
        val sdrPlain = render(composer, sdrFrame, solidNv12(64, 64, y = 126, cb = 128, cr = 128))
        val sdrToneMapped = render(
            composer, sdrFrame, solidNv12(64, 64, y = 126, cb = 128, cr = 128),
            toneMapped = true,
        )
        assertTrue(
            sdrPlain.contentEquals(sdrToneMapped),
            "an SDR transfer must pack mode 0 and stay bit-exact through the tone-mapped path",
        )
    }
}
