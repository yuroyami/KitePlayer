package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteffmpeg.Program
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.Scte35Splice

/**
 * What the player reads of a SCTE-35 `splice_info_section` (ANSI/SCTE 35, 9.6) (#702): its command
 * type, the time its splice takes effect with the section's `pts_adjustment` added, in 90 kHz ticks
 * of 33 bits, or null for a splice that is immediate, encrypted or states no time, and the
 * `break_duration` of a `splice_insert` that states one, in 90 kHz ticks.
 */
internal class Scte35Section(val commandType: Int, val spliceTicks: Long?, val durationTicks: Long?) {
    companion object {
        private const val WRAP = 1L shl 33

        /** The section [bytes], from its `table_id`, or null when they are not a whole one. */
        fun read(bytes: ByteArray): Scte35Section? {
            if (bytes.size < 14 || (bytes[0].toInt() and 0xFF) != 0xFC) return null
            val length = ((bytes[1].toInt() and 0x0F) shl 8) or (bytes[2].toInt() and 0xFF)
            if (3 + length > bytes.size) return null
            val encrypted = bytes[4].toInt() and 0x80 != 0
            val adjustment = time33(bytes, 4)
            val type = bytes[13].toInt() and 0xFF
            if (encrypted) return Scte35Section(type, null, null)
            return when (type) {
                Scte35Splice.TIME_SIGNAL -> Scte35Section(type, spliceTime(bytes, 14)?.let { (it + adjustment) % WRAP }, null)
                Scte35Splice.SPLICE_INSERT -> {
                    if (bytes.size < 19) return null
                    val cancelled = bytes[18].toInt() and 0x80 != 0
                    if (cancelled || bytes.size < 20) return Scte35Section(type, null, null)
                    val flags = bytes[19].toInt() and 0xFF
                    val programSplice = flags and 0x40 != 0
                    val hasDuration = flags and 0x20 != 0
                    val immediate = flags and 0x10 != 0
                    // A splice of each component on its own is placed where it arrived.
                    if (!programSplice) return Scte35Section(type, null, null)
                    var at = 20
                    var time: Long? = null
                    if (!immediate) {
                        if (at >= bytes.size) return null
                        time = spliceTime(bytes, at)?.let { (it + adjustment) % WRAP }
                        at += if (time != null) 5 else 1
                    }
                    val duration = if (hasDuration && at + 5 <= bytes.size) time33(bytes, at) else null
                    Scte35Section(type, time, duration)
                }
                else -> Scte35Section(type, null, null)
            }
        }

        /** A `splice_time()` at [at]: its `pts_time`, or null when `time_specified_flag` is off. */
        private fun spliceTime(bytes: ByteArray, at: Int): Long? {
            if (at >= bytes.size || bytes[at].toInt() and 0x80 == 0) return null
            if (at + 5 > bytes.size) return null
            return time33(bytes, at)
        }

        /** The 33 bits that end at the fifth byte from [at]: the lowest bit of the first byte and the four after it. */
        private fun time33(bytes: ByteArray, at: Int): Long =
            ((bytes[at].toLong() and 0x01) shl 32) or ((bytes[at + 1].toLong() and 0xFF) shl 24) or
                ((bytes[at + 2].toLong() and 0xFF) shl 16) or ((bytes[at + 3].toLong() and 0xFF) shl 8) or
                (bytes[at + 4].toLong() and 0xFF)

        /**
         * [spliceTicks] in microseconds on the clock of [arrivalMicros], the time the section
         * arrived, which FFmpeg dates by the program's last clock reference. The two meet across
         * a wrap of the 33 bit clock, by the nearer way round.
         */
        fun micros(spliceTicks: Long, arrivalMicros: Long): Long {
            // The nearest tick, because the microsecond was rounded from one, and one conversion back,
            // so each copy of a section names the same microsecond whenever it arrived (#1171).
            val arrival = (arrivalMicros * 9 + 50).floorDiv(100L)
            var delta = (spliceTicks - arrival).mod(WRAP)
            if (delta >= WRAP / 2) delta -= WRAP
            return ((arrival + delta) * 100 + 4).floorDiv(9L)
        }
    }
}

/** FFmpeg's name of a stream of timed ID3 tags (#1416). */
internal const val TIMED_ID3: String = "timed_id3"

/**
 * The SCTE-35 and timed ID3 streams to read beside [selected] (#1165): those of the programmes that hold a
 * selected stream, because the other channels of the stream have breaks and a clock of their own,
 * or all of them where no programme does.
 */
internal fun spliceStreamsFor(selected: List<StreamInfo>, streams: List<StreamInfo>, programs: List<Program>): List<StreamInfo> {
    val splices = streams.filter { it.type == MediaType.Data && (it.codec.name == "scte_35" || it.codec.name == TIMED_ID3) }
    val playing = programs.filter { program -> selected.any { it.index in program.streamIndexes } }
    return if (playing.isEmpty()) splices else splices.filter { one -> playing.any { one.index in it.streamIndexes } }
}
