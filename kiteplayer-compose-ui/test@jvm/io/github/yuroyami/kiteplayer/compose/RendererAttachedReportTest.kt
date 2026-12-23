package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The native view path reports an attachment once for each attachment, not once per recomposition.
 *
 * The desktop native view is a Swing panel, which a headless Compose scene cannot host, so a plain
 * box stands in for it. Everything else is the path itself.
 */
class RendererAttachedReportTest {

    private val players = mutableListOf<KitePlayer>()

    @AfterTest
    fun closePlayers() {
        players.forEach { it.close() }
        players.clear()
    }

    private fun player(): KitePlayer = KitePlayer.create(
        PlayerConfig(backends = Backends(backend = StubMediaBackend, output = StubOutputBackend)),
    ).also { players += it }

    @Test
    fun `a recomposition does not report the attachment again`() {
        val player = player()
        val padding = mutableStateOf(0)
        val reported = mutableListOf<KitePlayer>()
        val scene = ImageComposeScene(40, 40, Density(1f), content = {
            // A new modifier on each change, as a call site whose padding moves passes one.
            NativeViewVideo(player, Modifier.padding(padding.value.dp), surface = { _, placed -> Box(placed) }) {
                reported += it
            }
        })
        try {
            var nanos = 0L
            repeat(4) {
                padding.value = it
                scene.render(nanos)
                nanos += 16_666_667L
            }
        } finally {
            scene.close()
        }
        assertEquals(listOf(player), reported, "four compositions of one attachment")
    }

    /** The resolved path is reported when it changes, not after every recomposition (#938). */
    @Test
    fun aRecompositionDoesNotReportTheEffectivePathAgain() {
        val padding = mutableStateOf(0)
        val reported = mutableListOf<KiteRenderPath>()
        val scene = ImageComposeScene(40, 40, Density(1f), content = {
            KitePlayerVideo(
                null,
                Modifier.padding(padding.value.dp),
                path = KiteRenderPath.ComposeCanvas,
                onEffectivePath = { reported += it },
                keepDisplayAwake = false,
            )
        })
        try {
            var nanos = 0L
            repeat(4) {
                padding.value = it
                scene.render(nanos)
                nanos += 16_666_667L
            }
        } finally {
            scene.close()
        }
        assertEquals(listOf(KiteRenderPath.ComposeCanvas), reported, "four compositions of one path")
    }

    @Test
    fun `a different player is reported as a new attachment`() {
        val first = player()
        val second = player()
        val current = mutableStateOf(first)
        val reported = mutableListOf<KitePlayer>()
        val scene = ImageComposeScene(40, 40, Density(1f), content = {
            NativeViewVideo(current.value, Modifier, surface = { _, placed -> Box(placed) }) { reported += it }
        })
        try {
            scene.render(0L)
            current.value = second
            scene.render(16_666_667L)
            scene.render(33_333_334L)
        } finally {
            scene.close()
        }
        assertEquals(listOf(first, second), reported)
    }

    /** The picture of a player that came back from a television stood still (#1435). */
    @Test
    fun aPlayerThatComesBackFromAnotherDisplayGetsItsRendererAgain() {
        val player = player()
        val elsewhere = mutableStateOf(false)
        val reported = mutableListOf<KitePlayer>()
        val scene = ImageComposeScene(40, 40, Density(1f), content = {
            AttachRenderer(player, StubRenderer, elsewhere.value) { reported += it }
        })
        try {
            var nanos = 0L
            fun frames() = repeat(4) {
                scene.render(nanos)
                nanos += 16_666_667L
            }
            frames()
            assertEquals(1, reported.size)
            elsewhere.value = true
            frames()
            assertEquals(1, reported.size, "attached while the player shows on the other display")
            elsewhere.value = false
            frames()
        } finally {
            scene.close()
        }
        assertEquals(2, reported.size, "the player came back")
    }
}

/** Draws nothing. */
private object StubRenderer : VideoRenderer {
    override val events: Flow<RendererEvent> = emptyFlow()
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()
    override fun supports(format: PlayerPixelFormat): Boolean = true
    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        frame.close()
        return true
    }
    override fun vsyncIntervalNanos(): Long? = null
    override fun setViewport(width: Int, height: Int, scale: Float) = Unit
    override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit
    override fun close() = Unit
}

/** Never opened: these tests attach a view, they never play anything. */
private object StubMediaBackend : MediaBackend {
    override suspend fun open(media: MediaItem): BackendSession = error("no media in this test")
}

private object StubOutputBackend : OutputBackend {
    override val clock: MonotonicClock = MonotonicClock.System
    override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
        override val name: String = "stub"
        override suspend fun create(): AudioSink = error("no audio in this test")
    }
}
