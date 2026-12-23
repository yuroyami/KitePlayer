package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.yuroyami.kiteplayer.subtitle.coverageBitmap

internal actual fun coverageImageBitmap(coverage: ByteArray, width: Int, height: Int): ImageBitmap =
    coverageBitmap(coverage, width, height).asImageBitmap()
