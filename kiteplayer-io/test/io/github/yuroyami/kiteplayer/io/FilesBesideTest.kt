package io.github.yuroyami.kiteplayer.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which files belong to which film (#1632). */
class FilesBesideTest {
    private fun beside(film: String, vararg files: String): FilesBeside = filesBeside(film) { folder ->
        val at = folder.trimEnd('/').let { if (it == ".") "" else "$it/" }
        files.filter { it.startsWith(at) }.map { it.removePrefix(at).substringBefore('/') }.distinct()
    }

    @Test
    fun theNameOfTheFilmAndALanguageAfterADotBelongToIt() {
        val found = beside(
            "/f/Film.mkv", "/f/Film.mkv", "/f/Film.en.srt", "/f/film.pt-BR.sdh.SRT", "/f/Film.ass", "/f/Filmstar.srt", "/f/Film 2.srt",
            "/f/Film.nfo", "/f/Film.commentary.ac3", "/f/Other.srt", "/f/poster.jpg", "/f/Film.jpg",
        )
        assertEquals(listOf("/f/Film.ass", "/f/Film.en.srt", "/f/film.pt-BR.sdh.SRT"), found.subtitles)
        assertEquals(listOf("/f/Film.commentary.ac3"), found.sounds)
        assertEquals("/f/Film.jpg", found.cover)
    }

    @Test
    fun aFileBelongsToTheFilmWithTheLongestName() {
        val files = arrayOf("/f/Show.mkv", "/f/Show.S01.mkv", "/f/Show.srt", "/f/Show.S01.en.srt", "/f/Subs/Show.S01.de.srt", "/f/Subs/odd.srt")
        assertEquals(listOf("/f/Show.srt"), beside("/f/Show.mkv", *files).subtitles)
        assertEquals(listOf("/f/Show.S01.en.srt", "/f/Subs/Show.S01.de.srt"), beside("/f/Show.S01.mkv", *files).subtitles)
    }

    @Test
    fun aFolderOfSubtitlesCountsForItsFilm() {
        val alone = beside("/f/Film [1080p] (2001).mkv", "/f/Film [1080p] (2001).mkv", "/f/subs/2_English.srt", "/f/subs/3_French.srt", "/f/subs/a.txt")
        assertEquals(listOf("/f/subs/2_English.srt", "/f/subs/3_French.srt"), alone.subtitles)
        val two = beside("/f/E1.mkv", "/f/E1.mkv", "/f/E2.mkv", "/f/Subs/E1/2_English.srt", "/f/Subs/E2/2_English.srt")
        assertEquals(listOf("/f/Subs/E1/2_English.srt"), two.subtitles)
    }

    @Test
    fun aVobSubPairIsOneFile() {
        val found = beside("/f/Film.avi", "/f/Film.avi", "/f/Film.idx", "/f/Film.sub", "/f/Film.en.sub")
        assertEquals(listOf("/f/Film.en.sub", "/f/Film.idx"), found.subtitles)
    }

    @Test
    fun aSongTakesItsWordsAndItsCoverAndNoOtherSound() {
        val found = beside("Song.mp3", "Song.mp3", "Song.flac", "Song.lrc", "Folder.JPG")
        assertEquals(listOf("Song.lrc"), found.subtitles)
        assertEquals(emptyList(), found.sounds)
        assertEquals("Folder.JPG", found.cover)
        assertNull(beside("Song.mp3", "Song.mp3").cover)
    }
}
