package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen
import io.github.yuroyami.kiteplayer.view.SceneFullScreen

@Composable
internal actual fun platformFullScreen(): KitePlayerFullScreen? = remember { SceneFullScreen() }
