package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.view.KitePlayerExternalDisplay

internal actual fun resolveRenderPath(requested: KiteRenderPath): KiteRenderPath = when (requested) {
    KiteRenderPath.Auto, KiteRenderPath.NativeView -> KiteRenderPath.NativeView
    KiteRenderPath.ComposeCanvas -> KiteRenderPath.ComposeCanvas
}

@Composable
internal actual fun rememberPlatformKiteVideoState(): KiteVideoState = rememberKiteVideoState()

/** Compose content over the native view takes clicks here. */
internal actual val nativeViewTakesOverlayClicks: Boolean = true

@Composable
internal actual fun showsElsewhere(player: KitePlayer?): Boolean {
    val players by KitePlayerExternalDisplay.players.collectAsState()
    return player != null && player in players
}
