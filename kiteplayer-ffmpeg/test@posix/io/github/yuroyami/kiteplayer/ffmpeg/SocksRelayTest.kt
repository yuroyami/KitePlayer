package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.NetworkProxy
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The relay to a SOCKS proxy over the sockets of a POSIX system (#1577). The JVM's own are played through in `SocksStreamTest`. */
class SocksRelayTest {

    private fun Wire.take(count: Int): ByteArray {
        var all = ByteArray(0)
        while (all.size < count) {
            val part = ByteArray(count - all.size)
            val now = read(part)
            check(now > 0) { "the other side hung up after ${all.size} of $count bytes" }
            all += part.copyOf(now)
        }
        return all
    }

    @Test
    fun bytesGoBothWaysAndACloseEndsTheConnection(): Unit = runBlocking {
        withTimeout(20_000) {
            val proxy = listenOnThisDevice()
            val asked = ArrayList<Byte>()
            val serving = launch(blockingWork) {
                val wire = checkNotNull(proxy.accept())
                val _ = wire.take(3)
                wire.write(byteArrayOf(5, 0), 2)
                asked += wire.take(4 + 1 + 9 + 2).toList()
                wire.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), 10)
                val sent = wire.take(100_000)
                wire.write(sent, sent.size)
                assertEquals(-1, wire.read(ByteArray(1)), "the close of the relay reaches the proxy")
                wire.release()
            }
            val relay = checkNotNull(openProxyRelay(checkNotNull(streamServer("tcp://kite.test:258")), NetworkProxy("socks5h://127.0.0.1:${proxy.port}")))
            val near = connectWire(LOOPBACK, relay.port)
            val data = ByteArray(100_000) { (it * 7).toByte() }
            val writing = launch(blockingWork) { near.write(data, data.size) }
            assertContentEquals(data, near.take(data.size))
            writing.join()
            relay.close()
            serving.join()
            assertEquals(listOf<Byte>(5, 1, 0, 3, 9) + "kite.test".encodeToByteArray().toList() + listOf<Byte>(1, 2), asked)
            assertEquals(-1, near.read(ByteArray(1)))
            near.release()
            proxy.hangUp()
            proxy.release()
        }
    }

    @Test
    fun aProxyThatIsNotThereIsNamedAsTheReason(): Unit = runBlocking {
        val closed = listenOnThisDevice().let { it.release(); it.port }
        val relay = checkNotNull(openProxyRelay(checkNotNull(streamServer("tcp://kite.test:9")), NetworkProxy("socks5h://127.0.0.1:$closed")))
        val near = connectWire(LOOPBACK, relay.port)
        withTimeout(10_000) { while (relay.failure == null) delay(10) }
        assertTrue("does not answer" in relay.failure.orEmpty(), relay.failure)
        near.release()
        relay.close()
    }
}
