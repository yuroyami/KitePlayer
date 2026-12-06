package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.HardwareAccel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The desktop JVM picks its hardware routes by the operating system it runs on (#101, #695). */
class DesktopJvmRouteTest {

    private val direct3d = HardwareRoute.Accel(HardwareAccel.D3d11va, HwdecKind.D3d11va)
    private val videoToolbox = HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox)
    private val nvdec = HardwareRoute.Accel(HardwareAccel.Cuda, HwdecKind.Nvdec)
    private val vaapi = HardwareRoute.Accel(HardwareAccel.Vaapi, HwdecKind.Vaapi)

    @Test
    fun windowsAsksDirect3dForTheCodecsItAttaches() {
        listOf("Windows 11", "Windows 10", "Windows Server 2022").forEach { os ->
            assertEquals(listOf(direct3d), desktopJvmRoutes("h264", os), os)
            assertEquals(listOf(direct3d), desktopJvmRoutes("vc1", os), os)
            assertEquals(listOf(direct3d.copy(decoder = DecoderId("av1"))), desktopJvmRoutes("av1", os), os)
            assertEquals(emptyList(), desktopJvmRoutes("vp8", os), os)
        }
    }

    @Test
    fun macAsksVideoToolboxAsBefore() {
        assertEquals(listOf(videoToolbox), desktopJvmRoutes("hevc", "Mac OS X"))
        // The JVM cannot ask VideoToolbox whether it decodes VP9, so VP9 stays software there (#643).
        assertEquals(emptyList(), desktopJvmRoutes("vp9", "Mac OS X"))
    }

    @Test
    fun linuxAsksNvdecThenVaapiForTheCodecsBothAttach() {
        listOf("h264", "H264", "avc1", " hevc ", "h265", "hev1", "vp8", "vp9", "mpeg2video", "vc1", "wmv3").forEach { codec ->
            assertEquals(listOf(nvdec, vaapi), desktopJvmRoutes(codec, "Linux"), codec)
        }
    }

    /** By name, because FFmpeg finds dav1d first for AV1 and dav1d cannot take the attach (#643). */
    @Test
    fun linuxAsksForAv1OnFFmpegsOwnDecoder() {
        val av1 = DecoderId("av1")
        assertEquals(listOf(nvdec.copy(decoder = av1), vaapi.copy(decoder = av1)), desktopJvmRoutes("av1", "Linux"))
    }

    @Test
    fun linuxDecodesOtherCodecsInSoftware() {
        listOf("mpeg4", "h263", "vvc", "mjpeg", "prores", "theora", "").forEach { codec ->
            assertTrue(desktopJvmRoutes(codec, "Linux").isEmpty(), "$codec must decode in software on Linux")
        }
    }

    @Test
    fun everyOtherSystemStaysSoftware() {
        listOf("FreeBSD", "SunOS", "").forEach { os ->
            assertTrue(desktopJvmRoutes("h264", os).isEmpty(), "'$os' must decode in software")
        }
    }
}
