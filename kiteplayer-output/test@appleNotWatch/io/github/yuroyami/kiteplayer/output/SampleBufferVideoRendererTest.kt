@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.HdrPolicy
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.get
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVQueuedSampleBufferRenderingStatusFailed
import platform.AVFoundation.AVSampleBufferDisplayLayer
import platform.AVFoundation.error
import platform.AVFoundation.sampleBufferRenderer
import platform.AVFoundation.status
import platform.CoreMedia.CMSampleBufferGetFormatDescription
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMVideoFormatDescriptionGetPresentationDimensions
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetPlaneCount
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange

/**
 * The parts of the picture in picture path that can be proved without a device.
 *
 * Core Video's 8-bit 4:2:0 is bi-planar and the decoder's is three separate planes, so every
 * software frame is interleaved on the way in. Getting that loop wrong does not crash: it swaps
 * the colours or shears them, which is exactly the sort of thing that only shows up on a phone in
 * somebody's hand. So the interleaving is read back and compared byte for byte here.
 *
 * The rest is what reaches the layer: every sample marked to show at once, and the picture as
 * decoded while there is no text. Burned-in text needs a Metal device, which the iOS simulator does
 * not give a test process, so `SampleBufferSubtitleTest` proves it on the macOS host.
 */
class SampleBufferVideoRendererTest {

    private fun plane(bytesPerRow: Int, rows: Int, fill: (Int, Int) -> Byte) =
        MetalPicture.SoftwarePlanes.Plane(
            bytes = ByteArray(bytesPerRow * rows) { at -> fill(at % bytesPerRow, at / bytesPerRow) },
            bytesPerRow = bytesPerRow,
            rows = rows,
        )

    private fun planarPicture(width: Int = 4, height: Int = 4) = MetalPicture.SoftwarePlanes(
        width = width,
        height = height,
        format = PlayerPixelFormat.Yuv420p,
        planes = listOf(
            plane(width, height) { x, y -> (10 + x + y * width).toByte() },
            plane(width / 2, height / 2) { x, y -> (100 + x + y * 10).toByte() },
            plane(width / 2, height / 2) { x, y -> (200 + x + y * 10).toByte() },
        ),
    )

    @Test
    fun `a planar frame becomes a two plane buffer`() {
        val buffer = assertNotNull(copyIntoPixelBuffer(planarPicture(), fullRange = true))
        try {
            assertEquals(2, CVPixelBufferGetPlaneCount(buffer).toInt())
            assertEquals(4uL, CVPixelBufferGetWidth(buffer))
            assertEquals(4uL, CVPixelBufferGetHeight(buffer))
        } finally {
            CVPixelBufferRelease(buffer)
        }
    }

