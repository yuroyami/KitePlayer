@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.CoverArt
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** When a poster stands over the picture (#1728). */
class PosterTest {
    private val film = playingSnapshot().copy(media = MediaItem("a.mkv"), videoSize = VideoSize(1920, 1080))
    private val state = MutableStateFlow(PlayerSnapshot())
    private val pictureShown = MutableStateFlow(false)
    private val cover = MutableStateFlow<CoverArt?>(null)
    private val drawn = mutableListOf<PosterLook<String>>()

    private fun TestScope.driver() = PosterDriver<String>(StandardTestDispatcher(testScheduler), { it.decodeToString() }) { drawn += it }

    private val look get() = drawn.last().let { if (it.shown) it.picture else null }

    @Test
    fun thePosterStandsFromTheStartToTheFirstPictureAndForTheNextItem() = runTest {
        val driver = driver()
        driver.picture = "own"
        assertEquals("own", look, "with no player")
        driver.follow(state, pictureShown, cover)
        assertEquals("own", look, "before the open")
        state.value = film.copy(status = PlaybackStatus.Opening, videoSize = null)
        runCurrent()
        assertEquals("own", look)
        state.value = film
        pictureShown.value = true
        runCurrent()
        assertEquals(null, look)
        state.value = film.copy(status = PlaybackStatus.Opening, videoSize = null)
        pictureShown.value = false
        runCurrent()
        assertEquals("own", look, "the next item")
        state.value = film.copy(status = PlaybackStatus.Failed, videoSize = null)
        runCurrent()
        assertEquals("own", look, "under the words of a failure")
        driver.close()
    }

    @Test
    fun aFilmThatFollowsWithoutAGapShowsNoPosterBetween() = runTest {
        val driver = driver()
        driver.picture = "own"
        state.value = film
        pictureShown.value = true
        driver.follow(state, pictureShown, cover)
        runCurrent()
        pictureShown.value = false
        advanceTimeBy(100)
        pictureShown.value = true
        advanceTimeBy(1_000)
        assertTrue(drawn.drop(1).none { it.shown }, "the poster flashed up")
        pictureShown.value = false
        advanceTimeBy(1_000)
        assertEquals("own", look, "a picture that does not come")
        driver.close()
    }

    @Test
    fun theEndAndSoundAloneFollowTheOptions() {
        val ended = film.copy(status = PlaybackStatus.Ended)
        assertFalse(posterBelongs(ended, true, PosterOptions()))
        assertTrue(posterBelongs(ended, true, PosterOptions(showsAtEnd = true)))
        assertFalse(posterBelongs(film, true, PosterOptions(showsAtEnd = true)))
        val song = film.copy(videoSize = null)
        assertTrue(posterBelongs(song, false, PosterOptions()))
        val picturesOnly = PosterOptions(staysForSound = false)
        assertFalse(posterBelongs(song, false, picturesOnly))
        assertTrue(posterBelongs(film, false, picturesOnly))
        assertTrue(posterBelongs(song.copy(status = PlaybackStatus.Opening), false, picturesOnly))
    }

    @Test
    fun theCoverOfTheItemStandsInForAMissingPoster() = runTest {
        val driver = driver()
        driver.follow(state, pictureShown, cover)
        cover.value = CoverArt("album".encodeToByteArray(), "image/png")
        runCurrent()
        assertEquals(null, look, "not asked for")
        driver.usesCover = true
        state.value = film.copy(videoSize = null, videoScale = VideoScale.Fill)
        awaitLook("album")
        assertEquals(VideoScale.Fill, drawn.last().scale)
        driver.picture = "own"
        runCurrent()
        assertEquals("own", look)
        driver.close()
    }

    /** The cover is decoded on a real thread, so this turns the test's own loop until it is there. */
    private suspend fun TestScope.awaitLook(expected: String) {
        repeat(500) {
            runCurrent()
            if (look == expected) return
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.delay(10) }
        }
        assertEquals(expected, look)
    }

    @Test
    fun theOptionsAreAValue() {
        val options = PosterOptions(showsAtEnd = true, staysForSound = false, fade = 50.milliseconds)
        assertEquals(options, PosterOptions.ofMillis(true, false, 50))
        assertEquals(options.hashCode(), options.copy().hashCode())
        for (other in listOf(options.copy(showsAtEnd = false), options.copy(staysForSound = true), options.copy(fade = 1.milliseconds))) assertNotEquals(options, other)
        assertEquals("PosterOptions(showsAtEnd=true, staysForSound=false, fade=50ms)", options.toString())
        val _ = assertFailsWith<IllegalArgumentException> { PosterOptions(fade = (-1).milliseconds) }
    }
}
