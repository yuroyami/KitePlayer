package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.test.Test
import kotlin.test.assertEquals

/** A sound that its file marks as karaoke says so in the list of tracks (#1735). */
class KaraokeTrackTest {
    @Test
    fun theFileMarksTheSongWithoutItsSinger() {
        requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = Files.createTempFile("karaoke", ".nut")
        try {
            val made = ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=duration=1", "-map", "0", "-map", "0",
                "-c:a", "flac", "-disposition:a:0", "karaoke", "-disposition:a:1", "0", file.toString(),
            ).inheritIO().start()
            check(made.waitFor(30, TimeUnit.SECONDS) && made.exitValue() == 0)
            runBlocking {
                KiteFFmpegMediaBackend().open(MediaItem(file.toString())).use { session ->
                    assertEquals(listOf(true, false), session.source.streams.map { it.isKaraoke })
                }
            }
        } finally {
            file.deleteIfExists()
        }
    }
}
