package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo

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
 * `vp09.PP.LL.DD` from what the container declares. A stream that names no level is given level 4.1,
 * which every browser takes for any size it can decode: the level only bounds the stream, and the
 * decoder reads the real figures from each keyframe.
 */
private fun vp9Config(stream: PlayerStreamInfo): WebCodecsConfig {
    val declared = stream.vp9
    val profile = declared?.profile?.number ?: 0
    val level = declared?.level?.code ?: 41
    val depth = declared?.bitDepth?.bits ?: if (profile >= 2) 10 else 8
    return WebCodecsConfig(WebCodecsFamily.Vp9, "vp09.${profile.twoDigits()}.${level.twoDigits()}.${depth.twoDigits()}", null)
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
