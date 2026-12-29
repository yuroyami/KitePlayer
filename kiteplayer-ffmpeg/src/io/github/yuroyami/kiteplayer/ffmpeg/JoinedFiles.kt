package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A plain file on this device, read by position. */
internal interface PlainFile : AutoCloseable {
    val size: Long

    /** Fills [into] from [offset] with up to [length] bytes at [position], and answers how many: 0 at the end. */
    fun readAt(position: Long, into: ByteArray, offset: Int, length: Int): Int
}

/** Opens the file at [path], or answers null when it is no plain file, cannot be read, or this platform has no files. */
internal expect fun openPlainFile(path: String): PlainFile?

/** A time that a container states at byte [at]. [cut] is where the file would be cut for a part that starts with it. */
internal class ClockMark(val at: Long, val ticks: Long, val startsPart: Boolean, val cut: Long = at)

/**
 * How to read the clock of a container that several recordings can be written into one after the other (#1824). MP3 and AAC have
 * no clock of their own, and MP4 and Matroska files do not join this way.
 */
internal abstract class JoinFormat(val ticksPerSecond: Long) {
    /**
     * The times in the first [count] of [bytes], which stand at [base] in the file, in the order of the file. Null for a file that
     * cannot be cut.
     */
    abstract fun marks(bytes: ByteArray, count: Int, base: Long): List<ClockMark>?

    /** How far the clock goes from [from] to [to], negative for back. */
    open fun between(from: Long, to: Long): Long = to - from

    /** False when a place in the middle of the file cannot be read alone, so only a small file is looked through. */
    open val samples: Boolean get() = true

    companion object {
        /** The format of a file that starts with [head], or null for one that does not join this way. */
        fun of(head: ByteArray): JoinFormat? = when {
            head.startsWith("OggS") -> OggJoin(isMultiplexed = OggJoin.streamsAtStart(head) > 1)
            head.startsWith("fLaC") -> FlacJoin.of(head)
            head.size > 14 && u32(head, 0) == PACK_START -> ProgramStreamJoin
            else -> TransportJoin.packetLayout(head, head.size)?.let { TransportJoin }
        }
    }
}

private fun ByteArray.startsWith(text: String): Boolean = size >= text.length && text.indices.all { this[it].toInt() == text[it].code }
private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 0xFF
private fun u32(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl 24) or (u8(bytes, at + 1) shl 16) or (u8(bytes, at + 2) shl 8) or u8(bytes, at + 3)

/** The clock of MPEG goes round every 26.5 hours. */
private fun mpegBetween(from: Long, to: Long): Long {
    val turn = 1L shl 33
    val ahead = (to - from).mod(turn)
    return if (ahead >= turn / 2) ahead - turn else ahead
}

/** MPEG-TS, by the decode times of its sound and picture. A file with several programs has several clocks, and is not cut. */
internal object TransportJoin : JoinFormat(90_000) {
    override fun between(from: Long, to: Long): Long = mpegBetween(from, to)

    /** The first sync byte and the length of a packet, or null when [bytes] hold no transport stream. */
    fun packetLayout(bytes: ByteArray, count: Int): Pair<Int, Int>? {
        for (length in intArrayOf(188, 192, 204)) {
            for (first in 0 until length) {
                if (first + length * SYNCS > count) break
                if ((0 until SYNCS).all { bytes[first + it * length].toInt() == 0x47 }) return first to length
            }
        }
        return null
    }

