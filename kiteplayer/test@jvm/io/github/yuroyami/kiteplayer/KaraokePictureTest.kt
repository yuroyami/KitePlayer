package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.output.DesktopOutputBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A line of an LRC file, drawn by the desktop's own rasterizer before, during and after its words are sung (#1639). */
class KaraokePictureTest {

    private val sound = CapturingOutput()

    private val output = object : OutputBackend by sound {
        override val subtitleRasterizer: SubtitleRasterizer = DesktopOutputBackend.subtitleRasterizer
    }

    @Test
    fun theSameLineLightsUpWordByWord() = runBlocking {
        val lyrics = File.createTempFile("kite", ".lrc")
        try {
            lyrics.writeText("[00:00.20]<00:00.20>MMMM <00:01.00>MMMM <00:01.80>MMMM\n[00:02.80]")
            val film = requireTestMedia(
                File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia", "sync1080p30.mp4").takeIf { it.isFile },
                "no sync1080p30.mp4 to play; run scripts/testmedia.sh",
            )
            KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output))).use { player ->
                player.open(MediaItem(film.path))
                player.selectTrack(TrackKind.Subtitle, player.addExternalSubtitle(SubtitleSource(lyrics.path)))
                val bright = listOf(500, 1400, 2300).map { at ->
                    player.seek(at.milliseconds)
                    withTimeout(10.seconds) { while (player.subtitleCues.value.isEmpty()) delay(20) }
                    delay(300)
                    val overlay = checkNotNull(player.captureFrame(withSubtitles = true).overlay)
                    overlay.images.sumOf { image -> image.bitmap.pixels.toList().chunked(4).count { p -> p.all { it == 0xFF.toByte() } } }
                }
                assertTrue(bright[0] > 500, "$bright")
                assertEquals(2.0, bright[1].toDouble() / bright[0], 0.05, "two words of three: $bright")
                assertEquals(3.0, bright[2].toDouble() / bright[0], 0.08, "the whole line: $bright")
            }
        } finally {
            lyrics.delete()
            sound.close()
        }
    }
}
