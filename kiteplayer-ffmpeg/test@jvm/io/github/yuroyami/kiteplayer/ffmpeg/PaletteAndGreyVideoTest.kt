package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Paletted and grey video, which the engine does not model, reaches a renderer as RGBA (#740).
 *
 * The decoder converts these frames through a filter graph. Each clip is lossless PNG, and each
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
