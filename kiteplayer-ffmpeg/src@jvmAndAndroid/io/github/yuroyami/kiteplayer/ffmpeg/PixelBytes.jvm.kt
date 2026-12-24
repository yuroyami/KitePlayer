package io.github.yuroyami.kiteplayer.ffmpeg

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One bulk copy. The JVM merges four byte stores into one only since version 23, and ART never does. */
internal actual fun writePixels(pixels: IntArray, count: Int, out: ByteArray, at: Int) {
    ByteBuffer.wrap(out, at, count * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(pixels, 0, count)
}
