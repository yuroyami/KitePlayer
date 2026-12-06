package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.HardwareAccel
import kotlin.test.Test
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which codecs the Apple axis asks VideoToolbox for, pinned per codec.
 *
 * The Android twin of this test exists and this one did not, which is how av1 stayed unrouted while
 * the hwaccel sat compiled in the archive. Route tables are data, and untested data drifts.
 */
class AppleDecoderSelectionTest {

    private val videoToolbox = HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox)

    /** By name, because FFmpeg finds dav1d first for AV1 and dav1d cannot take the attach. */
    private val videoToolboxAv1 =
        HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox, decoder = DecoderId("av1"))

    private fun routeOf(codec: String, policy: HwdecPolicy = HwdecPolicy.Auto): HardwareRoute? =
        platformDecoderSelection(codec, policy).hardware

    @Test
    fun everyEligibleCodecAndAliasReachesVideoToolbox() {
        listOf(
            "h264", "H264", "avc1",
            "hevc", "HEVC", "h265", "hev1",
        ).forEach { codec ->
            assertEquals(videoToolbox, routeOf(codec), "$codec must route to VideoToolbox")
        }
        listOf("av1", "AV1", " av1 ").forEach { codec ->
            assertEquals(videoToolboxAv1, routeOf(codec), "$codec must route to VideoToolbox on FFmpeg's own decoder")
        }
    }

    /**
     * An eligible AV1 route still authorises the software attempt, because a device before A17 Pro
     * refuses the attach. The software attempt opens the decoder FFmpeg finds first, which is dav1d.
     */
    @Test
    fun av1RidesTheOrdinaryFallbackContract() {
        val auto = platformDecoderSelection("av1", HwdecPolicy.Auto)
        assertEquals(videoToolboxAv1, auto.hardware)
        assertTrue(auto.mayFallback)

        val required = platformDecoderSelection("av1", HwdecPolicy.Require)
        assertEquals(videoToolboxAv1, required.hardware)
        assertTrue(required.requiresHardware)
    }

    /**
     * VP9 routes to VideoToolbox only where VideoToolbox says it decodes VP9 after the supplemental
     * decoder is registered (#643). That is never on iOS, because the VP9 hwaccel is built for macOS only.
     */
    @Test
    fun vp9FollowsTheVideoToolboxProbe() {
        @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
        val macos = Platform.osFamily == OsFamily.MACOSX
        println("VideoToolbox decodes VP9 in hardware: $videoToolboxDecodesVp9")
        if (!macos) assertFalse(videoToolboxDecodesVp9, "only macOS builds the VP9 hwaccel")
        listOf("vp9", "VP9", "vp09").forEach { codec ->
            assertEquals(if (videoToolboxDecodesVp9) videoToolbox else null, routeOf(codec), codec)
        }
        assertNull("vp9".videoToolboxRoute(), "the table alone never claims VP9")
        assertEquals(videoToolbox, "vp9".videoToolboxRoute(vp9 = true))
    }

    @Test
    fun ineligibleCodecsAndDisabledPolicyStaySoftware() {
        listOf("vp8", "mpeg4", "mpeg2video", "prores").forEach { codec ->
            assertNull(routeOf(codec), "$codec must stay software on Apple")
        }
        assertNull(routeOf("av1", HwdecPolicy.Off))
        assertNull(routeOf("h264", HwdecPolicy.Off))
        assertNull(routeOf("av1", HwdecPolicy.Prefer(listOf(HwdecKind.MediaCodec))))
        assertEquals(
            videoToolboxAv1,
            routeOf("av1", HwdecPolicy.Prefer(listOf(HwdecKind.VideoToolbox))),
        )
    }

    /**
     * The AudioToolbox table, pinned per codec so the short list stays a decision and not a drift.
     */
    @Test
    fun audioToolboxIsNamedForExactlyTheFourOffloadCodecs() {
        mapOf(
            "aac" to "aac_at",
            "AAC" to "aac_at",
            "alac" to "alac_at",
            "ac3" to "ac3_at",
            "eac3" to "eac3_at",
        ).forEach { (codec, expected) ->
            assertEquals(DecoderId(expected), platformAudioDecoder(codec), "$codec must name $expected")
        }

        // Deliberate omissions, each for a reason recorded next to the table itself.
        listOf("mp3", "mp2", "mp1", "pcm_alaw", "pcm_mulaw", "amr_nb", "gsm_ms", "ilbc", "flac", "opus", "vorbis")
            .forEach { codec ->
                assertNull(platformAudioDecoder(codec), "$codec must decode in software")
            }
    }
}
