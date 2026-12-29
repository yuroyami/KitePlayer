package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

internal actual fun decodePicture(bytes: ByteArray): ImageBitmap? = Image.makeFromEncoded(bytes).toComposeImageBitmap()
