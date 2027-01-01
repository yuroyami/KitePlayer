@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.StreamListFound
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * An item that is a list of streams (#1312): the engine opens the entries, each as an item of its
 * own with what the list says of it. JVM-hosted because a list on disk is a real file.
 */
class StreamListPlaybackTest {

    private fun harness(scope: TestScope, lists: Map<String, ByteArray>, fails: Set<String> = emptySet()): Pair<CoreHarness, MutableList<MediaItem>> {
        val opened = mutableListOf<MediaItem>()
        val harness = CoreHarness(scope, script = MediaScript(containerTags = mapOf("title" to "", "artist" to "")))
        harness.backend.openFailureFor = { item ->
            opened += item
            lists[item.uri]?.let { StreamListFound(it, item.uri) }
                ?: if (item.uri in fails) PlaybackException(PlaybackError.NotMedia(item.uri, "not media")) else null
        }
        return harness to opened
    }

    @Test
    fun anEntryOpensWithItsOwnHeadersAndGivesItsNames() = runTest {
        val list = "https://tv.test/news.m3u"
        // Latin-1, as an old server sends it.
        val text = "#EXTM3U\n#EXTINF:-1,Nachrichten für alle\n#EXTART:Tagesschau\n#EXTVLCOPT:http-user-agent=Box/1.0\nhttps://cdn.test/news.ts\n"
        val (harness, opened) = harness(this, mapOf(list to text.toByteArray(Charsets.ISO_8859_1)))
        harness.attachRenderer()
        harness.core.open(MediaItem(list, headers = mapOf("Cookie" to "a=b")))
        assertEquals("https://cdn.test/news.ts", opened.last().uri)
        // The list's own headers stay with the list's own server.
        assertEquals(mapOf("User-Agent" to "Box/1.0"), opened.last().headers)
        val shown = harness.core.snapshots.value.metadata
        assertEquals("Nachrichten für alle", shown["title"])
        assertEquals("Tagesschau", shown["artist"])
        assertEquals(list, harness.core.snapshots.value.media?.uri)
        harness.close()
    }

    @Test
    fun theNextEntryPlaysWhenTheFirstFails() = runTest {
        val list = "https://radio.test/station.pls"
        val text = "[playlist]\nFile1=https://radio.test/gone\nTitle1=Main\nFile2=backup\nTitle2=Backup\n"
        val (harness, opened) = harness(this, mapOf(list to text.toByteArray()), fails = setOf("https://radio.test/gone"))
        harness.attachRenderer()
        harness.core.open(MediaItem(list, headers = mapOf("Cookie" to "a=b")))
        assertEquals(listOf(list, "https://radio.test/gone", "https://radio.test/backup"), opened.map { it.uri })
        assertEquals(mapOf("Cookie" to "a=b"), opened.last().headers)
        assertEquals("Backup", harness.core.snapshots.value.metadata["title"])
        harness.close()
    }

    @Test
    fun aListThatNamesItselfEndsAsNotMedia() = runTest {
        val list = "https://radio.test/station.pls"
        val (harness, opened) = harness(this, mapOf(list to "[playlist]\nFile1=station.pls\n".toByteArray()))
        val refused = assertFailsWith<PlaybackException> { harness.core.open(MediaItem(list)) }
        assertIs<PlaybackError.NotMedia>(refused.error)
        assertEquals(1, opened.size, "the list was asked for again")
        harness.close()
    }

    @Test
    fun aListOnDiskPlaysItsStream() = runTest {
        val file = File.createTempFile("listen", ".pls").apply {
            deleteOnExit()
            writeText("[playlist]\nFile1=https://radio.test/live\nTitle1=Radio One\n")
        }
        val (harness, opened) = harness(this, emptyMap())
        harness.attachRenderer()
        harness.core.open(MediaItem(file.absolutePath))
        assertEquals(listOf("https://radio.test/live"), opened.map { it.uri })
        assertEquals("Radio One", harness.core.snapshots.value.metadata["title"])
        harness.close()
    }

    @Test
    fun anHlsPlaylistOnDiskGoesToTheBackendAsItIs() = runTest {
        val file = File.createTempFile("film", ".m3u8").apply {
            deleteOnExit()
            writeText("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg-0.ts\n#EXT-X-ENDLIST\n")
        }
        val (harness, opened) = harness(this, emptyMap())
        harness.attachRenderer()
        harness.core.open(MediaItem(file.absolutePath))
        assertEquals(listOf(file.absolutePath), opened.map { it.uri })
        harness.close()
    }
}
