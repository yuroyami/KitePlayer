package io.github.yuroyami.kiteplayer.ffmpeg

internal actual fun writePixels(pixels: IntArray, count: Int, out: ByteArray, at: Int) {
    var byte = at
    for (index in 0 until count) {
        val pixel = pixels[index]
        out[byte] = pixel.toByte()
        out[byte + 1] = (pixel shr 8).toByte()
        out[byte + 2] = (pixel shr 16).toByte()
        out[byte + 3] = (pixel shr 24).toByte()
        byte += 4
    }
}
