package io.github.yuroyami.kiteplayer.view

import kotlin.test.Test
import kotlin.test.assertEquals

/** The aspect a picture-in-picture window asks for: the picture's shape as shown, within the OS limits. */
class PictureInPictureAspectTest {

    @Test
    fun aPortraitPictureAsksForAPortraitWindow() {
        // What the player reports for a 1920x1080 phone recording that its file turns a quarter (#936).
        assertEquals(PipAspect(9, 16), pictureInPictureAspect(1080f / 1920f))
        assertEquals(PipAspect(9, 16), pictureInPictureAspect(1f / (1920f / 1080f)))
    }

    @Test
    fun aCommonAspectIsReducedToItsSmallPair() {
        assertEquals(PipAspect(16, 9), pictureInPictureAspect(1920f / 1080f))
        assertEquals(PipAspect(4, 3), pictureInPictureAspect(640f / 480f))
        assertEquals(PipAspect(47, 20), pictureInPictureAspect(2.35f))
        assertEquals(PipAspect(1, 1), pictureInPictureAspect(1f))
    }

    @Test
    fun aRibbonIsClampedToTheWidestTheSystemAllows() {
        // Android refuses anything wider than 2.39:1 or taller than 1:2.39.
        assertEquals(PipAspect(239, 100), pictureInPictureAspect(40f))
        assertEquals(PipAspect(100, 239), pictureInPictureAspect(1f / 40f))
    }

    @Test
    fun anUnknownAspectFallsBackToSixteenNine() {
        assertEquals(PipAspect(16, 9), pictureInPictureAspect(null))
        assertEquals(PipAspect(16, 9), pictureInPictureAspect(0f))
        assertEquals(PipAspect(16, 9), pictureInPictureAspect(-1f))
        assertEquals(PipAspect(16, 9), pictureInPictureAspect(Float.NaN))
    }
}
