package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Video in a layout the engine does not model reaches a renderer in one it does (#740). Paletted
 * and grey video arrives as RGBA, and deep or 4:4:0 YUV video as the nearest modelled YUV layout.
 *
 * The decoder converts these frames through a filter graph. Each clip is lossless, and each
 * reference is ffmpeg's own RGBA conversion of the clip's first frame.
 */
class PaletteAndGreyVideoTest {

    private class Decoded(val frames: List<VideoFrame>, val warnings: List<PlaybackWarning>)

    /** Every frame of [clip]'s video track, decoded in software, and what the source warned. */
    private fun decodeAll(clip: String): Decoded = runBlocking {
        val mediaDir = requireTestMedia(formatMatrixMediaDir(), "testmedia missing; run scripts/testmedia.sh")
        val file = File(mediaDir, clip)
        requireTestMedia(file.exists(), "$clip missing; run scripts/testmedia.sh")
        val source = KiteFFmpegSourceFactory().open(MediaItem(file.path)) as KiteFFmpegSource
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        val frames = mutableListOf<VideoFrame>()
        try {
            val video = source.streams.first { it.kind == TrackKind.Video }
            source.selectStreams(setOf(video.index))
            val decoder = checkNotNull(
                source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Off) },
            ) { "no software decoder accepted ${video.codec}" }
            try {
                while (true) {
                    val packet = source.readPacket()
                    if (packet == null) {
                        decoder.send(null)
                        while (true) frames += decoder.receive() ?: break
                        break
                    }
                    try {
                        while (!decoder.send(packet)) frames += decoder.receive() ?: break
                    } finally {
                        packet.close()
                    }
                    while (true) frames += decoder.receive() ?: break
                }
            } finally {
                decoder.close()
            }
        } catch (failure: Throwable) {
            frames.forEach { it.close() }
            throw failure
        } finally {
            source.close()
        }
        Decoded(frames, warnings)
    }

    /** Asserts that the first frame of [clip] is RGBA and converts to its reference dump. */
    private fun assertConvertsToReference(clip: String, reference: String): Decoded {
        val decoded = decodeAll(clip)
        try {
            assertEquals(3, decoded.frames.size, "$clip has three frames")
            for (frame in decoded.frames) {
                assertEquals(PlayerPixelFormat.Rgba, frame.pixelFormat, "a frame of $clip must arrive as RGBA")
            }
            val expected = File(formatMatrixMediaDir(), reference).readBytes()
            val actual = SoftwareConverter.toRgba(decoded.frames.first() as KiteFFmpegVideoFrame)
            assertEquals(expected.size, actual.size, "the converted frame is the wrong size")
            val first = expected.indices.firstOrNull { expected[it] != actual[it] }
            assertEquals(null, first, "$clip must show ffmpeg's own RGBA picture. First difference at byte $first")
        } finally {
            decoded.frames.forEach { it.close() }
        }
        return decoded
    }

    /**
     * Asserts that every frame of [clip] arrives as [layout], keeps the clip's BT.709 studio range
     * tags, and shows ffmpeg's own picture within rounding (#740).
     */
    private fun assertConvertsToYuv(clip: String, layout: PlayerPixelFormat): Decoded {
        val decoded = decodeAll(clip)
        try {
            assertEquals(3, decoded.frames.size, "$clip has three frames")
            for (frame in decoded.frames) {
                assertEquals(layout, frame.pixelFormat, "a frame of $clip must arrive as $layout")
                assertEquals(ColorMatrix.Bt709, frame.colorSpace.matrix, "a frame of $clip lost its matrix")
                assertFalse(frame.colorSpace.fullRange, "a frame of $clip lost its studio range")
            }
            val expected = File(formatMatrixMediaDir(), clip.substringBeforeLast('.') + ".rgba").readBytes()
            val actual = SoftwareConverter.toRgba(decoded.frames.first() as KiteFFmpegVideoFrame)
            assertEquals(expected.size, actual.size, "the converted frame is the wrong size")
            // Colour components only. A shifted matrix or range moves the mean by tens of levels.
            val errors = expected.indices.filter { it % 4 != 3 }.map { abs((expected[it].toInt() and 0xFF) - (actual[it].toInt() and 0xFF)) }
            assertTrue(errors.average() < 2.0, "$clip differs from ffmpeg's picture by ${errors.average()} on average, ${errors.max()} at most")
        } finally {
            decoded.frames.forEach { it.close() }
        }
        return decoded
    }

    @Test
    fun aDeep444FrameArrivesAs8Bit444AndWarnsOnce() {
        val decoded = assertConvertsToYuv("colors-yuv444p10le.mkv", PlayerPixelFormat.Yuv444p)
        val warning = decoded.warnings.single()
        assertTrue(warning is PlaybackWarning.ColorApproximated && "yuv444p10le" in warning.detail, "got $warning")
    }

    @Test
    fun aTwelveBit420FrameArrivesAsTenBit420AndWarnsOnce() {
        val decoded = assertConvertsToYuv("colors-yuv420p12le.mkv", PlayerPixelFormat.Yuv420p10le)
        val warning = decoded.warnings.single()
        assertTrue(warning is PlaybackWarning.ColorApproximated && "yuv420p12le" in warning.detail, "got $warning")
    }

    @Test
    fun a440FrameArrivesAs444WithNoWarning() {
        val decoded = assertConvertsToYuv("colors-yuv440p.mkv", PlayerPixelFormat.Yuv444p)
        assertEquals(emptyList(), decoded.warnings, "4:4:0 goes to 4:4:4 with no loss")
    }

    @Test
    fun aPalettedFrameArrivesAsItsRgbaPicture() {
        val decoded = assertConvertsToReference("colors-pal8.mkv", "colors-pal8.rgba")
        assertEquals(emptyList(), decoded.warnings, "a palette converts to RGBA exactly, so nothing is approximated")
    }

    @Test
    fun anEightBitGreyFrameArrivesAsItsRgbaPicture() {
        val decoded = assertConvertsToReference("colors-gray.mkv", "colors-gray.rgba")
        assertEquals(emptyList(), decoded.warnings, "8-bit grey converts to RGBA exactly, so nothing is approximated")
    }

    @Test
    fun aDeepGreyFrameArrivesAsRgbaAndWarnsOnce() {
        val decoded = assertConvertsToReference("colors-gray16be.mkv", "colors-gray16be.rgba")
        val warning = decoded.warnings.single()
        assertTrue(warning is PlaybackWarning.ColorApproximated, "the cut to 8 bits is said once, got $warning")
        assertTrue("gray16be" in warning.detail, "the warning names the source layout: ${warning.detail}")
    }
}
