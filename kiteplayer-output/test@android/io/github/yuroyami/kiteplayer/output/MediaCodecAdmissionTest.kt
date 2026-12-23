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

    /** With no level in the file, the size, the rate and the bitrate choose what a decoder must cover (#1505). */
    @Test
    fun theLowestVp9LevelHoldsTheSizeTheRateAndTheBitrate() {
        fun level(width: Int, height: Int, rate: Double?, bitrate: Long? = null) = lowestVp9Level(width, height, rate, bitrate)
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level31, level(1280, 720, 30.0))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level4, level(1920, 1080, null))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level41, level(1920, 1080, 60.02))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level41, level(1920, 1080, 30.0, bitrate = 25_000_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level51, level(3840, 2160, 60.0))
        assertNull(level(20_000, 100, 30.0))
    }

    /** A record and the stream that disagree are refused still, and one that is silent is not a conflict. */
    @Test
    fun onlyAVp9DisagreementIsRefused() {
        val typed = Vp9CodecConfiguration(
            profile = Vp9Profile.Profile0,
            level = null,
            bitDepth = Vp9BitDepth.Eight,
            chromaSubsampling = Vp9ChromaSubsampling.Yuv420,
        )
        // WebM CodecPrivate features: id, length, value. Feature 1 is the profile and 2 the level.
        val level41 = assertNotNull(parseMediaCodecConfiguration("vp9", byteArrayOf(2, 1, 41), typed))
        assertEquals(MediaCodecInfo.CodecProfileLevel.VP9Level41, level41.level)
        assertNull(assertNotNull(parseMediaCodecConfiguration("vp9", byteArrayOf(1, 1, 0), typed)).level)
        assertNull(parseMediaCodecConfiguration("vp9", byteArrayOf(1, 1, 2), typed))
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
}