    override fun marks(bytes: ByteArray, count: Int, base: Long): List<ClockMark>? {
        val (first, length) = packetLayout(bytes, count) ?: return emptyList()
        // The packets of a Blu-ray start with four bytes of their own.
        val before = if (length == 192) 4 else 0
        val out = ArrayList<ClockMark>()
        val last = HashMap<Int, Long>()
        var latest = -1L
        var map = -1L
        var at = first
        while (at + 188 <= count) {
            if (bytes[at].toInt() != 0x47) {
                // Damage, or a second recording that begins off the grid.
                val next = packetLayout(bytes.copyOfRange(at, minOf(count, at + 204 * (SYNCS + 1))), minOf(count, at + 204 * (SYNCS + 1)) - at)
                at += next?.first ?: 188
                continue
            }
            val pid = ((u8(bytes, at + 1) and 0x1F) shl 8) or u8(bytes, at + 2)
            val control = u8(bytes, at + 3) shr 4 and 3
            val payload = at + 4 + if (control and 2 != 0) 1 + u8(bytes, at + 4) else 0
            val starts = u8(bytes, at + 1) and 0x40 != 0 && control and 1 != 0
            val here = base + at - before
            if (starts && pid == 0 && payload + 13 < at + 188) {
                if (programs(bytes, payload, at + 188) > 1) return null
                map = here
            } else if (starts && payload + 19 <= at + 188) {
                val ticks = decodeTime(bytes, payload)
                if (ticks >= 0) {
                    val own = last[pid]
                    val goesBack = when {
                        own != null -> between(own, ticks) < -ticksPerSecond / 2
                        else -> latest >= 0 && between(latest, ticks) < -3 * ticksPerSecond
                    }
                    val starts = goesBack || latest >= 0 && between(latest, ticks) > JUMP_SECONDS * ticksPerSecond
                    out += ClockMark(here, ticks, starts, if (map > (out.lastOrNull()?.at ?: -1L)) map else here)
                    if (starts) last.clear()
                    last[pid] = ticks
                    latest = ticks
                }
            }
            at += length
        }
        return out
    }

    private fun programs(bytes: ByteArray, payload: Int, end: Int): Int {
        val section = payload + 1 + u8(bytes, payload)
        if (section + 8 > end) return 0
        val until = minOf(section + 3 + ((u8(bytes, section + 1) and 0x0F) shl 8 or u8(bytes, section + 2)) - 4, end - 3)
        // Program 0 names the network.
        return (section + 8 until until step 4).count { u8(bytes, it) or u8(bytes, it + 1) != 0 }
    }

    /** The decode time of the picture or sound that starts at [at], or -1. */
    private fun decodeTime(bytes: ByteArray, at: Int): Long {
        if (u8(bytes, at) or u8(bytes, at + 1) != 0 || u8(bytes, at + 2) != 1) return -1
        val stream = u8(bytes, at + 3)
        if (stream !in 0xC0..0xEF && stream != 0xFD) return -1
        return when (u8(bytes, at + 7) shr 6) {
            2 -> stamp(bytes, at + 9)
            3 -> stamp(bytes, at + 14)
            else -> -1
        }
    }

    private fun stamp(bytes: ByteArray, at: Int): Long =
        (u8(bytes, at) shr 1 and 7).toLong() shl 30 or
            (u8(bytes, at + 1) shl 22).toLong() or (u8(bytes, at + 2) shr 1 shl 15).toLong() or
            (u8(bytes, at + 3) shl 7).toLong() or (u8(bytes, at + 4) shr 1).toLong()

    private const val SYNCS = 6
}

private const val PACK_START = 0x000001BA

/** A gap in the clock that is another recording rather than a lost signal. */
private const val JUMP_SECONDS = 10

/** MPEG program stream, by the clock that each pack states. */
internal object ProgramStreamJoin : JoinFormat(90_000) {
    override fun between(from: Long, to: Long): Long = mpegBetween(from, to)

    override fun marks(bytes: ByteArray, count: Int, base: Long): List<ClockMark> {
        val out = ArrayList<ClockMark>()
        var latest = -1L
        var at = 0
        while (at + 10 <= count) {
            if (bytes[at].toInt() != 0 || u32(bytes, at) != PACK_START) {
                at++
                continue
            }
            val ticks = clock(bytes, at + 4)
            if (ticks >= 0) {
                val moved = if (latest < 0) 0 else between(latest, ticks)
                out += ClockMark(base + at, ticks, moved < -ticksPerSecond / 2 || moved > JUMP_SECONDS * ticksPerSecond)
                latest = ticks
            }
            at += 10
        }
        return out
    }

