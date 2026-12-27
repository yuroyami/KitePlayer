package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The sound after a jump has its full level from the first sample (#1849). The files hold a steady tone. */
class FullLevelAfterJumpTest {

    private val folder: File = sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
        .filterNotNull().first { it.isDirectory }

    /** One sound channel as the device got it, from its first sample of sound. */
    private class Heard {
        private val samples = ArrayList<Float>()
        var rate = 0

        fun add(block: FloatArray, frames: Int, channels: Int, sampleRate: Int) = synchronized(this) {
            rate = sampleRate
            for (frame in 0 until frames) samples += block[frame * channels]
        }

        fun clear() = synchronized(this) { samples.clear() }
        fun copy(): FloatArray = synchronized(this) { samples.toFloatArray() }
    }

    /** The highest sample of each 5 ms. */
    private fun levels(samples: FloatArray, rate: Int): List<Float> =
        samples.toList().chunked(rate / 200).filter { it.size == rate / 200 }.map { part -> part.maxOf { abs(it) } }

    private suspend fun played(name: String, from: Duration = 2.31.seconds, act: suspend (KitePlayer, Heard) -> Unit): Heard {
        val file = requireTestMedia(File(folder, name).takeIf { it.isFile }, "no $name; run scripts/testmedia.sh")
        val heard = Heard()
        val output = CapturingOutput(heard = heard::add)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output)))
        try {
            player.open(MediaItem(file.absolutePath, startPosition = from))
            act(player, heard)
        } finally {
            player.closeAndAwait()
        }
        assertEquals(null, output.failure.get())
        return heard
    }

    /** The first sound the device gets, whose first 5 ms may hold the silence before play. */
    private fun assertFullFromTheStart(heard: Heard, case: String) {
        val levels = levels(heard.copy(), heard.rate)
        val full = levels.drop(levels.size / 2).max()
        val first = levels.indexOfFirst { it > 0.001f }
        val start = levels.subList(first + 1, first + 41)
        assertTrue(start.min() > full * 0.9f, "$case: full is $full, the first 200 ms are $start")
        assertTrue(first < 12, "$case: ${first * 5} ms of silence came first")
    }

    @Test
    fun aSongHasItsFullLevelFromTheStartAndAfterASeek() = runBlocking {
        for (name in listOf("tone-vbr.mp3", "tone-32k.mp3", "tone-opus.mp4")) {
            assertFullFromTheStart(played(name) { player, _ -> player.play(); delay(700.milliseconds) }, "$name at the open")
            for (mode in SeekMode.entries) {
                val heard = played(name) { player, heard ->
                    player.seek(7.13.seconds, mode)
                    assertEquals(7.13, player.position().inWholeMicroseconds / 1e6, 0.001, "$name, $mode")
                    heard.clear()
                    player.play()
                    delay(700.milliseconds)
                }
                assertFullFromTheStart(heard, "$name after $mode")
            }
        }
    }

    /** From 2 s to 3 s, where a keyframe of the film stands exactly on 2 s. Each round is a second long. */
    @Test
    fun aLoopHoldsEverythingBetweenItsEnds() = runBlocking {
        for (name in listOf("tone-vbr.mp3", "tone-32k.mp3", "tone-film.webm")) {
            val heard = played(name, from = 1.seconds) { player, _ ->
                player.setAbLoop(2.seconds, 3.seconds)
                player.play()
                delay(5.5.seconds)
            }
            val samples = heard.copy().dropWhile { abs(it) < 0.001f }.drop(heard.rate / 10).take(heard.rate * 5)
            val full = samples.maxOf { abs(it) }
            // A second holds 440 whole waves, so with nothing missing each sample is that of a second before.
            // A round that is 21 ms short puts the wave out of step.
            val apart = (0 until samples.size - heard.rate).maxBy { abs(samples[it] - samples[it + heard.rate]) }
            val most = abs(samples[apart] - samples[apart + heard.rate])
            assertTrue(most < full * 0.3f, "$name: full is $full, and at ${apart * 1000L / heard.rate + 100} ms the wave is out of step by $most")
        }
    }
}
