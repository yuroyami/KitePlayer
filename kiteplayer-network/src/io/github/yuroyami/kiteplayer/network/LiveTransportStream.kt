package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo

/**
 * A live MPEG transport stream whose connections follow each other without a seam (#1893).
 *
 * The clock of a new connection may start anywhere, at 0 too, and its bytes start in the middle of a packet. So after
 * each new connection of [io] this reader drops the packet that was cut, waits for the start of a frame on each stream,
 * and moves the times of the frames so that they go on where the last connection stopped. It works on the bytes, because
 * the frames read before the break are still on their way to the decoder and have the same times as the new ones.
 *
 * Anything that is no transport stream passes through as it is.
 */
internal class LiveTransportStream(private val io: KtorMediaIo) : MediaIo by io {
    private val joiner = TransportJoiner()
    private val chunk = ByteArray(CHUNK)
    private var ready = ByteArray(0)
    private var readyAt = 0
    private var connection = io.connections

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        while (readyAt == ready.size) {
            val count = io.read(chunk, 0, chunk.size)
            if (count == 0) return 0
            if (io.connections != connection) {
                connection = io.connections
                joiner.connected()
            }
            ready = if (count < 0) joiner.rest() else joiner.take(chunk, count)
            readyAt = 0
            if (count < 0 && ready.isEmpty()) return -1
        }
        val count = minOf(length, ready.size - readyAt)
        ready.copyInto(into, offset, readyAt, readyAt + count)
        readyAt += count
        return count
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}

/** The work on the bytes of [LiveTransportStream], one connection after another. */
internal class TransportJoiner {
    private var held = ByteArray(0)

    /** Null until enough bytes came to tell. */
    private var isTransport: Boolean? = null

    /** True until the first whole packet of a new connection is found. */
    private var seeking = false

    /** What is added to the times of this connection, in ticks of 90 kHz. Null until its first frame decides it. */
    private var shift: Long? = 0L

    /** The last time written for each stream, by its packet id. */
    private val lastTimes = HashMap<Int, Long>()

    /** The last packet count written for each stream. */
    private val counts = HashMap<Int, Int>()

    /** The streams that had a frame start on this connection. Null on the first one, where all pass. */
    private var started: HashSet<Int>? = null

    /** The bytes from here on come from a new connection. */
    fun connected() {
        if (isTransport != true) return
        held = ByteArray(0)
        seeking = true
        lastShift = shift ?: lastShift
        shift = null
        started = HashSet()
    }

    private var lastShift = 0L

    /** Takes in the first [count] of [bytes], and answers what can be read now. */
    fun take(bytes: ByteArray, count: Int): ByteArray {
        if (isTransport == false) return bytes.copyOf(count)
        held += bytes.copyOf(count)
        if (isTransport == null) {
            // The first connection can start in the middle of a packet too.
            if (held.size < PACKET * 3) return ByteArray(0)
            val start = (0 until PACKET).firstOrNull { held[it] == SYNC && held[it + PACKET] == SYNC && held[it + PACKET * 2] == SYNC }
            isTransport = start != null
            if (start == null) return rest()
            held = held.copyOfRange(start, held.size)
        }
        if (seeking && !findPacket()) return ByteArray(0)
        val out = ByteArray(held.size / PACKET * PACKET)
        var written = 0
        var at = 0
        while (at + PACKET <= held.size) {
            if (held[at] != SYNC) {
                // Bytes are missing in the middle, so the next packet is looked for as after a new connection.
                held = held.copyOfRange(at, held.size)
                seeking = true
                if (!findPacket()) return out.copyOf(written)
                at = 0
                continue
            }
            if (keeps(held, at)) {
                held.copyInto(out, written, at, at + PACKET)
                written += PACKET
            }
            at += PACKET
        }
        held = held.copyOfRange(at, held.size)
        return if (written == out.size) out else out.copyOf(written)
    }

    /** What is left at the end of the stream. */
    fun rest(): ByteArray = held.also { held = ByteArray(0) }

    /** Moves [held] to the first place with three packets in a row. False when more bytes are needed. */
    private fun findPacket(): Boolean {
        for (at in 0 until held.size - PACKET * 2) {
            if (held[at] == SYNC && held[at + PACKET] == SYNC && held[at + PACKET * 2] == SYNC) {
                held = held.copyOfRange(at, held.size)
                seeking = false
                return true
            }
        }
        held = held.copyOfRange((held.size - PACKET * 2).coerceAtLeast(0), held.size)
        return false
    }

