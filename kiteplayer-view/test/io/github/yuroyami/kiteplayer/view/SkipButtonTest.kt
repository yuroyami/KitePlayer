@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Progress
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The button that skips an intro or an ad and opens the next item (#1620). */
class SkipButtonTest {

    private val episode = playingSnapshot(duration = 100).copy(
        chapters = listOf(
            Chapter(0, 0.seconds, 10.seconds, skipType = ChapterSkipType.Recap),
            Chapter(1, 10.seconds, 20.seconds, skipType = ChapterSkipType.OpeningCredits),
            Chapter(2, 20.seconds, 80.seconds),
            Chapter(3, 80.seconds, skipType = ChapterSkipType.EndCredits),
        ),
        queue = List(2) { MediaItem("item$it.mp4") },
        queueIndex = 0,
        queueOrder = listOf(0, 1),
    )

    private fun ScriptedControlsPlayer.commands() = calls.filterNot { "inset" in it }

    private fun TestScope.at(player: ScriptedControlsPlayer, position: Duration) {
        player.progress.value = Progress(position = position)
        testScheduler.runCurrent()
    }

    @Test
    fun eachKindOfChapterHasItsButtonWhereverTheViewerComesIn() = runTest {
        val player = ScriptedControlsPlayer(episode)
        val model = controlsModel(player)
        fun text(position: Duration): String? = at(player, position).let { model.state.value.skipText }
        assertEquals("Skip recap", text(0.seconds))
        assertEquals("Skip intro", text(15.seconds))
        assertNull(text(19.5.seconds), "the button would go away under the finger")
        assertNull(text(50.seconds))
        assertEquals("Play next", text(85.seconds))
        assertNull(model.state.value.skipStopText)
        text(12.seconds)
        model.hide()
        model.skip()
        assertEquals("seek 20s KeyframeThenRefine", player.commands().last())
        assertFalse(model.state.value.visible, "a skip does not bring the controls up")
        // The last item of the queue has nothing behind its credits.
        player.state.value = episode.copy(queueIndex = 1)
        assertNull(text(85.seconds))
    }

    /** Any touch answers, and what the controls do by themselves does not (#1790). */
    @Test
    fun theQuestionWhetherSomebodyWatchesHasItsButton() = runTest {
        val player = ScriptedControlsPlayer(playingSnapshot(duration = 100))
        val model = controlsModel(player)
        model.options = PlayerControlsOptions(showsSkipButton = false)
        player.state.value = player.state.value.copy(asksViewer = true)
        at(player, 5.seconds)
        assertEquals("Still watching? Continue", model.state.value.skipText)
        assertEquals(0, player.acts)
        model.skip()
        assertEquals(1, player.acts)
        assertEquals(emptyList(), player.commands())
        model.poke()
        model.toggleVisible()
        assertEquals(3, player.acts)
        // The countdown opens the next item, and nobody pressed anything.
        model.options = PlayerControlsOptions(nextCountdown = 5.seconds)
        player.state.value = episode
        at(player, 80.seconds)
        at(player, 86.seconds)
        assertEquals("next", player.commands().last())
        assertEquals(3, player.acts)
    }

    @Test
    fun theCreditsCountDownToTheNextItemUnlessTheViewerStays() = runTest {
        val player = ScriptedControlsPlayer(episode)
        val model = controlsModel(player)
        model.options = PlayerControlsOptions(nextCountdown = 5.seconds)
        at(player, 80.seconds)
        assertEquals("Next in 5" to "Stay here", model.state.value.let { it.skipText to it.skipStopText })
        at(player, 82.5.seconds)
        assertEquals("Next in 3", model.state.value.skipText)
        model.stopCountdown()
        at(player, 90.seconds)
        assertEquals("Play next" to null, model.state.value.let { it.skipText to it.skipStopText })
        assertEquals(emptyList(), player.commands())
        // Leaving the credits and coming back counts again.
        at(player, 50.seconds)
        at(player, 81.seconds)
        at(player, 86.seconds)
        at(player, 86.2.seconds)
        assertEquals(listOf("next"), player.commands())
    }

    @Test
    fun anAdIsSkippedOnlyWhenItMayBe() = runTest {
        val player = ScriptedControlsPlayer(episode, Progress(position = 12.seconds))
        val model = controlsModel(player)
        fun ad(skippable: Boolean) = InterstitialPlayback(null, "ad.mp4", 0, 1, 30.seconds, 3.seconds, skippable)
        player.interstitial.value = ad(false)
        testScheduler.runCurrent()
        assertNull(model.state.value.skipText, "the intro stands still behind the ad")
        player.interstitial.value = ad(true)
        testScheduler.runCurrent()
        assertEquals("Skip ad", model.state.value.skipText)
        model.skip()
        testScheduler.runCurrent()
        assertEquals(listOf("skip ad"), player.commands())
        model.options = PlayerControlsOptions(showsSkipButton = false)
        assertNull(model.state.value.skipText)
    }
}
