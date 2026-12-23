package io.github.yuroyami.kiteplayer.sample.desktop

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The desktop sample finds a song of your own where the Android build finds it (#1292). */
class NamedSongTest {

    private val root: File = createTempDirectory("sample-song").toFile()

    @AfterTest
    fun clean() {
        root.deleteRecursively()
    }

    private fun properties(text: String) = root.resolve("local.properties").writeText(text)

    @Test
    fun localPropertiesNamesTheSong() {
        val song = root.resolve("music/mine.mp3").absolutePath
        properties("sdk.dir=/sdk\nkiteplayer.sample.song=$song\n")
        assertEquals(song, SampleOptions.namedSong(root, emptyMap()))
    }

    @Test
    fun aRelativePathStartsAtTheRoot() {
        properties("kiteplayer.sample.song=music/mine.mp3\n")
        assertEquals(root.resolve("music/mine.mp3").path, SampleOptions.namedSong(root, emptyMap()))
    }

    @Test
    fun theEnvironmentWinsOverTheFile() {
        properties("kiteplayer.sample.song=/music/file.mp3\n")
        assertEquals("/music/environment.mp3", SampleOptions.namedSong(root, mapOf("KITEPLAYER_SAMPLE_SONG" to "/music/environment.mp3")))
    }

    @Test
    fun withoutANameTheSharedSongsPlay() {
        assertNull(SampleOptions.namedSong(root, emptyMap()))
        properties("kiteplayer.sample.song=\n")
        assertNull(SampleOptions.namedSong(root, mapOf("KITEPLAYER_SAMPLE_SONG" to " ")))
    }
}
