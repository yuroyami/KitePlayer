@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.WebRgbaConverter
import kotlinx.coroutines.await
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise

internal actual val browserImages: BrowserImages? get() = CanvasImages

/** Draws the picture on an `OffscreenCanvas`, which a worker has too, and lets the browser encode it (#1235). */
private object CanvasImages : BrowserImages {

    override fun writer(format: SnapshotFormat): ImageWriter = CanvasImageWriter(format)

    override suspend fun encode(
        rgba: ByteArray,
        width: Int,
        height: Int,
        pixelAspectNumerator: Int,
        pixelAspectDenominator: Int,
        shown: ShownAs,
        format: SnapshotFormat,
    ): ByteArray {
        val pixels = newPixels(rgba.size)
        // Each byte as one character, a part at a time, so no string holds a whole picture.
        for (from in rgba.indices step PART_BYTES) {
            val part = CharArray(minOf(PART_BYTES, rgba.size - from)) { (rgba[from + it].toInt() and 0xFF).toChar() }
            writePixels(pixels, from, part.concatToString())
        }
        return draw(pixels, width, height, pixelAspectNumerator, pixelAspectDenominator, shown, format).bytes
    }

    suspend fun draw(
        pixels: JsAny,
        width: Int,
        height: Int,
        pixelAspectNumerator: Int,
        pixelAspectDenominator: Int,
        shown: ShownAs,
        format: SnapshotFormat,
    ): EncodedImage {
        if (!hasOffscreenCanvas()) {
            throw UnsupportedOperationException("an image needs OffscreenCanvas, which this browser or Node does not have")
        }
        val geometry = shownGeometry(
            width, height, pixelAspectNumerator, pixelAspectDenominator,
            shown.crop, shown.rotationDegrees, shown.mirrored, shown.maxWidth,
        )
        val crop = shown.crop?.takeIf { it.fits(width, height) }
        val left = crop?.left ?: 0
        val top = crop?.top ?: 0
        val file = canvasImage(
            pixels, width, height,
            left, top, width - left - (crop?.right ?: 0), height - top - (crop?.bottom ?: 0),
            geometry.width, geometry.height,
            ((shown.rotationDegrees % 360) + 360) % 360, shown.mirrored,
            if (format == SnapshotFormat.Png) "image/png" else "image/jpeg",
        ).await<JsAny>()
        val bytes = ByteArray(fileLength(file))
        for (from in bytes.indices step PART_BYTES) {
            val part = filePart(file, from, minOf(PART_BYTES, bytes.size - from)).toString()
            for (i in part.indices) bytes[from + i] = part[i].code.toByte()
        }
        return EncodedImage(geometry.width, geometry.height, bytes)
    }

    private const val PART_BYTES = 1 shl 20
}

private class CanvasImageWriter(private val format: SnapshotFormat) : ImageWriter {
    private val converter = WebRgbaConverter()

    override suspend fun write(picture: Frame, shown: ShownAs): EncodedImage {
        val info = picture.info
        val pixels = picture.use {
            require(info.width > 0 && info.height > 0) { "the picture has no size" }
            newPixels(info.width * info.height * 4).also { into ->
                check(converter.copyInto(picture, into)) { "the codec module cannot convert a ${info.pixelFormat.name} picture" }
                dropAlpha(info, into)
            }
        }
        if (info.color.withKnownNames(info.width, info.height).toPlayerColorSpace(info.pixelFormat).isWideStandardRange) {
            wideToStandard(makeGamutTables(), pixels, info.width * info.height * 4)
        }
        return CanvasImages.draw(
            pixels, info.width, info.height, info.sampleAspectRatio.num, info.sampleAspectRatio.den, shown, format,
        )
    }

    override fun close() = converter.close()
}

@JsFun("() => typeof OffscreenCanvas === 'function' && typeof OffscreenCanvas.prototype.convertToBlob === 'function'")
private external fun hasOffscreenCanvas(): Boolean

@JsFun("(length) => new Uint8ClampedArray(length)")
private external fun newPixels(length: Int): JsAny

@JsFun("(pixels, from, latin1) => { for (let i = 0; i < latin1.length; i++) pixels[from + i] = latin1.charCodeAt(i); }")
private external fun writePixels(pixels: JsAny, from: Int, latin1: String)

@JsFun("(file) => file.length")
private external fun fileLength(file: JsAny): Int

@JsFun(
    """(file, from, count) => {
      let text = '';
      for (let at = from; at < from + count; at += 8192) {
        text += String.fromCharCode.apply(null, file.subarray(at, Math.min(at + 8192, from + count)));
      }
      return text;
    }""",
)
private external fun filePart(file: JsAny, from: Int, count: Int): JsString

/**
 * The part of the picture at [left], [top], drawn to fill [outWidth] by [outHeight]: mirrored
 * first and then turned clockwise, the order of [shownGeometry]. A JPEG has no alpha, so it gets
 * a black ground.
 */
@JsFun(
    """(pixels, width, height, left, top, partWidth, partHeight, outWidth, outHeight, turn, mirrored, type) => {
      const stored = new OffscreenCanvas(width, height);
      const from = stored.getContext('2d');
      const out = new OffscreenCanvas(outWidth, outHeight);
      const to = out.getContext('2d');
      if (!from || !to) return Promise.reject(new Error('the browser gave no 2D canvas'));
      from.putImageData(new ImageData(pixels, width, height), 0, 0);
      if (type === 'image/jpeg') { to.fillStyle = '#000'; to.fillRect(0, 0, outWidth, outHeight); }
      to.imageSmoothingQuality = 'high';
      to.translate(outWidth / 2, outHeight / 2);
      to.rotate(turn * Math.PI / 180);
      if (mirrored) to.scale(-1, 1);
      const across = turn % 180 === 0 ? outWidth : outHeight, down = turn % 180 === 0 ? outHeight : outWidth;
      to.drawImage(stored, left, top, partWidth, partHeight, -across / 2, -down / 2, across, down);
      return out.convertToBlob({ type: type }).then((blob) => blob.arrayBuffer()).then((buffer) => new Uint8Array(buffer));
    }""",
)
private external fun canvasImage(
    pixels: JsAny,
    width: Int,
    height: Int,
    left: Int,
    top: Int,
    partWidth: Int,
    partHeight: Int,
    outWidth: Int,
    outHeight: Int,
    turn: Int,
    mirrored: Boolean,
    type: String,
): Promise<JsAny>
