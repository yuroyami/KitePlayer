package io.github.yuroyami.kiteplayer.ffmpeg

import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NeedsPushedMedia
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.output.AndroidOutputBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Whether the AudioTrack's minimum buffer runs dry on a real phone (#825): `soak30min.mp4` plays
 * for the asked number of minutes, sound and picture decoding, and every underrun the device
 * reports is counted. It runs only when asked, for example with
 * `am instrument -w -e class <this class> -e soakMinutes 30 <runner>`, with the screen off.
 */
@NeedsPushedMedia
internal class AudioUnderrunSoakDeviceTest {

    @Test
    fun theMinimumBufferPlaysASoakWithNoUnderrun() = runBlocking {
        val minutes = InstrumentationRegistry.getArguments().getString("soakMinutes")?.toIntOrNull()
        assumeTrue("runs only with -e soakMinutes <n>", minutes != null && minutes > 0)
        val mediaDir = formatMatrixMediaDir() ?: error("no media dir on this device")
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), AndroidOutputBackend)))
        try {
            withTimeout(30_000) { player.open(MediaItem("$mediaDir/soak30min.mp4")) }
            player.play()
            val started = TimeSource.Monotonic.markNow()
            while (started.elapsedNow() < minutes!!.minutes) {
                delay(10_000)
                println("SOAK DEVICE at ${started.elapsedNow().inWholeSeconds} s: position ${player.position()}, status ${player.state.value.status}, underruns ${player.stats.value.audioUnderruns}")
                if (player.state.value.status == PlaybackStatus.Ended) break
            }
            val warned = player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AudioDeviceUnderrun>()
            println("SOAK DEVICE done after ${started.elapsedNow()}: position ${player.position()}, underruns ${player.stats.value.audioUnderruns}, warnings ${warned.size}")
            assertEquals(0L, player.stats.value.audioUnderruns, "the AudioTrack ran dry")
            assertEquals(0, warned.size, "the device reported underruns: $warned")
        } finally {
            player.closeAndAwait()
        }
    }
}
