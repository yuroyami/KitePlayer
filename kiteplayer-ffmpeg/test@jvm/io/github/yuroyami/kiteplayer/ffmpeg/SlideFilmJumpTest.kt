package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Slides 40 seconds apart with a tone that is another one each second, written by the `ffmpeg` command line,
 * which puts minutes of sound before the slide shown with it (#1921). Skips where there is no `ffmpeg`.
 */
class SlideFilmJumpTest {

    @Test
    fun aJumpPlaysTheSoundAndTheSlideOfItsPlace() = runBlocking {
        for (keyframes in listOf("250", "1")) for (extension in listOf("mkv", "mp4")) withFixture(extension, keyframes) { file ->
            for (at in listOf(20, 90, 130, 300)) jump("$extension, a keyframe each $keyframes slides, to $at s", MediaItem(file.absolutePath), at)
        }
    }

    /** The index of a Matroska file lists the slides alone, so the sound is found by them and not by a read through the file. */
    @Test
    fun aJumpFarIntoTheFilmReadsLittleOfIt() = runBlocking {
        withFixture("mkv", "1", seconds = 2_400) { file ->
            val io = CountingFile(file)
            jump("mkv of 40 minutes", MediaItem(file.name, io = { io }), 2_010) { io.read = 0 }
            assertTrue(io.read < file.length() / 3, "read ${io.read} of ${file.length()} bytes")
        }
    }

    /** A jump into a stretch where the sound pauses plays on, in silence. */
    @Test
    fun aJumpIntoAPauseOfTheSoundPlays() = runBlocking {
        withFixture("mkv", "1", sound = listOf("-af", "aselect='lt(t,10)+gte(t,60)'")) { jumpIntoThePause(it) }
    }

    /** The other language goes on two seconds longer, so its packet is the last one read before the pause. */
    @Test
    fun aJumpIntoAPauseOfTheSoundPlaysBesideASecondLanguage() = runBlocking {
        val two = "[1:a]asplit[x][y];[x]aselect='lt(t,10)+gte(t,60)'[a];[y]aselect='lt(t,12)+gte(t,60)'[b]"
        withFixture("mkv", "1", sound = listOf("-filter_complex", two, "-map", "0:v", "-map", "[a]", "-map", "[b]")) { file ->
            // What the reads meet first differs from run to run.
            repeat(8) { jumpIntoThePause(file) }
        }
    }

    private suspend fun jumpIntoThePause(file: File) {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            player.attachRendererAndAwait(FlashRecorder())
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            withTimeout(30.seconds) { player.seek(45.seconds) }
            player.play()
            withTimeout(15.seconds) { while (player.position() < 48.seconds) delay(20) }
        } finally {
            player.closeAndAwait()
        }
    }

    private class CountingFile(file: File) : MediaIo {
        private val input = RandomAccessFile(file, "r")
        @Volatile var read = 0L
        override val size: Long get() = input.length()
        override val seekable: Boolean get() = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int =
            input.read(into, offset, length).also { if (it > 0) read += it }
        override suspend fun seek(position: Long) = input.seek(position)
        override fun close() = input.close()
    }

    private suspend fun jump(what: String, item: MediaItem, at: Int, opened: () -> Unit = {}) {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val screen = FlashRecorder()
            val sound = Tones()
            player.attachRendererAndAwait(screen)
            player.attachAudioTap(sound)
            withTimeout(30.seconds) { player.open(item) }
            opened()
            withTimeout(30.seconds) { player.seek(at.seconds) }
            player.play()
            val since = TimeSource.Monotonic.markNow()
            while (player.position() < (at + 3).seconds) {
                assertTrue(since.elapsedNow() < 15.seconds, "$what: it stands at ${player.position()}")
                delay(20)
            }
            // The sound can join a moment after the picture on a busy machine.
            val heard = sound.hertz((at + 1) * 1_000_000L + 100_000, (at + 1) * 1_000_000L + 900_000)
            val expected = 400 + 10 * ((at + 1) % 500)
            assertTrue(abs(heard - expected) < 8, "$what: $heard Hz, expected $expected")
            assertEquals(at / 40 * 40_000_000L, screen.shownPts.last(), "$what: slides ${screen.shownPts}")
        } finally {
            player.closeAndAwait()
        }
    }

    private class Tones : AudioTap {
        private val blocks = CopyOnWriteArrayList<Pair<Long, FloatArray>>()
        private var rate = 48_000

        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            rate = format.sampleRate
            blocks += pts.micros to FloatArray(frames) { interleaved[it * format.channels] }
        }

        /** The pitch between two media times, from the sign changes of the samples. */
        fun hertz(fromUs: Long, toUs: Long): Double {
            val samples = blocks.filter { it.first in fromUs until toUs }.flatMap { it.second.asList() }
            if (samples.isEmpty()) return 0.0
            return samples.zipWithNext().count { (a, b) -> a < 0f != b < 0f } / 2.0 * rate / samples.size
        }
    }

    private suspend fun withFixture(extension: String, keyframes: String, seconds: Int = 480, sound: List<String> = emptyList(), block: suspend (File) -> Unit) {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val directory = Files.createTempDirectory("slides").toFile()
        try {
            val file = File(directory, "slides.$extension")
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=1/40:duration=$seconds",
                "-f", "lavfi", "-i", "aevalsrc='0.5*sin(2*PI*(400+10*mod(floor(t)\\,500))*t)':s=48000:d=$seconds",
                *sound.toTypedArray(), "-c:v", "libx264", "-g", keyframes, "-pix_fmt", "yuv420p", "-c:a", "aac", file.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), "ffmpeg could not write the fixture: $log")
            block(file)
        } finally {
            directory.deleteRecursively()
        }
    }
}
