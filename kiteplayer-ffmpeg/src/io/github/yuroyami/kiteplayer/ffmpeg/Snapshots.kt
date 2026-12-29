package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.CodecId
import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.PixelFormat
import io.github.yuroyami.kiteplayer.CapturedFrame
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.coroutines.withContext

/**
 * The standalone image formats a snapshot can take. FFmpeg encodes both everywhere but on the web,
 * where the browser does (#1235).
 */
public enum class SnapshotFormat { Png, Jpeg }

/**
 * Encodes a frame with readable planes as a standalone image: a `CapturedFrame` from
 * `KitePlayer.captureFrame`, or any software frame a backend produced.
 *
 * The image is the picture as a renderer shows it (#608): the frame's crop comes off, its pixels
 * become square by its pixel aspect, and its mirror and turn apply, so a portrait phone recording
 * saves upright and an anamorphic picture keeps its proportions. Its colours are those on the screen, and HDR is
 * brought down to standard range. The subtitles that a
 * `CapturedFrame` took with it are drawn on top (#1229), unless [subtitles] is false. One from
 * `KitePlayer.captureView` is drawn as that view, at its size (#1658).
 * Runs the pixel conversion FFmpeg needs on the calling thread and leaves this frame untouched.
 * A hardware frame that is read through a downloaded copy, such as a VideoToolbox frame, encodes
 * that copy.
 *
 * Not on the web, where only the browser encodes an image and it answers later: call [encodeImage]
 * there.
 *
 * @throws UnsupportedOperationException for a frame whose pixel format has no FFmpeg name, and on
 *         the web
 * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the encoder refuses the frame
 */
public fun SoftwareReadableFrame.encode(format: SnapshotFormat = SnapshotFormat.Jpeg, subtitles: Boolean = true): ByteArray =
    encodeWith(format, overlayToDraw(subtitles))

/** [encode] from before its subtitles parameter, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun SoftwareReadableFrame.encode(format: SnapshotFormat = SnapshotFormat.Jpeg): ByteArray = encode(format, subtitles = true)

private fun SoftwareReadableFrame.overlayToDraw(subtitles: Boolean): SubtitleOverlay? =
    (this as? CapturedFrame)?.overlay?.takeIf { subtitles && it.images.isNotEmpty() }

/** [encode] with [overlay] drawn on the picture. */
internal fun SoftwareReadableFrame.encodeWith(format: SnapshotFormat, overlay: SubtitleOverlay?): ByteArray {
    if (browserImages != null) {
        throw UnsupportedOperationException("encode cannot wait for the browser's image encoder; call encodeImage, which suspends")
    }
    return shownRgba(overlay).encodeWithFFmpeg(format)
}

/** This opaque picture as an image file. FFmpeg gets it in RGB, so it has no matrix, range or HDR to guess (#1142, #1197). */
internal fun RgbaBitmap.encodeWithFFmpeg(format: SnapshotFormat): ByteArray {
    val rgb = ByteArray(width * height * RGB_PIXEL)
    var to = 0
    for (from in 0 until width * height * RGBA_BYTES step RGBA_BYTES) {
        rgb[to++] = pixels[from]
        rgb[to++] = pixels[from + 1]
        rgb[to++] = pixels[from + 2]
    }
    val codec = if (format == SnapshotFormat.Png) CodecId.Png else CodecId.Mjpeg
    return Frame.ofVideo(rgb, width, height, PixelFormat("rgb24")).use { it.encodeImage(codec) }
}

private const val RGBA_BYTES = 4
private const val RGB_PIXEL = 3

/**
 * [encode] on every platform, the web included (#1235): the same picture, encoded off the caller's
 * thread. On the web the browser encodes it through an `OffscreenCanvas`, in a page or a worker.
 *
 * @throws UnsupportedOperationException for a frame whose pixel format has no FFmpeg name, and
 *         outside a browser on the web
 * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the encoder refuses the frame
 */
