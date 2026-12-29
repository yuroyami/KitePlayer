package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.toRgba
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The number and the timecode of the picture on the screen (#1788), read back from films with the number drawn into each picture. */
class FramePositionTest {
    private val made = mutableListOf<File>()

    @AfterTest
    fun clean() = made.forEach { it.delete() }

    /** [seconds] of a film at [rate]. Each picture has its number in 16 stripes, white for a 1. [drop] leaves out pictures of the source. */
    private fun film(rate: String, seconds: Int, ending: String, vararg options: String, drop: String? = null): File {
        val file = File.createTempFile("kite-numbered", ending).also { made += it }
        val pick = if (drop == null) "" else "select='$drop',"
        val command = listOf(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "nullsrc=s=256x32:r=$rate:d=$seconds",
            "-vf", "${pick}format=gray,geq=lum='if(bitand(N\\,pow(2\\,floor(X/16)))\\,235\\,16)',format=yuv420p",
        ) + (if (drop == null) emptyList() else listOf("-fps_mode", "passthrough")) + options + file.path
        val tool = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (_: java.io.IOException) {
            null
        }
        requireTestMedia(tool != null, "no ffmpeg on PATH")
        val said = tool!!.inputStream.bufferedReader().readText()
        requireTestMedia(tool.waitFor() == 0, "ffmpeg made no film: $said")
        return file
    }

    private fun opened(item: MediaItem, block: suspend (KitePlayer) -> Unit) = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), hardwareDecode = HwdecPolicy.Off)).use { player ->
            player.attachRenderer(CapturingScreen())
            player.open(item)
            withTimeout(3.minutes) { block(player) }
        }
    }

    /** The number drawn into the picture on the screen. */
    private suspend fun KitePlayer.drawn(): Long {
        val picture = captureFrame().use { it.toRgba() }
        return (0 until 16).sumOf { bit ->
            val light = picture.pixels[(16 * picture.width + bit * 16 + 8) * 4].toInt() and 0xFF
            if (light > 128) 1L shl bit else 0L
        }
    }

    private suspend fun KitePlayer.landsOn(numbers: Iterable<Long>, name: String) {
        for (number in numbers) {
            seekToFrame(number)
            assertEquals(number, drawn(), "$name: the picture drawn")
            assertEquals(number, framePosition().number, "$name: the number told")
        }
    }

    @Test
    fun aSeekLandsOnThePictureOfTheNumber() {
        for ((rate, ending) in listOf("24000/1001" to ".mkv", "25" to ".mp4", "30000/1001" to ".ts", "60000/1001" to ".mkv")) {
            opened(MediaItem(film(rate, 20, ending, "-c:v", "libx264", "-g", "48", "-crf", "20").path)) { player ->
                val random = Random(1788)
                player.landsOn(listOf(0L, 1L, 2L) + List(50) { random.nextLong(400) }, "$rate in $ending")
                player.seekToFrame(200)
                player.stepFrame()
                assertEquals(listOf(201L, 201L), listOf(player.drawn(), player.framePosition().number))
                player.stepFrame(StepDirection.Backward)
                player.stepFrame(StepDirection.Backward)
                assertEquals(listOf(199L, 199L), listOf(player.drawn(), player.framePosition().number))
                assertNull(player.framePosition().timecode)
                assertFailsWith<UnsupportedOperationException> { player.seekToTimecode("00:00:01:00") }
                assertFailsWith<IllegalArgumentException> { player.seekToFrame(5_000) }
                assertFailsWith<IllegalArgumentException> { player.seekToFrame(-1) }
            }
        }
    }

    @Test
    fun aFilmWithAChangingRateIsCounted() {
        // One picture of seven is left out, then every second one, and at the end one stays for a second.
        val drop = "if(lt(n\\,200)\\,not(eq(mod(n\\,7)\\,3))\\,if(lt(n\\,400)\\,not(mod(n\\,2))\\,not(mod(n\\,30))))"
        for (ending in listOf(".mp4", ".mkv")) {
            opened(MediaItem(film("30", 20, ending, "-c:v", "libx264", "-g", "48", "-crf", "20", drop = drop).path)) { player ->
                player.landsOn((0L..264L step 11) + listOf(1L, 3L, 171L, 172L, 270L, 273L), "a changing rate in $ending")
                // The mp4 states an end at 17.1 s, before its last two pictures.
                if (ending == ".mkv") player.landsOn(listOf(276L), "the last one")
                else assertFailsWith<UnsupportedOperationException> { player.seekToFrame(276) }
                assertFailsWith<IllegalArgumentException> { player.seekToFrame(277) }
                player.seekToFrame(100)
                player.stepFrame()
                assertEquals(101, player.framePosition().number)
            }
        }
    }

    @Test
    fun theTimecodeCountsOnFromTheOneOfTheFile() {
        val film = film("30000/1001", 20, ".mov", "-c:v", "libx264", "-g", "48", "-timecode", "00:59:59;20")
        opened(MediaItem(film.path)) { player ->
            assertEquals("00:59:59;20", player.framePosition().timecode)
            player.seekToFrame(10)
            // A tenth minute skips nothing.
            assertEquals("01:00:00;00", player.framePosition().timecode)
            player.seekToTimecode("01:00:05:12")
            assertEquals(listOf(172L, 172L), listOf(player.drawn(), player.framePosition().number))
            assertEquals("01:00:05;12", player.framePosition().timecode)
            assertFailsWith<IllegalArgumentException> { player.seekToTimecode("00:59:59;19") }
            assertFailsWith<IllegalArgumentException> { player.seekToTimecode("later") }
        }
        // Two numbers are skipped at each minute.
        opened(MediaItem(film("30000/1001", 4, ".mov", "-c:v", "libx264", "-timecode", "01:00:59;28").path)) { player ->
            player.seekToFrame(2)
            assertEquals("01:01:00;02", player.framePosition().timecode)
            assertFailsWith<IllegalArgumentException> { player.seekToTimecode("01:01:00;00") }
        }
    }

    /** Matroska keeps the timecode as a tag, and says nothing of how many pictures it has. */
    @Test
    fun aMatroskaFilmCountsItsTimecodeToo() {
        opened(MediaItem(film("25", 8, ".mkv", "-c:v", "libx264", "-metadata:s:v", "timecode=10:00:00:00").path)) { player ->
            player.seekToTimecode("10:00:03:05")
            assertEquals(80, player.drawn())
            assertEquals("10:00:03:05", player.framePosition().timecode)
        }
    }

    @Test
    fun aClipKeepsTheNumbersOfItsFilm() {
        val film = film("25", 20, ".mp4", "-c:v", "libx264", "-g", "48")
        opened(MediaItem(film.path, clip = MediaClip(5.seconds, 10.seconds))) { player ->
            assertEquals(125, player.framePosition().number)
            player.seekToFrame(130)
            assertEquals(130, player.drawn())
            assertEquals(200.milliseconds, player.framePosition().time)
            player.seekToFrame(125)
            assertEquals(125, player.drawn())
            assertFailsWith<IllegalArgumentException> { player.seekToFrame(124) }
            assertFailsWith<IllegalArgumentException> { player.seekToFrame(250) }
        }
    }

    @Test
    fun aSongHasNoPicture() {
        val song = File.createTempFile("kite-song", ".wav").also { made += it }
        val tool = ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=d=2", song.path).start()
        requireTestMedia(tool.waitFor() == 0, "ffmpeg made no song")
        opened(MediaItem(song.path)) { player -> assertFailsWith<IllegalStateException> { player.framePosition() } }
    }
}
