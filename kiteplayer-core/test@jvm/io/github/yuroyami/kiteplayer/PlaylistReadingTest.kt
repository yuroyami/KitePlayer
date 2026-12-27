@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Playlist files read from disk into a queue (#490): their encoding decided from the bytes, a list
 * they name read in its place one level deep, and a list that names itself refused. JVM-hosted
 * because the files are real files.
 */
class PlaylistReadingTest {

    private val folder = File.createTempFile("kiteplayer-lists", "").apply { delete(); mkdirs(); deleteOnExit() }

    private fun file(name: String, bytes: ByteArray): File = File(folder, name).apply {
        writeBytes(bytes)
        deleteOnExit()
    }

    private fun file(name: String, text: String): File = file(name, text.encodeToByteArray())

    @Test
    fun aListOnDiskIsReadAndOpenedAsTheQueue() = runTest {
        val list = file("album.m3u", "#EXTM3U\r\n#EXTINF:1,One\r\na.mp3\r\n#EXTINF:1,Two\r\nb.mp3\r\n")
        val harness = CoreHarness(this)
        val items = harness.core.readPlaylist(list.absolutePath, emptyMap())
        assertEquals(listOf("${folder.absolutePath}/a.mp3" to "One", "${folder.absolutePath}/b.mp3" to "Two"), items.map { it.uri to it.title })
        harness.attachRenderer()
        harness.core.openQueue(items, 0)
        assertEquals(2, harness.core.snapshots.value.queue.size)
        harness.close()
    }

    @Test
    fun aListInALegacyCodePageKeepsItsTitles() = runTest {
        // "Café" and "Déjà vu" in windows-1252, as an old player wrote them.
        val bytes = "#EXTINF:1,Café\na.mp3\n#EXTINF:1,Déjà vu\nb.mp3\n".toByteArray(Charsets.ISO_8859_1)
        val list = file("old.m3u", bytes)
        val harness = CoreHarness(this)
        assertEquals(listOf("Café", "Déjà vu"), harness.core.readPlaylist(list.absolutePath, emptyMap()).map { it.title })
        harness.close()
    }

    @Test
    fun aListItNamesIsReadInItsPlaceOneLevelDeep() = runTest {
        file("inner.pls", "[playlist]\nFile1=c.mp3\nTitle1=Three\nFile2=deeper.m3u\n")
        file("deeper.m3u", "d.mp3\n")
        val outer = file("outer.m3u", "a.mp3\ninner.pls\nb.mp3\n")
        val harness = CoreHarness(this)
        val uris = harness.core.readPlaylist(outer.absolutePath, emptyMap()).map { it.uri.substringAfterLast('/') }
        assertEquals(listOf("a.mp3", "c.mp3", "deeper.m3u", "b.mp3"), uris)
        harness.close()
    }

    @Test
    fun aListThatNamesItselfIsRefused() = runTest {
        val loop = file("loop.m3u", "a.mp3\nloop.m3u\n")
        file("back.m3u", "outer2.m3u\n")
        val outer = file("outer2.m3u", "back.m3u\n")
        val harness = CoreHarness(this)
        val self = assertFailsWith<PlaybackException> { harness.core.readPlaylist(loop.absolutePath, emptyMap()) }
        assertEquals(loop.absolutePath, assertIs<PlaybackError.NotMedia>(self.error).uri)
        assertIs<PlaybackError.NotMedia>(assertFailsWith<PlaybackException> { harness.core.readPlaylist(outer.absolutePath, emptyMap()) }.error)
        harness.close()
    }

    @Test
    fun whatCannotBecomeAQueueIsRefused() = runTest {
        val harness = CoreHarness(this)
        // Each is the typed error every other call throws, so a caller's catch of PlaybackException holds (#654).
        val missing = assertFailsWith<PlaybackException> { harness.core.readPlaylist("${folder.absolutePath}/missing.m3u", emptyMap()) }
        val unreadable = assertIs<PlaybackError.SourceUnavailable>(missing.error)
        assertTrue("could not be read" in unreadable.detail.orEmpty(), missing.message)
        val hls = file("live.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg.ts\n")
        assertIs<PlaybackError.NotMedia>(assertFailsWith<PlaybackException> { harness.core.readPlaylist(hls.absolutePath, emptyMap()) }.error)
        val empty = file("empty.pls", "[playlist]\nNumberOfEntries=0\n")
        val nothing = assertFailsWith<PlaybackException> { harness.core.readPlaylist(empty.absolutePath, emptyMap()) }
        assertTrue("names nothing" in assertIs<PlaybackError.NotMedia>(nothing.error).detail.orEmpty(), nothing.message)
        harness.close()
    }

    /** Java's `File.toURI`, Android's `Uri.fromFile` and Apple's `NSURL` all name a file this way (#1250). */
    @Test
    fun aListNamedByAFileAddressIsRead() = runTest {
        val list = file("my album.m3u", "#EXTM3U\n#EXTINF:1,One\na.mp3\n")
        val harness = CoreHarness(this)
        val items = harness.core.readPlaylist(list.toURI().toString(), emptyMap())
        assertEquals(listOf("One"), items.map { it.title })
        harness.close()
    }

    @Test
    fun aListWhoseNameHoldsAHashIsReadInsideAnother() = runTest {
        file("disc #2.m3u", "b.mp3\n")
        val outer = file("outer3.m3u", "a.mp3\ndisc #2.m3u\n")
        val harness = CoreHarness(this)
        val uris = harness.core.readPlaylist(outer.absolutePath, emptyMap()).map { it.uri.substringAfterLast('/') }
        assertEquals(listOf("a.mp3", "b.mp3"), uris)
        harness.close()
    }

    @Test
    fun aSubtitleNamedByAFileAddressLoads() = runTest {
        val srt = file("my film.srt", "1\n00:00:00,000 --> 00:00:02,000\nhello\n")
        val harness = CoreHarness(this)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", externalSubtitles = listOf(SubtitleSource(uri = srt.toURI().toString()))))
        assertEquals(1, harness.core.snapshots.value.tracks.all.count { it.kind == TrackKind.Subtitle && it.id.value < 0 })
        harness.close()
    }

    /** The app's own resolver is asked for a subtitle's address as it is for a film's (#1250). */
    @Test
    fun aSubtitleOfASchemeOfTheAppsOwnGoesThroughItsResolver() = runTest {
        val asked = mutableListOf<String>()
        val resolver = MediaIoResolver { uri ->
            asked += uri
            if (uri.startsWith("vault://")) MediaIo.ofBytes("1\n00:00:00,000 --> 00:00:02,000\nhello\n".encodeToByteArray()).open() else null
        }
        val harness = CoreHarness(this, config = PlayerConfig(network = NetworkConfig(ioResolver = resolver)))
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", externalSubtitles = listOf(SubtitleSource(uri = "vault://film.srt"))))
        assertEquals(1, harness.core.snapshots.value.tracks.all.count { it.kind == TrackKind.Subtitle && it.id.value < 0 })
        assertTrue("vault://film.srt" in asked, "the resolver was asked for $asked")
        harness.close()
    }

    /** The caller is an app's main thread, and a television catalogue is longer than a subtitle (#1254). */
    @Test
    fun aLongListIsReadAwayFromTheCallersThread() = runTest {
        val line = "#EXTINF:-1,${"x".repeat(200)}\nhttps://tv.test/a.ts\n"
        val list = file("long.m3u", "#EXTM3U\n" + line.repeat(20 * 1024 * 1024 / line.length + 1))
        assertTrue(list.length() > 20L * 1024 * 1024)
        val harness = CoreHarness(this)
        assertTrue(harness.core.readPlaylist(list.absolutePath, emptyMap()).size > 90_000)
        harness.close()
    }

    @Test
    fun thePictureOfTheListIsTheCoverOfAnOpenedQueue() = runTest {
        val list = file("covers.m3u", "#EXTM3U\n#PLAYLIST:Mine\n#EXTINF:12,One\n#EXTIMG:one.png\na.mp3\n")
        val harness = CoreHarness(this)
        val player = KitePlayer(harness.core)
        val contents = player.readPlaylistContents(list.absolutePath)
        assertEquals("Mine", contents.title)
        assertEquals("${folder.absolutePath}/one.png", contents.entries.single().artwork)
        assertEquals(listOf(null), player.readPlaylist(list.absolutePath).map { it.cover })
        player.openPlaylist(list.absolutePath)
        assertEquals(CoverSource("${folder.absolutePath}/one.png", preferFile = true), harness.core.snapshots.value.queue.single().cover)
        harness.close()
    }

    @Test
    fun aSheetFromBeforeTheAlbumWasCompressedFindsIt() = runTest {
        val flac = file("Album 1.flac", "x")
        file("My Song.mp3", "x")
        val sheet = file("album.cue", "FILE \"C:\\rip\\Album 1.wav\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 01:00:00\n")
        val list = file("escaped.m3u", "My%20Song.mp3\ngone.mp3\n")
        val harness = CoreHarness(this)
        assertEquals(listOf(flac.absolutePath, flac.absolutePath), harness.core.readPlaylist(sheet.absolutePath, emptyMap()).map { it.uri })
        assertEquals(listOf("My Song.mp3", "gone.mp3"), harness.core.readPlaylist(list.absolutePath, emptyMap()).map { it.uri.substringAfterLast('/') })
        harness.close()
    }
}