    private fun clock(bytes: ByteArray, at: Int): Long {
        fun b(index: Int) = u8(bytes, at + index).toLong()
        return when {
            b(0) shr 6 == 1L ->
                (b(0) shr 3 and 7 shl 30) or (b(0) and 3 shl 28) or (b(1) shl 20) or (b(2) shr 3 shl 15) or (b(2) and 3 shl 13) or (b(3) shl 5) or (b(4) shr 3)
            b(0) shr 4 == 2L -> (b(0) shr 1 and 7 shl 30) or (b(1) shl 22) or (b(2) shr 1 shl 15) or (b(3) shl 7) or (b(4) shr 1)
            else -> -1
        }
    }
}

/** Ogg, where every recording starts with pages that say so. */
internal class OggJoin(private val isMultiplexed: Boolean) : JoinFormat(48_000) {
    // The times of a picture count in another way than those of the sound beside it.
    override val samples: Boolean get() = !isMultiplexed

    override fun marks(bytes: ByteArray, count: Int, base: Long): List<ClockMark> {
        val out = ArrayList<ClockMark>()
        var hasData = base > 0
        var at = 0
        while (at + 27 <= count) {
            if (!isPage(bytes, at)) {
                at++
                continue
            }
            val begins = u8(bytes, at + 5) and 2 != 0
            var ticks = 0L
            for (index in 7 downTo 0) ticks = ticks shl 8 or u8(bytes, at + 6 + index).toLong()
            if (begins && hasData) out += ClockMark(base + at, 0, startsPart = true)
            else if (!begins && ticks >= 0) out += ClockMark(base + at, ticks, startsPart = false)
            hasData = !begins
            at += 27
        }
        return out
    }

    companion object {
        private fun isPage(bytes: ByteArray, at: Int): Boolean =
            bytes[at].toInt() == 'O'.code && u32(bytes, at) == 0x4F676753 && bytes[at + 4].toInt() == 0 && u8(bytes, at + 5) < 8

        fun streamsAtStart(head: ByteArray): Int = (0..head.size - 27).count { isPage(head, it) && u8(head, it + 5) and 2 != 0 }
    }
}

/** FLAC, by the number that each frame has. A frame counts samples, or blocks of [blockSize]. */
internal class FlacJoin(rate: Long, private val blockSize: Int) : JoinFormat(rate) {
    override fun marks(bytes: ByteArray, count: Int, base: Long): List<ClockMark> {
        val out = ArrayList<ClockMark>()
        var at = 0
        while (at + 42 <= count) {
            val byte = bytes[at].toInt()
            if (byte == 'f'.code && isStart(bytes, at)) {
                // What starts the file starts no second part.
                if (base + at > 0) out += ClockMark(base + at, 0, startsPart = true)
                at += 42
            } else {
                if (byte == -1 && u8(bytes, at + 1) and 0xFE == 0xF8) frame(bytes, at)?.let { out += ClockMark(base + at, it, startsPart = false) }
                at++
            }
        }
        return out
    }

    private fun frame(bytes: ByteArray, at: Int): Long? {
        val sizes = u8(bytes, at + 2)
        if (sizes shr 4 == 0 || sizes and 15 == 15 || u8(bytes, at + 3) shr 4 > 10 || u8(bytes, at + 3) and 1 != 0) return null
        val first = u8(bytes, at + 4)
        val more = when {
            first < 0x80 -> 0
            first < 0xC0 || first == 0xFF -> return null
            else -> (first.inv() and 0xFF).countLeadingZeroBits() - 25
        }
        var number = if (more == 0) first.toLong() else (first and (0x3F shr more)).toLong()
        for (index in 1..more) {
            val next = u8(bytes, at + 4 + index)
            if (next shr 6 != 2) return null
            number = number shl 6 or (next and 0x3F).toLong()
        }
        val after = at + 5 + more +
            (when (sizes shr 4) { 6 -> 1; 7 -> 2; else -> 0 }) + (when (sizes and 15) { 12 -> 1; 13, 14 -> 2; else -> 0 })
        var check = 0
        for (index in at until after) {
            check = check xor u8(bytes, index)
            repeat(8) { check = if (check and 0x80 != 0) (check shl 1 xor 7) and 0xFF else check shl 1 }
        }
        if (check != u8(bytes, after)) return null
        return if (u8(bytes, at + 1) and 1 != 0) number else number * blockSize
    }

