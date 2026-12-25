package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/** An anamorphic film whose container alone states the shape of its pixels is shown in that shape (#1146). */
class ContainerPixelShapeTest {

    @Test
    fun theShapeOfTheContainerReachesTheFrameOnce() = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val directory = Files.createTempDirectory("pixel-shape").toFile()
        try {
            val square = File(directory, "square.mkv")
            run(ffmpeg, "-f", "lavfi", "-i", "testsrc2=s=720x576:r=25:d=1", "-c:v", "libx264", "-pix_fmt", "yuv420p", square.path)
            for (name in listOf("wide.mkv", "wide.mp4")) {
                val file = File(directory, name)
                run(ffmpeg, "-i", square.path, "-c", "copy", "-aspect", "16:9", file.path)
                val wide = VideoSize(720, 576, 64, 45)
                val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
                try {
                    withTimeout(30.seconds) { player.open(MediaItem(file.path)) }
                    assertEquals(wide, player.state.value.videoSize, "$name: the size of the player")
                    assertEquals(16f / 9, assertNotNull(player.state.value.shownAspect), 1e-3f, "$name: the shape on screen")
                } finally {
                    player.closeAndAwait()
                }
                assertEquals(wide, firstFrameSize(file), "$name: the size of a frame")
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    private suspend fun firstFrameSize(file: File): VideoSize {
        val source = openSource(MediaItem(file.path))
        val video = source.streams.first { it.kind == TrackKind.Video }
        source.selectStreams(setOf(video.index))
        val decoder = assertNotNull(source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Off) })
        try {
            while (true) {
                val packet = source.readPacket()
                decoder.send(packet)
                packet?.close()
                decoder.receive()?.use { return it.size } ?: check(packet != null) { "the clip has no picture" }
            }
        } finally {
            decoder.close()
            source.close()
        }
    }

    private fun run(vararg command: String) {
        val process = ProcessBuilder(command.first(), "-v", "error", "-y", *command.drop(1).toTypedArray()).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the clip: $log")
    }
}
