package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * Pictures written one after the other into one file, which FFmpeg reads through the same demuxer as
 * one picture (#1818). One is a photo and stays for five seconds, and more are a film at 25 a second.
 * The test skips where there is no `ffmpeg`.
 */
class PictureFilmTest {

    @Test
    fun aFileWithMoreThanOnePictureIsAFilm() = runBlocking {
        val wrong = mutableListOf<String>()
        for (codec in listOf("mjpeg", "png")) {
            for ((pictures, seconds) in listOf(1 to 5.0, 2 to 0.08, 75 to 3.0)) {
                val file = pictures(codec, pictures)
                val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
                try {
                    val screen = FlashRecorder()
                    player.attachRendererAndAwait(screen)
                    withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
                    player.play()
                    val began = TimeSource.Monotonic.markNow()
                    withTimeout(30.seconds) { player.state.first { it.status == PlaybackStatus.Ended } }
                    val took = began.elapsedNow().toDouble(DurationUnit.SECONDS)
                    val stats = player.stats.value
                    val seen = screen.shownPts.distinct().size + stats.droppedFramesLate
                    if (seen != pictures.toLong() || took !in seconds - 0.2..seconds + 0.6) {
                        wrong += "$codec with $pictures pictures: $seen went out, and it ended after $took s"
                    }
                } finally {
                    player.closeAndAwait()
                    file.delete()
                }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    private fun pictures(codec: String, count: Int): File {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        // Named for neither, so that FFmpeg looks at the bytes.
        val file = File.createTempFile("film", ".bin")
        val process = ProcessBuilder(
            ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=25",
            "-frames:v", "$count", "-c:v", codec, "-f", if (codec == "png") "image2pipe" else "mjpeg", file.absolutePath,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the pictures: $log")
        return file
    }
}