    /** Writes the times and the count of the packet at [at] anew. False for one that belongs to a frame that was cut. */
    private fun keeps(bytes: ByteArray, at: Int): Boolean {
        val id = (bytes.at(at + 1) and 0x1F shl 8) or bytes.at(at + 2)
        if (id == NULL_PACKET) return true
        val starts = bytes.at(at + 1) and 0x40 != 0
        val control = bytes.at(at + 3) shr 4 and 3
        val hasField = control and 2 != 0
        val hasPayload = control and 1 != 0
        val waiting = started
        if (waiting != null && hasPayload && id !in waiting) {
            if (!starts) return false
            waiting += id
        }
        val payload = at + 4 + if (hasField) 1 + bytes.at(at + 4) else 0
        if (hasPayload && starts) moveFrame(bytes, payload, at + PACKET, id)
        val moved = shift
        if (hasField && moved != null && moved != 0L && bytes.at(at + 4) >= 7 && bytes.at(at + 5) and 0x10 != 0) moveClock(bytes, at + 6, moved)
        val count = bytes.at(at + 3) and 0x0F
        val last = counts[id]
        val written = when {
            waiting == null || last == null -> count
            hasPayload -> last + 1 and 0x0F
            else -> last
        }
        bytes[at + 3] = (bytes.at(at + 3) and 0xF0 or written).toByte()
        counts[id] = written
        return true
    }

    /** Moves the times in the header of the frame that starts at [from]. */
    private fun moveFrame(bytes: ByteArray, from: Int, until: Int, id: Int) {
        if (from + 14 > until || bytes.at(from) != 0 || bytes.at(from + 1) != 0 || bytes.at(from + 2) != 1) return
        if (bytes.at(from + 6) and 0xC0 != 0x80) return
        val flags = bytes.at(from + 7) shr 6
        if (flags < 2) return
        val hasDecode = flags == 3 && from + 19 <= until
        val shown = readTime(bytes, from + 9)
        val time = if (hasDecode) readTime(bytes, from + 14) else shown
        val moved = shift ?: shiftFor(id, time).also { shift = it }
        if (moved != 0L) {
            writeTime(bytes, from + 9, shown + moved)
            if (hasDecode) writeTime(bytes, from + 14, time + moved)
        }
        lastTimes[id] = time + moved and TIME_MASK
    }

    /** What to add to the times of a connection whose first frame is of the stream [id] and has [time]. */
    private fun shiftFor(id: Int, time: Long): Long {
        val last = lastTimes[id] ?: lastTimes.values.reduceOrNull { a, b -> if (ahead(b, a) > 0) b else a } ?: return lastShift
        // A clock that runs on needs no move, and the time that was lost stays a gap.
        if (ahead(time + lastShift, last) in 1..LONGEST_GAP) return lastShift
        return last + STEP - time
    }

    /** How far [time] is ahead of [other], on a clock that starts again after 2^33 ticks. */
    private fun ahead(time: Long, other: Long): Long {
        val distance = time - other and TIME_MASK
        return if (distance > TIME_MASK / 2) distance - TIME_MASK - 1 else distance
    }

    private fun readTime(bytes: ByteArray, at: Int): Long =
        (bytes.at(at) shr 1 and 7).toLong() shl 30 or
            (bytes.at(at + 1).toLong() shl 22) or (bytes.at(at + 2) shr 1).toLong().shl(15) or
            (bytes.at(at + 3).toLong() shl 7) or (bytes.at(at + 4) shr 1).toLong()

    private fun writeTime(bytes: ByteArray, at: Int, time: Long) {
        val ticks = time and TIME_MASK
        bytes[at] = (bytes.at(at) and 0xF1 or ((ticks shr 30).toInt() and 7 shl 1)).toByte()
        bytes[at + 1] = (ticks shr 22).toByte()
        bytes[at + 2] = ((ticks shr 14).toInt() and 0xFE or 1).toByte()
        bytes[at + 3] = (ticks shr 7).toByte()
        bytes[at + 4] = ((ticks shl 1).toInt() and 0xFE or 1).toByte()
    }

    /** Moves the 33 bits of the program's clock at [at], and leaves its fine part. */
    private fun moveClock(bytes: ByteArray, at: Int, moved: Long) {
        val ticks = ((0..3).fold(0L) { value, i -> value shl 8 or bytes.at(at + i).toLong() } shl 1 or (bytes.at(at + 4) shr 7).toLong()) + moved and TIME_MASK
        for (i in 0..3) bytes[at + i] = (ticks shr (25 - 8 * i)).toByte()
        bytes[at + 4] = (bytes.at(at + 4) and 0x7F or ((ticks and 1).toInt() shl 7)).toByte()
    }

    private fun ByteArray.at(index: Int): Int = this[index].toInt() and 0xFF

    private companion object {
        const val SYNC: Byte = 0x47
        const val PACKET = 188
        const val NULL_PACKET = 0x1FFF
        const val TIME_MASK = (1L shl 33) - 1

        /** One frame of 25 a second, which the first frame of a connection comes after the last one. */
        const val STEP = 3_600L

        /** Three seconds. A longer jump ahead is another clock, or a break that nobody should wait out in silence. */
        const val LONGEST_GAP = 270_000L
    }
}
