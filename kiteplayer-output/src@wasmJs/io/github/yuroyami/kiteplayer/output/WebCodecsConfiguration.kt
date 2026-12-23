package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.Vp9ChromaSubsampling

/**
 * What a browser `VideoDecoder` is configured with for one stream (#642): the codec string the
 * WebCodecs registry names, and the decoder configuration record when the packets carry their
 * parameter sets out of band.
 *
 * With an `avcC` or `hvcC` record the packets are length prefixed, as MP4 and Matroska store them,
 * and the record goes to the browser as `description`. Parameter sets in the stream itself, as in
 * MPEG-TS, mean Annex B packets and no description. An AV1 or VP9 decoder takes no description:
 * each keyframe carries what it needs.
 */
internal class WebCodecsConfig(
    val family: WebCodecsFamily,
    val codec: String,
    val description: ByteArray?,
)

/** The four codecs the web player hands to WebCodecs. */
internal enum class WebCodecsFamily {
    Av1,
    Avc,
    Hevc,
    Vp9,
}

/**
 * The WebCodecs configuration of [stream], or null when its codec is not one of the four, or when
 * its configuration is missing or malformed. A null keeps the stream on FFmpeg, which is always the
 * safe answer: a guessed codec string could configure a decoder that then fails at the first packet.
 */
internal fun webCodecsConfigOf(stream: PlayerStreamInfo): WebCodecsConfig? {
    val extradata = stream.codecExtradata?.takeIf { it.isNotEmpty() }
    return when (stream.codec.lowercase()) {
        "av1", "av01", "libdav1d" -> av1Config(extradata ?: return null)
        "h264", "avc", "avc1" -> avcConfig(extradata ?: return null)
        "hevc", "h265", "hev1", "hvc1" -> hevcConfig(extradata ?: return null)
        "vp9", "vp09" -> vp9Config(stream)
        else -> null
    }
}

/**
 * `av01.P.LLT.DD` from an `av1C` record: the profile, the level index of operating point 0 with its
 * tier, and the bit depth (AV1 codec ISO media file format binding, section 5).
 */
private fun av1Config(record: ByteArray): WebCodecsConfig? {
    if (record.size < 4 || record[0].u8() != 0x81) return null
    val profile = record[1].u8() ushr 5
    val level = record[1].u8() and 0x1F
    val flags = record[2].u8()
    val tier = if (flags and 0x80 != 0) "H" else "M"
    val depth = when {
        flags and 0x40 == 0 -> 8
        profile == 2 && flags and 0x20 != 0 -> 12
        else -> 10
    }
    return WebCodecsConfig(WebCodecsFamily.Av1, "av01.$profile.${level.twoDigits()}$tier.${depth.twoDigits()}", null)
}

/** `avc1.PPCCLL` from an `avcC` record, or from the first SPS of Annex B parameter sets. */
private fun avcConfig(extradata: ByteArray): WebCodecsConfig? {
    if (extradata[0].u8() == 1) {
        if (extradata.size < 7) return null
        return WebCodecsConfig(WebCodecsFamily.Avc, "avc1." + hex(extradata, 1, 3), extradata.copyOf())
    }
    val sps = annexBUnits(extradata).firstOrNull { it.isNotEmpty() && it[0].u8() and 0x1F == 7 } ?: return null
    if (sps.size < 4) return null
    return WebCodecsConfig(WebCodecsFamily.Avc, "avc1." + hex(sps, 1, 3), null)
}

/**
 * `hvc1.` followed by the profile space and profile, the compatibility flags in reverse bit order,
 * the tier and level, and the constraint bytes without the zero ones at the end (ISO/IEC 14496-15,
 * annex E), from an `hvcC` record or from the first SPS of Annex B parameter sets.
 */
private fun hevcConfig(extradata: ByteArray): WebCodecsConfig? {
    if (extradata.size >= 23 && extradata[0].u8() == 1) {
        val codec = hevcCodec(extradata, 1) ?: return null
        return WebCodecsConfig(WebCodecsFamily.Hevc, codec, extradata.copyOf())
    }
    val sps = annexBUnits(extradata).firstOrNull { it.size > 2 && (it[0].u8() ushr 1) and 0x3F == 33 } ?: return null
    // The NAL header is two bytes, then one byte of ids and sub-layer counts, then profile_tier_level.
    val rbsp = withoutEmulationPrevention(sps, 2)
    if (rbsp.size < 13) return null
    return WebCodecsConfig(WebCodecsFamily.Hevc, hevcCodec(rbsp, 1) ?: return null, null)
}

