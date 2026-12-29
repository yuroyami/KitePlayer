package io.github.yuroyami.kiteplayer.output

import android.graphics.Bitmap
import android.os.Handler
import android.view.PixelCopy
import android.view.Surface
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** How long a picture handed to MediaCodec takes at most to reach its Surface, before it is read back (#1668). */
internal const val READBACK_DELAY_MILLIS: Long = 50

/**
 * What stands on [surface] now, scaled by the system to [columns] by [rows], as RGBA from the top, or null when the system
 * gives none (#1668). The copy is turned as the picture is shown. It runs on the graphics chip and answers on [handler].
 */
internal suspend fun readBack(surface: Surface, columns: Int, rows: Int, handler: Handler): ByteArray? {
    val bitmap = Bitmap.createBitmap(columns, rows, Bitmap.Config.ARGB_8888)
    val copied = suspendCancellableCoroutine { waiting ->
        try {
            PixelCopy.request(surface, bitmap, { result -> waiting.resume(result == PixelCopy.SUCCESS) }, handler)
        } catch (_: IllegalArgumentException) {
            // The Surface left between the question and here.
            waiting.resume(false)
        }
    }
    if (!copied) return null
    val argb = IntArray(columns * rows)
    bitmap.getPixels(argb, 0, columns, 0, 0, columns, rows)
    bitmap.recycle()
    return rgbaOf(argb)
}

/** Android's `0xAARRGGBB` pixels as opaque RGBA bytes. */
internal fun rgbaOf(argb: IntArray): ByteArray {
    val rgba = ByteArray(argb.size * 4)
    for (index in argb.indices) {
        val pixel = argb[index]
        rgba[index * 4] = (pixel shr 16).toByte()
        rgba[index * 4 + 1] = (pixel shr 8).toByte()
        rgba[index * 4 + 2] = pixel.toByte()
        rgba[index * 4 + 3] = -1
    }
    return rgba
}

/** [rgba], whose rows came back bottom first from GL, with the top row first, in an array of its own. */
internal fun topRowFirst(rgba: ByteArray, columns: Int, rows: Int): ByteArray {
    val stride = columns * 4
    val turned = ByteArray(stride * rows)
    for (row in 0 until rows) rgba.copyInto(turned, row * stride, (rows - 1 - row) * stride, (rows - row) * stride)
    return turned
}

/** Runs [read] on this thread's own and waits for its answer. Null when it threw or the thread ended. */
internal suspend fun <T : Any> Handler.answer(read: () -> T?): T? = suspendCancellableCoroutine { waiting ->
    if (!post { waiting.resume(runCatching(read).getOrNull()) }) waiting.resume(null)
}
