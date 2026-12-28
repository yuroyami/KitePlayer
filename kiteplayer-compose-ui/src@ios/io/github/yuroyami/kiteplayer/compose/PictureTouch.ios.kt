@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.view.PictureBrightness
import io.github.yuroyami.kiteplayer.view.ScreenBrightness

@Composable
internal actual fun rememberPictureBrightness(): PictureBrightness? = remember { ScreenBrightness() }
