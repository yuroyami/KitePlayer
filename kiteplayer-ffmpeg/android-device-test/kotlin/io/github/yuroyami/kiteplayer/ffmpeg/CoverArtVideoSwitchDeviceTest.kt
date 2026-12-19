package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NeedsPushedMedia
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.output.AndroidOutputBackend
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A song whose only picture is its cover plays on through the AudioTrack when an app turns video
 * off as it leaves the screen and on again as it comes back (#1024). Each return is one off and on.
 * The song is the one the issue makes, pushed as `coverart-song.mp3`.
 */
@NeedsPushedMedia
internal class CoverArtVideoSwitchDeviceTest {

    private class StopCountingOutput(val stops: AtomicInteger) : OutputBackend by AndroidOutputBackend {
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String = "stop-counting(${AndroidOutputBackend.audioSink.name})"
            override suspend fun create(): AudioSink {
                val real = AndroidOutputBackend.audioSink.create()
                return object : AudioSink by real {
                    override suspend fun stop() {
                        stops.incrementAndGet()
                        real.stop()
                    }
                }
            }
        }
    }

    @Test
    fun aSongWithCoverArtPlaysOnThroughEachReturnToTheApp() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: error("no media dir on this device")
        val stops = AtomicInteger()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), StopCountingOutput(stops))))
        try {
            val song = "$mediaDir/coverart-song.mp3"
            withTimeout(15_000) { player.openQueue(listOf(MediaItem(song), MediaItem(song))) }
            player.play()
            val started = withTimeoutOrNull(20.seconds) {
                while (player.progress.value.position < 500.milliseconds) delay(20)
                true
            }
            assertTrue(started == true, "the song never played: ${player.state.value.status}")
            val cover = player.state.value.tracks.selectedTrack(TrackKind.Video)
            assertTrue(cover?.isCoverArt == true, "the cover was not the selected video track: $cover")

            val before = player.progress.value.position
            repeat(3) {
                player.setVideoEnabled(false)
                delay(1_000)
                player.setVideoEnabled(true)
                delay(1_000)
            }
            delay(2_000)
            val after = player.progress.value.position
            println("COVER ART DEVICE stops=${stops.get()} before=$before after=$after status=${player.state.value.status}")
            assertEquals(0, stops.get(), "the AudioTrack stopped")
            assertEquals(PlaybackStatus.Playing, player.state.value.status, "the song did not play on")
            assertTrue(after - before >= 7.seconds, "the position stood still: $before then $after in 8 s")
        } finally {
            player.closeAndAwait()
        }
    }
}
