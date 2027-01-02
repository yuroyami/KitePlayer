@file:OptIn(ExperimentalForeignApi::class, KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.withPlanes
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import platform.posix.memcpy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * [uploadPlanesOrNull] copies each plane in one C copy (#207). With cinterop's `readBytes` it
 * stored one byte per loop turn: 368 ms against 0.29 ms of `memcpy` for a 1080p frame in a debug
 * test binary.
 */
class UploadPlanesCopyTest {

    private val mediaDir: String = platform.posix.getenv("KITEPLAYER_TESTMEDIA")?.toKString() ?: "testmedia"

    private suspend fun firstFrame(file: String, videoFilter: String? = null): Pair<KiteFFmpegSource, KiteFFmpegVideoFrame> {
        val source = openSource(MediaItem("$mediaDir/$file", videoFilter = videoFilter))
        val stream = assertNotNull(source.firstVideo, "no video stream in $file")
        source.selectStreams(setOf(stream.index))
        val decoder = assertNotNull(source.videoDecoderFactories().first().create(stream, HwdecPolicy.Off))
        var frame: VideoFrame? = null
        while (frame == null) {
            val packet = source.readPacket() ?: break
            if (packet.streamIndex != stream.index) {
                packet.close()
                continue
            }
            while (!decoder.send(packet)) {
                frame = decoder.receive()
                if (frame != null) break
            }
            packet.close()
            if (frame == null) frame = decoder.receive()
        }
        return source to assertNotNull(frame, "no frame decoded from $file") as KiteFFmpegVideoFrame
    }

    private fun millis(block: () -> Unit): Double {
        val mark = TimeSource.Monotonic.markNow()
        block()
        return mark.elapsedNow().inWholeNanoseconds / 1e6
    }

    @Test
    fun theUploadPlanesHoldTheFrameBytesAtAboutTheCostOfMemcpy() = runBlocking {
        val (source, frame) = firstFrame("sync1080p30.mp4")
        try {
            val uploaded = assertNotNull(frame.uploadPlanesOrNull(), "a software frame has planes")
            val expected = frame.frame.withPlanes { planes, strides, heights ->
                planes.indices.map { planes[it].readBytes(strides[it] * heights[it]) }
            }
            assertEquals(expected.size, uploaded.planes.size)
            expected.indices.forEach { assertContentEquals(expected[it], uploaded.planes[it].bytes, "plane $it") }

            // The reference allocates its arrays too, as the upload must. The allocation varies more than the copy.
            val reference = {
                frame.frame.withPlanes { planes, _, _ ->
                    planes.indices.forEach { index ->
                        val size = expected[index].size
                        ByteArray(size).usePinned { memcpy(it.addressOf(0), planes[index], size.convert()) }
                    }
                }
            }
            // The two take turns, so a busy moment of the machine slows both. A ratio over the bound is measured
            // on, because a copy by single bytes stays over it however often it runs.
            var memcpyMillis = Double.MAX_VALUE
            var uploadMillis = Double.MAX_VALUE
            var ratio = Double.MAX_VALUE
            var runs = 0
            while (runs < RUNS || (ratio > MOST_RATIO && runs < MOST_RUNS)) {
                memcpyMillis = minOf(memcpyMillis, millis(reference))
                uploadMillis = minOf(uploadMillis, millis { frame.uploadPlanesOrNull() })
                ratio = uploadMillis / memcpyMillis.coerceAtLeast(0.001)
                runs++
            }
            println("1080p upload planes, best of $runs: uploadPlanesOrNull $uploadMillis ms, allocation and memcpy $memcpyMillis ms, ratio $ratio")
            assertTrue(ratio <= MOST_RATIO, "uploadPlanesOrNull took $ratio times an allocation and one memcpy")
        } finally {
            frame.close()
            source.close()
        }
    }

    /** A flipped picture is stored from its last row to its first, and gave no planes at all (#1212). */
    @Test
    fun aPictureStoredUpsideDownGivesItsRowsInOrder() = runBlocking {
        val (source, frame) = firstFrame("sync1080p30.mp4", videoFilter = "vflip")
        try {
            frame.frame.withPlanes { _, strides, _ -> assertTrue(strides.all { it < 0 }, "vflip gives negative strides") }
            val uploaded = assertNotNull(frame.uploadPlanesOrNull())
            val packed = frame.frame.copyPlanesToByteArray()
            val layout = planeLayoutFor(uploaded.format, uploaded.width, uploaded.height)
            assertEquals(layout.size, uploaded.planes.size)
            layout.forEachIndexed { index, plane ->
                for (row in 0 until plane.height) {
                    val from = plane.offset + row * plane.strideBytes
                    val at = row * uploaded.planes[index].bytesPerRow
                    assertContentEquals(
                        packed.copyOfRange(from, from + plane.strideBytes),
                        uploaded.planes[index].bytes.copyOfRange(at, at + plane.strideBytes),
                        "plane $index row $row",
                    )
                }
            }
        } finally {
            frame.close()
            source.close()
        }
    }

    @Test
    fun aRecycledPoolHandsTheSameArraysBack() = runBlocking {
        val (source, frame) = firstFrame("sync1080p30.mp4")
        try {
            val pool = UploadPlanePool()
            val first = assertNotNull(frame.uploadPlanesOrNull(pool))
            val fresh = assertNotNull(frame.uploadPlanesOrNull())
            pool.recycle(first)
            assertEquals(first.planes.size, pool.size)
            val second = assertNotNull(frame.uploadPlanesOrNull(pool))
            assertEquals(0, pool.size, "every plane came from the pool")
            first.planes.indices.forEach { index ->
                assertTrue(first.planes[index].bytes === second.planes[index].bytes, "plane $index is the same array")
                assertContentEquals(fresh.planes[index].bytes, second.planes[index].bytes, "plane $index")
            }
        } finally {
            frame.close()
            source.close()
        }
    }

    @Test
    fun thePoolKeepsNoMoreThanItsCapacity() {
        val pool = UploadPlanePool(capacity = 2)
        val planes = UploadPlanes(
            2, 2, io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat.Yuv420p,
            List(3) { UploadPlanes.UploadPlane(ByteArray(4), 2, 2) },
        )
        pool.recycle(planes)
        assertEquals(2, pool.size)
    }

    @Test
    fun theConverterWritesIntoTheArrayItIsGiven() = runBlocking {
        val (source, frame) = firstFrame("sync1080p30.mp4")
        try {
            val fresh = SoftwareConverter.toRgba(frame)
            val reuse = ByteArray(fresh.size) { 0x55 }
            val converted = SoftwareConverter.toRgba(frame, reuse)
            assertTrue(converted === reuse, "the array of the right size is reused")
            assertContentEquals(fresh, converted)
            assertTrue(SoftwareConverter.toRgba(frame, ByteArray(3)) !== reuse, "an array of another size is not")
        } finally {
            frame.close()
            source.close()
        }
    }

    private companion object {
        const val RUNS = 7
        const val MOST_RUNS = 40

        /** An M2 measures about 1 for the copy by plane and about 1,800 for the old byte loop. */
        const val MOST_RATIO = 50.0
    }
}
