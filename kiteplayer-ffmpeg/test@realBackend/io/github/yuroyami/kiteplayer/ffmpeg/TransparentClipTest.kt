package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A clip with an alpha layer plays and is saved as a whole picture, with nothing transparent in it. */
class TransparentClipTest {

    private fun item() = MediaItem.from(MediaIo.ofBytes(transparentClip()), "sticker.webm")

    @Test
    fun theAlphaLayerIsLeftOutOfThePicture() = runBlocking {
        val source = openSource(item())
        val video = source.streams.first { it.kind == TrackKind.Video }
        source.selectStreams(setOf(video.index))
        val decoder = checkNotNull(source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Auto) })
        try {
            while (true) {
                val packet = source.readPacket()
                decoder.send(packet)
                val end = packet == null
                packet?.close()
                val frame = decoder.receive() ?: if (end) error("the clip has no picture") else continue
                (frame as SoftwareReadableFrame).use {
                    assertEquals(PlayerPixelFormat.Yuv420p, it.planeFormat)
                    assertEquals(3, it.planeCount)
                    // Red has the luma 81. The hidden half keeps it.
                    val luma = ByteArray(it.planeStride(0) * it.planeHeight(0)).also { bytes -> it.copyPlane(0, bytes, 0) }
                    for (x in listOf(8, 56)) assertEquals(81.0, (luma[x].toInt() and 0xFF).toDouble(), 6.0, "the luma at $x")
                }
                break
            }
        } finally {
            decoder.close()
            source.close()
        }
    }

    @Test
    fun aThumbnailHasNoAlpha() = runBlocking {
        for (width in listOf(64, 32)) {
            val image = Thumbnails.at(item(), listOf(Duration.ZERO), maxWidth = width, format = SnapshotFormat.Png).single()
            assertEquals(width, image.width)
            assertEquals(PNG_RGB, image.bytes[PNG_COLOR_TYPE].toInt(), "the colour type of a PNG $width wide")
        }
    }

    private companion object {
        /** Where a PNG states its colour type, and the type with no alpha. */
        const val PNG_COLOR_TYPE = 25
        const val PNG_RGB = 2
    }
}
