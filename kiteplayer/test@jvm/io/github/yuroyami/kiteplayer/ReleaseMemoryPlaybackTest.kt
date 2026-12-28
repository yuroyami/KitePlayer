package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Real files whose read-ahead goes back to the system while they play (#1696). */
class ReleaseMemoryPlaybackTest {
    private val folder: File = Files.createTempDirectory("kite-memory").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private class Heard(val samples: FloatArray, val aheadBefore: Double, val aheadAfter: Double, val pictures: Map<Long, Long>)

    private fun play(film: File, release: Boolean): Heard = runBlocking {
        val sound = ArrayList<FloatArray>()
        val output = CapturingOutput(heard = { block, frames, channels, _ -> synchronized(sound) { sound += block.copyOf(frames * channels) } })
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output)))
        val screen = CapturingScreen()
        try {
            withTimeout(60.seconds) {
                player.attachRenderer(screen)
                player.open(MediaItem(film.path))
                player.play()
                player.progress.first { it.position >= 2.seconds }
                val before = player.progress.value.bufferedAhead
                if (release) player.releaseMemory()
                delay(500.milliseconds)
                val after = player.progress.value.bufferedAhead
                player.state.first { it.status == PlaybackStatus.Ended }
                assertEquals(emptyList(), player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.SourceDamaged>())
                val all = synchronized(sound) { sound.toList() }
                Heard(
                    all.flatMap { it.asIterable() }.dropWhile { it == 0f }.dropLastWhile { it == 0f }.toFloatArray(),
                    before.inWholeMilliseconds / 1e3, after.inWholeMilliseconds / 1e3, screen.pictures.associate { it.ptsMicros to it.checksum },
                )
            }
        } finally {
            player.close()
        }
    }

    @Test
    fun theSoundIsTheSameWithAndWithoutTheWarning() {
        for (name in listOf("film.mp4", "film.mkv", "film.ts")) {
            val film = File(folder, name)
            val made = ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi", "-i",
                "sine=frequency=100:beep_factor=7:sample_rate=48000", "-t", "15", "-c:v", "libx264", "-g", "50", "-bf", "3", "-c:a", "aac", film.path,
            ).redirectErrorStream(true).redirectOutput(File(folder, "log")).start().waitFor()
            requireTestMedia(made == 0, "the ffmpeg command line made no $name")
            val calm = play(film, release = false)
            val warned = play(film, release = true)
            assertTrue(calm.aheadAfter > 9, "$name ${calm.aheadAfter}")
            assertTrue(warned.aheadAfter < 7, "$name ${warned.aheadBefore} to ${warned.aheadAfter}")
            assertEquals(calm.samples.size, warned.samples.size, name)
            val first = calm.samples.indices.firstOrNull { calm.samples[it] != warned.samples[it] }
            assertEquals(null, first, "$name differs at sample $first")
            // A busy machine can drop a picture, but one that shows is whole.
            val broken = warned.pictures.filter { (at, sum) -> calm.pictures[at]?.let { it != sum } == true }.keys
            assertEquals(emptySet(), broken, name)
            assertTrue(warned.pictures.size > 350, "$name shows ${warned.pictures.size} of 375")
        }
    }
}
