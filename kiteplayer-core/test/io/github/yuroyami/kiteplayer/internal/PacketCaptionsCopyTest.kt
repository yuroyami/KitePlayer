package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The caption scan of a hardware decoder's lane reads each packet into one array of its own,
 * through [PlayerPacket.copyInto], and never asks for a new copy of the packet (#889).
 */
class PacketCaptionsCopyTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** A length-prefixed H.264 packet of [units]. */
    private fun packetOf(vararg units: ByteArray): ByteArray =
        units.fold(ByteArray(0)) { all, unit -> all + bytes(0, 0, 0, unit.size) + unit }

    private val triplets = bytes(0xFC, 0x94, 0x2C)

    /** An SEI unit with one A/53 caption message that holds [triplets]. No byte needs escaping. */
    private val sei = run {
        val t35 = bytes(0xB5, 0x00, 0x31, 'G'.code, 'A'.code, '9'.code, '4'.code, 0x03, 0x40 or 1, 0xFF) + triplets + bytes(0xFF)
        bytes(0x06, 4, t35.size) + t35 + bytes(0x80)
    }
    private val slice = bytes(0x65, 0x88, 0x84, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10)

    /** A packet that can only be read through [copyInto]. */
    private class InPlaceOnly(private val payload: ByteArray, micros: Long) : PlayerPacket {
        var copies = 0
        override val streamIndex = 0
        override val pts: Pts = Pts(micros)
        override val dts: Pts? = null
        override val duration: Pts? = null
        override val isKeyframe = true
        override val sizeBytes = payload.size
        override val bytePosition: Long? = null
        override fun copyBytes(): ByteArray = error("the caption scan asked for a new copy of the packet")
        override fun copyInto(destination: ByteArray, destinationOffset: Int, offset: Int, length: Int): Int {
            copies++
            payload.copyInto(destination, destinationOffset, offset, offset + length)
            return length
        }
        override fun close() = Unit
    }

    @Test
    fun theScanReadsEachPacketIntoItsOwnArray() {
        val captions = PacketCaptions(hevc = false, nalLengthSize = 4)
        val first = InPlaceOnly(packetOf(sei, slice, slice), micros = 0)
        val second = InPlaceOnly(packetOf(slice), micros = 40_000)
        val third = InPlaceOnly(packetOf(sei, slice), micros = 80_000)
        for (packet in listOf(first, second, third)) captions.read(packet, Generation.Initial)

        val delivered = ArrayList<Pair<Long, ByteArray>>()
        captions.picture(80_000, Generation.Initial, own = null) { at, found -> delivered += at to found }

        // The second packet is shorter than the first, so the array still holds the first one's tail.
        // Only the second packet's own bytes are read, so it gives no caption.
        assertEquals(listOf(0L, 80_000L), delivered.map { it.first })
        for ((_, found) in delivered) assertContentEquals(triplets, found)
        assertEquals(listOf(1, 1, 1), listOf(first.copies, second.copies, third.copies))
    }

    @Test
    fun theDefaultCopyIntoCopiesTheRangeItIsAskedFor() {
        val payload = bytes(1, 2, 3, 4, 5)
        val packet = object : PlayerPacket {
            override val streamIndex = 0
            override val pts: Pts? = null
            override val dts: Pts? = null
            override val duration: Pts? = null
            override val isKeyframe = false
            override val sizeBytes = payload.size
            override val bytePosition: Long? = null
            override fun copyBytes(): ByteArray = payload.copyOf()
            override fun close() = Unit
        }
        val destination = ByteArray(4)
        assertEquals(2, packet.copyInto(destination, destinationOffset = 1, offset = 2, length = 2))
        assertContentEquals(bytes(0, 3, 4, 0), destination)
        assertFailsWith<IndexOutOfBoundsException> { packet.copyInto(destination, offset = 4, length = 2) }
        assertFailsWith<IndexOutOfBoundsException> { packet.copyInto(destination, destinationOffset = 3, length = 2) }
        assertContentEquals(bytes(0, 3, 4, 0), destination)
    }
}
