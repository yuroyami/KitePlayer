package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.TrackChange
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A seek in a real Matroska file to a place never read before, inside a line that began before the
 * keyframe (#1387). The film has 100 seconds, a keyframe every 10, and a line from 78 to 95 as SubRip,
 * as ASS and as Blu-ray pictures. The `ffmpeg` command line makes it, and the test skips without it.
 */
class MatroskaLineBeforeSeekTest {

    private val lines = listOf(Triple(3, 5, "first"), Triple(71, 74, "over"), Triple(78, 95, "running"), Triple(96, 98, "last"))

    @Test
    fun theRunningLineOfEachKindOfTrackShows() = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH") ?: return@runBlocking
        val directory = Files.createTempDirectory("linebeforeseek").toFile()
        try {
            val film = makeFilm(ffmpeg, directory)
            for (codec in listOf("subrip", "ass", "hdmv_pgs_subtitle")) {
                val player = KitePlayer.create(
                    PlayerConfig(
                        backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
                        subtitles = SubtitleConfig(autoSelect = false, typesetting = false),
                    ),
                )
                try {
                    withTimeout(30.seconds) { player.open(MediaItem(film.absolutePath)) }
                    val track = player.state.value.tracks.subtitles.single { it.codec == codec }
                    assertIs<TrackChange.Applied>(withTimeout(10.seconds) { player.selectTrack(TrackKind.Subtitle, track.id) })
                    player.play()
                    withTimeout(10.seconds) { player.seek(82.seconds) }
                    val shown = player.linesFrom(78)
                    assertEquals(listOf(78.seconds.inWholeMicroseconds), shown.map { it.startMicros }, "the $codec line of $shown")
                    // The reads came back: playback goes on through what was read ahead and after it.
                    val at = player.position()
                    delay(1_500.milliseconds)
                    assertTrue(player.position() - at > 1.seconds, "playback stood at ${player.position()}")
                    withTimeout(10.seconds) { player.seek(97.seconds) }
                    assertEquals(1, player.linesFrom(96).size, "the last $codec line")
                } finally {
                    player.closeAndAwait()
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    /** What shows once a line that starts at [second] is among it, or what shows after three seconds without one. */
    private suspend fun KitePlayer.linesFrom(second: Int): List<SubtitleCue> = withTimeoutOrNull(3.seconds) {
        subtitleCues.first { cues -> cues.any { it.startMicros == second.seconds.inWholeMicroseconds } }
    } ?: subtitleCues.value

    private fun makeFilm(ffmpeg: String, directory: File): File {
        val text = File(directory, "lines.srt")
        text.writeText(
            lines.mapIndexed { index, (from, to, line) -> "${index + 1}\n${stamp(from)} --> ${stamp(to)}\n$line\n" }.joinToString("\n"),
        )
        val pictures = File(directory, "lines.sup")
        pictures.writeBytes(
            bluRaySubtitles(
                // The command line moves the first set of a file to zero.
                0 to emptyList(),
                *lines.flatMap { (from, to, _) -> listOf(from to listOf(PgsCaption(from, 900, forced = false)), to to emptyList()) }.toTypedArray(),
            ),
        )
        val film = File(directory, "film.mkv")
        val process = ProcessBuilder(
            ffmpeg, "-v", "error", "-y",
            "-f", "lavfi", "-i", "testsrc=s=320x180:r=25:d=100",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=100",
            "-i", text.absolutePath, "-i", pictures.absolutePath,
            "-map", "0:v", "-map", "1:a", "-map", "2:s", "-map", "2:s", "-map", "3:s",
            "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "250", "-keyint_min", "250", "-sc_threshold", "0",
            "-c:a", "aac", "-c:s:0", "srt", "-c:s:1", "ass", "-c:s:2", "copy",
            film.absolutePath,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")
        return film
    }

    private fun stamp(second: Int) = "00:%02d:%02d,000".format(second / 60, second % 60)
}
