package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertSame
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

    private class NamedDecoder(val route: String) : VideoDecoder {
        override val hardware: HwdecStatus = HwdecStatus.Software
        override suspend fun send(packet: PlayerPacket?): Boolean = true
        override suspend fun receive(): VideoFrame? = null
        override val isDrained: Boolean = false
        override suspend fun flush(newGeneration: Generation) = Unit
        override fun close() = Unit
    }

    private class Routes(guard: Boolean, gl: () -> VideoDecoder?) {
        val direct = NamedDecoder("direct")
        val reasons = mutableListOf<String>()
        val factory = ViewDecoderRoutes(
            wantsGl = { stream -> guard || stream.projection != null },
            direct = { _, _ -> direct },
            glDecoder = { _, _ -> gl() },
            unavailable = { reasons += it },
        )
    }

    private val stream = PlayerStreamInfo(index = 0, kind = io.github.yuroyami.kiteplayer.TrackKind.Video, codec = "hevc")

    @Test
    fun theViewDecodesStraightToItsSurfaceWithTheGuardOff() = runBlocking {
        val routes = Routes(guard = false) { error("the GL route was asked for with the guard off") }
        assertSame(routes.direct, routes.factory.create(stream, HwdecPolicy.Auto))
        assertTrue(routes.reasons.isEmpty())
    }

    @Test
    fun theViewDecodesThroughTheGlRouteWithTheGuardOn() = runBlocking {
        val gl = NamedDecoder("gl")
        val routes = Routes(guard = true) { gl }
        assertSame(gl, routes.factory.create(stream, HwdecPolicy.Auto))
        assertTrue(routes.reasons.isEmpty())
    }

    @Test
    fun aSphericalStreamDecodesThroughTheGlRouteWithTheGuardOff() = runBlocking {
        // #586: the native view draws the view into a 360 degree picture in its GL pass.
        val gl = NamedDecoder("gl")
        val routes = Routes(guard = false) { gl }
        val spherical = PlayerStreamInfo(
            index = 0,
            kind = io.github.yuroyami.kiteplayer.TrackKind.Video,
            codec = "hevc",
            projection = io.github.yuroyami.kiteplayer.VideoProjection(ProjectionKind.Equirectangular),
        )
        assertSame(gl, routes.factory.create(spherical, HwdecPolicy.Auto))
        assertSame(routes.direct, routes.factory.create(stream, HwdecPolicy.Auto), "a flat stream stays direct")
    }

    @Test
    fun aStreamTheGlRouteRefusesStaysDirectAndSaysWhy() = runBlocking {
        for (refuse in listOf<() -> VideoDecoder?>({ null }, { error("the decoder refused to tone map") })) {
            val routes = Routes(guard = true, gl = refuse)
            assertSame(routes.direct, routes.factory.create(stream, HwdecPolicy.Auto))
            assertEquals(1, routes.reasons.size)
            assertTrue(routes.reasons.single().contains("flash guard"), routes.reasons.single())
        }
    }

    @Test
    fun theWindowShowsThePictureUprightWithNoTurn() {
        assertContentEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), windowTexCoords(0, mirrored = false))
    }

    @Test
    fun aQuarterTurnPutsThePicturesTopLeftAtTheWindowsTopRight() {
        val coords = windowTexCoords(90, mirrored = false)
        // The window's top right corner, the last of the four, shows the picture's top left (0, 1).
        assertEquals(0f, coords[6])
        assertEquals(1f, coords[7])
        // And its bottom left, the first, shows the picture's bottom right (1, 0).
        assertEquals(1f, coords[0])
        assertEquals(0f, coords[1])
    }

    @Test
    fun turnsAndMirrorsMatchTheFrameLayoutRule() {
        // Mirror first, then turn clockwise: follow the picture's top left corner (0, 1).
        val expected = mapOf(
            (0 to false) to 2, (90 to false) to 3, (180 to false) to 1, (270 to false) to 0,
            // Mirrored, the top left goes to the top right first, then turns with it.
            (0 to true) to 3, (90 to true) to 1, (180 to true) to 0, (270 to true) to 2,
        )
        for ((key, corner) in expected) {
            val coords = windowTexCoords(key.first, key.second)
            assertEquals(0f, coords[corner * 2], "turn ${key.first} mirrored ${key.second}: s")
            assertEquals(1f, coords[corner * 2 + 1], "turn ${key.first} mirrored ${key.second}: t")
        }
    }
}
