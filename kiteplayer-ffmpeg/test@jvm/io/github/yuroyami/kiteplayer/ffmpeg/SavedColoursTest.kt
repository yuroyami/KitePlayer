package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A saved picture has the colours that a renderer shows (#1142, #1197). */
class SavedColoursTest {

    /** One colour in 4:2:0. */
    private class Flat(
        width: Int,
        height: Int,
        private val y: Int,
        private val u: Int,
        private val v: Int,
        override val colorSpace: ColorSpaceInfo,
        override val rotationDegrees: Int = 0,
    ) : SoftwareReadableFrame {
        override val pts = Pts(0)
        override val duration: Pts? = null
        override val size = VideoSize(width, height)
        override val pixelFormat = PlayerPixelFormat.Yuv420p
        override val mirrored = false
        override val crop: PictureCrop? = null
        override val generation = Generation(0)
        override val hardwareSurface: HwSurfaceKind? = null
        override val planeCount = 3
        override fun planeStride(index: Int) = if (index == 0) size.width else size.width / 2
        override fun planeHeight(index: Int) = if (index == 0) size.height else size.height / 2
        override fun copyPlane(index: Int, into: ByteArray, offset: Int) {
            into.fill(intArrayOf(y, u, v)[index].toByte(), offset, offset + planeStride(index) * planeHeight(index))
        }
        override fun close() = Unit
    }

    private fun read(file: ByteArray): BufferedImage = ImageIO.read(file.inputStream())

    private fun middle(file: ByteArray): List<Int> = read(file).let { rgbOf(it, it.width / 2, it.height / 2) }

    private fun rgbOf(image: BufferedImage, x: Int, y: Int): List<Int> =
        image.getRGB(x, y).let { listOf(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) }

    private fun assertNear(expected: List<Int>, actual: List<Int>, within: Int, what: String) =
        assertTrue(expected.indices.all { abs(expected[it] - actual[it]) <= within }, "$what was saved as $actual, and it is $expected")

    @Test
    fun aFullRangeGreyKeepsItsLevel() {
        val full = ColorSpaceInfo(matrix = ColorMatrix.Bt709, fullRange = true)
        for (level in listOf(8, 24, 240)) for (format in SnapshotFormat.entries) {
            assertNear(List(3) { level }, middle(Flat(1280, 720, level, 128, 128, full).encode(format)), 2, "a full range $level in $format")
        }
    }

    @Test
    fun theMatrixOfTheVideoIsUsedWhateverItsSizeAndTurn() {
        val hd = ColorSpaceInfo(matrix = ColorMatrix.Bt709)
        val sd = ColorSpaceInfo(matrix = ColorMatrix.Smpte170m)
        val wide = ColorSpaceInfo(matrix = ColorMatrix.Bt2020Ncl)
        assertNear(listOf(255, 0, 0), middle(Flat(640, 360, 63, 102, 240, hd).encode(SnapshotFormat.Png)), 3, "BT.709 red")
        assertNear(listOf(255, 0, 0), middle(Flat(640, 360, 63, 102, 240, hd, 90).encode(SnapshotFormat.Png)), 3, "BT.709 red on its side")
        assertNear(listOf(255, 0, 0), middle(Flat(1920, 1080, 81, 90, 240, sd).encode(SnapshotFormat.Jpeg)), 3, "BT.601 red")
        assertNear(listOf(255, 0, 0), middle(Flat(3840, 2160, 74, 97, 240, wide).encode(SnapshotFormat.Jpeg)), 3, "BT.2020 red")
    }

    /** Each layout and matrix of the test media, against the player's own conversion of the same frame. */
    @Test
    fun aThumbnailHasTheColoursOfTheScreen() = runBlocking {
        val dir = File(formatMatrixMediaDir() ?: return@runBlocking)
        val clips = dir.listFiles().orEmpty().filter { it.name.startsWith("colors-") && it.extension in setOf("mp4", "mkv") }.sortedBy { it.name }
        assertTrue(clips.size > 10, "the colour clips are missing")
        for (clip in clips) {
            val (width, height, screen) = firstPicture(clip)
            val whole = read(Thumbnails.at(MediaItem(clip.path), listOf(0.seconds), width, SnapshotFormat.Png).single().bytes)
            assertEquals(width to height, whole.width to whole.height, clip.name)
            for (y in 0 until height step 7) for (x in 0 until width step 7) {
                assertNear(screenAt(screen, width, x, y), rgbOf(whole, x, y), 3, "${clip.name} at $x,$y")
            }
            // A small one mixes neighbours, so only its mean says something.
            val small = read(Thumbnails.at(MediaItem(clip.path), listOf(0.seconds), width / 2, SnapshotFormat.Png).single().bytes)
            assertEquals(width / 2, small.width, clip.name)
            assertNear(meanOf(whole), meanOf(small), 4, "the mean of ${clip.name}, made small,")
        }
    }

    private fun screenAt(rgba: ByteArray, width: Int, x: Int, y: Int): List<Int> = List(3) { rgba[(y * width + x) * 4 + it].toInt() and 0xFF }

    private fun meanOf(image: BufferedImage): List<Int> {
        val sums = LongArray(3)
        for (y in 0 until image.height) for (x in 0 until image.width) rgbOf(image, x, y).forEachIndexed { i, value -> sums[i] += value }
        return sums.map { (it / (image.width * image.height)).toInt() }
    }

    private suspend fun firstPicture(clip: File): Triple<Int, Int, ByteArray> {
        val source = openSource(MediaItem(clip.path))
        try {
            val stream = assertNotNull(source.firstVideo)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(source.videoDecoderFactories().first().create(stream, HwdecPolicy.Off))
            try {
                var frame: VideoFrame? = null
                while (frame == null) {
                    val packet = source.readPacket()
                    if (packet == null) decoder.send(null) else packet.use { decoder.send(it) }
                    frame = decoder.receive()
                }
                return frame.use { Triple(it.size.width, it.size.height, SoftwareConverter.toRgba(it as KiteFFmpegVideoFrame)) }
            } finally {
                decoder.close()
            }
        } finally {
            source.close()
        }
    }
}
