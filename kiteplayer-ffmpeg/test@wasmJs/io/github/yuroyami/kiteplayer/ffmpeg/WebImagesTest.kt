package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Screenshots and thumbnails on the web, where the browser encodes them (#1235). */
class WebImagesTest {

    @Test
    fun aFrameIsSavedAsTheScreenShowsIt() = runTest(timeout = 3.minutes) {
        if (karmaMatrixConfig() == null) return@runTest println("skipped: runs only in the browser half, which has a canvas")
        // Four columns: one the crop removes, then red, green and blue. Turned right by a quarter.
        val columns = listOf(listOf(9, 9, 9), listOf(255, 0, 0), listOf(0, 255, 0), listOf(0, 0, 255))
        val frame = PackedFrame(4, 2, ByteArray(4 * 2 * 4) { at ->
            val column = columns[at / 4 % 4]
            (if (at % 4 == 3) 255 else column[at % 4]).toByte()
        }, PictureCrop(left = 1), rotationDegrees = 90)
        val png = frame.encodeImage(SnapshotFormat.Png)
        assertContentEquals(PNG_SIGNATURE, png.copyOf(8))
        assertEquals(2 to 3, pngSize(png))
        val jpeg = frame.encodeImage(SnapshotFormat.Jpeg)
        assertEquals(listOf(0xFF, 0xD8, 0xFF), jpeg.take(3).map { it.toInt() and 0xFF })
        assertFailsWith<UnsupportedOperationException> { frame.encode(SnapshotFormat.Png) }
    }

    @Test
    fun twoThumbnailsOfAClip() = runTest(timeout = 3.minutes) {
        val setup = karmaMatrixConfig()?.split("\n") ?: return@runTest println("skipped: runs only in the browser half")
        val (module, media) = setup
        KiteFFmpegWeb.load(module)
        val bytes = checkNotNull(fetchBytes("$media/sync1080p30.mp4")) { "the page could not fetch sync1080p30.mp4" }
        val item = MediaItem.from(MediaIo.ofBytes(bytes), "sync1080p30.mp4")
        val images = Thumbnails.at(item, listOf(1.seconds, 2.seconds), maxWidth = 160, format = SnapshotFormat.Png)
        assertEquals(listOf(1.seconds, 2.seconds), images.map { it.position })
        for (image in images) {
            assertEquals(160 to 90, image.width to image.height)
            assertEquals(160 to 90, pngSize(image.bytes))
        }
        assertTrue(!images[0].bytes.contentEquals(images[1].bytes), "both images show the same picture")
    }

    private fun pngSize(png: ByteArray): Pair<Int, Int> {
        fun int(at: Int) = (0 until 4).fold(0) { value, i -> (value shl 8) or (png[at + i].toInt() and 0xFF) }
        return int(16) to int(20)
    }

    private class PackedFrame(
        width: Int,
        height: Int,
        private val rgba: ByteArray,
        override val crop: PictureCrop?,
        override val rotationDegrees: Int,
    ) : SoftwareReadableFrame {
        override val size = VideoSize(width, height)
        override val pts = Pts.Zero
        override val duration: Pts? get() = null
        override val generation = Generation(1)
        override val pixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace = ColorSpaceInfo()
        override val hardwareSurface: HwSurfaceKind? get() = null
        override val planeCount: Int get() = 1
        override fun planeStride(index: Int): Int = size.width * 4
        override fun planeHeight(index: Int): Int = size.height
        override fun copyPlane(index: Int, into: ByteArray, offset: Int) {
            rgba.copyInto(into, offset)
        }
        override fun close() {}
    }

    private companion object {
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
