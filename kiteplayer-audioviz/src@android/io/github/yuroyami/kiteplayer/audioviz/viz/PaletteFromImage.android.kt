package io.github.yuroyami.kiteplayer.audioviz.viz

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** A hardware bitmap has no pixels the processor can read, so Compose copies all of it at each read. */
internal actual fun readableCopyOf(image: ImageBitmap): ImageBitmap {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return image
    val bitmap = image.asAndroidBitmap()
    if (bitmap.config != Bitmap.Config.HARDWARE) return image
    return bitmap.copy(Bitmap.Config.ARGB_8888, false)?.asImageBitmap() ?: image
}
