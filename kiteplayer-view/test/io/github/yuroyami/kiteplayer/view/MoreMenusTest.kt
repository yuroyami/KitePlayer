@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.Marker
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The menus inside the menu for more: the chapters, the picture size and the sleep timer. */
class MoreMenusTest {

    private val film = playingSnapshot(duration = 100).copy(
        media = MediaItem("film.mp4"),
        videoSize = VideoSize(1920, 1080),
        shownAspect = 16f / 9f,
        chapters = listOf(
            Chapter(0, 0.seconds, 30.seconds, "The bridge"),
            Chapter(1, 30.seconds, null, null),
            Chapter(2, 60.seconds, 100.seconds, "The end"),
        ),
    )

    private fun PlayerControlsModel.labels(menu: PlayerControlsMenu) = state.value.options(menu).map { it.label }
    private fun PlayerControlsModel.chosen(menu: PlayerControlsMenu) = state.value.options(menu).filter { it.selected }.map { it.label }
    private fun PlayerControlsModel.pick(menu: PlayerControlsMenu, label: String) = select(menu, state.value.options(menu).first { it.label == label })

    @Test
    fun theSleepTimerOffersMinutesAndTheEnds() = runTest {
        val player = ScriptedControlsPlayer(film, Progress(position = 10.seconds))
        val model = controlsModel(player)
        val menu = PlayerControlsMenu.SleepTimer
        assertEquals(
            listOf("Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes", "At the end", "At the end of the chapter"),
            model.labels(menu),
        )
        assertEquals(listOf("Off"), model.chosen(menu))
        model.pick(menu, "30 minutes")
        model.pick(menu, "At the end of the chapter")
        model.options = PlayerControlsOptions(sleepFade = 0.seconds)
        model.pick(menu, "At the end")
        model.pick(menu, "Off")
        assertEquals(
            listOf(
                "sleep ${SleepTimer.After(30.minutes)} 10s", "sleep ${SleepTimer.At(30.seconds)} 10s",
                "sleep ${SleepTimer.EndOfItem} 0s", "sleep null 0s",
            ),
            player.calls.filter { it.startsWith("sleep") },
        )
    }

    @Test
    fun aRunningSleepTimerSaysWhatIsLeftAndTakesMore() = runTest {
        val player = ScriptedControlsPlayer(film.copy(sleepTimer = SleepTimer.After(30.minutes)), Progress(sleepTimeLeft = 11.minutes + 5.seconds))
        val model = controlsModel(player)
        val menu = PlayerControlsMenu.SleepTimer
        assertEquals(listOf("12 minutes left"), model.chosen(menu))
        val before = model.state.value.options(menu)
        player.progress.value = Progress(sleepTimeLeft = 11.minutes + 1.seconds)
        testScheduler.runCurrent()
        assertTrue(before === model.state.value.options(menu), "an open menu was replaced within a minute")
        player.progress.value = Progress(sleepTimeLeft = 40.seconds)
        testScheduler.runCurrent()
        assertEquals(listOf("Less than a minute left"), model.chosen(menu))
        model.pick(menu, "15 more minutes")
        assertEquals("sleep ${SleepTimer.After(15.minutes + 40.seconds)} 10s", player.calls.last())
    }

    @Test
    fun aTimerAtTheEndSaysWhatIsLeftOnItsOwnLine() = runTest {
        val player = ScriptedControlsPlayer(film.copy(sleepTimer = SleepTimer.EndOfItem), Progress(sleepTimeLeft = 90.seconds))
        assertEquals(listOf("At the end, 2 minutes left"), controlsModel(player).chosen(PlayerControlsMenu.SleepTimer))
    }

    @Test
    fun thePictureSizeMarksTheOneInUseAndDropsTheZoomButNotTheTurn() = runTest {
        val turned = VideoTransform(rotationDegrees = 90, zoom = 2f)
        val player = ScriptedControlsPlayer(film.copy(videoTransform = turned))
        val model = controlsModel(player)
        val menu = PlayerControlsMenu.PictureSize
        assertEquals(listOf("Fit", "Fill", "Stretch", "16:9", "4:3", "21:9"), model.labels(menu))
        assertEquals(listOf("Fit"), model.chosen(menu))
        model.pick(menu, "4:3")
        testScheduler.runCurrent()
        assertEquals(listOf("4:3"), model.chosen(menu))
        assertEquals(VideoTransform(rotationDegrees = 90, aspectOverride = 4f / 3f), player.state.value.videoTransform)
        model.pick(menu, "Fill")
        testScheduler.runCurrent()
        assertEquals(listOf("Fill"), model.chosen(menu))
        assertNull(player.state.value.videoTransform.aspectOverride)
    }

