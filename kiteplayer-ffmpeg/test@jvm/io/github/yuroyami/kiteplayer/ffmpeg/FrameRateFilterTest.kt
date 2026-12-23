package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteffmpeg.dsl.videoFilters
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A filter that changes the time base plays, and its pictures keep the times it gives them (#1273). */
class FrameRateFilterTest {

    @Test
    fun aClipOfTwentyFivePicturesASecondShowsThirtyThroughTheFilter() = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val clip = Files.createTempFile("framerate", ".mkv").toFile()
        val shown = ShownTimes()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=25:duration=2",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", clip.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "ffmpeg failed: $log")

            player.attachRendererAndAwait(shown)
            val item = MediaItem(clip.absolutePath).withVideoFilter(videoFilters { fps(Rational(30, 1)) })
            withTimeout(30.seconds) {
                player.open(item)
                player.play()
                player.state.first { it.status == PlaybackStatus.Ended }
            }
        } finally {
            player.closeAndAwait()
            clip.delete()
        }

        val times = shown.micros.toList().distinct()
        assertEquals(times.sorted(), times, "the pictures came out of order")
        // Each time is a whole number of thirtieths. A picture of the clip itself comes every 40 ms.
        val slots = times.map { time ->
            val slot = (time * 30 / 1_000_000.0).roundToLong()
            assertTrue(abs(time - slot * 1_000_000 / 30) <= 1_000, "a picture was shown at $time us: $times")
            slot
        }
        assertEquals(0L, slots.first())
        // A busy machine drops late pictures, so some of the 60 can be missing. The clip has only 50.
        assertTrue(slots.last() in 55L..60L, "the last picture shown is number ${slots.last()} of 60")
        assertTrue(slots.zipWithNext().any { (a, b) -> b == a + 1 }, "no two pictures a thirtieth apart: $times")
    }

    private class ShownTimes : VideoRenderer {
        val micros = ConcurrentLinkedQueue<Long>()

        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
            frame.use { micros += it.pts.micros }
            return true
        }

        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

        override fun supports(format: PlayerPixelFormat): Boolean = true

        override fun vsyncIntervalNanos(): Long? = null

        override fun setViewport(width: Int, height: Int, scale: Float) = Unit

        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit

        override val events: Flow<RendererEvent> = emptyFlow()

        override val outputSize: VideoSize? get() = null

        override fun close() = Unit
    }
}
