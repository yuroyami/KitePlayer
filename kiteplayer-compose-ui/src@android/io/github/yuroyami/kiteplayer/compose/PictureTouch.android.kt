@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.yuroyami.kiteplayer.view.PictureBrightness
import io.github.yuroyami.kiteplayer.view.WindowBrightness

@Composable
internal actual fun rememberPictureBrightness(): PictureBrightness? {
    val context = LocalContext.current
    return remember(context) { WindowBrightness(context) }
}
