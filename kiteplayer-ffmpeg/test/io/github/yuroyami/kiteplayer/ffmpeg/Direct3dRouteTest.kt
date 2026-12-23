package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.HardwareAccel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which codecs Windows asks Direct3D 11 for (#101), pinned per codec as the Apple and Android tables
 * are. Route tables are data, and untested data drifts.
 */
class Direct3dRouteTest {

    private val direct3d = HardwareRoute.Accel(HardwareAccel.D3d11va, HwdecKind.D3d11va)

    @Test
    fun everyCodecTheLibraryAttachesReachesDirect3d() {
        listOf("h264", "H264", "avc1", " hevc ", "h265", "hev1", "vp9", "VP9", "mpeg2video", "vc1", "wmv3").forEach { codec ->
            assertEquals(direct3d, codec.d3d11vaRoute(), "$codec must route to Direct3D 11")
        }
    }

    /** By name, because FFmpeg finds dav1d first for AV1 and dav1d cannot take the attach (#643). */
    @Test
    fun av1ReachesDirect3dOnFFmpegsOwnDecoder() {
        val av1 = HardwareRoute.Accel(HardwareAccel.D3d11va, HwdecKind.D3d11va, decoder = DecoderId("av1"))
        listOf("av1", "AV1", " av1 ").forEach { codec -> assertEquals(av1, codec.d3d11vaRoute(), codec) }
        assertTrue(decoderSelection(HwdecPolicy.Auto, "av1".d3d11vaRoute()).mayFallback, "dav1d must still play it")
    }

    /** The frames the player holds used up the decoder's surfaces, and it moved to the CPU (#1219). */
    @Test
    fun aDirect3dDecoderGetsASurfaceForEachFrameThePlayerHolds() {
        assertEquals(mapOf("extra_hw_frames" to "6"), routeDecoderOptions(emptyMap(), HardwareAccel.D3d11va))
        assertEquals(
            mapOf("threads" to "2", "extra_hw_frames" to "6"),
            routeDecoderOptions(mapOf("threads" to "2"), HardwareAccel.D3d11va),
        )
        val own = mapOf("extra_hw_frames" to "12")
        assertEquals(own, routeDecoderOptions(own, HardwareAccel.D3d11va), "the backend's own value wins")
        assertEquals(emptyMap(), routeDecoderOptions(emptyMap(), HardwareAccel.VideoToolbox))
        assertEquals(emptyMap(), routeDecoderOptions(emptyMap(), null), "software")
    }

    @Test
    fun codecsTheLibraryDoesNotAttachStaySoftware() {
        listOf("vp8", "mpeg4", "prores", "mjpeg", "theora", "").forEach { codec ->
            assertNull(codec.d3d11vaRoute(), "$codec must decode in software on Windows")
        }
    }

    @Test
    fun aDirect3dRouteRidesTheOrdinaryPolicyTable() {
        val auto = decoderSelection(HwdecPolicy.Auto, "h264".d3d11vaRoute())
        assertEquals(direct3d, auto.hardware)
        assertTrue(auto.mayFallback, "a machine without a usable device must still play in software")
        assertFalse(auto.requiresHardware)

        val required = decoderSelection(HwdecPolicy.Require, "hevc".d3d11vaRoute())
        assertEquals(direct3d, required.hardware)
        assertFalse(required.mayFallback)

        assertEquals(direct3d, decoderSelection(HwdecPolicy.Prefer(listOf(HwdecKind.D3d11va)), "vp9".d3d11vaRoute()).hardware)
        assertNull(decoderSelection(HwdecPolicy.Prefer(listOf(HwdecKind.VideoToolbox)), "vp9".d3d11vaRoute()).hardware)
        assertNull(decoderSelection(HwdecPolicy.Off, "h264".d3d11vaRoute()).hardware)
    }

    /**
     * A frame of these kinds is read through its downloaded copy, so a renderer that reads planes
     * can draw it. CUDA and VA-API joined with the Linux routes (#695).
     */
    @Test
    fun videoToolboxDirect3dCudaAndVaapiFramesDownloadToMemory() {
        val downloading = setOf(
            HwSurfaceKind.CoreVideoPixelBuffer,
            HwSurfaceKind.D3d11Texture,
            HwSurfaceKind.CudaDevicePointer,
            HwSurfaceKind.VaapiSurface,
        )
        HwSurfaceKind.entries.forEach { kind ->
            assertEquals(kind in downloading, kind.downloadsToMemory(), "$kind")
        }
    }

    /** The Linux routes download lazily, as Direct3D 11 does, so the status says zero copy until a renderer reads (#695). */
    @Test
    fun theLinuxRoutesDownloadLazily() {
        HwdecKind.entries.forEach { kind ->
            val lazily = kind in setOf(HwdecKind.VideoToolbox, HwdecKind.D3d11va, HwdecKind.Nvdec, HwdecKind.Vaapi)
            assertEquals(lazily, kind.downloadsLazily(), "$kind")
        }
    }
}
