package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.ColorMatrix
import io.github.yuroyami.kiteffmpeg.FilterGraph
import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Takes small copies of decoded pictures, for `KitePlayer.pictureColors` (#1668). One for each decoder.
 *
 * FFmpeg's own scaler picks the points, because it reads only the rows it needs: 0.1 ms for a 1080p or a 4K picture on a
 * desktop processor, where a copy of all planes takes 0.7 ms and 8 ms. The colours are then the player's own conversion.
 */
internal class PictureSampler : AutoCloseable {
    private val lock = SynchronizedObject()

    /** The newest last. The colours read one size of copy and the search for black bars two others (#1649). */
    private val graphs = LinkedHashMap<Any, FilterGraph>()
    private var closed = false

    /** [columns] by [rows] points of [picture] in RGBA, or null where there is no scaler or it cannot take the picture. */
    fun sample(picture: Frame, columns: Int, rows: Int): ByteArray? {
        // The web build of FFmpeg has no filters, and its renderers read the picture themselves.
        if (browserImages != null) return null
        return synchronized(lock) {
            if (closed) return@synchronized null
            try {
                read(picture, columns, rows)
            } catch (_: io.github.yuroyami.kiteffmpeg.FFmpegException) {
                drop()
                null
            }
        }
    }

    private fun read(picture: Frame, columns: Int, rows: Int): ByteArray? {
        val info = picture.info
        val color = info.color.withKnownNames(info.width, info.height)
        // The scaler refuses these two, and only few films have them.
        if (color.matrix == ColorMatrix.ICtCp || color.matrix == ColorMatrix.Bt2020Cl) return null
        val layout = convertedLayoutFor(info.pixelFormat.name) ?: info.pixelFormat.name.replace("yuvj", "yuv")
        val key = listOf(columns, rows, info.width, info.height, info.pixelFormat, color.matrix, color.fullRange)
        val current = graphs.remove(key) ?: run {
            if (graphs.size >= MOST_GRAPHS) graphs.remove(graphs.keys.first())?.close()
            FilterGraph.buildVideo(
                description = "scale=$columns:$rows:flags=neighbor,format=$layout",
                width = info.width,
                height = info.height,
                pixelFormat = info.pixelFormat,
                timeBase = info.timeBase,
                frameRate = Rational(25, 1),
                sampleAspectRatio = info.sampleAspectRatio,
                inputColor = color,
            )
        }
        graphs[key] = current
        var rgba: ByteArray? = null
        current.feedInput(0, picture.copy()) { small -> if (rgba == null) rgba = converted(small) ?: rgbaOf(small, color) }
        return rgba
    }

    /** The small copy of a Dolby Vision picture that is left to the renderer, composed here, or null for any other. */
    private fun converted(small: Frame): ByteArray? =
        small.composeDolbyVision()?.use { rgbaOf(it, it.info.color.withKnownNames(it.info.width, it.info.height)) }

    private fun rgbaOf(small: Frame, color: io.github.yuroyami.kiteffmpeg.ColorInfo): ByteArray? {
        val info = small.info
        val layout = info.pixelFormat.toPlayerFormat()
        if (layout == PlayerPixelFormat.Opaque) return null
        return tightlyPackedToRgba(small.copyPlanesToByteArray(), info.width, info.height, layout, color.toPlayerColorSpace(info.pixelFormat))
    }

    private fun drop() {
        graphs.values.forEach { it.close() }
        graphs.clear()
    }

    override fun close() = synchronized(lock) {
        closed = true
        drop()
    }

    private companion object {
        const val MOST_GRAPHS: Int = 3
    }
}