/** The codec string from the 12 bytes of a general profile_tier_level starting at [at]. */
private fun hevcCodec(bytes: ByteArray, at: Int): String? {
    if (bytes.size < at + 12) return null
    val first = bytes[at].u8()
    val space = when (first ushr 6) {
        0 -> ""
        1 -> "A"
        2 -> "B"
        else -> "C"
    }
    val tier = if (first and 0x20 != 0) "H" else "L"
    val profile = first and 0x1F
    var compatibility = 0L
    for (i in 0 until 4) compatibility = (compatibility shl 8) or bytes[at + 1 + i].u8().toLong()
    var reversed = 0L
    for (bit in 0 until 32) if (compatibility and (1L shl bit) != 0L) reversed = reversed or (1L shl (31 - bit))
    val constraints = (0 until 6).map { bytes[at + 5 + it].u8() }.dropLastWhile { it == 0 }
    val level = bytes[at + 11].u8()
    return buildString {
        append("hvc1.").append(space).append(profile)
        append('.').append(reversed.toString(16).uppercase())
        append('.').append(tier).append(level)
        constraints.forEach { append('.').append(it.toString(16).uppercase().padStart(2, '0')) }
    }
}

/**
 * `vp09.PP.LL.DD.CC.cp.tc.mc.FF` from what the container declares. A stream that names no level is
 * given level 4.1, which every browser takes for any size it can decode: the level only bounds the
 * stream, and the decoder reads the real figures from each keyframe.
 *
 * The last five fields are the chroma subsampling and the colour. A string without them means BT.709,
 * and Chromium lets the string win over the stream, so standard definition came out with the wrong
 * matrix (#1405).
 */
private fun vp9Config(stream: PlayerStreamInfo): WebCodecsConfig {
    val declared = stream.vp9
    val profile = declared?.profile?.number ?: 0
    val level = declared?.level?.code ?: 41
    val depth = declared?.bitDepth?.bits ?: if (profile >= 2) 10 else 8
    val chroma = when (declared?.chromaSubsampling) {
        Vp9ChromaSubsampling.Yuv422 -> 2
        Vp9ChromaSubsampling.Yuv444 -> 3
        // Chroma at the top left of each four samples, which is what a string without the field means.
        else -> 1
    }
    val color = webColorOf(stream)
    val fields = listOf(
        profile, level, depth, chroma,
        h273(color.primaries), h273(color.transfer), h273(color.matrix), if (color.fullRange) 1 else 0,
    )
    return WebCodecsConfig(WebCodecsFamily.Vp9, "vp09." + fields.joinToString(".") { it.twoDigits() }, null)
}

/** The colour of [stream] with each field that the file leaves out guessed from the picture's size, as FFmpeg's route does. */
internal fun webColorOf(stream: PlayerStreamInfo): ColorSpaceInfo {
    val guess = ColorSpaceInfo.guessFor(stream.videoSize?.width ?: 0, stream.videoSize?.height ?: 0)
    val stated = stream.colorSpace ?: return guess
    return stated.copy(
        matrix = stated.matrix.takeUnless { it == ColorMatrix.Unspecified } ?: guess.matrix,
        primaries = stated.primaries.takeUnless { it == ColorPrimaries.Unspecified } ?: guess.primaries,
        transfer = stated.transfer.takeUnless { it == ColorTransfer.Unspecified } ?: guess.transfer,
    )
}

/** The names WebCodecs gives the colour of [stream]: primaries, transfer and matrix. An empty one has no name there. */
internal fun webColorNames(color: ColorSpaceInfo): Triple<String, String, String> = Triple(
    when (color.primaries) {
        ColorPrimaries.Bt709 -> "bt709"
        ColorPrimaries.Bt470bg -> "bt470bg"
        ColorPrimaries.Bt601, ColorPrimaries.Smpte170m, ColorPrimaries.Smpte240m -> "smpte170m"
        ColorPrimaries.Bt2020 -> "bt2020"
        ColorPrimaries.DisplayP3 -> "smpte432"
        else -> ""
    },
    when (color.transfer) {
        // One curve under four names.
        ColorTransfer.Bt709, ColorTransfer.Bt2020Ten, ColorTransfer.Bt2020Twelve -> "bt709"
        ColorTransfer.Bt601 -> "smpte170m"
        ColorTransfer.Srgb -> "iec61966-2-1"
        ColorTransfer.Linear -> "linear"
        ColorTransfer.Pq -> "pq"
        ColorTransfer.Hlg -> "hlg"
        else -> ""
    },
    when (color.matrix) {
        ColorMatrix.Identity -> "rgb"
        ColorMatrix.Bt709 -> "bt709"
        ColorMatrix.Bt470bg -> "bt470bg"
        ColorMatrix.Bt601, ColorMatrix.Smpte170m -> "smpte170m"
        ColorMatrix.Bt2020Ncl -> "bt2020-ncl"
        else -> ""
    },
)

