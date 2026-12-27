@file:OptIn(ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A screen with a player shows in the preview of an IDE, which has no native library (#1631). */
class PreviewTest {

    /** A stack that no preview may ask for. */
    private object Forbidden : MediaBackend, OutputBackend {
        override suspend fun open(media: MediaItem): BackendSession = error("a preview opened media")
        override val clock: MonotonicClock get() = error("a preview made a real player")
        override val audioSink: AudioSinkFactory get() = error("a preview asked for sound")
    }

    @Test
    fun aPreviewShowsAPlaceholderWithControlsAndMakesNoRealPlayer() = runComposeUiTest {
        var player: KitePlayer? = null
        setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                val made = rememberKitePlayer(PlayerConfig(backends = Backends(Forbidden, Forbidden)))
                player = made
                KitePlayerVideo(made, Modifier.size(320.dp, 180.dp)) { KitePlayerControls(made) }
            }
        }
        onNodeWithContentDescription("Play").assertExists()
        assertEquals(PlaybackStatus.Idle, player?.state?.value?.status)
    }

    @Test
    fun bothPathsDrawTheSamePlaceholder() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                KitePlayerVideo(null, Modifier.size(100.dp).testTag("native"), KiteRenderPath.NativeView)
                KitePlayerVideo(null, Modifier.size(100.dp).testTag("canvas"), KiteRenderPath.ComposeCanvas)
            }
        }
        for (path in listOf("native", "canvas")) {
            val picture = onNodeWithTag(path).captureToImage().toPixelMap()
            assertNotEquals(picture[2, 2], picture[picture.width / 2, picture.height / 2], "a play sign on $path")
        }
    }
}
