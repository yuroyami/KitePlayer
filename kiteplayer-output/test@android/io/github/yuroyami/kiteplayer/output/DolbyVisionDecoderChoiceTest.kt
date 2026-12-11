package io.github.yuroyami.kiteplayer.output

import android.media.MediaCodecInfo.CodecProfileLevel
import io.github.yuroyami.kiteplayer.DolbyVisionInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which `video/dolby-vision` decoder the direct MediaCodec path takes, from a faked codec list (#485). */
class DolbyVisionDecoderChoiceTest {
    private val profile5Uhd30 = DolbyVisionInfo(profile = 5, level = 7, baseLayerCompatibility = 0)
    private val dv = "video/dolby-vision"

    private fun decoder(
        name: String,
        vararg levels: Pair<Int, Int>,
        encoder: Boolean = false,
        types: List<String> = listOf(dv),
    ) = ListedDecoder(name, encoder, types) { mime -> if (mime.equals(dv, ignoreCase = true)) levels.toList() else emptyList() }

    @Test
    fun aListedDecoderThatCoversTheStreamIsPicked() {
        val choice = chooseDolbyVisionDecoder(
            profile5Uhd30,
            listOf(
                decoder("c2.android.hevc.decoder", types = listOf("video/hevc")),
                decoder("c2.vendor.dolby.decoder", CodecProfileLevel.DolbyVisionProfileDvheStn to CodecProfileLevel.DolbyVisionLevelUhd60),
            ),
        )
        assertEquals(
            DolbyVisionDecoderChoice("c2.vendor.dolby.decoder", CodecProfileLevel.DolbyVisionProfileDvheStn, CodecProfileLevel.DolbyVisionLevelUhd30),
            choice,
        )
    }

    @Test
    fun aDecoderWithALowerLevelIsNotPicked() {
        val choice = chooseDolbyVisionDecoder(
            profile5Uhd30,
            listOf(decoder("c2.vendor.dolby.decoder", CodecProfileLevel.DolbyVisionProfileDvheStn to CodecProfileLevel.DolbyVisionLevelFhd60)),
        )
        assertNull(choice)
    }

    @Test
    fun aDecoderForAnotherProfileIsNotPicked() {
        val choice = chooseDolbyVisionDecoder(
            profile5Uhd30,
            listOf(decoder("c2.vendor.dolby.decoder", CodecProfileLevel.DolbyVisionProfileDvheSt to CodecProfileLevel.DolbyVisionLevelUhd60)),
        )
        assertNull(choice)
    }

    @Test
    fun anEmptyListOrAnEncoderKeepsTheRefusal() {
        assertNull(chooseDolbyVisionDecoder(profile5Uhd30, emptyList()))
        assertNull(
            chooseDolbyVisionDecoder(
                profile5Uhd30,
                listOf(decoder("c2.vendor.dolby.encoder", CodecProfileLevel.DolbyVisionProfileDvheStn to CodecProfileLevel.DolbyVisionLevelUhd60, encoder = true)),
            ),
        )
    }

    @Test
    fun profileTenOnAv1MapsToItsOwnConstant() {
        val profile10 = DolbyVisionInfo(profile = 10, level = 6, baseLayerCompatibility = 0)
        val choice = chooseDolbyVisionDecoder(
            profile10,
            listOf(decoder("c2.vendor.dolby.av1", CodecProfileLevel.DolbyVisionProfileDvav110 to CodecProfileLevel.DolbyVisionLevelUhd24)),
        )
        assertEquals(CodecProfileLevel.DolbyVisionProfileDvav110, choice?.profile)
        assertEquals(CodecProfileLevel.DolbyVisionLevelUhd24, choice?.level)
    }

    @Test
    fun aLevelAndroidDoesNotNameIsRefused() {
        assertNull(androidDolbyVisionLevel(13))
        assertNull(
            chooseDolbyVisionDecoder(
                DolbyVisionInfo(profile = 5, level = 13, baseLayerCompatibility = 0),
                listOf(decoder("c2.vendor.dolby.decoder", CodecProfileLevel.DolbyVisionProfileDvheStn to CodecProfileLevel.DolbyVisionLevel8k60)),
            ),
        )
    }
}
