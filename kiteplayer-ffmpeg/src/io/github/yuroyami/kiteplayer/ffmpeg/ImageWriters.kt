package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.CodecId
import io.github.yuroyami.kiteffmpeg.FilterGraph
import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteplayer.PictureCrop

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

/** Writes images with FFmpeg: a filter graph for the shape, then its encoder. */
internal class FFmpegImageWriter(private val format: SnapshotFormat, private val frameRate: Rational) : ImageWriter {
    private val codec = if (format == SnapshotFormat.Png) CodecId.Png else CodecId.Mjpeg
    private var graph: FilterGraph? = null
    private var graphFor: Any? = null

    override suspend fun write(picture: Frame, shown: ShownAs): EncodedImage {
        val info = picture.info
        // The picture is ours until the graph takes it, so a geometry or a build that throws in
        // between closes it: a 4K 10-bit picture is 25 MB (#717).
        val current = try {
            val shape = shownGeometry(
                info.width, info.height, info.sampleAspectRatio.num, info.sampleAspectRatio.den,
                shown.crop, shown.rotationDegrees, shown.mirrored, shown.maxWidth,
            ).filter
            // A PNG would keep the alpha plane of a transparent WebM, which no renderer shows.
            val opaque = info.pixelFormat.name.takeIf { it.startsWith("yuva") }?.let(::convertedLayoutFor)?.let { "format=$it" }
            val filter = listOfNotNull(opaque, shape).joinToString(",").ifEmpty { null }
            if (filter == null) null else graphFor(picture, filter)
        } catch (failure: Throwable) {
            picture.close()
            throw failure
        }
        if (current == null) return picture.use { EncodedImage(info.width, info.height, it.encodeImage(codec)) }
        var image: EncodedImage? = null
        val take: (Frame) -> Unit = { out ->
            if (image == null) image = EncodedImage(out.info.width, out.info.height, out.encodeImage(codec))
        }
        // The graph closes the frame it is fed. These filters answer at once; should a build ever
        // hold the frame back, the flush below gets it out and the graph is built again for the
        // next picture, since a flushed input takes no more.
        current.feedInput(0, picture, take)
        if (image == null) {
            current.flushInput(0, take)
            close()
        }
        return image ?: error("the filters produced no picture to encode")
    }

    /** The graph for [picture], built again when the geometry differs from the last one's. */
    private fun graphFor(picture: Frame, filter: String): FilterGraph {
        val info = picture.info
        val key = listOf(filter, info.width, info.height, info.pixelFormat)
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
}
