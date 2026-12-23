@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.mobile

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.UploadPlanePool
import io.github.yuroyami.kiteplayer.ffmpeg.corePixelBufferOrNull
import io.github.yuroyami.kiteplayer.ffmpeg.uploadPlanesOrNull
import io.github.yuroyami.kiteplayer.output.MetalPicture
import io.github.yuroyami.kiteplayer.output.MetalPictureResolver

/**
 * What `MetalVideoRenderer` and `SampleBufferVideoRenderer` need to draw the frames of the FFmpeg
 * backend. A VideoToolbox frame is drawn with no copy, and a software frame with one copy for each
 * plane, into arrays that the renderer hands back. A frame of another backend answers null.
 *
 * Make one for each renderer.
 *
 * ```kotlin
 * player.attachRenderer(MetalVideoRenderer(layer, kiteFFmpegPictureResolver()))
 * ```
 */
public fun kiteFFmpegPictureResolver(): MetalPictureResolver {
    // The renderer hands each picture's arrays back once it stops reading them (#840).
    val pool = UploadPlanePool()
    return MetalPictureResolver { frame ->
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
}
