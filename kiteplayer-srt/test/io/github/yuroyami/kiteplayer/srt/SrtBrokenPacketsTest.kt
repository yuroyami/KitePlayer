package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.MediaIoException
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The receiver against the packets of a real SRT sender ([SrtSamples]) that something broke on the
 * way: cut at every length and changed at random (#1781). Every run ends with what could be read, or
 * with the reader's own error.
 */
class SrtBrokenPacketsTest {

    /** Gives one of [packets] for each read, and ends after the last. */
    private class Recorded(private val packets: List<ByteArray>) : Connection {
        private var next = 0

        override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
            val packet = packets.getOrNull(next++) ?: return -1
            val count = minOf(length, packet.size)
            packet.copyInto(into, offset, 0, count)
            return count
        }

        override fun write(from: ByteArray, offset: Int, length: Int) = Unit
        override fun cancel() = Unit
        override fun close() = Unit
    }

    private class Played(val payloads: List<ByteArray>, val stats: SrtStats?, val failure: Throwable?)

    /** Runs the whole session over [packets]. Anything but the reader's own error fails the test. */
    private fun play(sample: SrtSample, packets: List<ByteArray>, what: () -> String): Played {
        val payloads = ArrayList<ByteArray>()
        var receiver: SrtReceiver? = null
        val failure = try {
            val connection = Recorded(packets)
            val open = if (sample.address.listener) {
                SrtReceiver.listen(sample.address, SrtSamples::random, { _, _ -> connection }) { true }
            } else {
                SrtReceiver.call(sample.address, SrtSamples::random, { _, _ -> connection }) { true }
            }
            receiver = open
            open.run()
            while (true) payloads += open.output.tryReceive().getOrNull() ?: break
            open.output.tryReceive().exceptionOrNull()
        } catch (failure: Exception) {
            failure
        }
        if (failure != null && failure !is MediaIoException) throw AssertionError("${sample.name}, ${what()}: $failure", failure)
        return Played(payloads, receiver?.stats(), failure)
    }

    private fun List<ByteArray>.with(index: Int, packet: ByteArray): List<ByteArray> = toMutableList().also { it[index] = packet }

    private fun isData(packet: ByteArray): Boolean = !Srt.isControl(packet)

    @Test
    fun theRecordedPacketsPlay() {
        for (sample in SrtSamples.all) {
            val played = play(sample, sample.packets) { "as recorded" }
            assertEquals(null, played.failure, sample.name)
            assertEquals(sample.packets.count(::isData), played.payloads.size, "${sample.name}: the packets that came out")
            for (payload in played.payloads) {
                assertTrue(payload.size % 188 == 0 && payload.indices.step(188).all { payload[it] == 0x47.toByte() }, "${sample.name}: a payload is no transport stream")
            }
        }
    }

    @Test
    fun aPacketCutAtAnyLengthEndsInWhatCouldBeReadOrInAnErrorOfTheReader() {
        var cuts = 0
        for (sample in SrtSamples.all) {
            for ((index, packet) in sample.packets.withIndex()) {
                // Past the headers of the media, a cut only makes the payload shorter.
                for (size in 0 until minOf(packet.size, 256)) {
                    val _ = play(sample, sample.packets.with(index, packet.copyOf(size))) { "packet $index of $size bytes" }
                    cuts++
                }
            }
        }
        println("SRT: ${SrtSamples.all.sumOf { it.packets.size }} recorded packets in ${SrtSamples.all.size} sessions, $cuts cuts")
    }

    @Test
    fun aPacketWithChangedBytesEndsInWhatCouldBeReadOrInAnErrorOfTheReader() {
        val random = Random(1781)
        var whole = 0
        for (sample in SrtSamples.all) {
            repeat(CHANGES) { run ->
                val index = random.nextInt(sample.packets.size)
                val packet = sample.packets[index].copyOf()
                val spots = List(random.nextInt(1, 5)) { random.nextInt(minOf(packet.size, 256)) }
                for (at in spots) packet[at] = EDGES.getOrElse(random.nextInt(EDGES.size * 2)) { random.nextInt() }.toByte()
                if (play(sample, sample.packets.with(index, packet)) { "change $run, packet $index at $spots" }.failure == null) whole++
            }
        }
        println("SRT: ${CHANGES * SrtSamples.all.size} changes of ${SrtSamples.all.size} sessions, $whole ended without an error")
    }

    /** Every word of every packet with the numbers at the edge of its range. */
    @Test
    fun aNumberAtTheEdgeOfItsRangeEndsInWhatCouldBeReadOrInAnErrorOfTheReader() {
        var changes = 0
        for (sample in SrtSamples.all) {
            for ((index, packet) in sample.packets.withIndex()) {
                for (at in 0..minOf(packet.size, 128) - 4 step 4) {
                    for (value in listOf(Int.MAX_VALUE, Int.MIN_VALUE, -1, 0, 0xFFFF, -0x10000)) {
                        val _ = play(sample, sample.packets.with(index, packet.copyOf().also { it.putWord(at, value) })) { "packet $index with $value at $at" }
                        changes++
                    }
                }
            }
        }
        println("SRT: $changes numbers at the edge of their range")
    }

    @Test
    fun aPacketNobodyCanReadDoesNotMoveTheStream() {
        for (sample in SrtSamples.all) {
            val first = sample.packets.indexOfFirst(::isData)
            // The odd key, which this sender never gave, on a packet a million places ahead.
            val foreign = sample.packets[first].copyOf().also {
                it.putWord(0, Srt.seqNext(it.word(0), 1 shl 20))
                it.putWord(4, it.word(4) and (3 shl 27).inv() or (2 shl 27))
            }
            val packets = sample.packets.toMutableList().also { it.add(first + 1, foreign) }
            val played = play(sample, packets) { "a packet nobody can read" }
            assertEquals(0L, played.stats?.lost, "${sample.name}: the packets that count as lost")
            assertEquals(sample.packets.count(::isData), played.payloads.size, "${sample.name}: the packets that came out")
        }
    }

    private companion object {
        const val CHANGES = 5_000

        /** The bytes that a length most often breaks on. A place past the end stands for any byte. */
        val EDGES = listOf(0, 1, 0x7F, 0x80, 0xFF)
    }
}

/** One recorded session: the datagrams of the sender, in order. */
internal class SrtSample(val name: String, address: String, packets: String) {
    val address: SrtAddress = checkNotNull(SrtAddress.parse(address))
    private val recorded: List<ByteArray> = packets.trimIndent().lines().map { Base64.decode(it) }

    /** The recorded packets, and after them those a sender sends only now and then: a dropped range and its key again. */
    val packets: List<ByteArray> = buildList {
        addAll(recorded)
        val receiver = SrtSamples.random(4).word(0) and 0x3FFFFFFF
        val last = Srt.sequence(recorded.last())
        val dropped = ByteArray(8).also { it.putWord(0, Srt.seqNext(last)); it.putWord(4, Srt.seqNext(last, 3)) }
        add(Srt.control(Srt.DROPREQ, 0, 1, 0, receiver, dropped))
        val passphrase = this@SrtSample.address.passphrase ?: return@buildList
        val key = if (this@SrtSample.address.listener) {
            checkNotNull(Handshake.decode(recorded[1], recorded[1].size)?.extension(Srt.EXT_KM_REQUEST))
        } else {
            KeyMaterial.create(passphrase, 16, SrtSamples::random).first.encode()
        }
        add(Srt.control(Srt.EXTENDED, Srt.EXT_KMREQ, 0, 0, receiver, key))
    }
}
