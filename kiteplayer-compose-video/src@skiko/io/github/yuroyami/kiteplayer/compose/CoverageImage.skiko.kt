package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

internal actual fun coverageImageBitmap(coverage: ByteArray, width: Int, height: Int): ImageBitmap {
    val bitmap = Bitmap()
    val info = ImageInfo(width, height, ColorType.ALPHA_8, ColorAlphaType.PREMUL)
    check(bitmap.installPixels(info, coverage, width)) { "Skia refused a ${width}x$height image of coverage" }
    // Nothing writes to it again, so Skia keeps one texture of it.
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
