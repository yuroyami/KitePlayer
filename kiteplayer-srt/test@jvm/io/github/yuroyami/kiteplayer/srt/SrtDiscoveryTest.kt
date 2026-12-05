package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.test.runTest
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The JVM finds the SRT provider through its service file, and the provider answers only `srt://`.
 * With a proxy set, it refuses an `srt://` address without a datagram sent (#1005).
 */
class SrtDiscoveryTest {

    @Test
    fun theServiceFileNamesTheProvider() {
        val providers = ServiceLoader.load(MediaIoResolverProvider::class.java).toList()
        assertNotNull(providers.singleOrNull { it.id == "io.github.yuroyami.kiteplayer.srt" }, "found ${providers.map { it.id }}")
    }

    @Test
    fun theProviderLeavesOtherSchemesAlone() = runTest {
        val resolver = SrtMediaIoResolverProvider().create()
        assertNull(resolver.resolve("https://example.com/live.ts"))
        assertNull(resolver.resolve("udp://127.0.0.1:9000"))
    }

    @Test
    fun withAProxyAnSrtAddressFailsWithoutADatagramSent() = runTest {
        val provider = ServiceLoader.load(MediaIoResolverProvider::class.java).single { it.id == "io.github.yuroyami.kiteplayer.srt" }
        val resolver = assertNotNull(provider.createWith(OpenContext(proxy = NetworkProxy("http://proxy.test:3128"))))
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { sender ->
            sender.soTimeout = 300
            for (address in listOf("srt://127.0.0.1:${sender.localPort}", "srt://:${sender.localPort}?mode=listener")) {
                val failure = assertFailsWith<PlaybackException>(address) { resolver.resolve(address) }
                assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "$address failed with ${failure.error}")
            }
            val received = try {
                sender.receive(DatagramPacket(ByteArray(2048), 2048))
                true
            } catch (_: SocketTimeoutException) {
                false
            }
            assertFalse(received, "a datagram went past the proxy")
        }
        // Every other address is left to the providers that read it.
        assertNull(resolver.resolve("https://example.com/live.ts"))
    }

    @Test
    fun withoutAProxyTheProviderUsesItsOwnResolver() {
        val store = object : SegmentStore {
            override val namespace: String = ""
            override val privateToOneAccount: Boolean = false
            override val sizeBytes: Long = 0
            override fun open(name: String): SegmentStoreEntry = error("unused")
            override fun remove(name: String) = Unit
            override fun clear() = Unit
            override fun close() = Unit
        }
        assertNull(SrtMediaIoResolverProvider().createWith(OpenContext()))
        assertNull(SrtMediaIoResolverProvider().createWith(OpenContext(segmentStore = store)))
    }
}
