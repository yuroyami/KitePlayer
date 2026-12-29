@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.yuroyami.kiteplayer.view.DesktopDisplayAwake

/** The request of [DesktopDisplayAwake] while this is composed in a window that is not minimised. */
@Composable
internal actual fun HoldDisplayAwake() {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (!state.isAtLeast(Lifecycle.State.STARTED)) return
    DisposableEffect(Unit) {
        DesktopDisplayAwake.setHeld(true)
        onDispose { DesktopDisplayAwake.setHeld(false) }
    }
}
