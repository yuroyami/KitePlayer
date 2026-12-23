package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.MediaIoException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** A receiver through a gap of the network, over a scripted socket. */
class SrtOutageTest {

    private class Link : Connection {
        val arriving = LinkedBlockingQueue<ByteArray>()
        val refused = AtomicInteger(0)

        @Volatile
        var refuses = false

        @Volatile
        var gone = false

        override fun read(into: ByteArray, offset: Int, length: Int, timeout: Duration): Int {
            if (gone) return -1
            val packet = arriving.poll(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS) ?: return if (gone) -1 else 0
            packet.copyInto(into, offset)
            return packet.size
        }

        override fun write(from: ByteArray, offset: Int, length: Int) {
            if (!refuses) return
            refused.incrementAndGet()
            throw MediaIoException("Network is unreachable")
        }

        override fun cancel() {
            gone = true
        }

        override fun close() {
            gone = true
        }

        fun data(sequence: Int) {
            val packet = ByteArray(Srt.HEADER + 4)
            packet.putWord(0, sequence)
            packet.putWord(4, 3 shl 30)
            packet.putWord(12, SOCKET)
            packet.putWord(Srt.HEADER, sequence)
            arriving += packet
        }
    }

    private fun withReceiver(block: suspend (Link, SrtReceiver) -> Unit) = runBlocking {
        val link = Link()
        val receiver = SrtReceiver(link, SOCKET, 2, FIRST, null, null, 120.milliseconds, TimeSource.Monotonic.markNow(), null)
        val running = thread(isDaemon = true) { receiver.run() }
        try {
            withTimeout(20.seconds) { block(link, receiver) }
        } finally {
            receiver.close()
            running.join(5_000)
        }
    }

    private suspend fun SrtReceiver.sequences(count: Int): List<Int> = List(count) { output.receive().word(0) }

    /** What a fast sender sent past the window during an outage does not end the stream (#1485). */
    @Test
    fun aGapLongerThanTheWindowGoesOnAtThePacketAfterIt() = withReceiver { link, receiver ->
        link.data(FIRST)
        link.data(FIRST + 1)
        link.data(FIRST + 3)
        assertEquals(listOf(FIRST, FIRST + 1), receiver.sequences(2))
        val after = FIRST + 100_000
        repeat(3) { link.data(after + it) }
        assertEquals(listOf(FIRST + 3, after, after + 1, after + 2), receiver.sequences(4))
        assertEquals(100_000L - 3, receiver.stats().skipped, "the packets nobody saw are not counted")
    }

    /** A packet that the system cannot send is one lost packet, not the end of the stream (#1479). */
    @Test
    fun aNetworkThatRefusesToSendDoesNotEndTheStream() = withReceiver { link, receiver ->
        link.data(FIRST)
        assertContentEquals(listOf(FIRST), receiver.sequences(1))
        link.refuses = true
        val until = TimeSource.Monotonic.markNow() + 3.seconds
        while (link.refused.get() == 0 && until.hasNotPassedNow()) Thread.sleep(5)
        assertTrue(link.refused.get() > 0, "nothing was sent, so nothing was refused")
        link.data(FIRST + 1)
        assertEquals(listOf(FIRST + 1), receiver.sequences(1))
    }

    private companion object {
        const val SOCKET = 0x77
        const val FIRST = 1_000
    }
}
