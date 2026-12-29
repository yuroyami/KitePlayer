package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.toRgba
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** One item of several files (#1686). Each second of the whole has its own tone, and each picture its number. */
class ItemPartsTest {
    private val folder: File = Files.createTempDirectory("kite-parts").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private fun tone(second: Int) = 400 + 100 * second

    private fun ffmpeg(vararg options: String) {
        val tool = try {
            ProcessBuilder("ffmpeg", "-v", "error", "-y", *options).redirectErrorStream(true).start()
        } catch (_: java.io.IOException) {
            null
        }
        requireTestMedia(tool != null, "no ffmpeg on PATH")
        val said = tool!!.inputStream.bufferedReader().readText()
        requireTestMedia(tool.waitFor() == 0, "ffmpeg made no part: $said")
    }

    /** [length] seconds that go on at second [from] of the whole. [scale] is how many pixels a pixel of the counter has. */
    private fun part(name: String, from: Int, length: Int, scale: Int = 1, vararg options: String): MediaPart {
        val file = File(folder, name)
        val picture = "format=gray,geq=lum='if(bitand(N+${from * 25}\\,pow(2\\,floor(X/16)))\\,235\\,16)',scale=iw*$scale:ih*$scale:flags=neighbor,format=yuv420p"
        ffmpeg(
            "-f", "lavfi", "-i", "aevalsrc='0.4*sin(2*PI*(${tone(from)}+100*floor(t))*t)':d=$length:s=48000",
            "-f", "lavfi", "-i", "nullsrc=s=256x32:r=25:d=$length", "-vf", picture, "-g", "25", *options, file.path,
        )
        return MediaPart(file.path)
    }

    /** 4 s of H.264 and AAC, 5 s of HEVC and FLAC at twice the size, and 3 s of MPEG-2 in a transport stream. */
    private fun discs(): List<MediaPart> = listOf(
        part("cd1.mp4", 0, 4, 1, "-c:v", "libx264", "-c:a", "aac", "-metadata", "title=The film"),
        part("cd2.mkv", 4, 5, 2, "-c:v", "libx265", "-x265-params", "log-level=error", "-c:a", "flac", "-metadata", "title=Disc two"),
        part("cd3.ts", 9, 3, 1, "-c:v", "mpeg2video", "-q:v", "2", "-c:a", "mp2", "-b:a", "192k"),
    )

    private class Heard {
        val samples = ArrayList<Float>()
        var channels = 1
        fun clear() = synchronized(samples) { samples.clear() }
        val frames: Int get() = synchronized(samples) { samples.size / channels }

        fun tone(from: Int, length: Int = 9_600): Int {
            val sound = synchronized(samples) { samples.toFloatArray() }.filterIndexed { index, _ -> index % channels == 0 }
            val begin = sound.indexOfFirst { abs(it) > 0.01f } + from
            return toneOf(sound.subList(begin, begin + length))
        }
    }

    private fun opened(item: MediaItem, block: suspend (KitePlayer, Heard) -> Unit) = runBlocking {
        val heard = Heard()
        val output = CapturingOutput(heard = { block, frames, channels, _ ->
            synchronized(heard.samples) { heard.channels = channels; for (index in 0 until frames * channels) heard.samples += block[index] }
        })
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), hardwareDecode = HwdecPolicy.Off)).use { player ->
            player.attachRenderer(CapturingScreen())
            player.open(item)
            withTimeout(3.minutes) { block(player, heard) }
        }
    }

    private suspend fun KitePlayer.drawn(): Int {
        val picture = captureFrame().use { it.toRgba() }
        val bit = picture.width / 16
        return (0 until 16).sumOf { if ((picture.pixels[(picture.height / 2 * picture.width + it * bit + bit / 2) * 4].toInt() and 0xFF) > 128) 1 shl it else 0 }
    }

    /** Jumps to [second] and checks the picture and the sound there, which are those of second [shown] of the counter. */
    private suspend fun KitePlayer.checkAt(second: Int, heard: Heard, shown: Int = second) {
        pause()
        seek((second * 1_000 + 300).milliseconds)
        val picture = drawn()
        assertTrue(abs(picture - (shown * 25 + 8)) <= 3, "a jump to second $second shows picture $picture")
        heard.clear()
        play()
        while (heard.frames < 48_000 / 2) delay(10)
        assertEquals(tone(shown), heard.tone(from = 2_400), "a jump to second $second")
    }

    @Test
    fun threeFilesOfThreeKindsPlayAsOneFilm() = opened(MediaItem.ofParts(discs())) { player, heard ->
        assertTrue(abs(player.state.value.duration!!.inWholeMilliseconds - 12_000) < 150, "${player.state.value.duration}")
        assertEquals("The film", player.state.value.metadata["title"])
        // Over both joins, forwards and back.
        for (second in listOf(1, 5, 10, 3, 8, 11, 6, 0)) player.checkAt(second, heard)
        assertEquals("The film", player.state.value.metadata["title"])
        player.pause()
        player.seek(10.seconds)
        val shown = player.framePosition().time.inWholeMilliseconds
        assertTrue(abs(shown - 10_000) < 100, "a picture of the third file is at $shown ms")
        player.seek(4.seconds)
        assertTrue(abs(player.drawn() - 100) <= 1)
        player.stepFrame(StepDirection.Backward)
        val before = player.drawn()
        assertTrue(before in 97..99, "the step back over the join shows $before")
        player.seek(Duration.ZERO)
        heard.clear()
        var last = Duration.ZERO
        val watch = CoroutineScope(currentCoroutineContext()).launch {
            player.progress.collect { assertTrue(it.position >= last - 20.milliseconds, "from $last to ${it.position}"); last = it.position }
        }
        player.play()
        player.state.first { it.status == PlaybackStatus.Ended }
        watch.cancel()
        assertTrue(abs(last.inWholeMilliseconds - 12_000) < 400, "ended at $last")
        for (second in 0 until 12) assertEquals(tone(second), heard.tone(from = second * 48_000 + 14_400), "second $second")
    }

    @Test
    fun aStretchOfEachFilePlaysAndTheItemHasAClipToo() {
        val (one, two, three) = discs()
        // Seconds 1 to 3, 6 to 8 and 10 to the end: six seconds of the counter.
        val parts = listOf(
            one.copy(clip = MediaClip(1.seconds, 3.seconds), title = "One"),
            two.copy(clip = MediaClip(2.seconds, 4.seconds), title = "Two"),
            three.copy(clip = MediaClip(1.seconds), title = "Three"),
        )
        val counter = listOf(1, 2, 6, 7, 10, 11)
        opened(MediaItem.ofParts(parts, title = "Cut")) { player, heard ->
            assertTrue(abs(player.state.value.duration!!.inWholeMilliseconds - 6_000) < 150, "${player.state.value.duration}")
            assertEquals(listOf("One", "Two", "Three"), player.state.value.chapters.map { it.title })
            assertEquals(listOf(0L, 2_000L, 4_000L), player.state.value.chapters.map { it.start.inWholeMilliseconds })
            for (second in listOf(4, 0, 3, 1, 5, 2)) player.checkAt(second, heard, counter[second])
            player.pause()
            player.seek(Duration.ZERO)
            heard.clear()
            player.play()
            player.state.first { it.status == PlaybackStatus.Ended }
            for (second in 0 until 6) assertEquals(tone(counter[second]), heard.tone(from = second * 48_000 + 14_400), "second $second")
            for (second in 0 until 6) {
                val at = (second * 1_000 + 500).milliseconds
                val picture = assertNotNull(player.thumbnailAt(at), "second $second")
                assertTrue(picture.start <= at && picture.end > at - 100.milliseconds && picture.start >= at - 1_600.milliseconds, "$second: ${picture.start} to ${picture.end}")
            }
            // The scan of the sound reads the same stretches.
            val sound = ArrayList<Float>()
            val scanned = player.scanAudio(MediaItem.ofParts(parts), null, null) { _, samples, frames, format ->
                for (index in 0 until frames) sound += samples[index * format.channels]
            }
            assertTrue(scanned.reachedEnd && abs(sound.size - 6 * 48_000) < 4_800, "${sound.size} frames")
            for (second in 0 until 6) assertEquals(tone(counter[second]), toneOf(sound.subList(second * 48_000 + 14_400, second * 48_000 + 24_000)), "second $second of the scan")
        }
        opened(MediaItem.ofParts(parts).copy(clip = MediaClip(1.seconds, 5.seconds))) { player, heard ->
            assertEquals(4.seconds, player.state.value.duration)
            assertEquals(listOf(0L, 1_000L, 3_000L), player.state.value.chapters.map { it.start.inWholeMilliseconds })
            for (second in listOf(3, 0, 2)) player.checkAt(second, heard, counter[second + 1])
        }
    }

    @Test
    fun theChaptersInsideTheFilesAreThoseOfTheItem() {
        val words = File(folder, "chapters.txt").apply {
            writeText(";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=1000\ntitle=A\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=1000\nEND=3000\ntitle=B\n")
        }
        val plain = part("plain.mkv", 0, 3, 1, "-c:v", "libx264", "-c:a", "flac")
        ffmpeg("-i", plain.uri, "-i", words.path, "-map_metadata", "1", "-c", "copy", File(folder, "named.mkv").path)
        val named = MediaPart(File(folder, "named.mkv").path)
        val item = MediaItem.ofParts(listOf(named, plain.copy(title = "Middle"), named))
        val expected = listOf("A" to 0L, "B" to 1L, "Middle" to 3L, "A" to 6L, "B" to 7L)
        opened(item) { player, _ ->
            assertEquals(expected, player.state.value.chapters.map { it.title to it.start.inWholeSeconds })
            assertEquals(listOf(0, 1, 2, 3, 4), player.state.value.chapters.map { it.index })
            player.seek(7.seconds)
            assertEquals(expected, player.state.value.chapters.map { it.title to it.start.inWholeSeconds })
            val told = player.inspect(item)
            assertEquals(expected, told.chapters.map { it.title to it.start.inWholeSeconds })
            assertTrue(abs(told.duration!!.inWholeMilliseconds - 9_000) < 150, "${told.duration}")
            assertEquals(3, told.runs.size)
        }
    }

    @Test
    fun filesOnAServerPlayAsOneFilm() {
        val names = discs().map { File(it.uri).name }
        FixtureServer(folder) { null }.use { server ->
            opened(MediaItem.ofParts(names.map { MediaPart("${server.root}/$it") })) { player, heard ->
                assertTrue(abs(player.state.value.duration!!.inWholeMilliseconds - 12_000) < 150, "${player.state.value.duration}")
                for (second in listOf(5, 1, 10, 3)) player.checkAt(second, heard)
            }
        }
    }

    @Test
    fun aMissingFileIsNamed(): Unit = runBlocking {
        val one = part("one.mp4", 0, 1, 1, "-c:v", "libx264", "-c:a", "aac")
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
            val failure = assertFailsWith<PlaybackException> { player.open(MediaItem.ofParts(listOf(one, MediaPart(File(folder, "gone.mp4").path)))) }
            assertTrue("gone.mp4" in failure.error.message, failure.error.message)
            val late = assertFailsWith<PlaybackException> { player.open(MediaItem.ofParts(listOf(one, one.copy(clip = MediaClip(5.seconds))))) }
            assertTrue(late.error is PlaybackError.ConfigurationInvalid, "${late.error}")
        }
    }

    @Test
    fun theLinesOfEachFileAreAtTheirPlaceOnTheItem() {
        fun lines(name: String, vararg said: String) = File(folder, name).apply {
            writeText(said.withIndex().joinToString("\n") { (index, text) -> "${index + 1}\n00:00:0$index,200 --> 00:00:0$index,900\n$text\n" })
        }
        val film = part("film.mkv", 0, 3, 1, "-c:v", "libx264", "-c:a", "flac")
        fun withLines(name: String, vararg said: String): MediaPart {
            ffmpeg("-i", film.uri, "-i", lines("$name.srt", *said).path, "-map", "0", "-map", "1", "-c", "copy", "-metadata:s:s:0", "language=eng", File(folder, name).path)
            return MediaPart(File(folder, name).path)
        }
        val item = MediaItem.ofParts(listOf(withLines("a.mkv", "a0", "a1", "a2"), withLines("b.mkv", "b0", "b1", "b2").copy(clip = MediaClip(1.seconds, 2.seconds)), withLines("c.mkv", "c0", "c1", "c2")))
        opened(item) { player, _ ->
            val track = player.state.value.tracks.subtitles.single().id
            val read = player.readSubtitleLines(track).lines.map { it.spans.joinToString("") { span -> span.text } to it.startMicros / 1_000 }
            assertEquals(listOf("a0" to 200L, "a1" to 1_200L, "a2" to 2_200L, "b1" to 3_200L, "c0" to 4_200L, "c1" to 5_200L, "c2" to 6_200L), read)
        }
    }

    private companion object {
        fun toneOf(part: List<Float>): Int = (300..3_000 step 50).maxBy { hertz ->
            var re = 0.0
            var im = 0.0
            part.forEachIndexed { index, value -> val turn = 2 * PI * hertz * index / 48_000; re += value * cos(turn); im += value * sin(turn) }
            re * re + im * im
        }
    }
}
