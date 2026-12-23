package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals

/** A saved picture holds the subtitles that were captured with it (#1229). */
class SnapshotSubtitlesTest {

    /** A 64 by 48 picture whose pixels name their place, turned and mirrored as asked. */
    private class Picture(
        override val rotationDegrees: Int = 0,
        override val mirrored: Boolean = false,
        override val crop: PictureCrop? = null,
    ) : SoftwareReadableFrame {
        override val pts = Pts(0)
        override val duration: Pts? = null
        override val size = VideoSize(64, 48)
        override val pixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace = ColorSpaceInfo()
        override val generation = Generation(0)
        override val hardwareSurface: HwSurfaceKind? = null
        override val planeCount = 1
        override fun planeStride(index: Int) = 64 * 4
        override fun planeHeight(index: Int) = 48
        override fun copyPlane(index: Int, into: ByteArray, offset: Int) {
            for (y in 0 until 48) for (x in 0 until 64) {
                val at = offset + (y * 64 + x) * 4
                into[at] = (x * 3).toByte()
                into[at + 1] = (y * 4).toByte()
                into[at + 2] = 40
                into[at + 3] = -1
            }
        }
        override fun close() = Unit
    }

    /** White at half alpha on the left and in full on the right, premultiplied, 8 by 4 at (10, 20). */
    private fun overlay(width: Int, height: Int) = SubtitleOverlay(
        listOf(
            OverlayImage(
                10, 20,
                RgbaBitmap(8, 4, ByteArray(8 * 4 * 4) { index -> if (index / 4 % 8 < 4) 128.toByte() else -1 }),
            ),
        ),
        width, height, 1L,
    )

    private fun read(png: ByteArray): BufferedImage = ImageIO.read(png.inputStream())

    @Test
    fun theSubtitlesAreDrawnOnceAndNothingElseChanges() {
        val plain = read(Picture().encodeWith(SnapshotFormat.Png, null))
        val titled = read(Picture().encodeWith(SnapshotFormat.Png, overlay(64, 48)))
        for (y in 0 until 48) for (x in 0 until 64) {
            val before = plain.getRGB(x, y) and 0xFFFFFF
            val after = titled.getRGB(x, y) and 0xFFFFFF
            when {
                y !in 20..23 || x !in 10..17 -> assertEquals(before, after, "at $x,$y")
                x >= 14 -> assertEquals(0xFFFFFF, after, "white text is white at $x,$y")
                else -> assertEquals(128 + ((before shr 16 and 0xFF) * 127 + 127) / 255, after shr 16 and 0xFF, "half white at $x,$y")
            }
        }
    }

    /** The picture an app draws itself is the picture the encoder saves, for each turn and mirror. */
    @Test
    fun thePixelsForAnAppAreThePictureTheFileHolds() {
        for (turn in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) for (crop in listOf(null, PictureCrop(4, 2, 6, 8))) {
            val picture = Picture(turn, mirrored, crop)
            val saved = read(picture.encodeWith(SnapshotFormat.Png, null))
            val shown = picture.shownRgba(null)
            assertEquals(saved.width to saved.height, shown.width to shown.height, "turn $turn")
            for (y in 0 until shown.height) for (x in 0 until shown.width) {
                val at = (y * shown.width + x) * 4
                val rgb = (shown.pixels[at].toInt() and 0xFF shl 16) or (shown.pixels[at + 1].toInt() and 0xFF shl 8) or (shown.pixels[at + 2].toInt() and 0xFF)
                assertEquals(saved.getRGB(x, y) and 0xFFFFFF, rgb, "at $x,$y with turn $turn, mirrored $mirrored, crop $crop")
            }
        }
    }

    /** An overlay laid out for another size lands at the same place of the picture. */
    @Test
    fun anOverlayOfAnotherSizeIsScaled() {
        val titled = Picture().shownRgba(overlay(128, 96))
        fun red(x: Int, y: Int) = titled.pixels[(y * 64 + x) * 4].toInt() and 0xFF
        assertEquals(255, red(8, 11), "the text is at half its place and half its size")
        assertEquals(12 * 3, red(12, 11))
    }
}
