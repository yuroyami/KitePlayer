package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen
import io.github.yuroyami.kiteplayer.view.WindowFullScreen
import java.awt.KeyboardFocusManager
import java.awt.Window

/** Compose does not say which window a composition is in, and the viewer's click made it the one in use. */
@Composable
internal actual fun platformFullScreen(): KitePlayerFullScreen? = remember {
    WindowFullScreen {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow ?: Window.getWindows().singleOrNull { it.isShowing }
    }
}
