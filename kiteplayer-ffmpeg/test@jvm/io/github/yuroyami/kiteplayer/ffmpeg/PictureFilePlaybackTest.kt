package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A PNG and a JPEG file through the whole player and FFmpeg, shown as a still picture (#1227). */
class PictureFilePlaybackTest {

    @Test
    fun aPictureFileStaysOnTheScreen() = runBlocking {
        for (format in listOf("png", "jpg")) {
            val file = File.createTempFile("picture", ".$format")
            val image = BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
            image.createGraphics().apply { color = Color.ORANGE }.fillRect(40, 40, 200, 120)
            check(ImageIO.write(image, format, file)) { "no $format writer" }
            val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
            try {
                withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
                player.play()
                withTimeout(10.seconds) { player.state.first { it.status == PlaybackStatus.Playing } }
                delay(2.seconds)
                assertEquals(PlaybackStatus.Playing, player.state.value.status, "a $format file after two seconds")
                withTimeout(10.seconds) { player.state.first { it.status == PlaybackStatus.Ended } }
            } finally {
                player.closeAndAwait()
                file.delete()
            }
        }
    }

    /** The kept picture answers a capture while the item plays and while it is paused (#1797). */
    @Test
    fun aPictureFileIsCaptured() = runBlocking {
        val file = File.createTempFile("picture", ".png")
        check(ImageIO.write(BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB), "png", file)) { "no png writer" }
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            assertEquals(320, withTimeout(10.seconds) { player.captureFrame() }.size.width, "paused")
            player.play()
            withTimeout(10.seconds) { player.state.first { it.status == PlaybackStatus.Playing } }
            assertEquals(320, withTimeout(10.seconds) { player.captureFrame() }.size.width, "playing")
        } finally {
            player.closeAndAwait()
            file.delete()
        }
    }
}
