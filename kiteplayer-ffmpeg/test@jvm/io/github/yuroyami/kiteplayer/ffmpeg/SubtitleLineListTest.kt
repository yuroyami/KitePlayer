package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.SubtitleSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The list of a real SubRip file, and the list of the same file inside a Matroska film, read without
 * playing it (#1636). The `ffmpeg` command line makes the film, and the test skips without it.
 */
class SubtitleLineListTest {

    private class Written(val fromMillis: Long, val toMillis: Long, val text: String)

    private val written = (0 until 200).map { index ->
        Written(index * 250L + 40, index * 250L + 240, if (index % 7 == 0) "line $index\nin two rows" else "line $index")
    }

    @Test
    fun theListOfAFileAndOfTheSameTrackInAFilmIsTheFile() = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH") ?: return@runBlocking
        val directory = Files.createTempDirectory("subtitlelines").toFile()
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()), subtitles = SubtitleConfig(autoSelect = false, typesetting = false)),
        )
        try {
            val text = File(directory, "lines.srt")
            text.writeText(written.mapIndexed { index, line -> "${index + 1}\n${stamp(line.fromMillis)} --> ${stamp(line.toMillis)}\n${line.text}\n" }.joinToString("\n"))
            val film = File(directory, "film.mkv")
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=160x90:r=10:d=52", "-i", text.absolutePath,
                "-map", "0:v", "-map", "1:s", "-map", "1:s", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:s:0", "srt", "-c:s:1", "ass", film.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")

            withTimeout(30.seconds) { player.open(MediaItem(film.absolutePath, externalSubtitles = listOf(SubtitleSource(text.absolutePath)))) }
            val expected = written.map { Triple(it.fromMillis * 1000, it.toMillis * 1000, it.text) }
            val tracks = player.state.value.tracks.subtitles
            assertEquals(3, tracks.size, "$tracks")
            for (track in tracks) {
                val all = withTimeout(30.seconds) { player.readSubtitleLines(track.id) }
                assertTrue(all.isComplete)
                assertEquals(expected, all.lines.map { Triple(it.startMicros, it.endMicros, it.plainText) }, "the list of ${track.codec}")
                assertEquals(all, player.subtitleLines(track.id).first())
            }
            assertEquals(PlaybackStatus.Paused, player.state.value.status)
        } finally {
            player.closeAndAwait()
            directory.deleteRecursively()
        }
    }

    private fun stamp(millis: Long) = "00:%02d:%02d,%03d".format(millis / 60_000, millis / 1000 % 60, millis % 1000)
}
