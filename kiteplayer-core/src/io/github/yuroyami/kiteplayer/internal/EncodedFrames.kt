package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEncoding

/*
 * The decoded frames each encoded unit carries, read from its bitstream (#180), which the
 * passthrough clock counts in. `ffprobe -show_frames` is the reference: its `nb_samples` for each
 * frame.
 *
 * - AC-3: always 1536 (ATSC A/52, six blocks of 256).
 * - E-AC-3: 256 for each audio block, from `numblkscod` (A/52 annex E), summed over the
 *   independent frames of substream 0 in the unit; dependent substreams carry the same time again.
 *   A Blu-ray disc stores an AC-3 frame and then dependent E-AC-3 frames, joined in one unit. The
 *   `bsid` of each header says which of the two it is.
 * - DTS: 32 times (NBLKS + 1), from the core frame header (ETSI TS 102 114), at the core's own rate.
 *   DTS-HD decodes at up to four times that rate, so its frames are counted at the decoded one.
 * - TrueHD: one access unit is 1/1200 of a second: 40 frames at 44.1 and 48 kHz, 80 at 88.2 and
 *   96 kHz and 160 at 176.4 and 192 kHz.
 */

/**
 * The decoded frames the [length] bytes of [unit] from [offset] carry, at [sampleRate], the rate the
 * receiver is told. Null when the unit does not start with the sync word of [encoding], or for TrueHD,
 * where most units have none, when the length in its first bytes is not the length of the unit.
 */
internal fun encodedFrames(encoding: AudioEncoding, unit: ByteArray, offset: Int, length: Int, sampleRate: Int): Int? =
    when (encoding) {
        AudioEncoding.Ac3 -> if (hasAc3Sync(unit, offset, length)) AC3_FRAMES else null
        AudioEncoding.EAc3, AudioEncoding.EAc3Joc -> eac3Frames(unit, offset, length)
        AudioEncoding.Dts, AudioEncoding.DtsHd -> dtsFrames(unit, offset, length, sampleRate)
        AudioEncoding.DolbyTrueHd -> truehdUnits(unit, offset, length)?.let { it * truehdFrames(sampleRate) }
    }

private const val AC3_FRAMES = 1536

private fun hasAc3Sync(b: ByteArray, at: Int, length: Int): Boolean =
    length >= 5 && b[at].toInt() and 0xFF == 0x0B && b[at + 1].toInt() and 0xFF == 0x77

private fun eac3Frames(b: ByteArray, offset: Int, length: Int): Int? {
    var at = offset
    val end = offset + length
    var frames = 0
    var found = false
    while (at + 6 <= end && hasAc3Sync(b, at, end - at)) {
        val bsid = (b[at + 5].toInt() and 0xFF) shr 3
        // An AC-3 frame, which has other fields in its first bytes (#1178).
        if (bsid <= LAST_AC3_BSID) {
            at += ac3FrameBytes(b, at) ?: return null
            frames += AC3_FRAMES
            found = true
            continue
        }
        if (bsid > LAST_EAC3_BSID) return null
        val strmtyp = (b[at + 2].toInt() and 0xC0) shr 6
        val substreamId = (b[at + 2].toInt() and 0x38) shr 3
        val frmsiz = ((b[at + 2].toInt() and 0x07) shl 8) or (b[at + 3].toInt() and 0xFF)
        val fscod = (b[at + 4].toInt() and 0xC0) shr 6
        val blocks = if (fscod == 3) 6 else when ((b[at + 4].toInt() and 0x30) shr 4) {
            0 -> 1
            1 -> 2
            2 -> 3
            else -> 6
        }
        // Stream type 0 is independent and 2 is a converted AC-3 stream; 1 is dependent.
        if (strmtyp != 1 && substreamId == 0) {
            frames += 256 * blocks
            found = true
        }
        at += (frmsiz + 1) * 2
    }
    return if (found) frames else null
}

/** The highest `bsid` of AC-3 and of E-AC-3, as `libavcodec/ac3_parser.c` tells them apart. */
private const val LAST_AC3_BSID = 10
private const val LAST_EAC3_BSID = 16

/** The bit rates of `frmsizecod`, in kbit/s, two codes to each (A/52 table 5.18). */
private val AC3_KBPS = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)

