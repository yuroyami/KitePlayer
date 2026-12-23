package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.test.runTest
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The JVM finds the NFS provider through its service file, and the provider answers only `nfs://`.
 * With a proxy set, it refuses an `nfs://` address without a connection made (#1005, #1011).
 */
class NfsDiscoveryTest {

    @Test
    fun theServiceFileNamesTheProvider() {
        val providers = ServiceLoader.load(MediaIoResolverProvider::class.java).toList()
        assertNotNull(providers.singleOrNull { it.id == "io.github.yuroyami.kiteplayer.nfs" }, "found ${providers.map { it.id }}")
    }

    @Test
    fun theProviderLeavesOtherSchemesAlone() = runTest {
        val resolver = NfsMediaIoResolverProvider().create()
        assertNull(resolver.resolve("https://example.com/film.mkv"))
        assertNull(resolver.resolve("/home/me/film.mkv"))
    }

    @Test
    fun aMalformedAddressIsAConfigurationError() = runTest {
        val failure = assertFailsWith<PlaybackException> { NfsMediaIoResolverProvider().create().resolve("nfs://nas/export/a.mkv?uid=nobody") }
        assertIs<PlaybackError.ConfigurationInvalid>(failure.error)
    }

    @Test
    fun withAProxyAnNfsAddressFailsWithoutAConnection() = runTest {
        val provider = ServiceLoader.load(MediaIoResolverProvider::class.java).single { it.id == "io.github.yuroyami.kiteplayer.nfs" }
        val resolver = assertNotNull(provider.createWith(OpenContext(proxy = NetworkProxy("http://proxy.test:3128"))))
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 300
            val address = "nfs://127.0.0.1:${server.localPort}/export/film.mkv?mountport=${server.localPort}"
            val failure = assertFailsWith<PlaybackException> { resolver.resolve(address) }
            assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "failed with ${failure.error}")
            val connected = try {
                server.accept().close()
                true
            } catch (_: SocketTimeoutException) {
                false
            }
            assertFalse(connected, "a connection went past the proxy")
        }
        assertNull(resolver.resolve("https://example.com/film.mkv"))
    }

    @Test
    fun withoutAProxyOtherAddressesAreLeftAlone() = runTest {
        assertNull(NfsMediaIoResolverProvider().createWith(OpenContext()).resolve("https://example.com/film.mkv"))
    }
}
