package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import kotlinx.coroutines.test.runTest
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The JVM finds the SRT provider through its service file, and the provider answers only `srt://`. */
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
}
