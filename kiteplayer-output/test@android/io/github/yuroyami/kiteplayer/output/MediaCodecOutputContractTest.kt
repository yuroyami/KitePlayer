package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaCodecOutputContractTest {
    @Test
    fun hdrToneMapUsesThePlatformBt709LimitedOutputContract() {
        listOf(ColorTransfer.Pq, ColorTransfer.Hlg).forEach { transfer ->
            val source = ColorSpaceInfo(
                matrix = ColorMatrix.Bt2020Ncl,
                primaries = ColorPrimaries.Bt2020,
                transfer = transfer,
            )
            val contract = requireNotNull(
                composeMediaCodecOutputContract(requirement(source), sdkInt = 31),
            )

            assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, contract.requestedColorTransfer)
            assertEquals(ColorSpaceInfo(), contract.trustedOutputColor)
            assertTrue(
                requireNotNull(contract.validateOutput).invoke(
                    MediaCodecOutputColor(ColorSpaceInfo(), reliable = true),
                ),
            )
            assertFalse(
                contract.validateOutput.invoke(
                    MediaCodecOutputColor(
                        source.copy(transfer = ColorTransfer.Bt2020Ten),
                        reliable = true,
                    ),
                ),
                "tone-mapped output must not retain BT.2020 primaries",
            )
            assertFalse(
                contract.validateOutput.invoke(
                    MediaCodecOutputColor(ColorSpaceInfo(fullRange = true), reliable = true),
                ),
                "the platform tone-map contract is limited range",
            )
        }
    }

    /** A guess is as good as a declaration here: the codec hears it, and what it reports wins (#1422). */
    @Test
    fun aStandardRangeGuessIsKeptAndWhatTheCodecReportsWins() {
        val guess = ColorSpaceInfo.guessFor(720, 576)
        val contract = requireNotNull(composeMediaCodecOutputContract(requirement(guess), sdkInt = 31))
        assertNull(contract.requestedColorTransfer)
        assertNull(contract.trustedOutputColor)

        val silent = mediaCodecOutputColorFromCodes(
            standard = 0,
            transferCode = 0,
            range = 0,
            fallback = guess,
            outputContract = contract,
            sourceColorDeclared = true,
        )
        assertEquals(guess, silent.colorSpace)
        assertTrue(requireNotNull(contract.validateOutput).invoke(silent))

        val bt709 = mediaCodecOutputColorFromCodes(
            standard = MediaFormat.COLOR_STANDARD_BT709,
            transferCode = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            range = MediaFormat.COLOR_RANGE_LIMITED,
            fallback = guess,
            outputContract = contract,
            sourceColorDeclared = true,
        )
        assertEquals(ColorSpaceInfo(), bt709.colorSpace)
        assertTrue(contract.validateOutput.invoke(bt709))
    }

    @Test
    fun unknownColorCodesNeverBecomeExplicitEvidence() {
        val contract = MediaCodecOutputContract()
        val fallback = ColorSpaceInfo.Unspecified

        val detected = mediaCodecOutputColorFromCodes(
            standard = Int.MAX_VALUE,
            transferCode = Int.MAX_VALUE,
            range = Int.MAX_VALUE,
            fallback = fallback,
            outputContract = contract,
            sourceColorDeclared = false,
        )

        assertFalse(detected.reliable)
        assertEquals(fallback, detected.colorSpace)
        assertFalse(detected.colorSpace.rangeSpecified)
        assertFalse(isRecognizedMediaCodecColorStandard(0))
        assertFalse(isRecognizedMediaCodecColorTransfer(0))
        assertFalse(isRecognizedMediaCodecColorRange(0))
    }

    @Test
    fun directPreservationRequiresBothGpuAndMediaCodecColorRepresentation() {
        val srgb = ColorSpaceInfo(transfer = ColorTransfer.Srgb)
        assertTrue(isComposeGpuColorRepresentable(srgb))
        assertTrue(canRepresentMediaCodecColorExactly(srgb), "the codec reads the tags itself (#1408)")
        assertNull(requireNotNull(composeMediaCodecOutputContract(requirement(srgb), sdkInt = 31)).requestedColorTransfer)
    }

    @Test
    fun entirelyUnspecifiedInputNeverBecomesTrustedToneMapMetadata() {
        val contract = requireNotNull(
            composeMediaCodecOutputContract(requirement(ColorSpaceInfo.Unspecified), sdkInt = 31),
        )

        assertNull(contract.requestedColorTransfer)
        assertNull(contract.trustedOutputColor)
        assertFalse(
            requireNotNull(contract.validateOutput)
                .invoke(MediaCodecOutputColor(ColorSpaceInfo.Unspecified, reliable = true)),
        )
    }

    /** A stream that names nothing opens with the guess for its size, and keeps a range it states. */
    @Test
    fun aStreamThatNamesNoColourOpensWithTheGuess() {
        val size = VideoSize(720, 576)
        assertEquals(ColorSpaceInfo.guessFor(720, 576), colorOrGuess(null, size))
        assertEquals(ColorSpaceInfo.guessFor(720, 576), colorOrGuess(ColorSpaceInfo.Unspecified, size))
        val fullRange = colorOrGuess(ColorSpaceInfo.Unspecified.copy(fullRange = true, rangeSpecified = true), size)
        assertTrue(fullRange.fullRange && fullRange.rangeSpecified)
        val stated = ColorSpaceInfo(transfer = ColorTransfer.Pq)
        assertEquals(stated, colorOrGuess(stated, size))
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
