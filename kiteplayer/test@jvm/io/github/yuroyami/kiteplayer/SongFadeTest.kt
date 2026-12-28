package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Songs of real files, as a library mixes them, fade into each other whatever their formats and lengths (#1878). */
class SongFadeTest {

    private val folder = File(System.getProperty("java.io.tmpdir"), "kite-song-fade-${System.nanoTime()}").apply { mkdirs() }

    private fun song(name: String, hz: Int, rate: Int, channels: Int, vararg codec: String): MediaItem? {
        val file = File(folder, "$hz-$name")
        val command = listOf(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=$hz:sample_rate=$rate:duration=8",
            "-af", "volume=6dB", "-ac", "$channels", "-ar", "$rate",
        ) + codec + file.path
        val made = runCatching {
            ProcessBuilder(command).redirectErrorStream(true).redirectOutput(File(folder, "log")).start().waitFor(60, TimeUnit.SECONDS)
        }.getOrDefault(false)
        return MediaItem(file.path).takeIf { made && file.length() > 0 }
    }

    /** How long both tones sound, in seconds. */
    private suspend fun bothSound(first: MediaItem, second: MediaItem): Double {
        val heard = ArrayList<Float>()
        var rate = 0
        val output = CapturingOutput { samples, frames, channels, at ->
            synchronized(heard) {
                rate = at
                for (i in 0 until frames) heard += samples[i * channels]
            }
        }
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), queue = QueueConfig(crossfade = 3.seconds)),
        )
        try {
            player.openQueue(listOf(first, second))
            player.play()
            withTimeout(60.seconds) { player.state.first { it.status == PlaybackStatus.Ended } }
            assertEquals(0, player.warningHistory().count { it.warning is PlaybackWarning.GaplessFallback }, "${first.uri} into ${second.uri}")
        } finally {
            player.close()
            output.close()
        }
        val samples = synchronized(heard) { heard.toFloatArray() }
        val window = rate / 20
        return (0 until samples.size - window step window).count { from ->
            listOf(440.0, 660.0).all { hz ->
                var re = 0.0
                var im = 0.0
                for (i in from until from + window) {
                    re += samples[i] * cos(2 * PI * hz * i / rate)
                    im += samples[i] * sin(2 * PI * hz * i / rate)
                }
                2 * sqrt(re * re + im * im) / window > 0.01
            }
        } / 20.0
    }

    @Test
    fun theSongsOfALibraryFadeIntoEachOther() {
        try {
            val opus = arrayOf("-c:a", "libopus")
            val plainMp3 = arrayOf("-write_xing", "0", "-id3v2_version", "0")
            val pairs = listOf(
                song("a.mp3", 440, 44_100, 2) to song("a.opus", 660, 48_000, 2, *opus),
                song("b.opus", 440, 48_000, 2, *opus) to song("b.mp3", 660, 44_100, 2),
                song("c.flac", 440, 44_100, 2) to song("c.flac", 660, 48_000, 2),
                song("d.mp3", 440, 44_100, 1) to song("d.mp3", 660, 44_100, 2),
                song("e.mp3", 440, 44_100, 2) to song("e.mp3", 660, 44_100, 1),
                song("f.mp3", 440, 44_100, 2, *plainMp3) to song("f.mp3", 660, 44_100, 2, *plainMp3),
                song("g.aac", 440, 44_100, 2) to song("g.aac", 660, 44_100, 2),
            )
            requireTestMedia(pairs.all { it.first != null && it.second != null }, "no ffmpeg on PATH, or one without an encoder")
            val lengths = runBlocking(Dispatchers.Default) {
                pairs.chunked(4).flatMap { some -> some.map { (first, second) -> async { bothSound(first!!, second!!) } }.awaitAll() }
            }
            assertTrue(lengths.all { it in 2.0..3.2 }, "both sound for $lengths s")
        } finally {
            folder.deleteRecursively()
        }
    }
}