/** The code points of ITU-T H.273, which the VP9 string carries. */
private fun h273(primaries: ColorPrimaries): Int = when (primaries) {
    ColorPrimaries.Unspecified -> 2
    ColorPrimaries.Bt709 -> 1
    ColorPrimaries.Bt470m -> 4
    ColorPrimaries.Bt470bg -> 5
    ColorPrimaries.Bt601, ColorPrimaries.Smpte170m -> 6
    ColorPrimaries.Smpte240m -> 7
    ColorPrimaries.Film -> 8
    ColorPrimaries.Bt2020 -> 9
    ColorPrimaries.SmpteSt428 -> 10
    ColorPrimaries.DciP3 -> 11
    ColorPrimaries.DisplayP3 -> 12
}

private fun h273(transfer: ColorTransfer): Int = when (transfer) {
    ColorTransfer.Unspecified -> 2
    ColorTransfer.Bt709 -> 1
    ColorTransfer.Gamma22 -> 4
    ColorTransfer.Gamma28 -> 5
    ColorTransfer.Bt601 -> 6
    ColorTransfer.Smpte240m -> 7
    ColorTransfer.Linear -> 8
    ColorTransfer.Log -> 9
    ColorTransfer.LogSqrt -> 10
    ColorTransfer.Iec6196624 -> 11
    ColorTransfer.Bt1361Ecg -> 12
    ColorTransfer.Srgb -> 13
    ColorTransfer.Bt2020Ten -> 14
    ColorTransfer.Bt2020Twelve -> 15
    ColorTransfer.Pq -> 16
    ColorTransfer.SmpteSt428 -> 17
    ColorTransfer.Hlg -> 18
}

private fun h273(matrix: ColorMatrix): Int = when (matrix) {
    ColorMatrix.Identity -> 0
    ColorMatrix.Bt709 -> 1
    ColorMatrix.Unspecified -> 2
    ColorMatrix.Fcc -> 4
    ColorMatrix.Bt470bg -> 5
    ColorMatrix.Bt601, ColorMatrix.Smpte170m -> 6
    ColorMatrix.Smpte240m -> 7
    ColorMatrix.YCgCo -> 8
    ColorMatrix.Bt2020Ncl -> 9
    ColorMatrix.Bt2020Cl -> 10
    ColorMatrix.ICtCp -> 14
}

/** The NAL units of Annex B bytes, each without its start code. */
private fun annexBUnits(bytes: ByteArray): List<ByteArray> {
    val starts = mutableListOf<Int>()
    var i = 0
    while (i + 2 < bytes.size) {
        if (bytes[i].u8() == 0 && bytes[i + 1].u8() == 0 && bytes[i + 2].u8() == 1) {
            starts += i + 3
            i += 3
        } else {
            i++
        }
    }
    return starts.mapIndexed { index, start ->
        var end = if (index + 1 < starts.size) starts[index + 1] - 3 else bytes.size
        while (end > start && bytes[end - 1].u8() == 0) end--
        bytes.copyOfRange(start, end)
    }
}

/** The payload of a NAL unit from [from], with each emulation prevention byte taken out. */
private fun withoutEmulationPrevention(unit: ByteArray, from: Int): ByteArray {
    val out = ArrayList<Byte>(unit.size)
    var zeros = 0
    for (i in from until unit.size) {
        val b = unit[i].u8()
        if (zeros >= 2 && b == 3) {
            zeros = 0
            continue
        }
        zeros = if (b == 0) zeros + 1 else 0
        out += b.toByte()
    }
    return out.toByteArray()
}

private fun hex(bytes: ByteArray, from: Int, count: Int): String =
    (from until from + count).joinToString("") { bytes[it].u8().toString(16).uppercase().padStart(2, '0') }

private fun Int.twoDigits(): String = toString().padStart(2, '0')

private fun Byte.u8(): Int = toInt() and 0xFF
