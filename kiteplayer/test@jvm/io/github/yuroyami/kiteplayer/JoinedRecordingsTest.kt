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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Files that hold several recordings one after the other (#1824). Each second has its own tone, and each picture its number. */
class JoinedRecordingsTest {
    private val folder: File = Files.createTempDirectory("kite-joined").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    /** The Vorbis encoder of the ffmpeg here. Homebrew's has only the built-in one, which takes stereo alone. */
    private val vorbis: List<String> by lazy {
        val encoders = ProcessBuilder("ffmpeg", "-hide_banner", "-encoders").redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        if (" libvorbis " in encoders) listOf("-c:a", "libvorbis") else listOf("-c:a", "vorbis", "-strict", "-2", "-ac", "2")
    }

    /** The tone of second [second] of the whole. */
    private fun tone(second: Int) = 400 + 100 * second

    /** Recordings of [lengths] seconds, one after the other in one file. [options] gives the options of each part. */
    private fun joined(ending: String, lengths: List<Int>, hasPicture: Boolean, options: (Int) -> List<String>): File {
        val whole = File(folder, "joined$ending")
        var from = 0
        for ((index, length) in lengths.withIndex()) {
            val part = File(folder, "part$index$ending")
            val picture = listOf(
                "-f", "lavfi", "-i", "nullsrc=s=256x32:r=25:d=$length", "-vf",
                "format=gray,geq=lum='if(bitand(N+${from * 25}\\,pow(2\\,floor(X/16)))\\,235\\,16)',format=yuv420p", "-g", "25",
            )
            val command = listOf("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "aevalsrc='0.4*sin(2*PI*(${tone(from)}+100*floor(t))*t)':d=$length:s=48000") +
                (if (hasPicture) picture else emptyList()) + options(index) + part.path
            val tool = try {
                ProcessBuilder(command).redirectErrorStream(true).start()
            } catch (_: java.io.IOException) {
                null
            }
            requireTestMedia(tool != null, "no ffmpeg on PATH")
            val said = tool!!.inputStream.bufferedReader().readText()
            requireTestMedia(tool.waitFor() == 0, "ffmpeg made no part: $said")
            whole.appendBytes(part.readBytes())
            from += length
        }
        return whole
    }

    private class Heard {
        val samples = ArrayList<Float>()
        var channels = 1
        fun clear() = synchronized(samples) { samples.clear() }

        /** The tone of the [length] samples after the first sound at [from]. */
        fun tone(from: Int = 0, length: Int = 9_600): Int {
            val sound = synchronized(samples) { samples.toFloatArray() }.filterIndexed { index, _ -> index % channels == 0 }
            val begin = sound.indexOfFirst { abs(it) > 0.01f } + from
            val part = sound.subList(begin, begin + length)
            return (300..3_000 step 50).maxBy { hertz ->
                var re = 0.0
                var im = 0.0
                part.forEachIndexed { index, value -> val turn = 2 * PI * hertz * index / 48_000; re += value * cos(turn); im += value * sin(turn) }
                re * re + im * im
            }
        }

        val frames: Int get() = synchronized(samples) { samples.size / channels }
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
        return (0 until 16).sumOf { bit -> if ((picture.pixels[(16 * picture.width + bit * 16 + 8) * 4].toInt() and 0xFF) > 128) 1 shl bit else 0 }
    }

    /** Opens [file], and checks its length, jumps into each part, and playing from the first part to the end. */
    private fun playsAsOne(file: File, lengths: List<Int>, hasPicture: Boolean) = opened(MediaItem(file.path)) { player, heard ->
        val name = file.name
        val total = lengths.sum()
        val length = assertNotNull(player.state.value.duration, name)
        assertTrue(abs((length - total.seconds).inWholeMilliseconds) < 250, "$name is $length long")
        val starts = lengths.runningFold(0) { sum, next -> sum + next }
        for (second in (starts.dropLast(1).map { it + 2 } + (total - 2) + 1).distinct().shuffled(kotlin.random.Random(1824))) {
            player.pause()
            player.seek((second * 1_000 + 300).milliseconds)
            if (hasPicture) {
                val picture = player.drawn()
                assertTrue(abs(picture - (second * 25 + 8)) <= 3, "$name: a jump to second $second shows picture $picture")
            }
            heard.clear()
            player.play()
            while (heard.frames < 48_000 / 2) kotlinx.coroutines.delay(10)
            assertEquals(tone(second), heard.tone(from = 2_400), "$name: a jump to second $second")
        }
        player.pause()
        player.seek(Duration.ZERO)
        heard.clear()
        var last = Duration.ZERO
        val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch { player.progress.collect { assertTrue(it.position >= last - 20.milliseconds, "$name went from $last to ${it.position}"); last = it.position } }
        player.play()
        player.state.first { it.status == PlaybackStatus.Ended }
        watch.cancel()
        assertTrue(abs(last.inWholeMilliseconds - total * 1_000) < 400, "$name ended at $last")
        // The middle of each second, over the joins too.
        for (second in 0 until total) assertEquals(tone(second), heard.tone(from = second * 48_000 + 14_400), "$name: second $second")
    }

    @Test
    fun aTransportStreamWhoseClockStartsAgain() {
        val lengths = listOf(6, 6, 4)
        playsAsOne(joined(".ts", lengths, true) { listOf("-c:v", "libx264", "-c:a", "aac") }, lengths, hasPicture = true)
    }

    @Test
    fun aTransportStreamWhoseClockJumpsAhead() {
        val lengths = listOf(5, 6)
        playsAsOne(joined(".ts", lengths, true) { listOf("-c:v", "libx264", "-c:a", "aac", "-output_ts_offset", "${it * 1_000}") }, lengths, hasPicture = true)
    }

    @Test
    fun aProgramStream() {
        val lengths = listOf(6, 5)
        playsAsOne(joined(".mpg", lengths, true) { listOf("-c:v", "mpeg2video", "-q:v", "2", "-c:a", "mp2", "-b:a", "192k", "-f", "vob") }, lengths, hasPicture = true)
    }

    @Test
    fun songsInFlacAndOgg() {
        val lengths = listOf(6, 5, 3)
        playsAsOne(joined(".flac", lengths, false) { listOf("-c:a", "flac") }, lengths, hasPicture = false)
        playsAsOne(joined(".ogg", lengths, false) { vorbis }, lengths, hasPicture = false)
        playsAsOne(joined(".opus", lengths, false) { listOf("-c:a", "libopus", "-b:a", "96k") }, lengths, hasPicture = false)
    }

    @Test
    fun aClipAndTheSeekBarPicturesReachTheLaterParts() {
        val file = joined(".ts", listOf(4, 4, 4), true) { listOf("-c:v", "libx264", "-c:a", "aac") }
        opened(MediaItem(file.path)) { player, _ ->
            for (second in listOf(1, 5, 10)) {
                val picture = assertNotNull(player.thumbnailAt((second * 1_000 + 500).milliseconds), "second $second")
                assertTrue(picture.start <= (second * 1_000 + 500).milliseconds && picture.end > (second * 1_000 + 400).milliseconds, "$second: ${picture.start} to ${picture.end}")
                assertTrue(picture.start >= (second - 1).seconds, "$second: ${picture.start}")
            }
        }
        opened(MediaItem(file.path, clip = MediaClip(5.seconds, 11.seconds))) { player, _ ->
            assertEquals(6.seconds, player.state.value.duration)
            player.seek(4.seconds)
            assertTrue(abs(player.drawn() - 225) <= 3)
        }
    }

    @Test
    fun aSoundFileOfSeveralRecordingsPlaysBesideAFilmToItsEnd() {
        val sound = joined(".flac", listOf(4, 4, 4), false) { listOf("-c:a", "flac") }
        val film = File(folder, "silent.mp4")
        val made = ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=128x72:r=25:d=12", "-c:v", "libx264", film.path).start().waitFor()
        requireTestMedia(made == 0, "ffmpeg made no film")
        opened(MediaItem(film.path, externalAudio = listOf(AudioSource(sound.path)))) { player, heard ->
            player.selectTrack(TrackKind.Audio, player.state.value.tracks.audio.single().id)
            heard.clear()
            player.play()
            player.state.first { it.status == PlaybackStatus.Ended || it.status == PlaybackStatus.Failed }
            for (second in 0 until 12) assertEquals(tone(second), heard.tone(second * 48_000 + 14_400), "second $second")
        }
    }

    @Test
    fun aRecordingByItselfHasNoRuns() {
        val file = joined(".ts", listOf(5), true) { listOf("-c:v", "libx264", "-c:a", "aac") }
        opened(MediaItem(file.path)) { player, _ ->
            assertEquals(null, player.inspect(MediaItem(file.path)).runs.takeIf { it.isNotEmpty() })
            assertTrue(abs(player.state.value.duration!!.inWholeMilliseconds - 5_000) < 100)
        }
    }
}
