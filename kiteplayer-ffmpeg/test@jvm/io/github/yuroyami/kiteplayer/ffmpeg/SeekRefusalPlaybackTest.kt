package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Files that FFmpeg plays and cannot seek in: a refused seek leaves them playing (#1796). */
class SeekRefusalPlaybackTest {

    /** With no container there are no times, so such a file says at the open that it cannot seek. */
    @Test
    fun aRawVideoStreamSaysThatItCannotSeek() = runBlocking {
        for ((codec, format) in listOf("libx264" to "h264", "mjpeg" to "mjpeg")) {
            plays(clip(codec, format, "bin"), format, seekableAtTheOpen = false)
        }
    }

    /** The Matroska reader cannot tell a VC-2 file before it is asked. */
    @Test
    fun aFileThatRefusesItsFirstSeekPlaysOn() = runBlocking {
        plays(clip("vc2", "matroska", "mkv"), "vc2 in matroska", seekableAtTheOpen = true)
    }

    private suspend fun plays(file: File, what: String, seekableAtTheOpen: Boolean) {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val screen = FlashRecorder()
            player.attachRendererAndAwait(screen)
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            assertEquals(seekableAtTheOpen, player.state.value.seekable, "$what: at the open")
            player.play()
            delay(400.milliseconds)
            assertFailsWith<UnsupportedOperationException>(what) { player.seek(1.seconds) }
            withTimeout(20.seconds) { player.state.first { it.status == PlaybackStatus.Ended || it.status == PlaybackStatus.Failed } }
            assertEquals(PlaybackStatus.Ended, player.state.value.status, "$what: ${player.state.value.error}")
            assertEquals(false, player.state.value.seekable, "$what: at the end")
            assertEquals(2_960L, screen.shownPts.last() / 1_000, "$what: the last picture")
        } finally {
            player.closeAndAwait()
            file.delete()
        }
    }

    private fun clip(codec: String, format: String, extension: String): File {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = File.createTempFile("refuses", ".$extension")
        val process = ProcessBuilder(
            ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25:duration=3",
            "-c:v", codec, "-f", format, file.absolutePath,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the clip: $log")
        return file
    }
}
