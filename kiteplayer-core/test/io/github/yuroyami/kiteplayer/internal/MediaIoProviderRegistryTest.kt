@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

class MediaIoProviderRegistryTest {
    private class Provider(override val id: String, private val trace: MutableList<String>) : MediaIoResolverProvider {
        var creates = 0
        override fun create(): MediaIoResolver {
            creates++
            return MediaIoResolver { trace += id; null }
        }
    }

    @Test
    fun registrationIsLazyAndSelectionIsSortedRegardlessOfRegistrationOrder() = runTest {
        val trace = mutableListOf<String>()
        val z = Provider("z", trace)
        val a = Provider("a", trace)
        val registry = MediaIoProviderRegistry()
        registry.register(z)
        registry.register(a)
        assertEquals(0, z.creates + a.creates)
        assertNull(registry.resolve("file:///media", emptyMap()))
        assertEquals(listOf("a", "z"), trace)
        registry.resolve("file:///other", emptyMap())
        assertEquals(1, a.creates)
        assertEquals(1, z.creates)
    }

    @Test
    fun duplicateIdentifiersRefuseInsteadOfDependingOnInitializationOrder() {
        val registry = MediaIoProviderRegistry()
        val first = Provider("same", mutableListOf())
        registry.register(first)
        registry.register(first)
        assertFailsWith<IllegalArgumentException> { registry.register(Provider("same", mutableListOf())) }
        assertFailsWith<IllegalArgumentException> { registry.register(Provider(" ", mutableListOf())) }
    }

    @Test
    fun concurrentRegistrationAndResolutionCreateOneSharedStatelessResolver() = runTest {
        val registry = MediaIoProviderRegistry()
        val creates = atomic(0)
        val opens = atomic(0)
        val provider = object : MediaIoResolverProvider {
            override val id: String = "one"
            override fun create(): MediaIoResolver {
                creates.incrementAndGet()
                return MediaIoResolver { opens.incrementAndGet(); null }
            }
        }
        (1..64).map {
            async(Dispatchers.Default) {
                registry.register(provider)
                registry.resolve("https://host/media", emptyMap())
            }
        }.awaitAll()
        assertEquals(1, creates.value)
        assertEquals(64, opens.value)
    }

    @Test
    fun aProviderFailureDoesNotSilentlySelectAnotherTransport() = runTest {
        val registry = MediaIoProviderRegistry()
        registry.register(object : MediaIoResolverProvider {
            override val id: String = "a"
            override fun create(): MediaIoResolver = MediaIoResolver { error("authentication refused") }
        })
        val trace = mutableListOf<String>()
        registry.register(Provider("z", trace))
        assertFailsWith<IllegalStateException> { registry.resolve("https://host/media", emptyMap()) }
        assertEquals(emptyList(), trace)
    }

    @Test
    fun aProviderThatServesLocalFilesIsAskedOnlyForALocalFile() = runTest {
        val trace = mutableListOf<String>()
        val files = object : MediaIoResolverProvider {
            override val id: String = "files"
            override val servesLocalFiles: Boolean = true
            override fun create(): MediaIoResolver = MediaIoResolver { uri -> trace += "files:$uri"; null }
        }
        val registry = MediaIoProviderRegistry()
        registry.register(Provider("network", trace))
        registry.register(files)
        assertNull(registry.resolve("/media/a.ts", emptyMap()))
        assertEquals(listOf("network"), trace, "automatic resolution asked a provider of local files")
        trace.clear()
        assertNull(registry.resolveLocalFile("/media/a.ts"))
        assertEquals(listOf("files:/media/a.ts"), trace)
    }

    @Test
    fun aPlayersSegmentStoreGoesToAProviderThatKeepsSegmentsAndToNoOther() = runTest {
        val store = object : SegmentStore {
            override val namespace: String = ""
            override val privateToOneAccount: Boolean = false
            override val sizeBytes: Long = 0
            override fun open(name: String): SegmentStoreEntry = error("unused")
            override fun remove(name: String) = Unit
            override fun clear() = Unit
            override fun close() = Unit
        }
        val trace = mutableListOf<String>()
        val given = mutableListOf<SegmentStore>()
        val keeping = object : MediaIoResolverProvider {
            override val id: String = "b"
            override fun create(): MediaIoResolver = MediaIoResolver { trace += "b"; null }
            override fun createWith(store: SegmentStore): MediaIoResolver {
                given += store
                return MediaIoResolver { trace += "b with a store"; null }
            }
        }
        val registry = MediaIoProviderRegistry()
        registry.register(Provider("a", trace))
        registry.register(keeping)
        registry.resolve("https://host/media", emptyMap(), OpenContext(segmentStore = store))
        assertEquals(listOf("a", "b with a store"), trace)
        assertEquals(listOf<SegmentStore>(store), given)
        // A player with no store gets the provider's plain resolver.
        registry.resolve("https://host/media", emptyMap())
        assertEquals(listOf("a", "b with a store", "a", "b"), trace)
    }

    private val proxied = OpenContext(proxy = NetworkProxy("http://proxy.test:3128"))

    private val reader = object : MediaIo {
        override val size: Long = 0
        override val seekable: Boolean = false
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun seek(position: Long) = Unit
        override fun close() = Unit
    }

    /** A provider that carries the proxy, answering every address it is asked with [answer]. */
    private class Carrier(override val id: String, private val trace: MutableList<String>, private val answer: MediaIo?) : MediaIoResolverProvider {
        var creates = 0
        override fun create(): MediaIoResolver {
            creates++
            return MediaIoResolver { trace += "$id direct"; answer }
        }
        override fun createWith(context: OpenContext): MediaIoResolver =
            MediaIoResolver { uri -> trace += "$id through ${context.proxy}: $uri"; answer }
    }

