package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals

/** A view into the sphere fills the box of the host, not a rectangle of the panorama's shape (#1399). */
class ProjectedViewGeometryTest {

    private val panorama = VideoSize(3840, 1920)
    private val phone = VideoSize(1080, 2400)
    private val heard = mutableListOf<Triple<VideoSize, Int, PictureCrop?>>()
    private val reporter = ViewGeometryReporter { size, turn, crop -> heard += Triple(size, turn, crop) }

    @Test
    fun aProjectedStreamReportsTheViewportWithNoTurnAndNoCrop() {
        reporter.project(phone)
        // The decoder of a stereo file still says its own shape, with the crop of one eye.
        reporter.picture(panorama, 90, PictureCrop(bottom = 960))
        assertEquals(listOf(Triple(phone, 0, null as PictureCrop?)), heard)
    }

    @Test
    fun aTurnedPhoneReportsItsNewBox() {
        reporter.picture(panorama, 0, null)
        reporter.project(phone)
        val onItsSide = VideoSize(2400, 1080)
        reporter.project(onItsSide)
        assertEquals(listOf(panorama, phone, onItsSide), heard.map { it.first })
    }

    @Test
    fun theFlatPictureReportsItsOwnShapeAgain() {
        reporter.project(phone)
        reporter.picture(panorama, 0, PictureCrop(bottom = 960))
        reporter.project(null)
        assertEquals(Triple(panorama, 0, PictureCrop(bottom = 960)), heard.last())
        reporter.project(null)
        assertEquals(2, heard.size)
    }
}
