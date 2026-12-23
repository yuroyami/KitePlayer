package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo
import android.media.MediaFormat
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

/** Which ordinary files the view's own MediaCodec decoder takes. */
class MediaCodecAdmissionTest {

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
