package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.CapturingOutput
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ObservedBackend
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The steps of #1024 with a real song and the whole player: a 20 second MP3 whose only picture is
 * its cover, in a queue of two, plays on through `setVideoEnabled(false)` and `setVideoEnabled(true)`.
 * Before the fix the sound device stopped twice and the position stood still in Buffering.
 */
class CoverArtVideoSwitchPlaybackTest {

    @Test
    fun aSongWithCoverArtPlaysOnThroughTurningVideoOffAndOn() = runBlocking {
        val song = requireTestMedia(makeSong(), "no ffmpeg on PATH to make the song of #1024")
        val output = CapturingOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output)))
        try {
            withTimeout(15.seconds) { player.openQueue(listOf(MediaItem(song.absolutePath), MediaItem(song.absolutePath))) }
            player.play()
            awaitPosition(player, 500)
            val cover = player.state.value.tracks.selectedTrack(TrackKind.Video)
            assertTrue(cover?.isCoverArt == true, "the cover was not the selected video track: $cover")

            val stopsBefore = output.stops.get()
            val before = player.progress.value.position
            player.setVideoEnabled(false)
            delay(300.milliseconds)
            player.setVideoEnabled(true)
            delay(1500.milliseconds)
            val after1500 = player.progress.value.position
            delay(8000.milliseconds)
            val after9500 = player.progress.value.position
            val status = player.state.value.status
            val stops = output.stops.get() - stopsBefore
            println("#1024 stops=$stops before=$before after1.5s=$after1500 after9.5s=$after9500 status=$status index=${player.state.value.queueIndex}")

            assertEquals(0, stops, "the sound device stopped")
            assertEquals(PlaybackStatus.Playing, status, "the song did not play on")
            assertTrue(after1500 - before >= 1.seconds, "the position stood still: $before then $after1500")
            assertTrue(after9500 - before >= 8.seconds, "the position stood still: $before then $after9500")
        } finally {
            withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
            output.close()
            song.parentFile.deleteRecursively()
        }
    }

    /** The song of #1024, made with its commands, or null with no ffmpeg on PATH. */
    private fun makeSong(): File? {
        val dir = Files.createTempDirectory("kite-1024").toFile()
        val cover = File(dir, "cover.jpg")
        val song = File(dir, "song.mp3")
        val made = run(dir, "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=600x600:rate=1:duration=1", "-frames:v", "1", cover.path) &&
            run(
                dir, "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=20", "-i", cover.path,
                "-map", "0:a", "-map", "1:v", "-c:a", "libmp3lame", "-b:a", "128k", "-c:v", "mjpeg",
                "-disposition:v", "attached_pic", "-id3v2_version", "3", song.path,
            )
        if (made && song.isFile) return song
        dir.deleteRecursively()
        return null
    }

    private fun run(dir: File, vararg command: String): Boolean = try {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (_: java.io.IOException) {
        false
    }

    private suspend fun awaitPosition(player: KitePlayer, millis: Long) {
        val reached = withTimeoutOrNull(20.seconds) {
            while (player.progress.value.position.inWholeMilliseconds < millis) delay(20.milliseconds)
            true
        }
        assertTrue(reached == true, "the song never reached $millis ms: ${player.progress.value}")
    }
}
