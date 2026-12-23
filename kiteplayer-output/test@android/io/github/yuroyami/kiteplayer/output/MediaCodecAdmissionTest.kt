package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.Vp9BitDepth
import io.github.yuroyami.kiteplayer.spi.Vp9ChromaSubsampling
import io.github.yuroyami.kiteplayer.spi.Vp9CodecConfiguration
import io.github.yuroyami.kiteplayer.spi.Vp9Profile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which ordinary files the view's own MediaCodec decoder takes. */
class MediaCodecAdmissionTest {

    /** What FFmpeg reports of a VP9 file: a profile and no level (#1505). */
    @Test
    fun aVp9StreamWithNoLevelIsTaken() {
        val probed = Vp9CodecConfiguration(
            profile = Vp9Profile.Profile0,
            level = null,
            bitDepth = Vp9BitDepth.Eight,
            chromaSubsampling = Vp9ChromaSubsampling.Yuv420,
        )
        val parsed = assertNotNull(parseMediaCodecConfiguration("vp9", null, probed))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Profile0, parsed.profile)
    }

    /** The parameter sets of an H.264 transport stream, as FFmpeg 6.1 gives them (#1506). */
    @Test
    fun h264FromATransportStreamIsTaken() {
        val extradata = hex(H264_BASELINE)
        val parsed = assertNotNull(parseMediaCodecConfiguration("h264", extradata))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline, parsed.profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel31, parsed.level)
        assertEquals(8, parsed.bitDepth)
        val csd = assertNotNull(parsed.csd)
        assertContentEquals(extradata.copyOfRange(0, 28), csd.csd0)
        assertContentEquals(extradata.copyOfRange(28, extradata.size), csd.csd1)
    }

    /** The same for HEVC, whose three parameter sets go in one buffer (#1506). */
    @Test
    fun hevcFromATransportStreamIsTaken() {
        val parsed = assertNotNull(parseMediaCodecConfiguration("hevc", hex(HEVC_MAIN)))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, parsed.profile)
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31, parsed.level)
        assertEquals(8, parsed.bitDepth)
        assertContentEquals(hex(HEVC_MAIN), assertNotNull(parsed.csd).csd0)

        val main10 = assertNotNull(parseMediaCodecConfiguration("hevc", hex(HEVC_MAIN_10)))
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, main10.profile)
        assertEquals(10, main10.bitDepth)
    }

    /** An untagged file keeps this library's guess, which Android's own default does not share (#1401). */
    @Test
    fun anUntaggedStreamNamesTheGuessedStandard() {
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, mediaCodecColorHints(ColorSpaceInfo.guessFor(3840, 2160)).standard)
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, mediaCodecColorHints(ColorSpaceInfo.guessFor(1920, 1080)).standard)
        assertTrue(
            mediaCodecColorHints(ColorSpaceInfo.guessFor(960, 540)).standard in
                setOf(MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC),
        )
        assertNull(mediaCodecColorHints(ColorSpaceInfo.guessFor(3840, 2160)).range, "a guessed range is not sent")
    }

    /** The tags of ordinary files, which the software path shows no better (#1408). */
    @Test
    fun standardRangeTagsWithNoAndroidKeyAreTaken() {
        fun tagged(primaries: ColorPrimaries, transfer: ColorTransfer, matrix: ColorMatrix) =
            ColorSpaceInfo(matrix = matrix, primaries = primaries, transfer = transfer)

        val pal = tagged(ColorPrimaries.Bt470bg, ColorTransfer.Bt709, ColorMatrix.Smpte170m)
        assertEquals(MediaFormat.COLOR_STANDARD_BT601_PAL, mediaCodecColorHints(pal).standard)
        val taken = listOf(
            pal,
            tagged(ColorPrimaries.Bt470bg, ColorTransfer.Gamma28, ColorMatrix.Bt470bg),
            tagged(ColorPrimaries.Bt709, ColorTransfer.Srgb, ColorMatrix.Bt709),
            tagged(ColorPrimaries.Bt709, ColorTransfer.Bt709, ColorMatrix.Smpte170m),
            tagged(ColorPrimaries.DisplayP3, ColorTransfer.Bt709, ColorMatrix.Bt709),
            tagged(ColorPrimaries.Bt470bg, ColorTransfer.Bt709, ColorMatrix.Bt709).copy(primariesSpecified = false),
        )
        for (color in taken) assertTrue(canRepresentMediaCodecColorExactly(color), "$color")

        val refused = listOf(
            tagged(ColorPrimaries.Bt2020, ColorTransfer.Bt2020Ten, ColorMatrix.Bt2020Cl),
            tagged(ColorPrimaries.Bt709, ColorTransfer.Log, ColorMatrix.Bt709),
            tagged(ColorPrimaries.Bt709, ColorTransfer.LogSqrt, ColorMatrix.Bt709),
            tagged(ColorPrimaries.DisplayP3, ColorTransfer.Pq, ColorMatrix.Bt2020Ncl),
        )
        for (color in refused) assertFalse(canRepresentMediaCodecColorExactly(color), "$color")
    }

    /** Untagged 576 line video opens as 480 line video does, with no tone map request (#1422). */
    @Test
    fun untaggedStandardDefinitionAsksForNoTransfer() {
        // The guess of KiteFFmpeg for 481 to 576 lines.
        val pal = ColorSpaceInfo(
            matrix = ColorMatrix.Bt470bg,
            primaries = ColorPrimaries.Bt470bg,
            transfer = ColorTransfer.Bt709,
            rangeSpecified = false,
            matrixSpecified = false,
            primariesSpecified = false,
            transferSpecified = false,
        )
        for (guess in listOf(pal, ColorSpaceInfo.guessFor(720, 576), ColorSpaceInfo.guessFor(960, 540), ColorSpaceInfo.guessFor(720, 480))) {
            val contract = assertNotNull(
                composeMediaCodecOutputContract(
                    MediaCodecStreamRequirement(
                        mime = MediaFormat.MIMETYPE_VIDEO_AVC,
                        profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                        level = MediaCodecInfo.CodecProfileLevel.AVCLevel3,
                        bitDepth = 8,
                        colorSpace = guess,
                    ),
                    sdkInt = 31,
                ),
            )
            assertNull(contract.requestedColorTransfer, "$guess")
        }
    }

    private companion object {
        const val H264_BASELINE =
            "0000016742c01fd9005005bb011000000300100000030320f18324800000000168cb83cb20"
        const val HEVC_MAIN =
            "00000140010c01ffff01600000030090000003000003005d95980900000001420101016000000300" +
                "90000003000003005da00280802d165959a4932bc05a020000030002000003003c10000000014401" +
                "c172b46240"
        const val HEVC_MAIN_10 =
            "00000140010c01ffff02200000030090000003000003005d95980900000001420101022000000300" +
                "90000003000003005da00280802d1365959a4932bc05a020000003002000000303c1000000014401" +
                "c172b46240"

        fun hex(text: String): ByteArray {
            val digits = text.filterNot { it.isWhitespace() }
            return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
