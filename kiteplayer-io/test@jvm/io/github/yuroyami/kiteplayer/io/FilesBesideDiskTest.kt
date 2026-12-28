package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.SubtitleSource
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.test.runTest

/** The files beside a film on a real disk (#1632). */
class FilesBesideDiskTest {
    private val folder = Files.createTempDirectory("kite films").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private fun put(name: String): String = File(folder, name).apply { parentFile.mkdirs(); writeText("x") }.path

    @Test
    fun anItemGetsWhatLiesBesideIt() = runTest {
        val film = put("Film (2001) [x].mkv")
        val english = put("Film (2001) [x].en.srt")
        val french = put("Subs/fr.srt")
        val sound = put("Film (2001) [x].de.ac3")
        val cover = put("cover.png")
        for (uri in listOf(film, File(film).toURI().toString())) {
            val item = MediaItem(uri).withFilesBeside()
            assertEquals(listOf(english, french), item.externalSubtitles.map { it.uri })
            assertEquals(listOf(sound to "de"), item.externalAudio.map { it.uri to it.language })
            assertEquals(CoverSource(cover, preferFile = true), item.cover)
            assertEquals(uri, item.uri)
        }
    }

    @Test
    fun whatTheItemHasStaysAndNothingComesTwice() = runTest {
        val film = put("a.mkv")
        val file = put("a.srt")
        val item = MediaItem(film, externalSubtitles = listOf(SubtitleSource(file, title = "Mine")), cover = CoverSource("https://x/y.png"))
        assertSame(item, item.withFilesBeside())
        val read = MediaItem(film, io = { error("not opened") })
        assertSame(read, read.withFilesBeside())
        val far = MediaItem("https://example.com/a.mkv")
        assertSame(far, far.withFilesBeside())
    }
}
