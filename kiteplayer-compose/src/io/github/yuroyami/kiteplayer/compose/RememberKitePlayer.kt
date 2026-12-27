package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalInspectionMode
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.previewPlayer

/**
 * A player that belongs to this place in the composition: built with `KitePlayer(config)` the
 * first time, and closed when this call leaves the composition.
 *
 * ```kotlin
 * val player = rememberKitePlayer()
 * var problem by remember { mutableStateOf<String?>(null) }
 * KitePlayerVideo(player, Modifier.fillMaxSize())
 * problem?.let { BasicText(it) }
 * LaunchedEffect(url) {
 *     problem = null
 *     try {
 *         // open is legal only from Idle, Ended and Failed, so a new url stops the item playing first.
 *         player.stop()
 *         player.open(MediaItem(url))
 *         player.play()
 *     } catch (failure: PlaybackException) {
 *         problem = failure.message
 *     }
 * }
 * ```
 *
 * Catch the [PlaybackException] of a failed open as above. An exception that leaves a
 * `LaunchedEffect` ends the whole composition, and with it most apps (#1097).
 *
 * [config] is read once. A later, different config does not rebuild the player, because a rebuild
 * would stop what is playing. On Android, a configuration change such as a rotation recreates the
 * activity, so its composition leaves and this player closes. Hold the player in a `ViewModel`
 * when it must outlive that.
 *
 * In the preview of an IDE, where `LocalInspectionMode` is true, this is a player that stays idle, opens
 * nothing and loads no native library, so the preview of a screen with a player works.
 *
 * @throws PlaybackException as `KitePlayer(config)` does, when the platform has no default stack.
 */
@OptIn(KitePlayerInternalApi::class)
@Composable
public fun rememberKitePlayer(config: PlayerConfig = PlayerConfig()): KitePlayer {
    val inPreview = LocalInspectionMode.current
    return remember { ComposedPlayer(if (inPreview) previewPlayer() else KitePlayer(config)) }.player
}

/** Closes the player when the composition forgets it, and also when it never kept it. */
private class ComposedPlayer(val player: KitePlayer) : RememberObserver {
    override fun onRemembered() = Unit

    override fun onForgotten() {
        player.close()
    }

    // A composition that was abandoned before it applied never remembered the player either.
    override fun onAbandoned() {
        player.close()
    }
}
