package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class MediaIoResolutionTest {
    private val reader = object : MediaIo {
        override val size: Long = 0
        override val seekable: Boolean = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun seek(position: Long) = Unit
        override fun close() = Unit
    }

    @Test
    fun defaultSelectionPassesTheUriAndHeadersToAutomaticTransport() = runTest {
        val headers = mapOf("Authorization" to "Bearer item")
        val result = resolveMediaIo(MediaItem("https://host/media", headers), NetworkConfig()) { uri, sent ->
            assertEquals("https://host/media", uri)
            assertEquals(headers, sent)
            reader
        }
        assertSame(reader, result)
    }

    @Test
    fun itemReaderBypassesBothExplicitAndAutomaticResolvers() = runTest {
        val config = NetworkConfig(ioResolver = MediaIoResolver { error("explicit resolver called") })
        val result = resolveMediaIo(MediaItem("https://host/media", io = { reader }), config) { _, _ ->
            error("automatic resolver called")
        }
        assertSame(reader, result)
    }

    @Test
    fun explicitNullResultChoosesTheBackendAndNeverFallsThroughToAutomaticTransport() = runTest {
        val config = NetworkConfig(ioResolver = MediaIoResolver { null })
        assertNull(resolveMediaIo(MediaItem("https://host/media"), config) { _, _ ->
            error("explicit null was replaced by automatic transport")
        })
    }

    @Test
    fun explicitResolverReceivesHeadersEvenWhenAutomaticSelectionIsDisabled() = runTest {
        val headers = mapOf("Authorization" to "Bearer item")
        val resolver = object : MediaIoResolver {
            override suspend fun resolve(uri: String): MediaIo? = error("headers were discarded")
            override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo {
                assertEquals("Bearer item", headers["Authorization"])
                return reader
            }
        }
        val config = NetworkConfig(ioResolver = resolver, autoResolve = false)
        assertSame(reader, resolveMediaIo(MediaItem("https://host/media", headers), config) { _, _ ->
            error("automatic resolver called")
        })
    }

    @Test
    fun disabledAutomaticSelectionDoesNotDiscoverOrConstructAProvider() = runTest {
        assertNull(resolveMediaIo(MediaItem("https://host/media"), NetworkConfig(autoResolve = false)) { _, _ ->
            error("disabled automatic transport was consulted")
        })
    }

    @Test
    fun existingSingleArgumentResolverStillWorksWithItemHeaders() = runTest {
        val resolver = MediaIoResolver { uri ->
            assertEquals("custom://media", uri)
            reader
        }
        assertSame(reader, resolver.resolve("custom://media", mapOf("X-Item" to "present")))
    }

    @Test
    fun noInstalledProviderPreservesBackendUriHandling() = runTest {
        // Core's test runtime has no network dependency and no manually registered provider.
        assertNull(resolveMediaIo(MediaItem("https://host/media"), NetworkConfig()))
    }

    @Test
    fun aGrowingLocalFileIsReadThroughAProviderThatServesLocalFiles() = runTest {
        val asked = mutableListOf<String>()
        val local: suspend (String) -> MediaIo? = { path -> asked += path; reader }
        val growing = io.github.yuroyami.kiteplayer.FileGrowth()
        assertSame(reader, resolveMediaIo(MediaItem("/rec/live.ts", growth = growing), NetworkConfig(), localFile = local) { _, _ -> null })
        assertSame(reader, resolveMediaIo(MediaItem("file:///rec/live.ts", growth = growing), NetworkConfig(), localFile = local) { _, _ -> null })
        assertEquals(listOf("/rec/live.ts", "/rec/live.ts"), asked)
        // A complete local file stays on the backend's own reader.
        assertNull(resolveMediaIo(MediaItem("/rec/done.ts"), NetworkConfig(), localFile = local) { _, _ -> null })
        // An address of another scheme is never a local file.
        assertNull(resolveMediaIo(MediaItem("https://host/live.ts", growth = growing), NetworkConfig(), localFile = local) { _, _ -> null })
        // An explicit resolver's answer stands, and so does turning automatic resolution off.
        assertNull(resolveMediaIo(MediaItem("/rec/live.ts", growth = growing), NetworkConfig(ioResolver = MediaIoResolver { null }), localFile = local) { _, _ -> null })
        assertNull(resolveMediaIo(MediaItem("/rec/live.ts", growth = growing), NetworkConfig(autoResolve = false), localFile = local) { _, _ -> null })
        assertEquals(2, asked.size)
    }

    /** A file still being written never reaches a network, so it plays with a proxy set (#1005). */
    @Test
    fun aGrowingLocalFileIsReadWithAProxySet() = runTest {
        val config = NetworkConfig(proxy = io.github.yuroyami.kiteplayer.NetworkProxy("http://proxy.test:3128"))
        val growing = io.github.yuroyami.kiteplayer.FileGrowth()
        // Through the player's own registry, which core's test runtime leaves empty.
        assertSame(reader, resolveMediaIo(MediaItem("/rec/live.ts", growth = growing), config, localFile = { reader }))
    }

    @Test
    fun aLocalPathIsABarePathOrAFileAddress() {
        assertEquals("/a/b.ts", localPathOf("/a/b.ts"))
        assertEquals("b.ts", localPathOf("b.ts"))
        assertEquals("/a/b.ts", localPathOf("file:/a/b.ts"))
        assertEquals("/a/b.ts", localPathOf("file:///a/b.ts"))
        assertEquals("C:\\v\\b.ts", localPathOf("C:\\v\\b.ts"))
        assertNull(localPathOf("https://host/b.ts"))
        assertNull(localPathOf("content://media/1"))
        assertNull(localPathOf(""))
        // The escapes of a file URI are decoded and a drive letter loses its slash (#655).
        assertEquals("/a/b c.ts", localPathOf("file:///a/b%20c.ts"))
        assertEquals("C:/v/b.ts", localPathOf("file:///C:/v/b.ts"))
        assertEquals("C:/Media/rec.ts", localPathOf("file:/C:/Media/rec.ts"))
        assertEquals("/sdcard/Movies/\u00c9t\u00e9 2024.mkv", localPathOf("file:///sdcard/Movies/%C3%89t%C3%A9%202024.mkv"))
        assertEquals("/music/\ud83d\ude00 mix.flac", localPathOf("file:///music/\ud83d\ude00%20mix.flac"))
        assertEquals("/music/\ud83d\ude00 mix.flac", localPathOf("file:///music/%F0%9F%98%80%20mix.flac"))
        assertEquals("/x/y.mkv", localPathOf("file://localhost/x/y.mkv"))
    }
}

