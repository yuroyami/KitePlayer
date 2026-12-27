package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A file whose picture starts four seconds after its sound, written by the `ffmpeg` command line, with
 * another tone for each second (#1830). A jump into the first four seconds plays the sound that is
 * there. The test skips where there is no `ffmpeg`.
 */
class LatePicturePlaybackTest {

    /** The reads after a seek start at the sound of the target, in each kind of file. */
    @Test
    fun theReadsStartAtTheSoundOfTheTarget() = runBlocking {
        val starts = mutableMapOf<String, Long?>()
        for (extension in listOf("mkv", "mp4", "ts")) withFixture(extension) { file ->
            val source = openSource(MediaItem(file.absolutePath))
            try {
                val sound = source.streams.first { it.kind == TrackKind.Audio }.index
                source.selectStreams(source.streams.map { it.index }.toSet())
                // As the player does, which reads from the start before anyone can seek.
                repeat(20) { source.readPacket()?.close() }
                source.seekToKeyframe(Pts(2_500_000))
                var first: Long? = null
                while (first == null) source.readPacket()?.use { if (it.streamIndex == sound) first = it.pts?.micros } ?: break
                starts[extension] = first
            } finally {
                source.close()
            }
        }
        assertTrue(starts.values.all { it != null && it in 1_500_000..2_510_000 }, "the first sound after a seek to 2.5 s: $starts")
    }

    @Test
    fun aJumpBeforeTheFirstPicturePlaysTheSoundThere() = runBlocking {
        for (extension in listOf("mkv", "mp4", "ts")) withFixture(extension) { file ->
            for (playing in listOf(false, true)) jumps("$extension, playing $playing", file, playing)
        }
    }

    private suspend fun jumps(what: String, file: File, playing: Boolean) {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val screen = FlashRecorder()
            val sound = Tones()
            player.attachRendererAndAwait(screen)
            player.attachAudioTap(sound)
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            assertTrue(player.position() < 100.milliseconds, "$what: it opens at ${player.position()}")
            if (playing) {
                player.play()
                delay(300)
            }
            player.seek(TARGET)
            assertTrue(player.position() in TARGET..TARGET + 100.milliseconds, "$what: after the jump it reads ${player.position()}")
            if (!playing) {
                delay(300)
                player.play()
            }
            val pictures = screen.shownPts.size
            var last = player.position()
            val since = TimeSource.Monotonic.markNow()
            while (last < 4300.milliseconds) {
                val now = player.position()
                assertTrue(now >= last, "$what: the position went back from $last to $now")
                assertTrue(since.elapsedNow() < 10.seconds, "$what: it stands at $now")
                last = now
                if (now < 3900.milliseconds) assertEquals(pictures, screen.shownPts.size, "$what: a picture showed at $now")
                delay(10)
            }
            assertTrue(screen.shownPts.size > pictures, "$what: the picture joined")
            // The old place, under a second, still reaches the tap until the seek has parked the workers.
            val places = sound.blocks.map { it.first }.dropWhile { it < 1_000_000 }
            assertEquals(emptyList(), places.filter { it < 1_000_000 }, "$what: sound of the old place after the jump")
            val first = assertNotNull(places.firstOrNull(), "$what: no sound")
            assertTrue(abs(first - TARGET.inWholeMicroseconds) < 30_000, "$what: the sound starts at $first us")
            for ((from, to, hertz) in listOf(Triple(2_550_000, 2_950_000, 800), Triple(3_050_000, 3_950_000, 1000))) {
                val heard = sound.hertz(from.toLong(), to.toLong())
                assertTrue(abs(heard - hertz) < 40, "$what: $heard Hz from $from us, expected $hertz")
            }
        } finally {
            player.closeAndAwait()
        }
    }

    /** What the player hands to its output, block by block, with the media time of each. */
    private class Tones : AudioTap {
        val blocks: MutableList<Pair<Long, FloatArray>> = CopyOnWriteArrayList()
        private var rate = 48_000

        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            rate = format.sampleRate
            blocks += pts.micros to FloatArray(frames) { interleaved[it * format.channels] }
        }

        /** The pitch between two media times, from the sign changes of the samples. */
        fun hertz(fromUs: Long, toUs: Long): Double {
            val samples = blocks.filter { it.first in fromUs until toUs }.flatMap { it.second.asList() }
            if (samples.isEmpty()) return 0.0
            val crossings = samples.zipWithNext().count { (a, b) -> a < 0f != b < 0f }
            return crossings / 2.0 * rate / samples.size
        }
    }

    private suspend fun withFixture(extension: String, block: suspend (File) -> Unit) {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val directory = Files.createTempDirectory("latepicture").toFile()
        try {
            val file = File(directory, "late.$extension")
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y",
                "-f", "lavfi", "-i", "aevalsrc='0.5*sin(2*PI*(400+200*floor(t))*t)':s=48000:d=12",
                "-itsoffset", "4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=25:duration=8",
                "-map", "1:v", "-map", "0:a",
                // Without it FFmpeg 6.1 fills the four seconds before the picture of an MP4 with copies.
                "-fps_mode", "vfr", "-c:v", "libx264", "-preset", "veryfast", "-g", "50", "-pix_fmt", "yuv420p",
                "-c:a", "aac", file.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), "ffmpeg could not write the fixture: $log")
            block(file)
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        val TARGET: Duration = 2500.milliseconds
    }
}
