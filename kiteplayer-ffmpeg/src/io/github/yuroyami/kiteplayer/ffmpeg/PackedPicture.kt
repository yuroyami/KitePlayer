package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.RgbaPixelSource
import io.github.yuroyami.kiteplayer.subtitle.rgbaBitmapFromSource
import kotlin.concurrent.Volatile

/**
 * A subtitle picture as a palette and runs of its indices, which is about how a Blu-ray or a DVD
 * stores it (#1094). As RGBA, the pictures of one film took half a gigabyte.
 *
 * [runs] holds a count byte first: below 128 it copies that many indices and one more, from 128 it
 * repeats the next index that many times less 126.
 */
private class PackedPicture(
    private val width: Int,
    private val height: Int,
    private val palette: IntArray,
    private val runs: ByteArray,
    private val unpacked: UnpackedPictures,
) : RgbaPixelSource {

    override fun sharedPixels(): ByteArray =
        unpacked.of(this) ?: ByteArray(width * height * 4).also { copyInto(it, 0); unpacked.keep(this, it) }

    override fun copyInto(destination: ByteArray, destinationOffset: Int) {
        var to = destinationOffset
        fun put(index: Int) {
            val color = palette[index]
            destination[to] = color.toByte()
            destination[to + 1] = (color shr 8).toByte()
            destination[to + 2] = (color shr 16).toByte()
            destination[to + 3] = (color shr 24).toByte()
            to += 4
        }
        var at = 0
        while (at < runs.size) {
            val count = runs[at++].toInt() and 0xFF
            if (count < REPEATS) {
                repeat(count + 1) { put(runs[at++].toInt() and 0xFF) }
            } else {
                val index = runs[at++].toInt() and 0xFF
                repeat(count - REPEATS + MIN_REPEAT) { put(index) }
            }
        }
    }
}

/** The pictures of one file that were read last, so one on the screen is not unpacked at every read. */
internal class UnpackedPictures {
    // Replaced whole: two readers that race lose an entry here and nothing else.
    @Volatile
    private var latest: List<Pair<RgbaPixelSource, ByteArray>> = emptyList()

    fun of(picture: RgbaPixelSource): ByteArray? = latest.firstOrNull { it.first === picture }?.second

    fun keep(picture: RgbaPixelSource, pixels: ByteArray) {
        latest = listOf(picture to pixels) + latest.take(KEPT - 1)
    }

    /** The runs of the pictures read last, which a picture that is shown again shares. Used by the reader alone. */
    private val runs = ArrayDeque<ByteArray>()

    /**
     * [read], or the same runs out of an earlier picture. A Blu-ray stream shows an object again for a few
     * dozen bytes, so without this a small file could fill the memory with copies of one picture.
     */
    fun shared(read: ByteArray): ByteArray {
        runs.firstOrNull { it.contentEquals(read) }?.let { return it }
        if (runs.size == SHARED) runs.removeFirst()
        runs.addLast(read)
        return read
    }

    private companion object {
        /** As many as a Blu-ray stream can hold at a time. */
        const val SHARED = 64

        /** A picture has at most a few objects, and two lines can overlap in time. */
        const val KEPT = 4
    }
}

/** Whether a subtitle picture has a size that a screen can have, up to 8K. */
internal fun isPicture(width: Int, height: Int): Boolean =
    width > 0 && height > 0 && width.toLong() * height <= 8_192L * 4_320L

/** A bitmap of [rgba], packed when its colours fit a palette, as every Blu-ray and DVD picture's do. */
internal fun packedBitmap(width: Int, height: Int, rgba: ByteArray, unpacked: UnpackedPictures): RgbaBitmap {
    val count = width * height
    val indices = ByteArray(count)
    val places = HashMap<Int, Int>()
    var palette = IntArray(16)
    var lastColor = 0
    var lastIndex = -1
    for (pixel in 0 until count) {
        val at = pixel * 4
        val color = (rgba[at].toInt() and 0xFF) or ((rgba[at + 1].toInt() and 0xFF) shl 8) or
            ((rgba[at + 2].toInt() and 0xFF) shl 16) or ((rgba[at + 3].toInt() and 0xFF) shl 24)
        if (color != lastColor || lastIndex < 0) {
            lastIndex = places[color] ?: places.size.also { next ->
                if (next > 0xFF) return RgbaBitmap(width, height, rgba)
                places[color] = next
                if (next == palette.size) palette = palette.copyOf(next * 2)
                palette[next] = color
            }
            lastColor = color
        }
        indices[pixel] = lastIndex.toByte()
    }
    return rgbaBitmapFromSource(width, height, PackedPicture(width, height, palette, unpacked.shared(runsOf(indices)), unpacked))
}

private fun runsOf(indices: ByteArray): ByteArray {
    // The longest it can get: one count byte for each 128 single indices.
    val out = ByteArray(indices.size + indices.size / REPEATS + 1)
    var length = 0
    var at = 0
    var singles = 0 // Where the indices not written yet begin.
    fun writeSingles(end: Int) {
        while (singles < end) {
            val count = minOf(REPEATS, end - singles)
            out[length++] = (count - 1).toByte()
            indices.copyInto(out, length, singles, singles + count)
            length += count
            singles += count
        }
    }
    while (at < indices.size) {
        var end = at + 1
        while (end < indices.size && end - at < MAX_REPEAT && indices[end] == indices[at]) end++
        if (end - at >= MIN_REPEAT + 1) {
            writeSingles(at)
            out[length++] = (end - at - MIN_REPEAT + REPEATS).toByte()
            out[length++] = indices[at]
            singles = end
        }
        at = end
    }
    writeSingles(indices.size)
    return out.copyOf(length)
}

private const val REPEATS = 128
private const val MIN_REPEAT = 2
private const val MAX_REPEAT = 255 - REPEATS + MIN_REPEAT
