package io.github.yuroyami.kiteplayer.io

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The order of a folder and what counts in it (#1685). */
class MediaFolderTest {

    private fun assertOrder(vararg names: String) =
        assertEquals(names.toList(), names.toList().shuffled(kotlin.random.Random(7)).sortedBy(::NaturalKey))

    private fun folder(vararg entries: Any): MediaFolder = MediaFolder {
        entries.map { entry ->
            if (entry is Pair<*, *>) MediaFolderEntry(entry.first as String, "x:${entry.first}", entry.second as MediaFolder) else MediaFolderEntry("$entry", "x:$entry")
        }
    }

    private suspend fun names(folder: MediaFolder, options: MediaFolderOptions = MediaFolderOptions()) = folder.items(options).map { it.uri.removePrefix("x:") }

    @Test
    fun numbersCountAsNumbers() {
        assertOrder("Episode 1", "Episode 2", "Episode 02b", "Episode 10", "Episode 100")
        assertOrder("s01e09", "S01E10", "s02e01", "S10E01")
        assertOrder("1", "2", "3 more", "00000000000000000000010", "99999999999999999999999")
        assertOrder("Show 2", "Show 2.5", "Show 10")
        assertOrder("Show", "Show 2", "Show_3", "Show.4", "Shower")
    }

    @Test
    fun everyAlphabetHasItsOrder() {
        assertOrder("Ägypten 1", "Ägypten 2", "Zebra")
        assertOrder("Eclair", "Église", "Etoile")
        assertOrder("Serie 2", "Серия 1", "серия 2", "Серия 10", "Фильм")
        assertOrder("الحلقة ٢", "الحلقة ٣", "الحلقة ١٠")
        assertOrder("第2話", "第10話", "第11話")
        assertOrder("エピソード１", "エピソード２", "エピソード１０")
        assertOrder("एपिसोड १", "एपिसोड २", "एपिसोड १०")
        assertOrder("Straße 1", "STRASSE 2", "straße 3")
    }

    @Test
    fun anAccentIsTheSameInBothWaysToWriteIt() {
        assertOrder("Caf\u00e9 1", "Cafe\u0301 2", "caf\u00e9 3")
        assertOrder("\u0439 1", "\u0438\u0306 2")
    }

    @Test
    fun onlyFilmsAndSongsCount() = runTest {
        val folder = folder(
            "b 10.mkv", "b 2.MP4", ".hidden.mkv", "b 2.en.srt", "cover.jpg", "notes", "sample.mkv", "b-sample.mkv", "Free Sample.mkv",
            "b 2.commentary.ac3", "song.flac", "Extras.mkv" to folder("inside.mkv"),
        )
        assertEquals(listOf("b 2.MP4", "b 10.mkv", "Free Sample.mkv", "song.flac"), names(folder))
        assertEquals(listOf("song.flac"), names(folder, MediaFolderOptions(films = false)))
        assertEquals(
            listOf("b 2.MP4", "b 10.mkv", "b-sample.mkv", "Free Sample.mkv", "sample.mkv"),
            names(folder, MediaFolderOptions(songs = false, samples = true)),
        )
    }

    @Test
    fun aFolderInsideComesAfterTheFiles() = runTest {
        val show = folder(
            "Season 10" to folder("e1.mkv"),
            "Season 2" to folder("e10.mkv", "e9.mkv", "Sample" to folder("s.mkv")),
            "Zero.mkv",
            "@eaDir" to folder("thumb.mkv"),
            "Locked" to MediaFolder { error("no access") },
        )
        assertEquals(listOf("Zero.mkv"), names(show))
        assertEquals(listOf("Zero.mkv", "e9.mkv", "e10.mkv", "e1.mkv"), names(show, MediaFolderOptions(subfolders = true)))
    }

    @Test
    fun aFilmWithoutANameInItsAddressKeepsIt() = runTest {
        val entry = MediaFolderEntry("Episode 1.mkv", "content://docs/tree/1/document/7", io = { error("not opened") })
        val folder = MediaFolder { listOf(entry, entry.copy(name = "Song.mp3"), entry.copy(name = "Episode 2.mkv", io = null)) }
        assertEquals(listOf("Episode 1", null, null), folder.items().map { it.title })
    }

    @Test
    fun theValuesCompareAndCopy() {
        val options = MediaFolderOptions()
        val changed = listOf(options.copy(subfolders = true), options.copy(films = false), options.copy(songs = false), options.copy(samples = true))
        assertEquals(5, (changed + options + MediaFolderOptions()).toSet().size)
        assertEquals("MediaFolderOptions(subfolders=false, films=true, songs=true, samples=false)", options.toString())
        val entry = MediaFolderEntry("a.mkv", "smb://me:secret@nas/a.mkv")
        val entries = listOf(entry.copy(name = "b"), entry.copy(uri = "b"), entry.copy(folder = folder()), entry.copy(io = { error("") }), entry.copy(size = 1), entry.copy(changedAtMillis = 1))
        assertEquals(7, (entries + entry + entry.copy()).toSet().size)
        assertEquals("MediaFolderEntry(name=a.mkv, folder=false, io=false, size=null, changedAtMillis=null)", entry.toString())
    }

    @Test
    fun aFolderThatHoldsItselfEnds() = runTest {
        lateinit var loop: MediaFolder
        loop = MediaFolder { listOf(MediaFolderEntry("a.mkv", "a"), MediaFolderEntry("again", "again", loop)) }
        assertEquals(13, loop.items(MediaFolderOptions(subfolders = true)).size)
    }
}
