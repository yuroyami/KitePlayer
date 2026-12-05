package io.github.yuroyami.kiteplayer.sample.shared

import io.github.yuroyami.kiteplayer.session.LibraryPick
import io.github.yuroyami.kiteplayer.session.MediaLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The sample's browse tree for a car. */
class SampleLibraryTest {

    private val tracks = listOf(SampleTrack("/files/blue.mp3", "blue"), SampleTrack("/files/helios.mp3", "helios"))

    @Test
    fun theTopLevelHoldsTwoFolders() {
        val top = sampleChildren(MediaLibrary.ROOT_ID, tracks).orEmpty()
        assertEquals(listOf(SampleLibrary.SONGS, SampleLibrary.COLLECTIONS), top.map { it.id })
        assertEquals(listOf(true, true), top.map { it.browsable && !it.playable })
    }

    @Test
    fun theSongsFolderHoldsOneRowPerSong() {
        val songs = sampleChildren(SampleLibrary.SONGS, tracks).orEmpty()
        assertEquals(listOf("blue", "helios"), songs.map { it.title })
        assertEquals(listOf(true, true), songs.map { it.playable && !it.browsable })
        assertEquals(songs, sampleChildren(SampleLibrary.EVERYTHING, tracks))
    }

    @Test
    fun everythingPlaysAndOpens() {
        val everything = sampleChildren(SampleLibrary.COLLECTIONS, tracks).orEmpty().single()
        assertEquals(true, everything.playable && everything.browsable)
        assertEquals(everything, sampleItem(SampleLibrary.EVERYTHING, tracks))
    }

    @Test
    fun anUnknownFolderIsNull() {
        assertNull(sampleChildren("nowhere", tracks))
        assertNull(sampleItem("song:9", tracks))
        assertNull(sampleItem("song:x", tracks))
    }

    @Test
    fun aPickPlaysEverySongFromThePickedOne() {
        val queue = assertIs<LibraryPick.Queue>(samplePick("song:1", tracks))
        assertEquals(1, queue.startIndex)
        assertEquals(listOf("/files/blue.mp3", "/files/helios.mp3"), queue.items.map { it.uri })
        assertEquals(0, assertIs<LibraryPick.Queue>(samplePick(SampleLibrary.EVERYTHING, tracks)).startIndex)
    }

    @Test
    fun anUnknownPickOrNoSongsIsRefused() {
        assertIs<LibraryPick.Refused>(samplePick("song:5", tracks))
        assertIs<LibraryPick.Refused>(samplePick("song:0", emptyList()))
    }
}
