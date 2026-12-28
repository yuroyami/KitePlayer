package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen

/**
 * Full screen for the window of this composition (#1700). [toggle] goes to the `onFullScreen` of [KitePlayerControls] as
 * it is: it is null where the system has no full screen, and the button is then left out.
 *
 * ```kotlin
 * val fullScreen = rememberKitePlayerFullScreen(player)
 * Column {
 *     if (!fullScreen.isFullScreen) Title()
 *     Box(if (fullScreen.isFullScreen) Modifier.fillMaxSize() else Modifier.aspectRatio(16f / 9f)) {
 *         KitePlayerVideo(player, Modifier.matchParentSize())
 *         KitePlayerControls(player, Modifier.matchParentSize(), onFullScreen = fullScreen.toggle, isFullScreen = fullScreen.isFullScreen)
 *     }
 * }
 * ```
 *
 * Keep the video at one place of the composition, as here, so that it is resized and not built again.
 */
@Stable
public class KitePlayerFullScreenState internal constructor(
    private val fullScreen: KitePlayerFullScreen?,
    private val video: () -> VideoSize?,
) {
    /** Whether the window is full screen now. Give the player the whole window while it is. */
    public var isFullScreen: Boolean by mutableStateOf(false)
        internal set

    /** Enters or leaves, or null where the system has no full screen. */
    public val toggle: (() -> Unit)? = if (fullScreen?.isAvailable == true) ({ fullScreen.toggle(video()) }) else null

    /** Enters full screen. A phone turns for the picture of the player. */
    public fun enter() {
        fullScreen?.enter(video())
    }

    /** Leaves full screen. */
    public fun leave() {
        fullScreen?.leave()
    }
}

/**
 * Full screen for the window that this composition is in. It ends when this leaves the composition.
 *
 * On Android the activity needs `configChanges` in its manifest for the phone to turn, see `ActivityFullScreen`. On the
 * desktop it is the window in use when full screen is entered; the other overload takes another one.
 *
 * @param player whose picture a phone turns for.
 */
@Composable
public fun rememberKitePlayerFullScreen(player: KitePlayer?): KitePlayerFullScreenState {
    val fullScreen = platformFullScreen()
    DisposableEffect(fullScreen) { onDispose { fullScreen?.close() } }
    return rememberFullScreenState(player, fullScreen)
}

/** The state of a [fullScreen] that the application made and closes itself, such as one for a window that it names. */
@Composable
public fun rememberKitePlayerFullScreen(player: KitePlayer?, fullScreen: KitePlayerFullScreen): KitePlayerFullScreenState =
    rememberFullScreenState(player, fullScreen)

@Composable
private fun rememberFullScreenState(player: KitePlayer?, fullScreen: KitePlayerFullScreen?): KitePlayerFullScreenState {
    val latest by rememberUpdatedState(player)
    val state = remember(fullScreen) { KitePlayerFullScreenState(fullScreen) { latest?.state?.value?.videoSize } }
    if (fullScreen != null) {
        val isOn by fullScreen.isFullScreen.collectAsState()
        state.isFullScreen = isOn
    }
    return state
}

/** One instance for the window of this composition, or null on a target with none. */
@Composable
internal expect fun platformFullScreen(): KitePlayerFullScreen?
