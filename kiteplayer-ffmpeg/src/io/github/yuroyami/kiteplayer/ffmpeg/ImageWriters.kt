package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.CodecId
import io.github.yuroyami.kiteffmpeg.ColorInfo
import io.github.yuroyami.kiteffmpeg.ColorMatrix as KiteColorMatrix
import io.github.yuroyami.kiteffmpeg.FilterGraph
import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap

/** A complete image file and the size its picture has. */
internal class EncodedImage(val width: Int, val height: Int, val bytes: ByteArray)

/** How the pixels of a stored picture become the picture a renderer shows. See [shownGeometry]. */
internal class ShownAs(val crop: PictureCrop?, val rotationDegrees: Int, val mirrored: Boolean, val maxWidth: Int? = null)

/** Writes decoded pictures as image files, one after the other. */
internal interface ImageWriter : AutoCloseable {
    /** Writes [picture], a software frame, and closes it whatever happens. */
    suspend fun write(picture: Frame, shown: ShownAs): EncodedImage
}

/**
 * The image encoders of the browser, for the web build of FFmpeg, which has neither an encoder nor
 * a filter graph (#1235).
 */
internal interface BrowserImages {
    fun writer(format: SnapshotFormat): ImageWriter

    /** Encodes tightly packed [rgba] of [width] by [height] pixels, as a renderer shows it. */
    suspend fun encode(
        rgba: ByteArray,
        width: Int,
        height: Int,
        pixelAspectNumerator: Int,
        pixelAspectDenominator: Int,
        shown: ShownAs,
        format: SnapshotFormat,
    ): ByteArray
}

/** Null everywhere but in the browser, where FFmpeg's own encoders are missing. */
internal expect val browserImages: BrowserImages?

/**
 * Writes images with FFmpeg: a filter graph for the shape, the player's own conversion for the colours, then the encoder.
 * The graph makes the picture small first, so a 4K HDR picture is brought down to standard range at the size of the image.
 */
internal class FFmpegImageWriter(private val format: SnapshotFormat, private val frameRate: Rational) : ImageWriter {
    private var graph: FilterGraph? = null
    private var graphFor: Any? = null

    override suspend fun write(picture: Frame, shown: ShownAs): EncodedImage {
        val info = picture.info
        val color = info.color.withKnownNames(info.width, info.height)
        // The picture is ours until the graph takes it, so a geometry or a build that throws in
        // between closes it: a 4K 10-bit picture is 25 MB (#717).
        var ours = picture
        val current = try {
            val shape = shownGeometry(
                info.width, info.height, info.sampleAspectRatio.num, info.sampleAspectRatio.den,
                shown.crop, shown.rotationDegrees, shown.mirrored, shown.maxWidth,
            ).filter
            // The shape can leave a layout with other chroma, such as a turned 4:2:2, so the last step names one again.
            val converted = convertedLayoutFor(info.pixelFormat.name)
            val layout = converted ?: info.pixelFormat.name.replace("yuvj", "yuv")
            if (shape == null && converted == null) {
                null
            } else {
                // FFmpeg's filters refuse a frame that says ICtCp or constant luminance. No step here needs the
                // matrix, because each YUV layout goes to another YUV layout.
                val named = color.matrix !in REFUSED_MATRICES
                if (!named) ours = picture.use { Frame.ofVideo(it.copyPlanesToByteArray(), info.width, info.height, info.pixelFormat) }
                graphFor(ours, listOfNotNull(shape, "format=$layout").joinToString(","), if (named) color else ColorInfo())
            }
        } catch (failure: Throwable) {
            ours.close()
            throw failure
        }
        if (current == null) return ours.use { encoded(it, color) }
        var image: EncodedImage? = null
        val take: (Frame) -> Unit = { out -> if (image == null) image = encoded(out, color) }
        // The graph closes the frame it is fed. These filters answer at once; should a build ever
        // hold the frame back, the flush below gets it out and the graph is built again for the
        // next picture, since a flushed input takes no more.
        current.feedInput(0, ours, take)
        if (image == null) {
            current.flushInput(0, take)
            close()
        }
        return image ?: error("the filters produced no picture to encode")
    }

    /** [picture], in a layout that the player models, as an image of the colours that a renderer shows for [color]. */
    private fun encoded(picture: Frame, color: ColorInfo): EncodedImage {
        val info = picture.info
        val layout = info.pixelFormat.toPlayerFormat()
        val bytes = if (layout == PlayerPixelFormat.Opaque) {
            picture.encodeImage(if (format == SnapshotFormat.Png) CodecId.Png else CodecId.Mjpeg)
        } else {
            val rgba = tightlyPackedToRgba(
                picture.copyPlanesToByteArray(), info.width, info.height, layout, color.toPlayerColorSpace(info.pixelFormat),
            )
            RgbaBitmap(info.width, info.height, rgba).encodeWithFFmpeg(format)
        }
        return EncodedImage(info.width, info.height, bytes)
    }

    /** The graph for [picture], built again when the geometry or the colour differs from the last one's. */
    private fun graphFor(picture: Frame, filter: String, color: ColorInfo): FilterGraph {
        val info = picture.info
        val key = listOf(filter, info.width, info.height, info.pixelFormat, color.matrix, color.fullRange)
        graph?.takeIf { graphFor == key }?.let { return it }
        close()
        return FilterGraph.buildVideo(
            description = filter,
            width = info.width,
            height = info.height,
            pixelFormat = info.pixelFormat,
            timeBase = info.timeBase,
            frameRate = frameRate,
            sampleAspectRatio = info.sampleAspectRatio,
            inputColor = color,
        ).also {
            graph = it
            graphFor = key
        }
    }

    override fun close() {
        graph?.close()
        graph = null
        graphFor = null
    }

    private companion object {
        val REFUSED_MATRICES = setOf(KiteColorMatrix.ICtCp, KiteColorMatrix.Bt2020Cl)
    }
}
