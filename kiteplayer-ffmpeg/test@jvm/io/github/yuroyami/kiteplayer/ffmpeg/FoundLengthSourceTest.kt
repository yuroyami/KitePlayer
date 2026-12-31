package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.BufferPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Files that do not state how long they are, or guess it (#1826). */
class FoundLengthSourceTest {
    private val folder: File = Files.createTempDirectory("kite-length").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private val film = "-f lavfi -i testsrc2=s=320x180:r=25:d=16 -f lavfi -i sine=440:d=16:r=48000"
    private val song = "-f lavfi -i sine=440:d=10:r=44100 -f lavfi -i anoisesrc=d=30:r=44100:a=0.3 -filter_complex [0][1]concat=n=2:v=0:a=1"

    /** What `ffmpeg` writes with [options] into a pipe, which it cannot go back in. */
    private fun piped(name: String, options: String): File {
        val file = File(folder, name)
        val made = try {
            ProcessBuilder(listOf("ffmpeg", "-v", "error") + options.split(' ') + "pipe:1")
                .redirectOutput(file).redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
        } catch (_: java.io.IOException) {
            false
        }
        requireTestMedia(made, "ffmpeg made no $name")
        return file
    }

    private fun shows(file: File, seconds: Double) = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            player.open(MediaItem(file.path))
            val state = withTimeout(5.seconds) { player.state.first { it.duration != null && !it.durationIsEstimate } }
            assertTrue(abs(state.duration!!.inWholeMilliseconds / 1_000.0 - seconds) < 0.1, "${file.name} is ${state.duration} long")
            val told = player.inspect(MediaItem(file.path), cover = false, exactDuration = true)
            assertEquals(state.duration, told.duration)
            assertFalse(told.durationIsEstimate)
            val plain = player.inspect(MediaItem(file.path))
            assertTrue(plain.duration == null || plain.durationIsEstimate, "${file.name} states ${plain.duration}")
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun aWebmOfABrowser() = shows(piped("r.webm", "$film -c:v libvpx -deadline realtime -c:a libopus -f webm"), 16.0)

    @Test
    fun aLargeMatroskaFromAPipe() = shows(piped("r.mkv", "$film -c:v rawvideo -pix_fmt yuv420p -c:a flac -f matroska"), 16.0)

    @Test
    fun aFlacFromAPipe() = shows(piped("r.flac", "-f lavfi -i sine=440:d=16:r=48000 -f flac"), 16.0)

    @Test
    fun anAviFromAPipe() = shows(piped("r.avi", "$film -c:v mpeg4 -c:a libmp3lame -f avi"), 16.0)

    @Test
    fun anMp3WithoutItsHeader() = shows(piped("r.mp3", "$song -c:a libmp3lame -q:a 4 -write_xing 0 -f mp3"), 40.0)

    @Test
    fun anAacSongWithoutAContainer() = shows(piped("r.aac", "$song -c:a aac -b:a 128k -f adts"), 40.0)

    @Test
    fun aFileFromAServerIsNotReadWhole() = runBlocking {
        val bytes = piped("r.mkv", "$film -c:v rawvideo -pix_fmt yuv420p -c:a flac -f matroska").readBytes()
        assertTrue(bytes.size > 20_000_000)
        val read = java.util.concurrent.atomic.AtomicLong()
        // The usual read-ahead would take in the whole of this short film.
        val buffer = BufferPolicy(totalBytes = 4L * 1024 * 1024)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()), buffer = buffer))
        try {
            player.open(MediaItem("https://example.com/r.mkv", io = {
                val reader = MediaIo.ofBytes(bytes).open()
                object : MediaIo by reader {
                    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int =
                        reader.read(into, offset, length).also { read.addAndGet(it.toLong()) }
                }
            }))
            val state = withTimeout(5.seconds) { player.state.first { it.duration != null } }
            assertTrue(abs(state.duration!!.inWholeMilliseconds - 16_000) < 100, "${state.duration}")
            assertTrue(read.get() < bytes.size, "${read.get()} of ${bytes.size} bytes were read")
        } finally {
            player.closeAndAwait()
        }
    }
}
