@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.ViewerRules
import io.github.yuroyami.kiteplayer.ViewerSeeking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The default controls of a course that must be watched in full (#1810). */
class ViewerRulesControlsTest {

    private fun course(seeking: ViewerSeeking, chapters: List<Chapter> = emptyList()) = MediaItem(
        "course.mp4", viewerRules = ViewerRules(seeking, fasterSpeed = false),
    ).let { item ->
        playingSnapshot(duration = 100).copy(
            media = item, queue = listOf(MediaItem("a.mp4"), item, MediaItem("b.mp4")), queueIndex = 1, queueOrder = listOf(0, 1, 2), chapters = chapters,
        )
    }

    private val ScriptedControlsPlayer.seeks get() = calls.filter { it.startsWith("seek") }.map { it.substringBefore(" KeyframeThenRefine") }

    @Test
    fun theSeekBarStopsAtTheFurthestPlaceSeen() = runTest {
        val player = ScriptedControlsPlayer(course(ViewerSeeking.UpToFurthest), Progress(position = 20.seconds, furthest = 40.seconds))
        val model = controlsModel(player)
        assertTrue(model.state.value.seekable)
        model.beginScrub(0.3f)
        model.moveScrub(0.9f)
        assertEquals(40.seconds, model.state.value.scrubTarget)
        model.endScrub()
        assertEquals(listOf("seek 30s", "seek 40s"), player.seeks)
        assertFalse(model.state.value.canGoNext)
        assertTrue(model.state.value.canGoPrevious)
        player.progress.value = Progress(position = 20.seconds, furthest = 100.seconds)
        testScheduler.runCurrent()
        assertTrue(model.state.value.canGoNext, "the course was seen in full")
    }

    @Test
    fun theStepButtonsAndTheKeysStopThereToo() = runTest {
        val player = ScriptedControlsPlayer(course(ViewerSeeking.UpToFurthest), Progress(position = 35.seconds, furthest = 40.seconds))
        val model = controlsModel(player)
        model.stepBy(10.seconds)
        model.stepBy((-10).seconds)
        assertEquals(listOf("seek 40s", "seek 25s"), player.seeks)
        player.progress.value = Progress(position = 40.seconds, furthest = 40.seconds)
        testScheduler.runCurrent()
        model.stepBy(10.seconds)
        assertEquals(2, player.seeks.size, "a step past the furthest place moved something")
    }

    @Test
    fun nowhereTakesTheSeekBarAway() = runTest {
        val player = ScriptedControlsPlayer(course(ViewerSeeking.Nowhere), Progress(position = 20.seconds, furthest = 20.seconds))
        val model = controlsModel(player)
        val shown = model.state.value
        assertEquals(listOf(false, false, false), listOf(shown.seekable, shown.canGoNext, shown.canGoPrevious))
        model.beginScrub(0.1f)
        model.stepBy((-10).seconds)
        assertEquals(emptyList(), player.seeks)
    }

    @Test
    fun theSpeedMenuOffersNoFasterSpeed() = runTest {
        val player = ScriptedControlsPlayer(course(ViewerSeeking.Anywhere))
        val model = controlsModel(player)
        val free = controlsModel(ScriptedControlsPlayer(playingSnapshot()))
        val slow = model.state.value.speeds.map { it.label }
        assertEquals(free.state.value.speeds.map { it.label }.take(slow.size), slow)
        assertTrue(slow.size in 1 until free.state.value.speeds.size, "$slow")
        assertFalse(PictureHold().begin(2.0, player.state.value) {}, "a finger that rests on the picture made it faster")
    }

    @Test
    fun anUnseenSectionHasNoSkipButton() = runTest {
        val intro = listOf(Chapter(0, 0.seconds, 30.seconds, skipType = ChapterSkipType.OpeningCredits), Chapter(1, 30.seconds, 100.seconds))
        val player = ScriptedControlsPlayer(course(ViewerSeeking.UpToFurthest, intro), Progress(position = 5.seconds, furthest = 5.seconds))
        val model = controlsModel(player)
        assertNull(model.state.value.skipText)
        player.progress.value = Progress(position = 5.seconds, furthest = 31.seconds)
        testScheduler.runCurrent()
        assertEquals("Skip intro", model.state.value.skipText)
    }
}