@Throws(Exception::class)
public suspend fun SoftwareReadableFrame.encodeImage(
    format: SnapshotFormat = SnapshotFormat.Jpeg,
    subtitles: Boolean = true,
): ByteArray =
    withContext(blockingWork) {
        val browser = browserImages ?: return@withContext encode(format, subtitles)
        if (planeFormat == PlayerPixelFormat.Opaque) {
            throw UnsupportedOperationException("a $planeFormat frame has no pixels an image encoder can take")
        }
        val overlay = overlayToDraw(subtitles)
        if (overlay != null || (this@encodeImage as? CapturedFrame)?.view != null) {
            val picture = shownRgba(overlay)
            return@withContext browser.encode(
                rgba = picture.pixels,
                width = picture.width,
                height = picture.height,
                pixelAspectNumerator = 1,
                pixelAspectDenominator = 1,
                shown = ShownAs(null, 0, false),
                format = format,
            )
        }
        browser.encode(
            rgba = tightlyPackedToRgba(tightlyPackedPlanes(), size.width, size.height, planeFormat, colorSpace),
            width = size.width,
            height = size.height,
            pixelAspectNumerator = size.pixelAspectNumerator,
            pixelAspectDenominator = size.pixelAspectDenominator,
            shown = ShownAs(crop, rotationDegrees, mirrored),
            format = format,
        )
    }

/** The FFmpeg name of a readable format, or null for the opaque one. */
internal fun PlayerPixelFormat.ffmpegName(): String? = when (this) {
    PlayerPixelFormat.Yuv420p -> "yuv420p"
    PlayerPixelFormat.Yuv422p -> "yuv422p"
    PlayerPixelFormat.Yuv444p -> "yuv444p"
    PlayerPixelFormat.Yuv420p10le -> "yuv420p10le"
    PlayerPixelFormat.Yuv422p10le -> "yuv422p10le"
    PlayerPixelFormat.Nv12 -> "nv12"
    PlayerPixelFormat.P010le -> "p010le"
    PlayerPixelFormat.Rgba -> "rgba"
    PlayerPixelFormat.Bgra -> "bgra"
    PlayerPixelFormat.Rgb24 -> "rgb24"
    PlayerPixelFormat.Opaque -> null
}

/** The bytes one row of [plane] holds for a picture [width] wide, without stride padding. */
internal fun PlayerPixelFormat.rowBytes(plane: Int, width: Int): Int {
    val chroma = (width + 1) / 2
    return when (this) {
        PlayerPixelFormat.Yuv420p, PlayerPixelFormat.Yuv422p -> if (plane == 0) width else chroma
        PlayerPixelFormat.Yuv444p -> width
        PlayerPixelFormat.Yuv420p10le, PlayerPixelFormat.Yuv422p10le -> (if (plane == 0) width else chroma) * 2
        PlayerPixelFormat.Nv12 -> if (plane == 0) width else chroma * 2
        PlayerPixelFormat.P010le -> (if (plane == 0) width else chroma * 2) * 2
        PlayerPixelFormat.Rgba, PlayerPixelFormat.Bgra -> width * 4
        PlayerPixelFormat.Rgb24 -> width * 3
        PlayerPixelFormat.Opaque -> throw UnsupportedOperationException("an opaque frame has no rows")
    }
}

/**
 * Every plane in order with its stride padding removed, which is the layout [Frame.ofVideo]
 * documents: tightly packed planes, Y then U then V, or interleaved for packed formats.
 */
internal fun SoftwareReadableFrame.tightlyPackedPlanes(): ByteArray {
    val width = size.width
    val rows = IntArray(planeCount) { rowBytes(it) }
    val total = (0 until planeCount).sumOf { rows[it].toLong() * planeHeight(it) }
    require(total <= Int.MAX_VALUE) { "a ${size.width}x${size.height} $planeFormat frame does not fit one array" }
    val packed = ByteArray(total.toInt())
    var at = 0
    for (plane in 0 until planeCount) {
        val stride = planeStride(plane)
        val height = planeHeight(plane)
        val rowBytes = rows[plane]
        require(rowBytes <= stride) { "plane $plane of a $planeFormat frame $width wide claims a stride of $stride" }
        val raw = ByteArray(stride * height).also { copyPlane(plane, it, 0) }
        for (row in 0 until height) {
            raw.copyInto(packed, destinationOffset = at, startIndex = row * stride, endIndex = row * stride + rowBytes)
            at += rowBytes
        }
    }
    return packed
}

private fun SoftwareReadableFrame.rowBytes(plane: Int): Int = planeFormat.rowBytes(plane, size.width)
