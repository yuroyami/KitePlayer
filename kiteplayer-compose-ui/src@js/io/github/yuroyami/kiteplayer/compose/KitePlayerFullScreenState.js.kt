package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen

/** None: js has no video path. */
@Composable
internal actual fun platformFullScreen(): KitePlayerFullScreen? = null
