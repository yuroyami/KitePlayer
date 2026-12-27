@file:OptIn(ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.sample.shared

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.compose.KiteRenderPath
import io.github.yuroyami.kiteplayer.test.TestMedia
import io.github.yuroyami.kiteplayer.test.TestPlayer
import io.github.yuroyami.kiteplayer.test.TestTrack
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The sample's own screen, tested as an app tests its screens: with a player of kiteplayer-test (#1631). */
class SampleScreenTest {

    private val songs = SampleMedia(listOf(SampleTrack("one.mp3", "one"), SampleTrack("two.mp3", "two")), songMissing = false)

    private fun ComposeUiTest.show(): TestPlayer {
        val test = TestPlayer(TestScope())
        test.otherMedia = TestMedia(duration = 3.minutes, tracks = listOf(TestTrack.audio()))
        mainClock.autoAdvance = false
        setContent { SampleScreen(test.player, songs, videoPath = KiteRenderPath.ComposeCanvas) }
        step(test)
        return test
    }

    /** Lets the player run for a second, and the screen show it. */
    private fun ComposeUiTest.step(test: TestPlayer) {
        mainClock.advanceTimeBy(100)
        test.run(1.seconds)
        mainClock.advanceTimeBy(100)
    }

    @Test
    fun theScreenPlaysASongAndPausesIt() = runComposeUiTest {
        val test = show()
        assertEquals(PlaybackStatus.Playing, test.player.state.value.status)
        onNodeWithText("Pause").performClick()
        step(test)
        assertEquals(PlaybackStatus.Paused, test.player.state.value.status)
        onNodeWithText("Play").assertExists()
        test.player.close()
        step(test)
    }

    @Test
    fun theOtherSongFollowsWhenOneEnds() = runComposeUiTest {
        val test = show()
        val first = test.player.state.value.media?.uri
        test.run(3.minutes)
        assertNotEquals(first, test.player.state.value.media?.uri)
        assertEquals(PlaybackStatus.Playing, test.player.state.value.status)
        test.player.close()
        step(test)
    }

    /** The app has a reader of network addresses, and the media of a test at such an address is made up all the same. */
    @Test
    fun aFilmAtANetworkAddressIsNotReadFromThere() {
        val test = TestPlayer(TestScope())
        // Nothing listens there, so an open that reads it fails.
        val address = "http://127.0.0.1:1/film.mp4"
        test.put(address, TestMedia(duration = 3.minutes))
        test.play(MediaItem(address))
        test.run(2.seconds)
        assertEquals(PlaybackStatus.Playing, test.player.state.value.status)
        assertEquals(listOf(address), test.opened.map { it.uri })
    }
}
