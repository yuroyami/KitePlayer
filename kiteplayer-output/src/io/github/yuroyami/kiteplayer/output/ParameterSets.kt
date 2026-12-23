package io.github.yuroyami.kiteplayer.output

/** The NAL units of Annex B bytes, each without its start code and the zeros after it. */
internal fun annexBUnits(bytes: ByteArray): List<ByteArray> {
    val starts = mutableListOf<Int>()
    var i = 0
    while (i + 2 < bytes.size) {
        if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1) {
            starts += i + 3
            i += 3
        } else {
            i++
        }
    }
    return starts.mapIndexed { index, start ->
        var end = if (index + 1 < starts.size) starts[index + 1] - 3 else bytes.size
        while (end > start && bytes[end - 1].toInt() == 0) end--
        bytes.copyOfRange(start, end)
    }
}

/** The payload of a NAL unit from [from], with each emulation prevention byte taken out. */
internal fun withoutEmulationPrevention(unit: ByteArray, from: Int): ByteArray {
    val out = ByteArray((unit.size - from).coerceAtLeast(0))
    var size = 0
    var zeros = 0
    for (i in from until unit.size) {
        val b = unit[i].toInt()
        if (zeros >= 2 && b == 3) {
            zeros = 0
            continue
        }
        zeros = if (b == 0) zeros + 1 else 0
        out[size++] = unit[i]
    }
    return out.copyOf(size)
}

/** What a sequence parameter set says about the pictures: ITU-T H.264 7.3.2.1.1 or H.265 7.3.2.2. */
internal class SequenceParameters(
    val profileIdc: Int,
    /** The constraint flags of H.264, as its header byte. 0 for HEVC. */
    val compatibility: Int,
    val levelIdc: Int,
    /** 0 is grey, 1 is 4:2:0, 2 is 4:2:2 and 3 is 4:4:4. */
    val chromaFormat: Int,
    val lumaDepth: Int,
    val chromaDepth: Int,
    /** HEVC only. */
    val profileSpace: Int = 0,
    /** HEVC only. */
    val highTier: Boolean = false,
)

/** Reads the first fields of an H.264 SPS, NAL header included, or null when it is cut short. */
internal fun parseAvcSps(unit: ByteArray): SequenceParameters? {
    val bits = BitReader(withoutEmulationPrevention(unit, 1))
    return bits.readOrNull {
        val profile = bits(8)
        val compatibility = bits(8)
        val level = bits(8)
        unsignedExpGolomb() // seq_parameter_set_id
        var chroma = 1
        var luma = 8
        var chromaDepth = 8
        if (profile in AVC_PROFILES_WITH_CHROMA) {
            chroma = unsignedExpGolomb()
            if (chroma == 3) bits(1) // separate_colour_plane_flag
            luma = 8 + unsignedExpGolomb()
            chromaDepth = 8 + unsignedExpGolomb()
        }
        SequenceParameters(profile, compatibility, level, chroma, luma, chromaDepth)
    }
}

/** Reads the first fields of an HEVC SPS, NAL header included, or null when it is cut short. */
internal fun parseHevcSps(unit: ByteArray): SequenceParameters? {
    val bits = BitReader(withoutEmulationPrevention(unit, 2))
    return bits.readOrNull {
        bits(4) // sps_video_parameter_set_id
        val subLayers = bits(3)
        bits(1) // sps_temporal_id_nesting_flag
        val space = bits(2)
        val highTier = bits(1) == 1
        val profile = bits(5)
        skip(32 + 48) // the compatibility and the constraint flags
        val level = bits(8)
        val present = List(subLayers) { (bits(1) == 1) to (bits(1) == 1) }
        if (subLayers > 0) skip((8 - subLayers) * 2)
        for ((hasProfile, hasLevel) in present) {
            if (hasProfile) skip(88)
            if (hasLevel) skip(8)
        }
        unsignedExpGolomb() // sps_seq_parameter_set_id
        val chroma = unsignedExpGolomb()
        if (chroma == 3) bits(1) // separate_colour_plane_flag
        unsignedExpGolomb() // the width
        unsignedExpGolomb() // the height
        if (bits(1) == 1) repeat(4) { unsignedExpGolomb() } // the conformance window
        val luma = 8 + unsignedExpGolomb()
        val chromaDepth = 8 + unsignedExpGolomb()
        SequenceParameters(profile, 0, level, chroma, luma, chromaDepth, space, highTier)
    }
}

/** The profiles whose SPS states its chroma format and its depth. */
private val AVC_PROFILES_WITH_CHROMA = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

private class BitReader(private val bytes: ByteArray) {
    private var at = 0
    private var overrun = false

    /** Null when [read] asked for a bit past the end, or read a number too long to be one. */
    fun <T> readOrNull(read: BitReader.() -> T): T? = read().takeUnless { overrun }

    fun bits(count: Int): Int {
        var value = 0
        repeat(count) { value = (value shl 1) or bit() }
        return value
    }

    fun skip(count: Int) {
        at += count
        if (at > bytes.size * 8) overrun = true
    }

    fun unsignedExpGolomb(): Int {
        var zeros = 0
        while (!overrun && bit() == 0) {
            if (++zeros > 30) overrun = true
        }
        if (overrun) return 0
        return (1 shl zeros) - 1 + bits(zeros)
    }

    private fun bit(): Int {
        if (at >= bytes.size * 8) {
            overrun = true
            return 0
        }
        val bit = (bytes[at ushr 3].toInt() ushr (7 - (at and 7))) and 1
        at++
        return bit
    }
}
