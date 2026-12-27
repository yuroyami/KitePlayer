package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Entries of a list on disk whose files have another name there (#1879). */
class ListedFilesTest {

    private val asked = mutableListOf<String>()

    private fun match(list: String, files: List<String>, vararg entries: String): List<String> {
        asked.clear()
        val separator = if ('\\' in list) '\\' else '/'
        val names = { folder: String ->
            asked += folder
            files.filter { it.substringBeforeLast(separator, "").ifEmpty { if (it.startsWith("/")) "/" else "." } == folder.trimEnd('\\') || it.substringBeforeLast(separator) == folder }
                .map { it.substringAfterLast(separator) }.ifEmpty { null }
        }
        return ListedFiles(list, names = names).match(entries.map { PlaylistEntry(MediaItem(it)) }).map { it.item.uri }
    }

    @Test
    fun aNameWithPercentSignsIsFoundAndARealOneIsKept() {
        assertEquals(listOf("/m/My Song.flac"), match("/m/l.m3u", listOf("/m/My Song.flac"), "/m/My%20Song.flac"))
        assertEquals(listOf("/m/100%25.mp3"), match("/m/l.m3u", listOf("/m/100%25.mp3", "/m/100%.mp3"), "/m/100%25.mp3"))
    }

    @Test
    fun aPathOfAnotherComputerIsFoundBesideTheListAndBelowIt() {
        val files = listOf("/m/My Song.flac", "/m/Album/01.mp3", "/m/Band/Album/02.mp3")
        assertEquals(
            listOf("/m/My Song.flac", "/m/Album/01.mp3", "/m/Band/Album/02.mp3", "/m/My Song.flac"),
            match("/m/l.m3u", files, "C:\\Music\\My Song.flac", "D:\\Band\\Album\\01.mp3", "/Users/me/Band/Album/02.mp3", "/home/x/My%20Song.flac"),
        )
        assertEquals(listOf("C:\\m\\a.mp3"), match("C:\\m\\l.m3u", listOf("C:\\m\\a.mp3"), "E:\\old\\a.mp3"))
        assertEquals(listOf("a.mp3"), match("l.m3u", listOf("a.mp3"), "E:\\old\\a.mp3"))
        assertEquals(listOf("/a.mp3"), match("/l.m3u", listOf("/a.mp3"), "E:\\old\\a.mp3"))
    }

    @Test
    fun onlyACueSheetTakesAnotherKindOfFile() {
        val files = listOf("/m/album.mp3", "/m/album.flac", "/m/album.jpg")
        assertEquals(listOf("/m/album.flac"), match("/m/album.cue", files, "/m/album.wav"))
        assertEquals(listOf("/m/album.flac"), match("/m/album.cue", files, "C:\\rip\\album.wav"))
        assertEquals(listOf("/m/album.wav"), match("/m/l.m3u", files, "/m/album.wav"))
        assertEquals(listOf("/m/other.wav"), match("/m/album.cue", files, "/m/other.wav"))
    }

    @Test
    fun otherLettersAreFoundAndAnExactNameWins() {
        assertEquals(listOf("/m/Song.MP3"), match("/m/l.m3u", listOf("/m/Song.MP3"), "/m/song.mp3"))
        assertEquals(listOf("/m/song.mp3"), match("/m/l.m3u", listOf("/m/Song.MP3", "/m/song.mp3"), "/m/song.mp3"))
    }

    @Test
    fun whatIsNotThereOrNotOnDiskStays() {
        val entries = arrayOf("/m/gone.mp3", "https://e.test/My%20Song.flac", "rtsp://cam/1", "C:\\x\\gone.mp3")
        assertEquals(entries.toList(), match("/m/l.m3u", listOf("/m/My Song.flac"), *entries))
        assertEquals(listOf("/m/b.mp3"), match("https://e.test/l.m3u", listOf("/m/a.mp3"), "/m/b.mp3"))
        assertEquals(listOf("/m/b.mp3"), match("content://x/l.m3u", listOf("/m/a.mp3"), "/m/b.mp3"))
        assertEquals(emptyList(), asked)
    }

    @Test
    fun aFileInAFolderThatShowsNoNamesIsKept() {
        val tried = mutableListOf<String>()
        val files = ListedFiles("/m/l.m3u", isThere = { tried += it; it == "/locked/a.mp3" }) { folder -> listOf("a.mp3", "b.mp3").takeIf { folder == "/m" } }
        fun match(vararg entries: String) = files.match(entries.map { PlaylistEntry(MediaItem(it)) }).map { it.item.uri }
        assertEquals(listOf("/locked/a.mp3", "/m/a.mp3", "/m/b.mp3", "/m/b.mp3"), match("/locked/a.mp3", "//nas/x/a.mp3", "//nas/x/b.mp3", "/m/b.mp3"))
        // A share that is gone is asked once, and what is there as written not at all.
        assertEquals(listOf("/locked/a.mp3", "//nas/x/a.mp3"), tried)
    }

    @Test
    fun aFolderIsReadOnceForALongList() {
        val files = List(10_000) { "/m/$it.mp3" }
        assertEquals(files, match("/m/l.m3u", files, *files.toTypedArray()))
        assertEquals(listOf("/m"), asked)
        val _ = match("/m/l.m3u", files, *Array(1_000) { "/gone/x$it.mp3" })
        assertEquals(2, asked.count { it == "/m" || it == "/gone" })
    }

    @Test
    fun theTracksOfASheetStillShareOneFile() {
        val sheet = "FILE \"album.wav\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 03:00:00\n"
        val entries = Playlists.entries(sheet, "/m/album.cue")!!
        val matched = ListedFiles("/m/album.cue") { listOf("album.flac", "album.cue") }.match(entries)
        assertEquals(listOf("/m/album.flac", "/m/album.flac"), matched.map { it.item.uri })
        assertEquals(entries.map { it.item.clip }, matched.map { it.item.clip })
        assertSame(matched[0].item.uri, matched[1].item.uri)
    }
}
