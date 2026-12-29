package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** How the connections of a live transport stream follow each other (#1893). */
class TransportJoinerTest {
    private val mask = (1L shl 33) - 1

    /** A packet of the stream [id]: with [time] the start of a frame, and without one the middle of it. */
    private fun packet(id: Int, count: Int, time: Long? = null, clock: Long? = null): ByteArray {
        val out = ByteArray(188) { 0x55 }
        out[0] = 0x47
        out[1] = ((if (time != null) 0x40 else 0) or (id shr 8)).toByte()
        out[2] = id.toByte()
        out[3] = ((if (clock != null) 0x30 else 0x10) or count).toByte()
        var at = 4
        if (clock != null) {
            out[4] = 7
            out[5] = 0x10
            for (i in 0..3) out[6 + i] = (clock shr (25 - 8 * i)).toByte()
            out[10] = (((clock and 1).toInt() shl 7) or 0x7E).toByte()
            out[11] = 0
            at = 12
        }
        if (time != null) {
            byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5).copyInto(out, at)
            out[at + 9] = (0x21 or ((time shr 30).toInt() and 7 shl 1)).toByte()
            out[at + 10] = (time shr 22).toByte()
            out[at + 11] = ((time shr 14).toInt() or 1).toByte()
            out[at + 12] = (time shr 7).toByte()
            out[at + 13] = ((time shl 1).toInt() or 1).toByte()
        }
        return out
    }

    private class Read(val id: Int, val count: Int, val time: Long?, val clock: Long?)

    private fun read(bytes: ByteArray): List<Read> {
        assertEquals(0, bytes.size % 188)
        fun at(i: Int) = bytes[i].toLong() and 0xFF
        return (bytes.indices step 188).map { p ->
            val hasClock = at(p + 3) and 0x20 != 0L
            val f = p + if (hasClock) 12 else 4
            val time = if (at(p + 1) and 0x40 == 0L) null else {
                (at(f + 9) shr 1 and 7 shl 30) or (at(f + 10) shl 22) or (at(f + 11) shr 1 shl 15) or (at(f + 12) shl 7) or (at(f + 13) shr 1)
            }
            val clock = if (hasClock) (at(p + 6) shl 25) or (at(p + 7) shl 17) or (at(p + 8) shl 9) or (at(p + 9) shl 1) or (at(p + 10) shr 7) else null
            Read(((at(p + 1) and 0x1F shl 8) or at(p + 2)).toInt(), (at(p + 3) and 15).toInt(), time, clock)
        }
    }

    private fun join(first: List<ByteArray>, second: List<ByteArray>, cut: Int = 0): List<Read> {
        val joiner = TransportJoiner()
        val before = first.reduce(ByteArray::plus)
        assertContentEquals(before, joiner.take(before, before.size))
        // The connection ends in the middle of a packet, and the next one starts in one.
        val _ = joiner.take(ByteArray(100) { if (it == 0) 0x47 else 1 }, 100)
        joiner.connected()
        val after = second.reduce(ByteArray::plus).let { it.copyOfRange(cut, it.size) }
        var out = ByteArray(0)
        for (at in after.indices step 333) {
            val part = after.copyOfRange(at, minOf(at + 333, after.size))
            out += joiner.take(part, part.size)
        }
        return read(out)
    }

    private val first = listOf(packet(256, 0, 900_000, clock = 890_000), packet(257, 5, 896_400), packet(256, 1, 903_600), packet(256, 2))

    @Test
    fun aClockThatStartsAgainGoesOn() {
        val out = join(
            first,
            listOf(packet(300, 1), packet(256, 9), packet(256, 10, 7_200, clock = 4_000), packet(257, 3), packet(257, 4, 3_600), packet(256, 11), packet(256, 12, 10_800)),
            cut = 50,
        )
        assertEquals(listOf(256, 257, 256, 256), out.map { it.id }, "the frames that were cut are left out")
        assertEquals(listOf(907_200L, 903_600L, null, 910_800L), out.map { it.time })
        assertEquals(904_000L, out.first().clock)
        assertEquals(listOf(3, 6, 4, 5), out.map { it.count })
    }

    @Test
    fun aFirstConnectionThatStartsInsideAPacketIsJoinedToo() {
        val joiner = TransportJoiner()
        val bytes = first.reduce(ByteArray::plus)
        // The first packet is cut, and what came of it is too little to tell at first.
        assertEquals(0, joiner.take(bytes.copyOfRange(60, 300), 240).size)
        val before = joiner.take(bytes.copyOfRange(300, bytes.size), bytes.size - 300)
        assertEquals(listOf(257, 256, 256), read(before).map { it.id })
        joiner.connected()
        val next = listOf(packet(256, 9, 7_200), packet(256, 10), packet(256, 11)).reduce(ByteArray::plus)
        assertEquals(907_200L, read(joiner.take(next, next.size)).first().time)
    }

    @Test
    fun aClockThatRunsOnIsLeftAlone() {
        val out = join(first, listOf(packet(256, 0, 1_000_000), packet(256, 1, 1_003_600), packet(256, 2)))
        assertEquals(listOf(1_000_000L, 1_003_600L, null), out.map { it.time })
    }

    @Test
    fun aClockFarAheadOrNearItsEndGoesOn() {
        val ahead = join(first, listOf(packet(256, 0, mask - 100), packet(256, 1, 3_499), packet(256, 2)))
        assertEquals(listOf(907_200L, 910_800L, null), ahead.map { it.time })
        val late = listOf(packet(256, 0, mask - 3_699), packet(256, 1, mask - 99), packet(256, 2))
        val wrapped = join(late, listOf(packet(256, 0, 50_000), packet(256, 1), packet(256, 2)))
        assertEquals(50_000L, wrapped.first().time, "a clock that starts again after its last value runs on")
        val again = join(late, listOf(packet(256, 0, 900_000), packet(256, 1), packet(256, 2)))
        assertEquals(3_500L - 0L, again.first().time)
    }

    @Test
    fun anythingElsePassesThrough() {
        val joiner = TransportJoiner()
        val song = ByteArray(1_000) { (it * 7).toByte() }
        assertContentEquals(song, joiner.take(song, song.size))
        joiner.connected()
        assertContentEquals(song, joiner.take(song, song.size))
        val short = TransportJoiner()
        assertEquals(0, short.take(byteArrayOf(0x47, 1, 2), 3).size)
        assertContentEquals(byteArrayOf(0x47, 1, 2), short.rest())
    }
}
