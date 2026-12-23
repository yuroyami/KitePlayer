package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat

/** The planes of a picture one after another, with no padding, in a layout the engine models. */
internal class PlanarCopy(val format: PlayerPixelFormat, val bytes: ByteArray)

/**
 * [bytes], the tightly packed copy of a picture that a graphics chip decoded, in a layout the engine
 * models, or null for a layout that needs no change or has none (#1395).
 *
 * A chip gives 4:2:2 and 4:4:4 video in layouts of its own, as cameras write it: VideoToolbox `nv16`,
 * `p210le`, `nv24` and `p410le`, and NVDEC and VA-API the packed ones too. No renderer knew them, so
 * such a clip played with sound and no picture. The samples are moved and not converted, so the
 * colour is the same. The engine models no deep 4:4:4, so that keeps the upper 8 bits.
 */
internal fun planarCopyOf(pixelFormatName: String, bytes: ByteArray, width: Int, height: Int): PlanarCopy? {
    val luma = width * height
    val half = (width + 1) / 2
    return when (pixelFormatName) {
        // The two lowest bits of a P012 sample fall below the ten that a P010 reader takes.
        "p012le" -> PlanarCopy(PlayerPixelFormat.P010le, bytes)
        "nv16" -> PlanarCopy(PlayerPixelFormat.Yuv422p, splitPairs(bytes, luma, half * height))
        "nv24" -> PlanarCopy(PlayerPixelFormat.Yuv444p, splitPairs(bytes, luma, luma))
        "p210le" -> PlanarCopy(
            PlayerPixelFormat.Yuv422p10le,
            samples16(luma + 2 * half * height) { index ->
                if (index < luma) high16(bytes, index)
                else {
                    val chroma = index - luma
                    val plane = half * height
                    high16(bytes, luma + 2 * (chroma % plane) + chroma / plane)
                }
            },
        )
        "p410le" -> {
            // The high byte of each sample, which is the 8 bits a shallow layout keeps.
            val out = ByteArray(3 * luma)
            for (i in 0 until luma) {
                out[i] = bytes[2 * i + 1]
                out[luma + i] = bytes[2 * (luma + 2 * i) + 1]
                out[2 * luma + i] = bytes[2 * (luma + 2 * i + 1) + 1]
            }
            PlanarCopy(PlayerPixelFormat.Yuv444p, out)
        }
        "yuyv422" -> {
            val out = ByteArray(luma + 2 * half * height)
            packed422(width, height) { from, to -> out[to] = bytes[from] }
            PlanarCopy(PlayerPixelFormat.Yuv422p, out)
        }
        "y210le", "y212le" -> {
            val out = ByteArray(2 * (luma + 2 * half * height))
            packed422(width, height) { from, to ->
                val value = high16(bytes, from)
                out[2 * to] = value.toByte()
                out[2 * to + 1] = (value shr 8).toByte()
            }
            PlanarCopy(PlayerPixelFormat.Yuv422p10le, out)
        }
        "vuyx", "vuya" -> {
            val out = ByteArray(3 * luma)
            for (i in 0 until luma) {
                out[i] = bytes[4 * i + 2]
                out[luma + i] = bytes[4 * i + 1]
                out[2 * luma + i] = bytes[4 * i]
            }
            PlanarCopy(PlayerPixelFormat.Yuv444p, out)
        }
        "xv30le" -> {
            // One 32 bit word a pixel, from the lowest bit: ten of U, ten of Y, ten of V, two unused.
            val out = ByteArray(3 * luma)
            for (i in 0 until luma) {
                val at = 4 * i
                val word = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[at + 2].toInt() and 0xFF) shl 16) or (bytes[at + 3].toInt() shl 24)
                out[i] = (word shr 12).toByte()
                out[luma + i] = (word shr 2).toByte()
                out[2 * luma + i] = (word shr 22).toByte()
            }
            PlanarCopy(PlayerPixelFormat.Yuv444p, out)
        }
        else -> null
    }
}

/** An 8 bit picture of a luma plane and one plane of [pairs] chroma pairs, with the pairs apart. */
private fun splitPairs(bytes: ByteArray, luma: Int, pairs: Int): ByteArray {
    val out = ByteArray(luma + 2 * pairs)
    bytes.copyInto(out, endIndex = luma)
    for (i in 0 until pairs) {
        out[luma + i] = bytes[luma + 2 * i]
        out[luma + pairs + i] = bytes[luma + 2 * i + 1]
    }
    return out
}

/** Sample [index] of 16 bit little endian [bytes], whose ten bits stand at the top, as their value. */
private fun high16(bytes: ByteArray, index: Int): Int =
    ((bytes[2 * index].toInt() and 0xFF) or ((bytes[2 * index + 1].toInt() and 0xFF) shl 8)) shr 6

private inline fun samples16(count: Int, value: (Int) -> Int): ByteArray {
    val out = ByteArray(2 * count)
    for (i in 0 until count) {
        val sample = value(i)
        out[2 * i] = sample.toByte()
        out[2 * i + 1] = (sample shr 8).toByte()
    }
    return out
}

/** Each sample of a `Y0 U Y1 V` picture and its place in three planes, both counted in samples. */
private inline fun packed422(width: Int, height: Int, move: (from: Int, to: Int) -> Unit) {
    val half = (width + 1) / 2
    val luma = width * height
    for (row in 0 until height) {
        val start = row * half * 4
        for (x in 0 until width) move(start + 2 * x, row * width + x)
        for (x in 0 until half) {
            move(start + 4 * x + 1, luma + row * half + x)
            move(start + 4 * x + 3, luma + (height + row) * half + x)
        }
    }
}
