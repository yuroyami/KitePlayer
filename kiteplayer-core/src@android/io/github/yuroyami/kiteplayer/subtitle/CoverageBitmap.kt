package io.github.yuroyami.kiteplayer.subtitle

import android.graphics.Bitmap
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import java.nio.ByteBuffer

/**
 * The bytes of a [CoverageMask] as an ALPHA_8 bitmap, which a canvas draws in the colour of the paint
 * (#1378). [coverage] has no padding, and the bitmap's own rows can have some.
 */
@KitePlayerInternalApi
public fun coverageBitmap(coverage: ByteArray, width: Int, height: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
    val stride = bitmap.rowBytes
    val rows = if (stride == width) coverage else ByteArray(stride * height).also { padded ->
        for (row in 0 until height) coverage.copyInto(padded, row * stride, row * width, (row + 1) * width)
    }
    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rows))
    return bitmap
}
