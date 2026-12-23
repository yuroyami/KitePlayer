package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.io.openUdp
import java.net.DatagramSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The listener against a scripted caller on the loopback address: a stray sender before the caller
 * does not take the port over (#1040), packets that are clear or name another socket are dropped
 * (#1039), and a caller that never finishes its handshake fails the open with a reason (#1036).
 */
class SrtListenerGuardTest {

    private val pool = Executors.newCachedThreadPool()

    @AfterTest
    fun stop() {
        pool.shutdownNow()
    }

    private fun freePort(): Int = DatagramSocket(0).use { it.localPort }

    private fun Connection.receive(): ByteArray {
        val into = ByteArray(2048)
        val got = read(into, 0, into.size, 5.seconds)
        check(got > 0) { "nothing came back: $got" }
        return into.copyOf(got)
    }

    private class Caller(val connection: Connection, val socketId: Int, val listenerId: Int, val isn: Int, val key: ByteArray, val salt: ByteArray)

    /** Runs the caller half of the handshake against the listener on [port], with [passphrase]. */
    private fun handshake(port: Int, passphrase: String): Caller {
        val connection = openUdp("127.0.0.1", port, 1 shl 16)
        val socketId = 0x1234
        val isn = 1_000
        fun send(body: ByteArray) {
            val packet = Srt.control(Srt.HANDSHAKE, 0, 0, 0, 0, body)
            connection.write(packet, 0, packet.size)
        }
        send(Handshake(4, 0, 2, isn, Srt.HS_INDUCTION, socketId, 0).encode())
        val induction = checkNotNull(connection.receive().let { Handshake.decode(it, it.size) })
        val (material, key) = KeyMaterial.create(passphrase, 16)
        val extensions = listOf(Srt.EXT_HSREQ to Handshake.srtOptions(120, 120), Srt.EXT_KM_REQUEST to material.encode())
        send(Handshake(5, 2, Srt.FLAG_HS or Srt.FLAG_KM, isn, Srt.HS_CONCLUSION, socketId, induction.cookie, extensions).encode())
        val concluded = checkNotNull(connection.receive().let { Handshake.decode(it, it.size) })
        assertEquals(Srt.HS_CONCLUSION, concluded.type, "the listener refused the conclusion")
        return Caller(connection, socketId, concluded.socketId, isn, key, material.salt)
    }

    /** A data packet of [sequence] for socket [destination], encrypted unless [clear]. */
    private fun Caller.data(sequence: Int, payload: ByteArray, destination: Int = listenerId, clear: Boolean = false): ByteArray {
        val packet = ByteArray(Srt.HEADER + payload.size)
        packet.putWord(0, sequence)
        packet.putWord(4, (3 shl 30) or (if (clear) 0 else 1 shl 27))
        packet.putWord(12, destination)
        payload.copyInto(packet, Srt.HEADER)
        if (!clear) aesCtr(key).apply(PayloadKeys.counter(packet, salt), packet, Srt.HEADER, payload.size)
        return packet
    }

    @Test
    fun aStrayDatagramClearDataAndAnotherSocketsPacketsAreDropped() {
        val port = freePort()
        val address = checkNotNull(SrtAddress.parse("srt://:$port?passphrase=kiteplayer-secret"))
        val listening = pool.submit(Callable { SrtReceiver.listen(address) { true } })
        Thread.sleep(200)
        // A stray sender reaches the port first.
        openUdp("127.0.0.1", port, 1 shl 16).use { stray -> stray.write(byteArrayOf(1, 2, 3, 4), 0, 4) }
        val caller = handshake(port, "kiteplayer-secret")
        val receiver = listening.get(10, TimeUnit.SECONDS)
        pool.submit { receiver.run() }
        try {
            val first = ByteArray(188) { 1 }
            val forged = ByteArray(188) { 2 }
            val second = ByteArray(188) { 3 }
            val elsewhere = ByteArray(188) { 4 }
            val third = ByteArray(188) { 5 }
            for (packet in listOf(
                caller.data(caller.isn, first),
                caller.data(caller.isn + 1, forged, clear = true),
                caller.data(caller.isn + 1, second),
                caller.data(caller.isn + 2, elsewhere, destination = caller.listenerId + 1),
                caller.data(caller.isn + 2, third),
            )) {
                caller.connection.write(packet, 0, packet.size)
            }
            val read = List(3) { assertTrueNotNull(receiver.output.receiveWithin()) }
            assertContentEquals(first, read[0])
            assertContentEquals(second, read[1], "the clear packet took the place of the encrypted one")
            assertContentEquals(third, read[2], "a packet for another socket was played")
            assertEquals(1L, receiver.stats().undecryptable, "the clear packet was not counted")
        } finally {
            receiver.close()
            caller.connection.close()
        }
    }

    @Test
    fun aCallerThatNeverFinishesItsHandshakeFailsTheOpenWithAReason() {
        val port = freePort()
        val address = checkNotNull(SrtAddress.parse("srt://:$port?connect_timeout=1000"))
        val listening = pool.submit(Callable { SrtReceiver.listen(address) { true } })
        Thread.sleep(200)
        openUdp("127.0.0.1", port, 1 shl 16).use { caller ->
            val induction = Srt.control(Srt.HANDSHAKE, 0, 0, 0, 0, Handshake(4, 0, 2, 7, Srt.HS_INDUCTION, 0x99, 0).encode())
            caller.write(induction, 0, induction.size)
            val failure = assertFailsWith<java.util.concurrent.ExecutionException> { listening.get(10, TimeUnit.SECONDS) }
            val cause = failure.cause
            assertTrue(cause is MediaIoException && "did not finish it" in cause.message.orEmpty(), "the open failed with $cause")
        }
    }

    private fun kotlinx.coroutines.channels.Channel<ByteArray>.receiveWithin(): ByteArray? =
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(5.seconds) { receive() } }

    private fun assertTrueNotNull(value: ByteArray?): ByteArray = checkNotNull(value) { "the receiver delivered too few packets" }
}
