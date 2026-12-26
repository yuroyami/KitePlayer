package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Thumbnails of files that FFmpeg cannot move in: a song's cover and raw streams of pictures (#1898). */
class ThumbnailsWithoutSeekTest {

    private val dir = kotlin.io.path.createTempDirectory("thumbs").toFile()

    @AfterTest
    fun clear() {
        dir.deleteRecursively()
    }

    private fun make(name: String, vararg arguments: String): File {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = File(dir, name)
        val made = ProcessBuilder(ffmpeg, "-v", "error", "-y", *arguments, file.path).inheritIO().start()
        assertEquals(0, made.waitFor(), name)
        return file
    }

    /** Six seconds at 25 pictures a second, which FFmpeg takes for a raw stream, whose grey rises by 40 each second. */
    private val steps = arrayOf("-f", "lavfi", "-i", "color=black:s=160x90:r=25:d=6,format=gray,geq=lum='20+40*floor(T)',format=yuv420p")

    private fun grey(image: ByteArray): Int {
        val picture: BufferedImage = ImageIO.read(image.inputStream())
        return picture.getRGB(picture.width / 2, picture.height / 2) and 0xFF
    }

    @Test
    fun aSongGivesItsCoverForEachPlace() = runBlocking<Unit> {
        val cover = make("cover.png", "-f", "lavfi", "-i", "color=red:s=300x300", "-frames:v", "1")
        val song = make("song.mp3", "-f", "lavfi", "-i", "sine=d=5", "-i", cover.path, "-map", "0", "-map", "1", "-c:v", "copy", "-disposition:v", "attached_pic", "-id3v2_version", "3")
        for (exact in listOf(true, false)) {
            val taken = Thumbnails.at(MediaItem(song.path), listOf(1.seconds, 4.seconds, 9.seconds), maxWidth = 100, exact = exact)
            assertEquals(listOf(100, 100, 100), taken.map { it.width }, "exact=$exact")
        }
    }

    @Test
    fun rawPicturesAreReadUpToThePlace() = runBlocking<Unit> {
        val films = listOf(
            make("film.h264", *steps, "-c:v", "libx264", "-g", "25", "-bf", "0"),
            make("film.hevc", *steps, "-c:v", "libx265", "-x265-params", "keyint=25:bframes=0:log-level=none"),
        )
        // Out of order, and with the start, whose keyframe is decoded alone in other files.
        val places = listOf(4500.milliseconds, Duration.ZERO, 2500.milliseconds, 60.seconds)
        for (film in films) for (exact in listOf(true, false)) {
            val greys = Thumbnails.at(MediaItem(film.path), places, exact = exact).map { grey(it.bytes) }
            for ((want, got) in listOf(180, 20, 100, 220).zip(greys)) assertTrue(abs(want - got) <= 6, "${film.name} exact=$exact gave $greys")
        }
    }

    /** Only the first picture of an animated PNG is marked as a keyframe. */
    @Test
    fun aFileWithOneKeyframeGivesItsFirstPicture() = runBlocking<Unit> {
        val film = make("film.apng", *steps, "-c:v", "apng", "-f", "apng")
        val greys = Thumbnails.at(MediaItem(film.path), listOf(500.milliseconds, 4500.milliseconds), exact = false).map { grey(it.bytes) }
        assertTrue(greys.all { abs(it - 20) <= 6 }, "$greys")
    }
}