    companion object {
        private fun isStart(bytes: ByteArray, at: Int): Boolean =
            u32(bytes, at) == 0x664C6143 && u8(bytes, at + 4) and 0x7F == 0 && u32(bytes, at + 4) and 0xFFFFFF == 34

        fun of(head: ByteArray): FlacJoin? {
            if (head.size < 42 || !isStart(head, 0)) return null
            val rate = u32(head, 18) ushr 12
            return if (rate == 0) null else FlacJoin(rate.toLong(), u8(head, 8) shl 8 or u8(head, 9))
        }
    }
}

/**
 * Where [file] is cut into the recordings that were written into it one after the other: the first byte of each, or null for a
 * file that is one recording (#1824). A file of up to [wholeBytes] is read through. Of a larger one some places are read, and
 * it is looked at closer between two of them whose times do not fit the bytes between them. A part far shorter than the
 * distance of two places can be missed.
 */
internal suspend fun findJoins(file: PlainFile, wholeBytes: Int = WHOLE_BYTES): List<Long>? {
    val head = ByteArray(minOf(file.size, HEAD_BYTES.toLong()).toInt())
    if (file.fill(0, head) != head.size) return null
    val format = JoinFormat.of(head) ?: return null
    val cuts = ArrayList<Long>()

    suspend fun marks(from: Long, length: Long): List<ClockMark>? {
        currentCoroutineContext().ensureActive()
        val bytes = ByteArray(minOf(length, file.size - from).coerceAtLeast(0).toInt())
        return format.marks(bytes, file.fill(from, bytes), from)
    }

    suspend fun first(from: Long): ClockMark? =
        marks(from, PLACE_BYTES)?.firstOrNull() ?: marks(from, PLACE_BYTES * 16)?.firstOrNull()

    if (file.size <= wholeBytes) {
        marks(0, file.size)?.forEach { if (it.startsPart) cuts += it.cut }
    } else {
        if (!format.samples) return null
        val step = file.size / PLACES
        val places = (0L until PLACES).mapNotNull { first(it * step) }.distinctBy { it.at }
        if (places.size < PLACES / 2) return null
        val paces = places.zipWithNext { a, b -> format.between(a.ticks, b.ticks).toDouble() / (b.at - a.at) }.filter { it > 0 }.sorted()
        if (paces.isEmpty()) return null
        val pace = paces[paces.size / 2]

        fun fits(a: ClockMark, b: ClockMark): Boolean {
            val moved = format.between(a.ticks, b.ticks).toDouble()
            val expected = pace * (b.at - a.at)
            val slack = 3.0 * format.ticksPerSecond
            return moved in expected / 8 - slack..expected * 8 + slack
        }

        suspend fun look(a: ClockMark, b: ClockMark) {
            if (b.at - a.at <= CLOSE_BYTES) {
                marks(a.at, b.at - a.at + PLACE_BYTES)?.forEach { if (it.startsPart && it.cut !in cuts) cuts += it.cut }
                return
            }
            val middle = first((a.at + b.at) / 2) ?: return
            if (middle.at <= a.at || middle.at >= b.at) return
            if (!fits(a, middle)) look(a, middle)
            if (!fits(middle, b)) look(middle, b)
        }
        places.zipWithNext { a, b -> a to b }.forEach { (a, b) -> if (!fits(a, b)) look(a, b) }
        // The last recording can begin after the last place.
        marks(maxOf(places.last().at, file.size - CLOSE_BYTES), CLOSE_BYTES.toLong())?.forEach { if (it.startsPart && it.cut !in cuts) cuts += it.cut }
    }
    val parts = cuts.filter { it in 1 until file.size }.distinct().sorted()
    return if (parts.isEmpty() || parts.size >= MOST_PARTS) null else listOf(0L) + parts
}

private fun PlainFile.fill(from: Long, into: ByteArray): Int {
    var count = 0
    while (count < into.size) {
        val read = readAt(from + count, into, count, into.size - count)
        if (read <= 0) break
        count += read
    }
    return count
}

private const val HEAD_BYTES = 4_096
private const val WHOLE_BYTES = 8 shl 20
private const val PLACES = 32
private const val PLACE_BYTES = 64L * 1024
private const val CLOSE_BYTES = 2 shl 20
private const val MOST_PARTS = 200
