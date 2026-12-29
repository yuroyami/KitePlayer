package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo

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
    var mapPid: Int? = null
    var found: String? = null
    val _ = eachTsSection(bytes, length, { it == 0 || it == mapPid }) { pid, section ->
        val table = section[0].toInt() and 0xFF
        if (pid == 0 && table == 0) {
            mapPid = programMaps(section).firstOrNull()?.second
            mapPid != null
        } else if (pid != 0 && table == 2) {
            found = streamsOf(section)
            false
        } else {
            true
        }
    }
    return found
}

/**
 * The lowest time that the first packets of each stream in [bytes], the start of an MPEG-TS segment, say, in microseconds.
 * Null when the bytes are not MPEG-TS or say none.
 */
internal fun tsClockOf(bytes: ByteArray): Long? {
    var start = (0 until minOf(bytes.size, TS_PACKET)).firstOrNull { at ->
        bytes[at] == SYNC && (at + TS_PACKET >= bytes.size || bytes[at + TS_PACKET] == SYNC)
    } ?: return null
    val first = HashMap<Int, Long>()
    fun u8(at: Int) = bytes[at].toInt() and 0xFF
    while (start + TS_PACKET <= bytes.size && bytes[start] == SYNC) {
        val end = start + TS_PACKET
        val pid = ((u8(start + 1) and 0x1F) shl 8) or u8(start + 2)
        val control = (u8(start + 3) ushr 4) and 0x3
        var at = start + 4
        if (control and 0x2 != 0) at += 1 + u8(at)
        // A PES packet of sound or picture that starts here and has a presentation time (ISO/IEC 13818-1, 2.4.3.6).
        if (u8(start + 1) and 0x40 != 0 && control and 0x1 != 0 && at + 14 <= end && pid !in first &&
            u8(at) == 0 && u8(at + 1) == 0 && u8(at + 2) == 1 && u8(at + 3) in 0xC0..0xEF && u8(at + 7) and 0x80 != 0
        ) {
            val ticks = ((u8(at + 9).toLong() ushr 1) and 0x7) shl 30 or
                (u8(at + 10).toLong() shl 22) or ((u8(at + 11).toLong() ushr 1) shl 15) or
                (u8(at + 12).toLong() shl 7) or (u8(at + 13).toLong() ushr 1)
            first[pid] = ticks * 100 / 9
        }
        start = end
    }
    return first.values.minOrNull()
}

/**
 * Gives [take] each whole section of the PIDs that [wants] names in the MPEG-TS packets of [bytes], until it answers false.
 * Answers false itself when the bytes are not MPEG-TS.
 */
private inline fun eachTsSection(bytes: ByteArray, length: Int, wants: (Int) -> Boolean, take: (Int, ByteArray) -> Boolean): Boolean {
    var start = (0 until minOf(length, TS_PACKET)).firstOrNull { at ->
        bytes[at] == SYNC && (at + TS_PACKET >= length || bytes[at + TS_PACKET] == SYNC)
    } ?: return false
    val sections = HashMap<Int, ByteArray>()
    while (start + TS_PACKET <= length) {
        val packet = start
        start += TS_PACKET
        if (bytes[packet] != SYNC) return false
        val b1 = bytes[packet + 1].toInt() and 0xFF
        val pid = ((b1 and 0x1F) shl 8) or (bytes[packet + 2].toInt() and 0xFF)
        if (!wants(pid)) continue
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
        if (!take(pid, section)) return true
    }
    return true
}

/**
 * The closed captions that the program maps in [bytes], the start of an MPEG-TS stream, announce with a caption service
 * descriptor (ATSC A/65, 6.9.2), each with the number of its program (#1643).
 */
internal fun tsCaptionServices(bytes: ByteArray): List<CaptionServiceInfo> {
    val maps = HashMap<Int, Int>()
    val done = HashSet<Int>()
    val out = ArrayList<CaptionServiceInfo>()
    val _ = eachTsSection(bytes, bytes.size, { it == 0 || it in maps }) { pid, section ->
        val table = section[0].toInt() and 0xFF
        if (pid == 0 && table == 0) {
            programMaps(section).forEach { (program, map) -> maps[map] = program }
        } else if (pid != 0 && table == 2 && section.size >= 16) {
            val program = ((section[3].toInt() and 0xFF) shl 8) or (section[4].toInt() and 0xFF)
            if (done.add(program)) out += captionsOf(section, program)
        }
        maps.isEmpty() || done.size < maps.size
    }
    return out.distinctBy { Triple(it.program, it.digital, it.number) }
}

/** The caption services of a program map [section], from the descriptors of the program and of its streams. */
private fun captionsOf(section: ByteArray, program: Int): List<CaptionServiceInfo> {
    val out = ArrayList<CaptionServiceInfo>()
    fun u8(at: Int) = section[at].toInt() and 0xFF
    fun descriptors(from: Int, length: Int) {
        var at = from
        val end = minOf(from + length, section.size - 4)
        while (at + 2 <= end) {
            val next = at + 2 + u8(at + 1)
            if (u8(at) == CAPTION_SERVICE_DESCRIPTOR && next <= end && next > at + 2) {
                val count = u8(at + 2) and 0x1F
                for (service in 0 until count) {
                    val s = at + 3 + 6 * service
                    if (s + 6 > next) break
                    val language = section.decodeToString(s, s + 3).trim { it <= ' ' }.takeIf { it.length == 3 && it.all(Char::isLetter) }?.lowercase()
                    val digital = u8(s + 3) and 0x80 != 0
                    // A line 21 service names only its field: CC1 is the first of the one, and CC3 of the other.
                    val number = if (digital) u8(s + 3) and 0x3F else if (u8(s + 3) and 1 == 0) 1 else 3
                    if (number == 0) continue
                    out += CaptionServiceInfo(digital, number, language, easyReader = u8(s + 4) and 0x80 != 0, wide = u8(s + 4) and 0x40 != 0, program = program)
                }
            }
            at = next
        }
    }
    val infoLength = ((u8(10) and 0x0F) shl 8) or u8(11)
    descriptors(12, infoLength)
    var at = 12 + infoLength
    while (at + 5 <= section.size - 4) {
        val esInfo = ((u8(at + 3) and 0x0F) shl 8) or u8(at + 4)
        descriptors(at + 5, esInfo)
        at += 5 + esInfo
    }
    return out
}

private const val CAPTION_SERVICE_DESCRIPTOR = 0x86

/** The byte that each MPEG-TS packet starts with. */
internal const val TS_SYNC: Byte = 0x47
private const val SYNC: Byte = TS_SYNC

/** The section at the start of [payload] once all of it is there, else null. */
private fun completeSection(payload: ByteArray): ByteArray? {
    if (payload.size < 3) return null
    val length = ((payload[1].toInt() and 0x0F) shl 8) or (payload[2].toInt() and 0xFF)
    if (payload.size < 3 + length) return null
    return payload.copyOf(3 + length)
}

/** The number and the program map's PID of each program that a program association table names, past the network PID of program 0. */
private fun programMaps(section: ByteArray): List<Pair<Int, Int>> {
    // The table's header is 8 bytes, and the CRC takes the last 4.
    var at = 8
    val out = ArrayList<Pair<Int, Int>>()
    while (at + 4 <= section.size - 4) {
        val program = ((section[at].toInt() and 0xFF) shl 8) or (section[at + 1].toInt() and 0xFF)
        val pid = ((section[at + 2].toInt() and 0x1F) shl 8) or (section[at + 3].toInt() and 0xFF)
        if (program != 0) out += program to pid
        at += 4
    }
    return out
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
