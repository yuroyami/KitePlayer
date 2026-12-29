package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.toRgba
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `KitePlayer.pictureColors` with real films (#1668). */
class PictureColorsPlaybackTest {
    private val dir: File = kotlin.io.path.createTempDirectory("colours").toFile().also { it.deleteOnExit() }

    @AfterTest
    fun deleteFilms() { dir.deleteRecursively() }

    /** Two seconds of red, green, blue and white corners, encoded with [encoder]. */
    private fun film(name: String, vararg encoder: String): File {
        val file = File(dir, name)
        val corners = "color=red:s=320x180:r=25:d=2[a];color=lime:s=320x180:r=25:d=2[b];color=blue:s=320x180:r=25:d=2[c];" +
            "color=white:s=320x180:r=25:d=2[d];[a][b]hstack[t];[c][d]hstack[u];[t][u]vstack,scale=out_color_matrix=bt709:out_range=tv"
        val run = runCatching {
            ProcessBuilder(listOf("ffmpeg", "-v", "error", "-y", "-filter_complex", corners) + encoder + file.path).redirectErrorStream(true).start()
        }.getOrNull()
        requireTestMedia(run != null, "no ffmpeg on PATH")
        val said = run!!.inputStream.bufferedReader().readText()
        assertEquals(0, run.waitFor(), said)
        return file
    }

    private fun colours(file: File, columns: Int = 2, rows: Int = 2, play: Boolean = false): PictureColors = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
            player.attachRenderer(CapturingScreen())
            player.open(MediaItem(file.path))
            if (play) player.play()
            withTimeout(20.seconds) { player.pictureColors(columns, rows).first() }
        }
    }

    private fun assertNear(expected: List<Int>, actual: PictureColors, within: Int = 12, of: String = "") {
        val far = expected.zip(actual.toArgb().toList()).any { (want, got) ->
            (0..16 step 8).any { abs((want shr it and 0xFF) - (got shr it and 0xFF)) > within }
        }
        assertTrue(!far, "$of expected ${expected.map { it.toUInt().toString(16) }}, was $actual")
    }

    private val corners = listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt())
    private val x264 = arrayOf("-c:v", "libx264", "-pix_fmt", "yuv420p", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709")

    @Test
    fun aPausedFilmGivesTheColoursOfItsCorners() = assertNear(corners, colours(film("paused.mp4", *x264)))

    @Test
    fun aPlayingFilmGivesTheColoursOfItsCorners() = assertNear(corners, colours(film("playing.mp4", *x264), play = true))

    @Test
    fun aPlanarRgbFilmAndA10BitFilmGiveTheSame() {
        assertNear(corners, colours(film("rgb.mkv", "-c:v", "ffv1", "-pix_fmt", "gbrp")))
        assertNear(corners, colours(film("ten.mkv", "-c:v", "ffv1", "-pix_fmt", "yuv422p10le", "-colorspace", "bt709")))
    }

    /** The player's own picture of the same frame, whole, with the mean light of each field. */
    @Test
    fun theColoursAreThoseOfTheWholePicture() {
        val media = listOf("../testmedia", "testmedia", System.getenv("KITEPLAYER_TESTMEDIA") ?: ".").map(::File)
        for (name in listOf("colors-pq.mp4", "colors-bt709.mp4", "rotated90ccw.mp4", "mirrored.mp4")) {
            val file = media.map { File(it, name) }.firstOrNull { it.isFile }
            requireTestMedia(file != null, "no $name")
            runBlocking {
                KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
                    player.attachRenderer(CapturingScreen())
                    player.open(MediaItem(file!!.path))
                    val colours = withTimeout(20.seconds) { player.pictureColors(4, 3).first() }
                    val whole = withTimeout(20.seconds) { player.captureFrame() }.use { it.toRgba() }
                    assertNear(meanColours(whole.pixels, whole.width, whole.height, 4, 3), colours, within = 24, of = name)
                }
            }
        }
    }

    private fun meanColours(rgba: ByteArray, width: Int, height: Int, columns: Int, rows: Int): List<Int> = List(columns * rows) { field ->
        val across = field % columns * width / columns until (field % columns + 1) * width / columns
        val down = field / columns * height / rows until (field / columns + 1) * height / rows
        var argb = 0xFF
        for (channel in 0 until 3) {
            var light = 0.0
            for (y in down) for (x in across) light += ((rgba[(y * width + x) * 4 + channel].toInt() and 0xFF) / 255.0).pow(2.2)
            argb = argb shl 8 or ((light / (across.count() * down.count())).pow(1 / 2.2) * 255 + 0.5).toInt()
        }
        argb
    }

    @Test
    fun aSeekOfAPausedFilmGivesTheNewColours(): Unit = runBlocking {
        val file = File(dir, "two.mp4")
        val run = runCatching {
            ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-filter_complex", "color=red:s=320x180:r=25:d=2[a];color=blue:s=320x180:r=25:d=2[b];[a][b]concat",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", file.path,
            ).inheritIO().start()
        }.getOrNull()
        requireTestMedia(run != null, "no ffmpeg on PATH")
        assertEquals(0, run!!.waitFor())
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
            player.attachRenderer(CapturingScreen())
            player.open(MediaItem(file.path))
            val colours = player.pictureColors(1, 1)
            withTimeout(20.seconds) { colours.first { it.average shr 16 and 0xFF > 200 } }
            player.seek(3.seconds)
            withTimeout(20.seconds) { colours.first { it.average and 0xFF > 200 && it.average shr 16 and 0xFF < 60 } }
        }
        Unit
    }
}