    @Test
    fun soundAloneHasNoPictureSizeAndAHiddenMenuIsGone() = runTest {
        val player = ScriptedControlsPlayer(film.copy(videoSize = null))
        val model = controlsModel(player)
        assertFalse(model.state.value.offers(PlayerControlsMenu.PictureSize))
        assertFalse(model.beginPinch(2f))
        model.hiddenButtons = setOf(PlayerControlsStandardButton.SleepTimer, PlayerControlsStandardButton.Chapters, PlayerControlsStandardButton.Lock)
        assertTrue(model.state.value.sideButtons().none { it.onlyInMore })
    }

    @Test
    fun aPinchFillsAndThenZooms() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        fun shown() = player.state.value.videoScale to player.state.value.videoTransform.zoom
        // A film of 16 to 9 on a phone of 20 to 9 fills it at 1.25.
        assertTrue(model.beginPinch(20f / 9f))
        model.movePinch(1.05f)
        assertEquals(VideoScale.Fit to 1f, shown())
        model.movePinch(1.2f)
        assertEquals(VideoScale.Fill to 1f, shown())
        val asked = player.calls.size
        model.movePinch(1.21f)
        assertEquals(asked, player.calls.size, "a small move asked again")
        model.movePinch(2.5f)
        assertEquals(VideoScale.Fill to 2f, shown())
        model.movePinch(50f)
        assertEquals(VideoScale.Fill to 4f, shown())
        model.endPinch()
        model.movePinch(0.1f)
        assertEquals(VideoScale.Fill to 4f, shown())
        assertTrue(model.beginPinch(20f / 9f))
        model.movePinch(0.1f)
        assertEquals(VideoScale.Fit to 1f, shown())
    }

    @Test
    fun thePinchDoesNothingWithThePictureSizeLeftOut() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        model.hiddenButtons = setOf(PlayerControlsStandardButton.PictureSize)
        assertFalse(model.beginPinch(2f))
        model.movePinch(3f)
        assertEquals(VideoScale.Fit, player.state.value.videoScale)
    }

    @Test
    fun theChaptersAreListedMarkedAndSought() = runTest {
        val player = ScriptedControlsPlayer(film, Progress(position = 35.seconds))
        val model = controlsModel(player)
        val menu = PlayerControlsMenu.Chapters
        assertEquals(listOf("0:00  The bridge", "0:30  Chapter 2", "1:00  The end"), model.labels(menu))
        assertEquals(listOf("0:30  Chapter 2"), model.chosen(menu))
        player.progress.value = Progress(position = 61.seconds)
        testScheduler.runCurrent()
        assertEquals(listOf("1:00  The end"), model.chosen(menu))
        model.pick(menu, "0:00  The bridge")
        assertEquals("seek 0s KeyframeThenRefine", player.calls.last())
        model.run(PlayerControlsCommand.PreviousChapter)
        assertEquals("seek 30s KeyframeThenRefine", player.calls.last())
        val asked = player.calls.size
        model.run(PlayerControlsCommand.NextChapter)
        assertEquals(asked, player.calls.size, "there is no chapter after the last one")
    }

    @Test
    fun theBarHasTheChaptersTheDotsAndTheName() = runTest {
        val markers = listOf(Marker(20.seconds, "a", showsOnSeekBar = true), Marker(40.seconds, "b"))
        val player = ScriptedControlsPlayer(film.copy(markers = markers), Progress(position = 5.seconds))
        val model = controlsModel(player)
        assertEquals(listOf(0.3f, 0.6f), model.state.value.chapterMarks)
        assertEquals(listOf(0.2f), model.state.value.markerDots)
        assertEquals("0:05 of 1:40, The bridge", model.state.value.seekBarValueText)
        model.beginScrub(0.7f)
        assertEquals("1:10\nThe end", model.state.value.scrubLines)
        model.moveScrub(0.4f)
        assertEquals("0:40", model.state.value.scrubLines, "a chapter with no name shows none")
        model.endScrub()
    }

    @Test
    fun oneChapterMakesNoMenuAndTooManyMakeNoGaps() {
        val one = PlayerControlsSnapshot(moreChoices = mapOf(PlayerControlsMenu.Chapters to listOf(PlayerControlsOption("x", true))))
        assertFalse(one.offers(PlayerControlsMenu.Chapters))
        assertEquals(emptyList(), chapterMarks(PlayerSnapshot(), SeekSpan(0.seconds, 100.seconds, live = false)))
        val many = List(200) { (it + 1) / 201f }
        assertEquals(emptyList(), readableMarks(many, 0.04f))
        assertEquals(many, readableMarks(many, 0.004f))
        assertEquals(listOf(0.2f, 0.5f), readableMarks(listOf(0.2f, 0.21f, 0.5f), 0.04f))
    }
}