    @Test
    fun `the chroma planes are interleaved in the order Core Video expects`() {
        val picture = planarPicture()
        val buffer = assertNotNull(copyIntoPixelBuffer(picture, fullRange = true))
        try {
            CVPixelBufferLockBaseAddress(buffer, 0uL)
            val base = assertNotNull(CVPixelBufferGetBaseAddressOfPlane(buffer, 1uL)).reinterpret<ByteVar>()
            val stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1uL).toInt()
            val u = picture.planes[1]
            val v = picture.planes[2]
            for (row in 0 until u.rows) {
                val chromaRow = base + row.toLong() * stride
                for (sample in 0 until u.bytesPerRow) {
                    assertEquals(
                        u.bytes[row * u.bytesPerRow + sample],
                        chromaRow!![sample * 2],
                        "blue difference at row $row sample $sample",
                    )
                    assertEquals(
                        v.bytes[row * v.bytesPerRow + sample],
                        chromaRow[sample * 2 + 1],
                        "red difference at row $row sample $sample",
                    )
                }
            }
            CVPixelBufferUnlockBaseAddress(buffer, 0uL)
        } finally {
            CVPixelBufferRelease(buffer)
        }
    }

    @Test
    fun `the luma plane survives a stride the destination does not share`() {
        val picture = planarPicture()
        val buffer = assertNotNull(copyIntoPixelBuffer(picture, fullRange = true))
        try {
            CVPixelBufferLockBaseAddress(buffer, 0uL)
            val base = assertNotNull(CVPixelBufferGetBaseAddressOfPlane(buffer, 0uL)).reinterpret<ByteVar>()
            val stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0uL).toInt()
            val luma = picture.planes[0]
            for (row in 0 until luma.rows) {
                val lumaRow = base + row.toLong() * stride
                for (x in 0 until luma.bytesPerRow) {
                    assertEquals(luma.bytes[row * luma.bytesPerRow + x], lumaRow!![x], "luma at $row $x")
                }
            }
            CVPixelBufferUnlockBaseAddress(buffer, 0uL)
        } finally {
            CVPixelBufferRelease(buffer)
        }
    }

    @Test
    fun `the range of the source picks the matching bi planar type`() {
        val full = assertNotNull(copyIntoPixelBuffer(planarPicture(), fullRange = true))
        val video = assertNotNull(copyIntoPixelBuffer(planarPicture(), fullRange = false))
        try {
            assertEquals(kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, CVPixelBufferGetPixelFormatType(full))
            assertEquals(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, CVPixelBufferGetPixelFormatType(video))
        } finally {
            CVPixelBufferRelease(full)
            CVPixelBufferRelease(video)
        }
    }

    @Test
    fun `a packed frame becomes a single plane buffer`() {
        val picture = MetalPicture.SoftwarePlanes(
            width = 4,
            height = 4,
            format = PlayerPixelFormat.Bgra,
            planes = listOf(plane(16, 4) { x, y -> (x + y).toByte() }),
        )
        val buffer = assertNotNull(copyIntoPixelBuffer(picture, fullRange = true))
        try {
            assertEquals(kCVPixelFormatType_32BGRA, CVPixelBufferGetPixelFormatType(buffer))
            assertEquals(0, CVPixelBufferGetPlaneCount(buffer).toInt())
        } finally {
            CVPixelBufferRelease(buffer)
        }
    }

    @Test
    fun `a format this renderer cannot show is refused rather than guessed`() {
        val picture = MetalPicture.SoftwarePlanes(
            width = 4,
            height = 4,
            format = PlayerPixelFormat.Opaque,
            planes = listOf(plane(4, 4) { _, _ -> 0 }),
        )
        assertNull(copyIntoPixelBuffer(picture, fullRange = true))
    }

    @Test
    fun `the renderer draws every software format`() {
        val renderer = SampleBufferVideoRenderer(AVSampleBufferDisplayLayer()) { null }
        for (format in PlayerPixelFormat.entries) {
            assertEquals(format != PlayerPixelFormat.Opaque, renderer.supports(format), format.name)
        }
        renderer.close()
    }

    /** The bytes of row [row] of plane [plane], or of the whole buffer when it has no planes. */
    private fun rowOf(buffer: CVPixelBufferRef, plane: Int, row: Int, count: Int): List<Int> {
        CVPixelBufferLockBaseAddress(buffer, 0uL)
        val planar = CVPixelBufferGetPlaneCount(buffer) > 0uL
        val base = assertNotNull(
            if (planar) CVPixelBufferGetBaseAddressOfPlane(buffer, plane.toULong()) else CVPixelBufferGetBaseAddress(buffer),
        ).reinterpret<ByteVar>()
        val stride = (if (planar) CVPixelBufferGetBytesPerRowOfPlane(buffer, plane.toULong()) else CVPixelBufferGetBytesPerRow(buffer)).toInt()
        val bytes = List(count) { base[row.toLong() * stride + it].toInt() and 0xFF }
        CVPixelBufferUnlockBaseAddress(buffer, 0uL)
        return bytes
    }

    private fun buffer(
        format: PlayerPixelFormat,
        matrix: ColorMatrix = ColorMatrix.Bt709,
        fullRange: Boolean = false,
        vararg planes: MetalPicture.SoftwarePlanes.Plane,
    ): CVPixelBufferRef = assertNotNull(
        copyIntoPixelBuffer(
            MetalPicture.SoftwarePlanes(width = 4, height = 4, format = format, planes = planes.toList()),
            fullRange = fullRange,
            colorSpace = ColorSpaceInfo(matrix = matrix, primaries = ColorPrimaries.Bt709, transfer = ColorTransfer.Bt709),
        ),
        "$format has a pixel buffer",
    )

    /** Ten-bit and high-colour video was refused, so the picture stayed black with sound (#1396). */
    @Test
    fun `chroma and depth of the source are kept`() {
        val y8 = plane(4, 4) { x, y -> (x + 4 * y).toByte() }
        fun low(width: Int, height: Int, first: Int) = plane(width * 2, height) { x, y ->
            ((first + x / 2 + y * width) shr (8 * (x % 2))).toByte()
        }
        fun high(vararg values: Int) = values.flatMap { listOf((it shl 6) and 0xFF, (it shl 6) shr 8) }
        val cases = listOf(
            Triple(PlayerPixelFormat.Yuv422p, kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_422YpCbCr8BiPlanarFullRange) to
                arrayOf(y8, plane(2, 4) { x, y -> (100 + x + 2 * y).toByte() }, plane(2, 4) { x, y -> (200 + x + 2 * y).toByte() }),
            Triple(PlayerPixelFormat.Yuv444p, kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_444YpCbCr8BiPlanarFullRange) to
                arrayOf(y8, plane(4, 4) { x, y -> (100 + x + 4 * y).toByte() }, plane(4, 4) { x, y -> (200 + x + 4 * y).toByte() }),
            Triple(PlayerPixelFormat.Yuv420p10le, kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr10BiPlanarFullRange) to
                arrayOf(low(4, 4, 300), low(2, 2, 500), low(2, 2, 700)),
            Triple(PlayerPixelFormat.Yuv422p10le, kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_422YpCbCr10BiPlanarFullRange) to
                arrayOf(low(4, 4, 300), low(2, 4, 500), low(2, 4, 700)),
        )
        for ((types, planes) in cases) {
            val (format, video, full) = types
            for (fullRange in listOf(false, true)) {
                val made = buffer(format, fullRange = fullRange, planes = planes)
                try {
                    assertEquals(if (fullRange) full else video, CVPixelBufferGetPixelFormatType(made), format.name)
                    when (format) {
                        PlayerPixelFormat.Yuv422p -> assertEquals(listOf(106, 206, 107, 207), rowOf(made, 1, 3, 4))
                        PlayerPixelFormat.Yuv444p -> assertEquals(listOf(112, 212, 113, 213), rowOf(made, 1, 3, 4))
                        PlayerPixelFormat.Yuv420p10le -> {
                            assertEquals(high(304, 305), rowOf(made, 0, 1, 4))
                            assertEquals(high(502, 702, 503, 703), rowOf(made, 1, 1, 8))
                        }
                        else -> assertEquals(high(506, 706, 507, 707), rowOf(made, 1, 3, 8))
                    }
                } finally {
                    CVPixelBufferRelease(made)
                }
            }
        }
    }

    @Test
    fun `every RGB layout becomes blue green red`() {
        val expected = listOf(3, 2, 1, 255, 13, 12, 11, 255)
        fun packed(step: Int) = plane(4 * step, 4) { x, _ -> if (x % step == 3) -1 else (10 * (x / step) + x % step + 1).toByte() }
        fun flat(first: Int) = plane(4, 4) { x, _ -> (first + 10 * x).toByte() }
        val made = listOf(
            buffer(PlayerPixelFormat.Rgba, planes = arrayOf(packed(4))),
            buffer(PlayerPixelFormat.Rgb24, planes = arrayOf(packed(3))),
            buffer(PlayerPixelFormat.Yuv444p, matrix = ColorMatrix.Identity, fullRange = true, planes = arrayOf(flat(2), flat(3), flat(1))),
        )
        for (each in made) {
            assertEquals(kCVPixelFormatType_32BGRA, CVPixelBufferGetPixelFormatType(each))
            assertEquals(expected, rowOf(each, 0, 2, 8))
            CVPixelBufferRelease(each)
        }
    }

    // A layer that failed, after an interruption or a media services reset, showed nothing more
    // while the sound played on and the frames counted as shown (#597).
    @Test
    fun aFailedLayerIsFlushedBeforeTheNextSampleAndSaysSoOnce() = runBlocking {
        val picture = planarPicture()
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { picture }, sink = sink)
        val events = mutableListOf<io.github.yuroyami.kiteplayer.spi.RendererEvent>()
        val collector = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
        renderer.awaitIdle()

        sink.failing = "The operation was interrupted."
        assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
        renderer.awaitIdle()
        assertEquals(1L, renderer.presentedFrames, "a frame that met a failed layer counted as shown")
        assertEquals(1L, renderer.failedFrames)
        assertEquals(listOf("enqueue", "flush", "enqueue"), sink.calls, "the failed layer was not flushed before the sample")
        assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
        renderer.awaitIdle()
        assertEquals(2L, renderer.presentedFrames)
        yield()
        assertEquals(1, events.count { it is io.github.yuroyami.kiteplayer.spi.RendererEvent.SurfaceLost }, "$events")
        assertTrue(
            (events.single { it is io.github.yuroyami.kiteplayer.spi.RendererEvent.SurfaceLost }
                as io.github.yuroyami.kiteplayer.spi.RendererEvent.SurfaceLost).detail.contains("interrupted"),
            "$events",
        )
        assertEquals(io.github.yuroyami.kiteplayer.spi.RendererEvent.SurfaceAvailable, events.last { it !is io.github.yuroyami.kiteplayer.spi.RendererEvent.FramePresented }, "$events")
        collector.cancel()
        renderer.close()
        sink.release()
    }

    /** The scale mode changed nothing in the Swift views, because nobody told the layer (#1425). */
    @Test
    fun theScaleModeIsTheGravityOfTheLayer() {
        val layer = AVSampleBufferDisplayLayer()
        val renderer = SampleBufferVideoRenderer(resolve = { null }, sink = LayerSink(layer, onMain = { it() }))
        for ((mode, gravity) in listOf(
            VideoScale.Fill to AVLayerVideoGravityResizeAspectFill,
            VideoScale.Stretch to AVLayerVideoGravityResize,
            VideoScale.Fit to AVLayerVideoGravityResizeAspect,
        )) {
            renderer.setScaleMode(mode)
            assertEquals(gravity, layer.videoGravity, mode.name)
        }
        renderer.close()
    }

    /** The size a layer shows [sample] at, which counts the shape of its pixels. */
    private fun shownSize(sample: CMSampleBufferRef): Pair<Int, Int> {
        val description = assertNotNull(CMSampleBufferGetFormatDescription(sample))
        return CMVideoFormatDescriptionGetPresentationDimensions(description, usePixelAspectRatio = true, useCleanAperture = false)
            .useContents { width.roundToInt() to height.roundToInt() }
    }

    /** A DVD showed narrow, and jumped to its shape while a subtitle was up (#1427). */
    @Test
    fun aPictureHasItsDisplayShapeWithNoSubtitle() = runBlocking {
        val picture = planarPicture(72, 58)
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { picture }, sink = sink, makeBurner = { null })
        renderer.present(SampleTestFrame(size = VideoSize(72, 58, 64, 45)), targetNanos = 0L)
        renderer.awaitIdle()
        assertEquals(102 to 58, shownSize(sink.samples.last()))

        // A forced aspect takes its place, on the paused picture too.
        renderer.setTransform(VideoTransform(aspectOverride = 1f))
        renderer.awaitIdle()
        assertEquals(58 to 58, shownSize(sink.samples.last()))

        // The buffer may come back from the pool, so square pixels take the note off.
        renderer.setTransform(VideoTransform.Identity)
        renderer.present(SampleTestFrame(size = VideoSize(72, 58)), targetNanos = 0L)
        renderer.awaitIdle()
        assertEquals(72 to 58, shownSize(sink.samples.last()))
        renderer.close()
        sink.release()
    }

    private class FixedHeadroom(override val potential: Float) : HeadroomSource {
        override val current: Float get() = potential
        override val known: Boolean = true
        override fun refresh() = Unit
        override fun close() = Unit
    }

    private val pq = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq, fullRange = false)

    /** An HDR film was never said to show as HDR, and a subtitle claimed a tone map that did not run (#1428). */
    @Test
    fun hdrIsSaidToShowAsHdrWithAndWithoutASubtitle() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { redNv12(64, 64) }, sink = sink, headroom = FixedHeadroom(4f))
        val events = mutableListOf<RendererEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        assertTrue(renderer.showsHdr)
        renderer.present(SampleTestFrame(64, 64, colorSpace = pq), targetNanos = 0L)
        renderer.awaitIdle()
        renderer.setOverlay(whiteSquare())
        renderer.awaitIdle()
        yield()
        // The renderer repeats a report after a second, and a slow machine takes that long here.
        assertEquals(setOf<RendererEvent>(RendererEvent.HdrShown("Pq", 4f)), events.filter { it is RendererEvent.HdrShown || it is RendererEvent.ToneMapEngaged }.toSet())
        renderer.setHdrPolicy(HdrPolicy.ToneMap)
        assertFalse(renderer.showsHdr)
        collector.cancel()
        renderer.close()
        sink.release()
    }

    @Test
    fun hdrOnAStandardDisplayIsSaidToBeToneMapped() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { redNv12(64, 64) }, sink = sink, headroom = FixedHeadroom(1f))
        val events = mutableListOf<RendererEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        assertFalse(renderer.showsHdr)
        renderer.present(SampleTestFrame(64, 64, colorSpace = pq), targetNanos = 0L)
        renderer.awaitIdle()
        yield()
        assertEquals(1, events.count { it is RendererEvent.ToneMapEngaged }, "$events")
        collector.cancel()
        renderer.close()
        sink.release()
    }

    @Test
    fun `a layer given one real sample does not go to failed`() = runBlocking {
        val layer = AVSampleBufferDisplayLayer()
        val picture = planarPicture()
        val renderer = SampleBufferVideoRenderer(
            resolve = { picture },
            sink = LayerSink(layer, onMain = { block -> block() }),
        )
        assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
        renderer.awaitIdle()
        assertEquals(1L, renderer.presentedFrames)
        assertEquals(0L, renderer.failedFrames)
        // Failed is the layer's own verdict on what it was handed, and the only one it reports.
        assertTrue(layer.status != AVQueuedSampleBufferRenderingStatusFailed, "layer error: ${layer.error}")
        renderer.close()
    }

    @Test
    fun theLayersVideoRendererGivenOneRealSampleDoesNotGoToFailed() = runBlocking {
        val layer = AVSampleBufferDisplayLayer()
        val picture = planarPicture()
        val renderer = SampleBufferVideoRenderer(
            resolve = { picture },
            sink = VideoRendererSink(layer),
        )
        assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
        renderer.awaitIdle()
        val video = layer.sampleBufferRenderer
        assertTrue(video.status != AVQueuedSampleBufferRenderingStatusFailed, "renderer error: ${video.error}")
        renderer.close()
    }

    @Test
    fun theLayersVideoRendererTakesTheSamplesWhereTheSystemHasOne() {
        // Every host this runs on is macOS 14 or iOS 17 and later, where the layer has one.
        assertIs<VideoRendererSink>(sampleSinkFor(AVSampleBufferDisplayLayer()))
    }

    @Test
    fun `a frame the resolver refuses is counted and closed`() = runBlocking {
        val frame = SampleTestFrame()
        val renderer = SampleBufferVideoRenderer(
            resolve = { null },
            sink = LayerSink(AVSampleBufferDisplayLayer(), onMain = { block -> block() }),
        )
        assertFalse(renderer.present(frame, targetNanos = 0L))
        assertEquals(1L, renderer.failedFrames)
        assertTrue(frame.closed, "the renderer owns the frame and closes it even when it refuses")
        renderer.close()
    }

    @Test
    fun everySampleIsMarkedToDisplayImmediately() = runBlocking {
        val sink = RecordingSampleSink()
        val picture = planarPicture()
        val renderer = SampleBufferVideoRenderer(resolve = { picture }, sink = sink)
        try {
            repeat(3) { at ->
                assertTrue(renderer.present(SampleTestFrame(), targetNanos = at * 40_000_000L))
                renderer.awaitIdle()
            }
            assertEquals(3, sink.samples.size)
            sink.samples.forEachIndexed { at, sample ->
                assertTrue(displaysImmediately(sample), "sample $at is not marked to display at once")
            }
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun withoutTextThePictureReachesTheLayerAsDecoded() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { redNv12(64, 64) }, sink = sink)
        try {
            renderer.setOverlay(noText())
            assertTrue(renderer.present(SampleTestFrame(64, 64, limited709), targetNanos = 0L))
            renderer.awaitIdle()
            val image = imageOf(sink.samples.single())
            assertEquals(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, CVPixelBufferGetPixelFormatType(image))
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun anOverlayWithoutTextOverAPlainPictureRedrawsNothing() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { redNv12(64, 64) }, sink = sink)
        try {
            assertTrue(renderer.present(SampleTestFrame(64, 64, limited709), targetNanos = 0L))
            renderer.awaitIdle()
            renderer.setOverlay(noText())
            renderer.setOverlay(null)
            renderer.awaitIdle()
            assertEquals(1, sink.samples.size)
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun withoutAMetalDeviceTheTextIsLeftOutAndThePictureStillShows() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(
            resolve = { redNv12(64, 64) },
            sink = sink,
            makeBurner = { null },
        )
        try {
            renderer.setOverlay(whiteSquare())
            assertTrue(renderer.present(SampleTestFrame(64, 64, limited709), targetNanos = 0L))
            renderer.awaitIdle()
            assertEquals(
                kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                CVPixelBufferGetPixelFormatType(imageOf(sink.samples.single())),
            )
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun aClearTakesThePictureOffTheLayerUntilTheNextFrame() = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { redNv12(64, 64) }, sink = sink, makeBurner = { null })
        try {
            assertTrue(renderer.present(SampleTestFrame(64, 64, limited709), targetNanos = 0L))
            renderer.awaitIdle()
            renderer.clearPicture()
            assertEquals(1, sink.flushes, "the picture left the layer")
            renderer.setOverlay(noText())
            renderer.setOverlay(null)
            renderer.awaitIdle()
            assertEquals(1, sink.samples.size, "no subtitle change brings the old picture back")

            assertTrue(renderer.present(SampleTestFrame(64, 64, limited709), targetNanos = 40_000_000L))
            renderer.awaitIdle()
            assertEquals(2, sink.samples.size, "the next frame shows")
            renderer.close()
            renderer.clearPicture()
            assertEquals(2, sink.flushes, "close flushes once more and a clear after it does nothing")
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun closeTakesThePictureOffTheLayerAndRefusesLaterFrames() = runBlocking {
        val sink = RecordingSampleSink()
        val picture = planarPicture()
        val renderer = SampleBufferVideoRenderer(resolve = { picture }, sink = sink)
        try {
            assertTrue(renderer.present(SampleTestFrame(), targetNanos = 0L))
            renderer.awaitIdle()
            renderer.close()
            assertEquals(1, sink.flushes)
            val late = SampleTestFrame()
            assertFalse(renderer.present(late, targetNanos = 0L))
            assertTrue(late.closed)
            assertEquals(1, sink.samples.size, "nothing reaches the layer after close")
        } finally {
            sink.release()
        }
    }


    @Test
    fun aPoolMakesOneCoreVideoPoolPerFormatAndSize() {
        val pool = SoftwareBufferPool()
        try {
            repeat(3) {
                val buffer = assertNotNull(copyIntoPixelBuffer(planarPicture(), fullRange = true, pool = pool))
                assertEquals(kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, CVPixelBufferGetPixelFormatType(buffer))
                assertEquals(4uL, CVPixelBufferGetWidth(buffer))
                CVPixelBufferRelease(buffer)
            }
            assertEquals(1, pool.poolsMade, "one size and format share one pool")
            val bigger = assertNotNull(copyIntoPixelBuffer(planarPicture(8, 8), fullRange = true, pool = pool))
            assertEquals(8uL, CVPixelBufferGetWidth(bigger))
            CVPixelBufferRelease(bigger)
            assertEquals(2, pool.poolsMade, "a new size takes a new pool")
        } finally {
            pool.close()
        }
    }

    @Test
    fun aPooledBufferHoldsTheInterleavedChroma() {
        val pool = SoftwareBufferPool()
        try {
            // Twice, so the second picture lands in a buffer that held the first.
            repeat(2) {
                val buffer = assertNotNull(copyIntoPixelBuffer(planarPicture(), fullRange = true, pool = pool))
                CVPixelBufferLockBaseAddress(buffer, 0uL)
                try {
                    val chroma = CVPixelBufferGetBaseAddressOfPlane(buffer, 1uL)!!.reinterpret<ByteVar>()
                    val stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1uL).toInt()
                    for (y in 0 until 2) {
                        for (x in 0 until 2) {
                            assertEquals((100 + x + y * 10).toByte(), (chroma + (y * stride + x * 2).toLong())!![0], "Cb at $x,$y")
                            assertEquals((200 + x + y * 10).toByte(), (chroma + (y * stride + x * 2 + 1).toLong())!![0], "Cr at $x,$y")
                        }
                    }
                } finally {
                    CVPixelBufferUnlockBaseAddress(buffer, 0uL)
                }
                CVPixelBufferRelease(buffer)
            }
        } finally {
            pool.close()
        }
    }
}