    private suspend fun refusal(registry: MediaIoProviderRegistry, uri: String, context: OpenContext = proxied): String {
        val failure = assertFailsWith<PlaybackException> { registry.resolve(uri, emptyMap(), context) }
        return assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "$uri failed with ${failure.error}").detail
    }

    @Test
    fun withAProxyAnHttpItemWhoseProviderCannotCarryItFailsAndNeverConnects() = runTest {
        val trace = mutableListOf<String>()
        val network = Provider("network", trace)
        val registry = MediaIoProviderRegistry()
        registry.register(network)
        val detail = refusal(registry, "https://host/media.m3u8")
        assertTrue("network" in detail, detail)
        assertEquals(0, network.creates, "the provider's direct resolver was made")
        assertEquals(emptyList(), trace)
    }

    @Test
    fun withAProxyEveryRefusedSchemeFailsBeforeAnyProviderIsAsked() = runTest {
        val trace = mutableListOf<String>()
        val registry = MediaIoProviderRegistry()
        registry.register(Carrier("carrier", trace, reader))
        for (scheme in listOf("rtmp", "rtmps", "rtsp", "rtsps", "rtp", "udp", "tcp", "srt", "smb", "nfs")) {
            val detail = refusal(registry, "$scheme://host:9000/live")
            assertTrue(scheme in detail, detail)
        }
        // The scheme is read in any case.
        for (uri in listOf("RTSP://host/live", "Srt://host:9000")) refusal(registry, uri)
        assertEquals(emptyList(), trace, "a provider was asked for an item the proxy cannot carry")
    }

    @Test
    fun withAProxyAProviderOfAnUnlistedSchemeThatCannotCarryItFailsTheItem() = runTest {
        val trace = mutableListOf<String>()
        val nfs = Provider("nfs", trace)
        val registry = MediaIoProviderRegistry()
        registry.register(nfs)
        assertTrue("nfs" in refusal(registry, "nfs://server/films/a.mkv"))
        assertEquals(0, nfs.creates)
    }

    @Test
    fun withAProxyALocalItemGoesToTheBackendPastAProviderThatCannotCarryIt() = runTest {
        val trace = mutableListOf<String>()
        val network = Provider("network", trace)
        val registry = MediaIoProviderRegistry()
        registry.register(network)
        for (uri in listOf("/media/a.ts", "file:///media/a.ts", "C:\\media\\a.ts", "fd:", "pipe:0", "data:video/mp4;base64,AAAA")) {
            assertNull(registry.resolve(uri, emptyMap(), proxied), uri)
        }
        assertEquals(0, network.creates)
        assertEquals(emptyList(), trace)
    }

    @Test
    fun withAProxyAProviderThatCarriesItAnswersAndIsNeverAskedDirectly() = runTest {
        val trace = mutableListOf<String>()
        val first = Provider("a", trace)
        val carrier = Carrier("b", trace, reader)
        val registry = MediaIoProviderRegistry()
        registry.register(first)
        registry.register(carrier)
        assertSame(reader, registry.resolve("jar:file:/app.jar!/clip.mp4", emptyMap(), proxied))
        assertSame(reader, registry.resolve("https://host/media", emptyMap(), proxied))
        assertEquals(0, first.creates + carrier.creates, "a direct resolver was made")
        assertEquals(
            listOf("b through NetworkProxy(host=proxy.test, port=3128): jar:file:/app.jar!/clip.mp4", "b through NetworkProxy(host=proxy.test, port=3128): https://host/media"),
            trace,
        )
    }

    @Test
    fun withAProxyAndNoProviderAnHttpItemGoesToTheBackend() = runTest {
        // The backend then carries the proxy itself or refuses the item.
        assertNull(MediaIoProviderRegistry().resolve("http://host/media.ts", emptyMap(), proxied))
    }

    @Test
    fun withoutAProxyAProviderThatCannotCarryOneStillAnswers() = runTest {
        val trace = mutableListOf<String>()
        val registry = MediaIoProviderRegistry()
        registry.register(Provider("network", trace))
        assertNull(registry.resolve("rtsp://host/live", emptyMap(), OpenContext()))
        assertNull(registry.resolve("https://host/media", emptyMap(), OpenContext()))
        assertEquals(listOf("network", "network"), trace)
    }

    /** A player that makes no network request asks no provider for an address that needs one (#1215). */
    @Test
    fun anOfflinePlayerOpensNoNetworkAddress() = runTest {
        val trace = mutableListOf<String>()
        val registry = MediaIoProviderRegistry()
        registry.register(Provider("a", trace))
        for (scheme in DIRECT_SCHEMES) {
            val failure = assertFailsWith<PlaybackException>(scheme) {
                registry.resolve("$scheme://nas.local/film.mkv", emptyMap(), OpenContext(offline = true))
            }
            assertIs<PlaybackError.NotDownloaded>(failure.error)
        }
        assertEquals(emptyList(), trace)
        // The network module answers these from the download store, so it is asked.
        assertNull(registry.resolve("https://host/film.mkv", emptyMap(), OpenContext(offline = true)))
        assertEquals(listOf("a"), trace)
        // With nobody to answer, the backend would connect by itself.
        for (uri in listOf("https://host/film.mkv", "http://host/film.mkv", "rtmp://host/live")) {
            val failure = assertFailsWith<PlaybackException>(uri) {
                resolveMediaIo(MediaItem(uri), NetworkConfig(autoResolve = false, offline = true))
            }
            assertIs<PlaybackError.NotDownloaded>(failure.error)
        }
        assertNull(resolveMediaIo(MediaItem("/films/film.mkv"), NetworkConfig(autoResolve = false, offline = true)))
    }
}
