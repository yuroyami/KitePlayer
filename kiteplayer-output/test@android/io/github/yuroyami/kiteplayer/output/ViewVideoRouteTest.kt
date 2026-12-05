package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where the native view sends each MediaCodec picture (#562, #586). */
class ViewVideoRouteTest {
    private val flat = ColorSpaceInfo(
        matrix = ColorMatrix.Bt709,
        primaries = ColorPrimaries.Bt709,
        transfer = ColorTransfer.Bt709,
        fullRange = false,
        rangeSpecified = true,
    )
    private val pq = ColorSpaceInfo(
        matrix = ColorMatrix.Bt2020Ncl,
        primaries = ColorPrimaries.Bt2020,
        transfer = ColorTransfer.Pq,
        fullRange = false,
        rangeSpecified = true,
    )

    @Test
    fun aFlatPictureWithTheGuardOffGoesStraightToTheSurfaceAsToday() {
        for (sdk in listOf(29, 31, 35)) {
            for (color in listOf(flat, pq)) {
                for (toneMap in listOf(false, true)) {
                    val route = chooseViewVideoRoute(requirement(color), flashGuardOn = false, projection = null, toneMapDirect = toneMap, sdkInt = sdk)
                    assertFalse(route.glWindow, "sdk $sdk, $color: the direct path")
                    assertNull(route.unavailable)
                    val today = directSurfaceOutputContract(requirement(color), toneMap = toneMap, sdkInt = sdk)
                    assertEquals(today?.requestedColorTransfer, route.contract?.requestedColorTransfer, "the decoder opens as it does today")
                    assertEquals(today?.trustedOutputColor, route.contract?.trustedOutputColor)
                }
            }
        }
    }

    @Test
    fun theGuardSendsAStandardRangePictureThroughTheGlPass() {
        val route = chooseViewVideoRoute(requirement(flat), flashGuardOn = true, projection = null, toneMapDirect = false, sdkInt = 29)
        assertTrue(route.glWindow)
        assertNull(route.unavailable)
        assertNull(assertNotNull(route.contract).requestedColorTransfer, "a standard range picture is not tone mapped")
    }

    @Test
    fun aViewIntoTheSphereSendsThePictureThroughTheGlPass() {
        for (kind in listOf(ProjectionKind.Equirectangular, ProjectionKind.EquirectangularTile(0.25, 0.0, 0.25, 0.0))) {
            val route = chooseViewVideoRoute(requirement(flat), flashGuardOn = false, projection = kind, toneMapDirect = false, sdkInt = 29)
            assertTrue(route.glWindow, "$kind")
            assertNull(route.unavailable)
        }
    }

    @Test
    fun aProjectionTheGlPassCannotDrawStaysDirect() {
        // The engine already warns that the renderer does not project these kinds.
        for (kind in listOf(ProjectionKind.Cubemap(0), ProjectionKind.Other("fisheye"))) {
            val route = chooseViewVideoRoute(requirement(flat), flashGuardOn = false, projection = kind, toneMapDirect = false, sdkInt = 35)
            assertFalse(route.glWindow, "$kind")
            assertNull(route.unavailable)
        }
    }

    @Test
    fun hdrOnTheGlPassAsksTheDecoderToToneMapFromAndroid12() {
        val route = chooseViewVideoRoute(requirement(pq), flashGuardOn = true, projection = null, toneMapDirect = false, sdkInt = 31)
        assertTrue(route.glWindow)
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, assertNotNull(route.contract).requestedColorTransfer)
        assertNull(route.unavailable)
    }

    @Test
    fun hdrBelowAndroid12StaysDirectAndSaysTheGuardIsUnavailable() {
        val route = chooseViewVideoRoute(requirement(pq), flashGuardOn = true, projection = null, toneMapDirect = false, sdkInt = 30)
        assertFalse(route.glWindow)
        assertNull(assertNotNull(route.contract).requestedColorTransfer, "the HDR picture still plays, untouched")
        val detail = assertNotNull(route.unavailable)
        assertTrue("flash guard" in detail, detail)
    }

    @Test
    fun hdrInASphereBelowAndroid12SaysTheViewIsUnavailable() {
        val route = chooseViewVideoRoute(requirement(pq), flashGuardOn = false, projection = ProjectionKind.Equirectangular, toneMapDirect = false, sdkInt = 30)
        assertFalse(route.glWindow)
        val detail = assertNotNull(route.unavailable)
        assertTrue("360 degree view" in detail, detail)
        assertFalse("flash guard" in detail, detail)
    }

    @Test
    fun aDecoderThatRefusesToToneMapLeavesThePictureOnTheDirectPathWithAWarning() {
        val gl = chooseViewVideoRoute(requirement(pq), flashGuardOn = true, projection = null, toneMapDirect = false, sdkInt = 33)
        assertTrue(gl.glWindow)
        val refused = gl.afterToneMapRefusal()
        assertFalse(refused.glWindow)
        assertNull(assertNotNull(refused.contract).requestedColorTransfer, "the direct path keeps the source's HDR")
        val detail = assertNotNull(refused.unavailable)
        assertTrue("flash guard" in detail && "tone map" in detail, detail)
    }

    @Test
    fun aDirectRouteHasNoToneMapRefusalToFallBackFrom() {
        val direct = chooseViewVideoRoute(requirement(flat), flashGuardOn = false, projection = null, toneMapDirect = false, sdkInt = 33)
        val after = direct.afterToneMapRefusal()
        assertFalse(after.glWindow)
        assertNull(after.contract, "a direct decoder that refused its request falls to software, as today")
    }

    private fun requirement(color: ColorSpaceInfo): MediaCodecStreamRequirement =
        MediaCodecStreamRequirement(
            mime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4,
            bitDepth = 10,
            colorSpace = color,
        )
}
