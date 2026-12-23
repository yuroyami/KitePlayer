package io.github.yuroyami.kiteplayer.ffmpeg

/*
 * What an MPEG-TS segment carries, by its program map (#1020).
 *
 * MPEG-TS has no initialization, so a stream that changes codec at a discontinuity, as an inserted
 * advertisement in HEVC after H.264 does, says so only in the program map of its segments. FFmpeg's
 * MPEG-TS reader keeps the codec it found for a PID, so a picture that changes codec on the same PID
 * reaches the old decoder, labelled with the old codec. The stream runs of `HlsRuns.kt` therefore
 * also start where the program map of a part's first segment differs from that of the run's first
 * part. ISO/IEC 13818-1 lays out the packets, the program association table and the program map.
 */

/** The size of an MPEG-TS packet. */
private const val TS_PACKET = 188

/** The most bytes of a segment read to find its program map. FFmpeg writes it in the first packets. */
internal const val TS_PROGRAM_PROBE_BYTES: Long = 64L * 1024

/**
 * The pictures and sounds the first program map of [bytes], the start of an MPEG-TS segment, lists:
 * each PID with its stream type, as `pid:type` in PID order and joined by commas. Null when the
 * bytes are not MPEG-TS or hold no whole program map.
 */
internal fun tsProgramOf(bytes: ByteArray, length: Int = bytes.size): String? {
    var start = (0 until minOf(length, TS_PACKET)).firstOrNull { at ->
        bytes[at] == SYNC && (at + TS_PACKET >= length || bytes[at + TS_PACKET] == SYNC)
    } ?: return null
    var mapPid: Int? = null
    val sections = HashMap<Int, ByteArray>()
    while (start + TS_PACKET <= length) {
        val packet = start
        start += TS_PACKET
        if (bytes[packet] != SYNC) return null
        val b1 = bytes[packet + 1].toInt() and 0xFF
        val pid = ((b1 and 0x1F) shl 8) or (bytes[packet + 2].toInt() and 0xFF)
        if (pid != 0 && pid != mapPid) continue
        val unitStart = b1 and 0x40 != 0
        val control = (bytes[packet + 3].toInt() ushr 4) and 0x3
        if (control and 0x1 == 0) continue
        var at = packet + 4
        if (control and 0x2 != 0) at += 1 + (bytes[at].toInt() and 0xFF)
        if (at >= packet + TS_PACKET) continue
        val payload = if (unitStart) {
            val pointer = bytes[at].toInt() and 0xFF
            bytes.copyOfRange(minOf(at + 1 + pointer, packet + TS_PACKET), packet + TS_PACKET)
        } else {
            val before = sections[pid] ?: continue
            before + bytes.copyOfRange(at, packet + TS_PACKET)
        }
        sections[pid] = payload
        val section = completeSection(payload) ?: continue
        sections.remove(pid)
        if (pid == 0) {
            if (section[0].toInt() and 0xFF != 0x00) continue
            mapPid = firstProgramMap(section) ?: return null
        } else {
            if (section[0].toInt() and 0xFF != 0x02) continue
            return streamsOf(section)
        }
    }
    return null
}

private const val SYNC: Byte = 0x47

/** The section at the start of [payload] once all of it is there, else null. */
private fun completeSection(payload: ByteArray): ByteArray? {
    if (payload.size < 3) return null
    val length = ((payload[1].toInt() and 0x0F) shl 8) or (payload[2].toInt() and 0xFF)
    if (payload.size < 3 + length) return null
    return payload.copyOf(3 + length)
}

/** The PID of the first program map a program association table names, past the network PID of program 0. */
private fun firstProgramMap(section: ByteArray): Int? {
    // The table's header is 8 bytes, and the CRC takes the last 4.
    var at = 8
    while (at + 4 <= section.size - 4) {
        val program = ((section[at].toInt() and 0xFF) shl 8) or (section[at + 1].toInt() and 0xFF)
        val pid = ((section[at + 2].toInt() and 0x1F) shl 8) or (section[at + 3].toInt() and 0xFF)
        if (program != 0) return pid
        at += 4
    }
    return null
}

/** The `pid:type` list of a program map section. */
private fun streamsOf(section: ByteArray): String? {
    if (section.size < 16) return null
    val infoLength = ((section[10].toInt() and 0x0F) shl 8) or (section[11].toInt() and 0xFF)
    var at = 12 + infoLength
    val streams = ArrayList<Pair<Int, String>>()
    while (at + 5 <= section.size - 4) {
        val type = section[at].toInt() and 0xFF
        val pid = ((section[at + 1].toInt() and 0x1F) shl 8) or (section[at + 2].toInt() and 0xFF)
        val esInfo = ((section[at + 3].toInt() and 0x0F) shl 8) or (section[at + 4].toInt() and 0xFF)
        soundOrPicture(type, section, at + 5, esInfo)?.let { streams += pid to it }
        at += 5 + esInfo
    }
    if (streams.isEmpty()) return null
    return streams.sortedBy { it.first }.joinToString(",") { (pid, type) -> "$pid:$type" }
}

/**
 * How a stream of [type] is told from another on its PID, or null for one that carries no picture
 * and no sound, such as timed ID3 or SCTE-35. An advertisement often lacks those, and it plays on in
 * the same decoders without them (#1167). Type 0x06 is private data, which is sound or text as its
 * descriptors, [length] bytes of [section] from [from], say.
 */
private fun soundOrPicture(type: Int, section: ByteArray, from: Int, length: Int): String? = when (type) {
    0x05, in 0x08..0x0E, in 0x12..0x19, 0x86, 0xC0 -> null
    0x06 -> privateSound(section, from, length)?.let { "$type/$it" }
    else -> type.toString()
}

private fun privateSound(section: ByteArray, from: Int, length: Int): String? {
    var at = from
    val end = minOf(from + length, section.size)
    while (at + 2 <= end) {
        val tag = section[at].toInt() and 0xFF
        val size = section[at + 1].toInt() and 0xFF
        when (tag) {
            // A registration: four letters that name the format, such as AC-3, EAC3, Opus or HEVC.
            0x05 -> if (at + 6 <= end) {
                val name = section.copyOfRange(at + 2, at + 6).decodeToString()
                if (name !in DATA_REGISTRATIONS) return name
            }
            // AC-3, E-AC-3, DTS and AAC of ETSI EN 300 468, and its extension, which AC-4 and others use.
            0x6A, 0x7A, 0x7B, 0x7C -> return tag.toString(16)
            0x7F -> if (at + 3 <= end) {
                val extension = section[at + 2].toInt() and 0xFF
                if (extension in SOUND_EXTENSIONS) return "7f.${extension.toString(16)}"
            }
        }
        at += 2 + size
    }
    return null
}

private val DATA_REGISTRATIONS = setOf("KLVA", "CUEI", "ID3 ", "VANC", "GA94")

/** The extension tags for sound: DTS-HD, DTS Neural, AC-4, DTS-UHD and FFmpeg's own for Opus. */
private val SOUND_EXTENSIONS = setOf(0x0E, 0x0F, 0x15, 0x21, 0x80)
