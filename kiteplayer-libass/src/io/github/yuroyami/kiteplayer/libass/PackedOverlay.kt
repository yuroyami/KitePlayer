package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.CoverageMask
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap

/**
 * Reads the one buffer `kite_ass_render` answers back into overlay images.
 *
 * Layout, every field a little-endian int32 (the driver writes native order, and every target this
 * module ships for is little-endian: arm64, x86-64 and wasm32):
 *
 *   int32 regionCount
 *   regionCount x { int32 x, y, w, h, pixelByteCount }
 *   the blobs back to back: red, green, blue, opacity, then w * h bytes of coverage
 *
 * A negative pixelByteCount means that region number -(count + 1) of the picture before has the same
 * pixels, and no blob follows. That region's bitmap, out of [previous], is used again, so a renderer
 * can tell by the bitmap that it holds this picture already (#1378).
 *
 * A byte count of w * h * 4 means premultiplied RGBA with no colour in front. The driver gives one such
 * region for a picture whose regions together would take too much memory.
 *
 * An ASS image has one colour, so it crosses as coverage, a quarter of its size in RGBA (#1378).
 *
 * The coverage is COPIED out of the packed buffer into one array per region, because
 * [CoverageMask] shares its array with every renderer that draws it, and the packed buffer is reused
 * by the next render.
 */
internal fun unpackOverlay(packed: ByteArray, previous: List<OverlayImage> = emptyList()): List<OverlayImage> {
    if (packed.size < 4) return emptyList()
    val count = packed.int32At(0)
    if (count <= 0) return emptyList()
    val headerBytes = 4 + count * 20
    require(packed.size >= headerBytes) { "packed overlay names $count regions but carries ${packed.size} bytes" }
    val images = ArrayList<OverlayImage>(count)
    var pixelAt = headerBytes
    for (index in 0 until count) {
        val header = 4 + index * 20
        val x = packed.int32At(header)
        val y = packed.int32At(header + 4)
        val width = packed.int32At(header + 8)
        val height = packed.int32At(header + 12)
        val byteCount = packed.int32At(header + 16)
        if (byteCount < 0) {
            images += OverlayImage(x = x, y = y, bitmap = keptBitmap(previous, byteCount, width, height))
            continue
        }
        val blended = byteCount == width * height * 4
        require((blended || byteCount == width * height + COLOR_BYTES) && pixelAt + byteCount <= packed.size) {
            "packed region $index is ${width}x$height with $byteCount bytes at $pixelAt of ${packed.size}"
        }
        if (blended) {
            images += OverlayImage(x = x, y = y, bitmap = RgbaBitmap(width, height, packed.copyOfRange(pixelAt, pixelAt + byteCount)))
            pixelAt += byteCount
            continue
        }
        val color = coverageColor(packed[pixelAt], packed[pixelAt + 1], packed[pixelAt + 2], packed[pixelAt + 3])
        val coverage = packed.copyOfRange(pixelAt + COLOR_BYTES, pixelAt + byteCount)
        pixelAt += byteCount
        images += OverlayImage(x = x, y = y, bitmap = RgbaBitmap(width, height, CoverageMask(coverage, color)))
    }
    return images
}

/**
 * The images of what `kite_ass_render` answered: null for an unchanged picture, and a failure for
 * an empty buffer, which means libass could not build it.
 */
internal fun imagesOf(packed: ByteArray?, previous: List<OverlayImage>): List<OverlayImage>? {
    if (packed == null) return null
    check(packed.isNotEmpty()) { "libass could not build the frame's packed buffer" }
    return unpackOverlay(packed, previous)
}

/** The bitmap a negative byte count names in the [previous] picture. */
internal fun keptBitmap(previous: List<OverlayImage>, byteCount: Int, width: Int, height: Int): RgbaBitmap {
    val bitmap = previous.getOrNull(-(byteCount + 1))?.bitmap
    require(bitmap != null && bitmap.width == width && bitmap.height == height) {
        "packed region points at region ${-(byteCount + 1)} of ${previous.size}, which is not ${width}x$height"
    }
    return bitmap
}

/** The bytes of colour in front of a region's coverage. */
internal const val COLOR_BYTES = 4

/** The colour in front of a region's coverage, as [CoverageMask.color] wants it. */
internal fun coverageColor(red: Byte, green: Byte, blue: Byte, opacity: Byte): Int =
    ((opacity.toInt() and 0xFF) shl 24) or
        ((red.toInt() and 0xFF) shl 16) or
        ((green.toInt() and 0xFF) shl 8) or
        (blue.toInt() and 0xFF)

private fun ByteArray.int32At(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)
