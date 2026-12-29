package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.hardwareSurface
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess

/** Only the points are read from the shared memory of the CVPixelBuffer. The 4:2:2 and 4:4:4 films take the longer way. */
@OptIn(ExperimentalForeignApi::class, KiteFFmpegLowLevelApi::class, UnsafeNumber::class)
internal actual fun surfacePoints(frame: Frame, width: Int, height: Int, columns: Int, rows: Int): PlanarCopy? {
    val pixels: CVPixelBufferRef = frame.hardwareSurface?.reinterpret() ?: return null
    val format = when (CVPixelBufferGetPixelFormatType(pixels)) {
        kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange -> PlayerPixelFormat.Nv12
        kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr10BiPlanarFullRange -> PlayerPixelFormat.P010le
        else -> return null
    }
    val sampleBytes = if (format == PlayerPixelFormat.P010le) 2 else 1
    val chromaColumns = (columns + 1) / 2
    val chromaRows = (rows + 1) / 2
    val out = ByteArray((columns * rows + chromaColumns * chromaRows * 2) * sampleBytes)
    if (CVPixelBufferLockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return null
    try {
        var at = 0
        for (plane in 0..1) {
            val base = CVPixelBufferGetBaseAddressOfPlane(pixels, plane.convert())?.reinterpret<ByteVar>() ?: return null
            val stride = CVPixelBufferGetBytesPerRowOfPlane(pixels, plane.convert()).convert<Long>()
            val across = if (plane == 0) columns else chromaColumns
            val down = if (plane == 0) rows else chromaRows
            val wide = if (plane == 0) width else (width + 1) / 2
            val high = if (plane == 0) height else (height + 1) / 2
            val pointBytes = if (plane == 0) sampleBytes else sampleBytes * 2
            for (row in 0 until down) {
                val line = pointAt(row, down, high) * stride
                for (column in 0 until across) {
                    val from = line + pointAt(column, across, wide).toLong() * pointBytes
                    for (byte in 0 until pointBytes) out[at++] = base[from + byte]
                }
            }
        }
    } finally {
        val _ = CVPixelBufferUnlockBaseAddress(pixels, kCVPixelBufferLock_ReadOnly)
    }
    return PlanarCopy(format, out)
}
