package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KeyframeChoice
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The FFmpeg source lands a keyframe seek on the keyframe its [KeyframeChoice] names (#496), with
 * real FFmpeg on the JVM, in a 40 s file with a keyframe every 10 s and B-frames, so a keyframe's
 * decode time and show time differ. The fixture is written by the `ffmpeg` command line, and the
 * test skips where there is none, as the live tests do.
 */
class KeyframeChoiceSourceTest {

    @Test
    fun eachChoiceLandsOnItsKeyframeInMp4AndMatroska() = runBlocking {
        val ffmpeg = ffmpegCli ?: return@runBlocking
        val directory = Files.createTempDirectory("keyframe-choice").toFile()
        try {
            for (extension in listOf("mp4", "mkv")) {
                val file = File(directory, "sparse.$extension")
                writeSparseKeyframes(ffmpeg, file)
                KiteFFmpegMediaBackend().open(MediaItem(file.absolutePath)).use { session ->
                    val source = session.source
                    val video = assertNotNull(source.streams.firstOrNull { it.kind == TrackKind.Video })
                    source.selectStreams(setOf(video.index))
                    suspend fun landing(target: Long, choice: KeyframeChoice): Long {
                        source.seekToKeyframe(Pts(target), choice)
                        return source.firstPictureMicros(video.index)
                    }
                    assertEquals(10_000_000, landing(17_000_000, KeyframeChoice.Before), extension)
                    assertEquals(20_000_000, landing(17_000_000, KeyframeChoice.After), extension)
                    assertEquals(20_000_000, landing(17_000_000, KeyframeChoice.Closest), extension)
                    assertEquals(10_000_000, landing(13_000_000, KeyframeChoice.Closest), extension)
                    assertEquals(20_000_000, landing(20_000_000, KeyframeChoice.After), extension)
                    // No keyframe follows 35 s, so both take the one before.
                    assertEquals(30_000_000, landing(35_000_000, KeyframeChoice.After), extension)
                    assertEquals(30_000_000, landing(35_000_000, KeyframeChoice.Closest), extension)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    /** Segments of 4 s with a keyframe every 2 s, so every second keyframe stands inside a segment (#1154). */
    @Test
    fun eachChoiceLandsOnItsKeyframeInHls() = runBlocking {
        val ffmpeg = ffmpegCli ?: return@runBlocking
        val directory = Files.createTempDirectory("keyframe-choice-hls").toFile()
        try {
            writeHls(ffmpeg, directory)
            KiteFFmpegMediaBackend().open(HlsFolder(directory.path).item("a.m3u8")).use { session ->
                val source = session.source
                val video = assertNotNull(source.streams.firstOrNull { it.kind == TrackKind.Video })
                source.selectStreams(source.streams.map { it.index }.toSet())
                suspend fun landing(target: Long, choice: KeyframeChoice): Double {
                    source.seekToKeyframe(Pts(target), choice)
                    return source.firstPictureMicros(video.index) / 1_000_000.0
                }
                // The sound starts a little before the picture, so the times are off by its lead.
                fun lands(expected: Double, at: Double, what: String) = assertEquals(expected, at, 0.1, what)
                for (start in listOf(2.0, 6.0, 4.0, 20.0)) {
                    val target = (start * 1_000_000).toLong() + 500_000
                    lands(start, landing(target, KeyframeChoice.Before), "before $target")
                    lands(start + 2, landing(target, KeyframeChoice.After), "after $target")
                    lands(start, landing(target, KeyframeChoice.Closest), "closest to $target")
                    lands(start + 2, landing(target + 1_000_000, KeyframeChoice.Closest), "closest to ${target + 1_000_000}")
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    /** The player turns a direction into a choice, so a skip moves the way it points (#1154). */
    @Test
    fun aSkipInHlsMovesTheWayItPoints() = runBlocking {
        val ffmpeg = ffmpegCli ?: return@runBlocking
        val directory = Files.createTempDirectory("keyframe-skip-hls").toFile()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            writeHls(ffmpeg, directory)
            withTimeout(30.seconds) { player.open(HlsFolder(directory.path).item("a.m3u8")) }
            player.setKeyframeChoice(KeyframeChoice.InSeekDirection)
            for ((from, to, landing) in listOf(Triple(2.0, 4.5, 6.0), Triple(6.0, 6.5, 8.0), Triple(8.0, 7.5, 6.0))) {
                player.seek(from.seconds)
                player.seek(to.seconds, SeekMode.Keyframe)
                assertEquals(landing, player.position().inWholeMilliseconds / 1_000.0, 0.1, "a skip from $from s to $to s")
            }
        } finally {
            player.closeAndAwait()
            directory.deleteRecursively()
        }
    }

    /** The show time of the first picture packet read, which a keyframe seek makes the keyframe. */
    private suspend fun PlayerMediaSource.firstPictureMicros(stream: Int): Long {
        while (true) {
            val packet = assertNotNull(readPacket(), "the media ended before a picture")
            packet.use {
                if (it.streamIndex == stream) {
                    assertTrue(it.isKeyframe, "the first picture after a keyframe seek is not a keyframe")
                    return assertNotNull(it.pts).micros
                }
            }
        }
    }

    /** 40 s of a moving test picture at 10 frames a second, a keyframe exactly every 10 s, with B-frames. */
    private fun writeSparseKeyframes(ffmpeg: String, file: File) {
        run(
            ffmpeg,
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10:duration=40",
            "-c:v", "libx264", "-preset", "veryfast", "-bf", "2",
            "-g", "100", "-keyint_min", "100", "-sc_threshold", "0", "-pix_fmt", "yuv420p",
            file.absolutePath,
        )
    }

    /** 40 s of picture and sound as `a.m3u8` in [directory], in segments of 4 s with a keyframe every 2 s. */
    private fun writeHls(ffmpeg: String, directory: File) = run(
        ffmpeg, "-f", "lavfi", "-i", "testsrc2=s=320x180:r=25:d=40", "-f", "lavfi", "-i", "sine=d=40",
        "-c:v", "libx264", "-g", "50", "-keyint_min", "50", "-sc_threshold", "0", "-pix_fmt", "yuv420p", "-c:a", "aac",
        "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "vod", File(directory, "a.m3u8").path,
    )

    private fun run(vararg command: String) {
        val process = ProcessBuilder(command.first(), "-v", "error", "-y", *command.drop(1).toTypedArray()).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the fixture: $log")
    }
}
