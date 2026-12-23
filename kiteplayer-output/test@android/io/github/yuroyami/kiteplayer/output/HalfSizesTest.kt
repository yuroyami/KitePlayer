package io.github.yuroyami.kiteplayer.output

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sizes that a picture drawn small passes through, so none of its lines is skipped (#1441). */
class HalfSizesTest {

    @Test
    fun aPictureAtHalfItsSizeOrMoreIsDrawnAtOnce() {
        assertFalse(drawsSmall(1920, 1080, 960, 540))
        assertEquals(emptyList(), halfSizesFor(1920, 1080, 1920, 1080))
        assertFalse(drawsSmall(1920, 1080, 0, 0))
    }

    @Test
    fun aFourKPictureInAListPassesThroughItsHalves() {
        assertTrue(drawsSmall(3840, 2160, 640, 360))
        assertEquals(listOf(1920 to 1080, 960 to 540), halfSizesFor(3840, 2160, 640, 360))
    }

    @Test
    fun noStepLeavesMoreThanTwoTexelsForOnePixel() {
        for ((width, height) in listOf(3841 to 2161, 4096 to 100, 1081 to 1921, 7680 to 4320)) {
            val sizes = listOf(width to height) + halfSizesFor(width, height, 270, 151) + (270 to 151)
            for ((from, to) in sizes.zipWithNext()) {
                assertTrue(from.first <= 2 * to.first && from.second <= 2 * to.second, "$from to $to skips texels")
            }
        }
    }
}
