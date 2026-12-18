package io.github.yuroyami.kiteplayer.swift

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.UploadPlanePool
import io.github.yuroyami.kiteplayer.ffmpeg.corePixelBufferOrNull
import io.github.yuroyami.kiteplayer.ffmpeg.uploadPlanesOrNull
import io.github.yuroyami.kiteplayer.output.MetalPicture
import io.github.yuroyami.kiteplayer.output.MetalPictureResolver
import io.github.yuroyami.kiteplayer.output.SampleBufferVideoRenderer
import platform.AVFoundation.AVSampleBufferDisplayLayer

/** Shows a player's picture in a layer until [close], for the Swift package's Mac view (#393). */
public class KiteLayerVideo internal constructor(
    private val player: KitePlayer,
    private val renderer: SampleBufferVideoRenderer,
) : AutoCloseable {
    override fun close() {
        player.detachRenderer(renderer)
    }
}

/**
 * Attaches a renderer that draws [player]'s picture into [layer]. A VideoToolbox frame reaches the
 * layer with no copy, and a software frame with one copy for each plane.
 */
public fun KiteSwift.attachLayer(player: KitePlayer, layer: AVSampleBufferDisplayLayer): KiteLayerVideo {
    val pool = UploadPlanePool()
    val resolver = MetalPictureResolver { frame ->
        val decoded = frame as? KiteFFmpegVideoFrame ?: return@MetalPictureResolver null
        decoded.corePixelBufferOrNull()?.let { MetalPicture.CorePixelBuffer(it) }
            ?: decoded.uploadPlanesOrNull(pool)?.let { planes ->
                MetalPicture.SoftwarePlanes(
                    width = planes.width,
                    height = planes.height,
                    format = planes.format,
                    planes = planes.planes.map { MetalPicture.SoftwarePlanes.Plane(it.bytes, it.bytesPerRow, it.rows) },
                    onRelease = { pool.recycle(planes) },
                )
            }
    }
    val renderer = SampleBufferVideoRenderer(layer, resolver)
    player.attachRenderer(renderer)
    return KiteLayerVideo(player, renderer)
}