/** The bytes of the AC-3 frame at [at], from its `fscod` and `frmsizecod`, or null for a reserved code. */
private fun ac3FrameBytes(b: ByteArray, at: Int): Int? {
    val code = b[at + 4].toInt() and 0x3F
    val kbps = AC3_KBPS.getOrNull(code shr 1) ?: return null
    return when ((b[at + 4].toInt() and 0xC0) shr 6) {
        0 -> kbps * 4
        // 1536 frames at 44.1 kHz are no whole number of words, so the odd code holds one word more.
        1 -> (kbps * 320 / 147 + (code and 1)) * 2
        2 -> kbps * 6
        else -> null
    }
}

private fun hasDtsSync(b: ByteArray, at: Int, length: Int): Boolean =
    length >= 10 &&
        b[at].toInt() and 0xFF == 0x7F && b[at + 1].toInt() and 0xFF == 0xFE &&
        b[at + 2].toInt() and 0xFF == 0x80 && b[at + 3].toInt() and 0xFF == 0x01

private fun dtsFrames(b: ByteArray, at: Int, length: Int, sampleRate: Int): Int? {
    if (!hasDtsSync(b, at, length)) return null
    // After the sync: FTYPE (1 bit), SHORT (5), CPF (1), NBLKS (7).
    val nblks = ((b[at + 4].toInt() and 0x01) shl 6) or ((b[at + 5].toInt() and 0xFC) shr 2)
    val frames = 32 * (nblks + 1)
    // After FSIZE (14 bits) and AMODE (6): SFREQ (4), the rate of the core.
    val coreRate = DTS_RATES[(b[at + 8].toInt() and 0x3C) shr 2]
    // The receiver may be told the rate of the extension, and the unit lasts as long as its core (#1169).
    return if (coreRate > 0 && sampleRate > 0) (frames.toLong() * sampleRate / coreRate).toInt() else frames
}

/** The core rates of `SFREQ`, zero for a code that is not used (ETSI TS 102 114, table 5-5). */
private val DTS_RATES = intArrayOf(
    0, 8_000, 16_000, 32_000, 0, 0, 11_025, 22_050, 44_100, 0, 0, 12_000, 24_000, 48_000, 96_000, 192_000,
)

/**
 * How many TrueHD access units the [length] bytes from [at] hold, or null when they are none. Each
 * unit starts with its own length in 16-bit words. A unit with a major sync is known by that too.
 */
private fun truehdUnits(b: ByteArray, at: Int, length: Int): Int? {
    val end = at + length
    var next = at
    var units = 0
    while (next + 4 <= end) {
        val bytes = (((b[next].toInt() and 0x0F) shl 8) or (b[next + 1].toInt() and 0xFF)) * 2
        if (bytes == 0) break
        next += bytes
        units++
    }
    return if (next == end) units else if (hasTrueHdMajorSync(b, at, length)) 1 else null
}

/** Whether the TrueHD unit carries a major sync, which a receiver needs to start on. */
internal fun hasTrueHdMajorSync(b: ByteArray, at: Int, length: Int): Boolean =
    length >= 8 &&
        b[at + 4].toInt() and 0xFF == 0xF8 && b[at + 5].toInt() and 0xFF == 0x72 &&
        b[at + 6].toInt() and 0xFF == 0x6F && b[at + 7].toInt() and 0xFF == 0xBA

private fun truehdFrames(sampleRate: Int): Int = when {
    sampleRate >= 176_400 -> 160
    sampleRate >= 88_200 -> 80
    else -> 40
}

/**
 * The bytes of the DTS core frame at the start of [unit], from its FSIZE field, or null when the
 * unit does not start with a core in the big-endian 16-bit form (#180).
 */
internal fun dtsCoreSize(unit: ByteArray, offset: Int, length: Int): Int? {
    if (!hasDtsSync(unit, offset, length)) return null
    // After NBLKS: FSIZE (14 bits), the frame's bytes less one.
    val fsize = ((unit[offset + 5].toInt() and 0x03) shl 12) or
        ((unit[offset + 6].toInt() and 0xFF) shl 4) or
        ((unit[offset + 7].toInt() and 0xF0) shr 4)
    return fsize + 1
}

/**
 * The DTS core of a DTS-HD unit: its first core frame, which every DTS receiver plays, without the
 * extension substream after it (#180). Null when the unit has no core in the big-endian 16-bit form
 * or is shorter than its core says, in which case the track is decoded instead.
 */
internal fun dtsCore(unit: ByteArray, offset: Int, length: Int): ByteArray? {
    val size = dtsCoreSize(unit, offset, length) ?: return null
    if (size > length) return null
    return unit.copyOfRange(offset, offset + size)
}
