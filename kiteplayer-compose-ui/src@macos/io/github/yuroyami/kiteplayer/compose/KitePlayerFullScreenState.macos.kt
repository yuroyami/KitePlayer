package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen
import io.github.yuroyami.kiteplayer.view.WindowFullScreen
import platform.AppKit.NSApplication

/** The app may not be active yet when it draws its first frame, and has no key window then, so the window is looked up when it is needed. */
@Composable
internal actual fun platformFullScreen(): KitePlayerFullScreen? = remember {
    WindowFullScreen {
        val app = NSApplication.sharedApplication
        app.keyWindow ?: app.mainWindow
    }
}
