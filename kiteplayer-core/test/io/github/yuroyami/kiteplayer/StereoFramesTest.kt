package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The crop and the size a decoder hands out with each frame of a stereo 3D stream (#697), worked out by hand. */
class StereoFramesTest {

    private fun stream(layout: Stereo3dLayout?, crop: PictureCrop? = null) =
        PlayerStreamInfo(index = 0, kind = TrackKind.Video, codec = "h264", crop = crop, stereo3d = layout)

    private val sideBySide = Stereo3dLayout(Stereo3dArrangement.SideBySide)
    private val topBottom = Stereo3dLayout(Stereo3dArrangement.TopBottom)

    @Test
    fun aStreamWithNoLayoutKeepsTheContainersCropAndItsSize() {
        val size = VideoSize(1920, 1088)
        assertNull(stream(null).frameCrop(size))
        assertEquals(PictureCrop(bottom = 8), stream(null, PictureCrop(bottom = 8)).frameCrop(size))
        assertEquals(size, stream(null).frameSize(size))
    }

    @Test
    fun sideBySideShowsTheLeftHalfUnlessTheRightEyeIsNamed() {
        val size = VideoSize(1920, 1080)
        assertEquals(PictureCrop(right = 960), stream(sideBySide).frameCrop(size))
        assertEquals(PictureCrop(left = 960), stream(sideBySide.copy(primaryEye = StereoEye.Right)).frameCrop(size))
        assertEquals(PictureCrop(right = 960), stream(sideBySide.copy(primaryEye = StereoEye.Left)).frameCrop(size))
    }

    @Test
    fun anInvertedLayoutTakesTheOtherHalf() {
        val size = VideoSize(1920, 1080)
        assertEquals(PictureCrop(left = 960), stream(sideBySide.copy(inverted = true)).frameCrop(size))
        assertEquals(
            PictureCrop(right = 960),
            stream(sideBySide.copy(inverted = true, primaryEye = StereoEye.Right)).frameCrop(size),
        )
        assertEquals(PictureCrop(top = 540), stream(topBottom.copy(inverted = true)).frameCrop(size))
    }

    @Test
    fun topBottomShowsTheTopHalfUnlessTheRightEyeIsNamed() {
        val size = VideoSize(512, 512)
        assertEquals(PictureCrop(bottom = 256), stream(topBottom).frameCrop(size))
        assertEquals(PictureCrop(top = 256), stream(topBottom.copy(primaryEye = StereoEye.Right)).frameCrop(size))
    }

    @Test
    fun theHalfIsTakenFromWhatTheContainersCropLeaves() {
        // 1920 by 1088 with 8 rows cropped at the bottom and 20 columns at each side: 1880 by 1080 left.
        val container = PictureCrop(bottom = 8, left = 20, right = 20)
        val size = VideoSize(1920, 1088)
        assertEquals(PictureCrop(bottom = 8, left = 20, right = 20 + 940), stream(sideBySide, container).frameCrop(size))
        assertEquals(
            PictureCrop(bottom = 8, left = 20 + 940, right = 20),
            stream(sideBySide.copy(primaryEye = StereoEye.Right), container).frameCrop(size),
        )
        assertEquals(PictureCrop(bottom = 8 + 540, left = 20, right = 20), stream(topBottom, container).frameCrop(size))
    }

    @Test
    fun anOddLengthGivesEachEyeTheSameWholeHalf() {
        val size = VideoSize(1921, 1081)
        assertEquals(PictureCrop(right = 961), stream(sideBySide).frameCrop(size))
        assertEquals(PictureCrop(left = 961), stream(sideBySide.copy(primaryEye = StereoEye.Right)).frameCrop(size))
        assertEquals(PictureCrop(bottom = 541), stream(topBottom).frameCrop(size))
    }

    @Test
    fun multiviewAndOtherPackingsCutNothing() {
        val size = VideoSize(1920, 1080)
        assertNull(stream(Stereo3dLayout(Stereo3dArrangement.MultiView)).frameCrop(size))
        assertNull(stream(Stereo3dLayout(Stereo3dArrangement.Other)).frameCrop(size))
        assertEquals(size, stream(Stereo3dLayout(Stereo3dArrangement.Other)).frameSize(size))
    }

    @Test
    fun aHalfPackedSideBySideEyeIsStretchedBackToTwiceItsWidth() {
        val stored = VideoSize(1920, 1080)
        val size = stream(sideBySide).frameSize(stored)
        assertEquals(VideoSize(1920, 1080, pixelAspectNumerator = 2), size)
        // The left eye, 960 by 1080, shows at 16:9.
        assertEquals(1920, size.cropped(stream(sideBySide).frameCrop(stored)).displayWidth)
    }

    @Test
    fun aFullPackedSideBySideEyeKeepsItsOwnAspect() {
        val stored = VideoSize(3840, 1080)
        assertEquals(stored, stream(sideBySide).frameSize(stored))
    }

    @Test
    fun aHalfPackedTopBottomEyeIsStretchedBackToTwiceItsHeight() {
        val stored = VideoSize(1920, 1080)
        val size = stream(topBottom).frameSize(stored)
        assertEquals(VideoSize(1920, 1080, pixelAspectDenominator = 2), size)
        // The top eye, 1920 by 540, shows at 16:9.
        val eye = size.cropped(stream(topBottom).frameCrop(stored))
        assertEquals(16f / 9f, eye.displayAspect, 0.001f)
    }

    @Test
    fun aFullPackedTopBottomPictureKeepsItsOwnAspect() {
        // Two whole 2:1 spheres one above the other.
        assertEquals(VideoSize(512, 512), stream(topBottom).frameSize(VideoSize(512, 512)))
    }

    @Test
    fun theStretchKeepsAPixelAspectTheFileStates() {
        // Anamorphic 1440 by 1080 at 4:3 pixels is a 16:9 picture, half packed.
        val stored = VideoSize(1440, 1080, pixelAspectNumerator = 4, pixelAspectDenominator = 3)
        assertEquals(stored.copy(pixelAspectNumerator = 8), stream(sideBySide).frameSize(stored))
    }
}
