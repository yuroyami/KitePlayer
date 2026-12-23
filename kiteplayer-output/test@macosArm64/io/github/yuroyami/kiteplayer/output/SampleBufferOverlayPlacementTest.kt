@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.runBlocking
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import kotlin.test.assertNotNull

/**
 * The placement contract on the sample buffer renderer (#1451).
 *
 * This renderer burns the subtitles into the picture that it gives the layer, so its output is that
 * picture. It reports no size, and the contract lays the overlay out for the picture, upright, the
 * way the engine does. The burning needs a Metal device, so this runs on the macOS host only.
 */
class SampleBufferOverlayPlacementTest : OverlayPlacementContractTest() {

    override fun reportedOutput(scene: Scene): VideoSize? {
        val renderer = SampleBufferVideoRenderer(resolve = { null }, sink = RecordingSampleSink())
        return try {
            renderer.outputSize
        } finally {
            renderer.close()
        }
    }

    override fun compose(scene: Scene, overlay: SubtitleOverlay): Composite = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(
            resolve = { blueNv12(scene.picture.width, scene.picture.height) },
            sink = sink,
        )
        try {
            renderer.setScaleMode(scene.scale)
            renderer.setTransform(scene.transform)
            renderer.setOverlay(overlay)
            check(renderer.present(PlacementFrame(scene.picture, scene.rotationDegrees), targetNanos = 0L)) {
                "the renderer refused the frame"
            }
            renderer.awaitIdle()
            readBack(imageOf(sink.samples.last()), overlay.images.size)
        } finally {
            renderer.close()
            sink.release()
        }
    }

    /** NV12 in the picture colour, limited range BT.709. */
    private fun blueNv12(width: Int, height: Int) = MetalPicture.SoftwarePlanes(
        width = width,
        height = height,
        format = PlayerPixelFormat.Nv12,
        planes = listOf(
            MetalPicture.SoftwarePlanes.Plane(ByteArray(width * height) { 32 }, width, height),
            MetalPicture.SoftwarePlanes.Plane(
                ByteArray(width * height / 2) { at -> if (at % 2 == 0) 240.toByte() else 118.toByte() },
                width,
                height / 2,
            ),
        ),
    )

    /** Where each marker sits in the BGRA buffer that the layer got, row zero at the top. */
    private fun readBack(buffer: CVPixelBufferRef, markers: Int): Composite {
        val width = CVPixelBufferGetWidth(buffer).toInt()
        val height = CVPixelBufferGetHeight(buffer).toInt()
        CVPixelBufferLockBaseAddress(buffer, 0uL)
        try {
            val base = assertNotNull(CVPixelBufferGetBaseAddress(buffer)).reinterpret<ByteVar>()
            val stride = CVPixelBufferGetBytesPerRow(buffer).toLong()
            val boxes = findMarkers(width, height, markers) { x, y ->
                val at = y * stride + x * 4
                ((base[at + 2].toInt() and 0xFF) shl 16) or ((base[at + 1].toInt() and 0xFF) shl 8) or (base[at].toInt() and 0xFF)
            }
            return Composite(width, height, boxes)
        } finally {
            CVPixelBufferUnlockBaseAddress(buffer, 0uL)
        }
    }

    private class PlacementFrame(picture: VideoSize, override val rotationDegrees: Int) : VideoFrame {
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val size: VideoSize = picture
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Nv12
        override val colorSpace: ColorSpaceInfo = limited709
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation.Initial
        override fun close() = Unit
    }
}
