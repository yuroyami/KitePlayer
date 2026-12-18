@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.SphericalView
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The sample buffer renderer's capability flags match what reaches the layer (#722). The engine
 * warns about picture controls and 360 degree video from these flags, so a flag that disagrees
 * with the samples would hide the warning or raise a false one.
 */
class SampleBufferCapabilityTest {

    /** A BGRA picture whose left half is [left] and right half is [right]. */
    private fun picture(width: Int, height: Int, left: Int, right: Int): MetalPicture.SoftwarePlanes {
        val bytes = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            val value = if (x < width / 2) left else right
            val at = (y * width + x) * 4
            bytes[at] = value.toByte()
            bytes[at + 1] = value.toByte()
            bytes[at + 2] = value.toByte()
            bytes[at + 3] = -1
        }
        return MetalPicture.SoftwarePlanes(width, height, PlayerPixelFormat.Bgra, listOf(MetalPicture.SoftwarePlanes.Plane(bytes, width * 4, height)))
    }

    /**
     * Presents one frame after each of [before] and returns [flag] with the red channel at the
     * centre of each sample.
     */
    private fun centreAfter(
        picture: MetalPicture.SoftwarePlanes,
        flag: (SampleBufferVideoRenderer) -> Boolean,
        vararg before: (SampleBufferVideoRenderer) -> Unit,
    ): Pair<Boolean, List<Int>> = runBlocking {
        val sink = RecordingSampleSink()
        val renderer = SampleBufferVideoRenderer(resolve = { picture }, sink = sink)
        try {
            flag(renderer) to before.map { step ->
                step(renderer)
                assertTrue(renderer.present(SampleTestFrame(picture.width, picture.height), targetNanos = 0L))
                renderer.awaitIdle()
                bgraAt(imageOf(sink.samples.last()), picture.width / 2 + 1, picture.height / 2)[2]
            }
        } finally {
            renderer.close()
            sink.release()
        }
    }

    @Test
    fun appliesAdjustmentsSaysWhetherABrighterPictureReachesTheLayer() {
        val (applies, read) = centreAfter(
            picture(32, 32, 128, 128),
            { it.appliesAdjustments },
            { it.setAdjustments(VideoAdjustments()) },
            { it.setAdjustments(VideoAdjustments(brightness = 0.3f)) },
        )
        val (plain, brighter) = read
        assertEquals(applies, brighter != plain, "appliesAdjustments is $applies and the picture read $plain then $brighter")
    }

    @Test
    fun projectsSaysWhetherTheViewTurnsThePicture() {
        // Dark on the left half of the sphere, light on the right: the front view and the view
        // behind look at different halves only when the view is drawn.
        val whole = VideoProjection(ProjectionKind.Equirectangular)
        val (projects, read) = centreAfter(
            picture(64, 32, 40, 220),
            { it.projects(whole.kind) },
            { it.setProjection(whole, SphericalView(yaw = 90f, fieldOfView = 60f)) },
            { it.setProjection(whole, SphericalView(yaw = -90f, fieldOfView = 60f)) },
        )
        val (front, behind) = read
        assertEquals(projects, front != behind, "projects is $projects and the two views read $front and $behind")
    }
}
