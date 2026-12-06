package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Linux routes of the desktop JVM on a machine that cannot open them (#695). KiteFFmpeg's
 * macOS library carries neither CUDA nor VA-API, and a Linux machine with no driver has neither
 * device, so NVDEC and then VA-API refuse at open, each with a warning that names it, and the
 * stream plays in software.
 *
 * On a Linux machine these tests run only where `KITEPLAYER_NO_GPU=1` says the machine has no GPU,
 * as on CI. A Linux machine with a GPU may open a route, which only a person at one can check.
 */
class LinuxHardwareFallbackTest {

    private val isLinux = System.getProperty("os.name").orEmpty().startsWith("Linux")

    private fun assumeNoHardwareRoute() {
        assumeTrue("a Linux machine may open NVDEC or VA-API", !isLinux || System.getenv("KITEPLAYER_NO_GPU") == "1")
    }

    @Test
    fun bothRoutesRefuseWithANamedWarningAndTheStreamDecodesInSoftware() = runBlocking {
        assumeNoHardwareRoute()
        val clip = requireTestMedia(File(MEDIA_DIR, CLIP).takeIf { it.isFile }, "no $CLIP in $MEDIA_DIR")
        val source = KiteFFmpegSourceFactory().open(MediaItem(clip.absolutePath)) as KiteFFmpegSource
        val warnings = Collections.synchronizedList(ArrayList<PlaybackWarning>())
        source.onWarning = { warnings += it }
        try {
            val stream = assertNotNull(source.firstVideo, "$CLIP has no picture")
            source.selectStreams(setOf(stream.index))
            val selection = decoderSelection(HwdecPolicy.Auto, desktopJvmRoutes(stream.codec, "Linux"))
            assertEquals(listOf(HwdecKind.Nvdec, HwdecKind.Vaapi), selection.routes.map { it.kind })

            val decoder: VideoDecoder = assertNotNull(KiteFFmpegVideoDecoderFactory(source).openSelected(stream, selection, filter = null))
            var pictures = 0
            try {
                suspend fun drain() {
                    while (true) {
                        val frame = decoder.receive() ?: break
                        frame.use {
                            assertEquals(null, frame.hardwareSurface, "a software picture lives in main memory")
                            pictures++
                        }
                    }
                }
                while (true) {
                    val packet = source.readPacket() ?: break
                    packet.use { while (!decoder.send(packet)) drain() }
                    drain()
                }
                decoder.send(null)
                drain()
                assertEquals(HwdecStatus.Software, decoder.hardware)
            } finally {
                decoder.close()
            }
            assertTrue(pictures > 0, "the fallback decoded no picture")
            assertRefusedInOrder(warnings)
            assertEquals(2, warnings.size, "one decoder, so one warning per route: $warnings")
        } finally {
            source.close()
        }
    }

    /**
     * The whole player with `HwdecPolicy.Auto`, as a Linux desktop app meets it. On another system
     * the player is forced onto the Linux routes, so this test proves the fallback here too.
     */
    @Test
    fun thePlayerUnderAutoPlaysInSoftwareAndNamesBothRefusals() = runBlocking {
        assumeNoHardwareRoute()
        val clip = requireTestMedia(File(MEDIA_DIR, PLAYER_CLIP).takeIf { it.isFile }, "no $PLAYER_CLIP in $MEDIA_DIR")
        val system = desktopOsName
        desktopOsName = "Linux"
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
                hardwareDecode = HwdecPolicy.Auto,
                progressInterval = 50.milliseconds,
                statsInterval = 20.milliseconds,
            ),
        )
        try {
            val screen = PlaneReader()
            player.attachRendererAndAwait(screen)
            withTimeout(30.seconds) { player.open(MediaItem(clip.absolutePath)) }
            player.play()
            val advanced = withTimeoutOrNull(20.seconds) {
                while (player.progress.value.position.inWholeMilliseconds < 1_000) delay(50)
                true
            }
            assertTrue(advanced == true, "the position never reached 1 s: ${player.progress.value}")
            assertTrue(screen.read.get() > 0, "no picture reached the screen")
            assertEquals(HwdecStatus.Software, player.stats.value.hardwareDecode)
            assertRefusedInOrder(player.warningHistory().map { it.warning })
        } finally {
            player.closeAndAwait()
            desktopOsName = system
        }
    }

    /**
     * For each decoder opened, one warning for NVDEC and then one for VA-API, each naming its
     * route, and no other decode warning. The player may open the decoder more than once.
     */
    private fun assertRefusedInOrder(warnings: List<PlaybackWarning>) {
        val reasons = warnings.filterIsInstance<PlaybackWarning.HardwareDecodeUnavailable>().map { it.reason }
        assertTrue(reasons.isNotEmpty() && reasons.size % 2 == 0, "warnings: $warnings")
        reasons.chunked(2).forEach { (nvdec, vaapi) ->
            assertTrue(nvdec.startsWith("Nvdec hardware decoder refused to open"), nvdec)
            assertTrue(vaapi.startsWith("Vaapi hardware decoder refused to open"), vaapi)
        }
    }

    /** A screen with no window that reads every picture's planes, as the AWT and Compose renderers do. */
    private class PlaneReader : VideoRenderer {
        val read = AtomicInteger()

        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

        override fun supports(format: PlayerPixelFormat): Boolean = true

        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean = frame.use {
            if (frame !is SoftwareReadableFrame) return false
            frame.tightlyPackedPlanes()
            read.incrementAndGet()
            true
        }

        override fun vsyncIntervalNanos(): Long? = null

        override fun setViewport(width: Int, height: Int, scale: Float) = Unit

        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit

        override val events: Flow<RendererEvent> = emptyFlow()

        override val outputSize: VideoSize? get() = null

        override fun close() = Unit
    }

    private companion object {
        val MEDIA_DIR: String = System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia"
        const val CLIP = "colors-bt709.mp4"
        const val PLAYER_CLIP = "sync1080p30.mp4"
    }
}
