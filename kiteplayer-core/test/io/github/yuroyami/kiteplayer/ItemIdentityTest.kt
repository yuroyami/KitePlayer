package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.continuesInFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/** The app's own id and texts of an item (#1559). */
class ItemIdentityTest {

    private val film = MediaItem("scripted://film", id = "film-7", extras = mapOf("page" to "7", "a.header.b" to "", "x.drm.key.y" to "z"))

    @Test
    fun theEventOfAMoveNamesTheIdOfTheItemItMovedTo() = runTest {
        val harness = CoreHarness(this)
        // The same address twice, which only the id tells apart.
        harness.core.openQueue(listOf(film, film.copy(id = "film-7-again")), 0)
        val opened = mutableListOf<MediaItem>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            harness.core.events.collect { event -> if (event is PlayerEvent.Opened) opened += event.media }
        }
        harness.core.queueNext()
        harness.run(1.seconds)
        assertEquals("film-7-again", opened.single().id)
        assertEquals(film.extras, opened.single().extras)
        val state = harness.core.snapshots.value
        assertEquals("film-7-again", state.media?.id)
        assertEquals(listOf("film-7", "film-7-again"), state.queue.map { it.id })
        collector.cancel()
        harness.close()
    }

    @Test
    fun aSavedStateKeepsTheIdAndTheTexts() {
        val advert = MediaItem("advert.mp4", id = "ad", extras = mapOf("campaign" to "3"))
        val item = film.copy(headers = mapOf("x.extra.y" to "h"), interstitials = listOf(Interstitial(3.seconds, listOf(advert))))
        val memento = PlayerMemento(
            queue = listOf(item, MediaItem("plain.mkv")),
            queueIndex = 0, position = Duration.ZERO, speed = 1.0, preservePitch = true, volume = 1f, muted = false,
            loop = LoopMode.Off, shuffle = false, subtitleDelay = Duration.ZERO, audioDelay = Duration.ZERO,
            audioLanguage = null, subtitleLanguage = null, subtitlesOff = false,
        )
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
        assertEquals("film-7", memento.asProperties(includeSecrets = false)["queue.0.id"])
    }

    @Test
    fun theBuilderAndTheTextOfAnItemKnowBoth() {
        val built = mediaItem("scripted://film") {
            id("film-7")
            extra("page", "7")
            extras(mapOf("a.header.b" to "", "x.drm.key.y" to "z"))
        }
        assertEquals(film, built)
        assertEquals(film.hashCode(), built.hashCode())
        assertNotEquals(film, film.copy(extras = emptyMap()))
        val text = MediaItem("film.mkv", id = "film-7", extras = mapOf("session" to "secret")).toString()
        assertTrue("id=film-7" in text && "session" in text, text)
        assertFalse("secret" in text, text)
    }

    /** Two tracks of one album file still join, whatever the app calls each. */
    @Test
    fun theIdDoesNotPartTwoTracksOfOneFile() {
        val first = MediaItem("album.flac", clip = MediaClip(0.seconds, 60.seconds), id = "track-1")
        val second = MediaItem("album.flac", clip = MediaClip(60.seconds), id = "track-2", extras = mapOf("n" to "2"))
        assertTrue(continuesInFile(first, second))
    }
}
