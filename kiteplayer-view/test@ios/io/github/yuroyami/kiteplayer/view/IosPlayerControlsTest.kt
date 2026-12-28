@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import platform.UIKit.UIKeyboardHIDUsageKeyboard1
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIAction
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIImageRenderingMode
import platform.UIKit.UIKeyboardHIDUsageKeyboardF
import platform.UIKit.UIKeyboardHIDUsageKeyboardM
import platform.UIKit.UIKeyboardHIDUsageKeyboardRightArrow
import platform.UIKit.UIKeyboardHIDUsageKeyboardSpacebar
import platform.UIKit.UIMenuElementState
import platform.UIKit.accessibilityLabel
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The UIKit controls, against a scripted player and real UIKit objects in the simulator (#469).
 *
 * No finger touches anything here: a control is sent the events UIKit sends it for a touch.
 */
class IosPlayerControlsTest {

    private val unconfined = CoroutineScope(Dispatchers.Unconfined)

    private fun overlay(player: ScriptedControlsPlayer): ControlsOverlayView {
        // The timeout never fires here; PlayerControlsModelTest owns it.
        val model = PlayerControlsModel(player, unconfined, PlayerControlsStrings.Default, 1.hours, DefaultControlsSpeeds, unconfined)
        return ControlsOverlayView(model, unconfined).also {
            it.setFrame(CGRectMake(0.0, 0.0, 400.0, 300.0))
            it.layoutIfNeeded()
        }
    }

    /** What the player was asked, without the subtitle lift every shown bar starts with. */
    private val ScriptedControlsPlayer.commands: List<String> get() = calls.filterNot { it.startsWith("inset") }

    @Test
    fun aPressOnAButtonReachesThePlayer() {
        val items = List(2) { MediaItem("item$it.mp4") }
        val player = ScriptedControlsPlayer(playingSnapshot().copy(queue = items, queueIndex = 0, queueOrder = listOf(0, 1)))
        val overlay = overlay(player)
        assertEquals("Pause", overlay.playButton.accessibilityLabel)
        overlay.playButton.sendActionsForControlEvents(UIControlEventTouchUpInside)
        overlay.nextButton.sendActionsForControlEvents(UIControlEventTouchUpInside)
        overlay.sideButtons.getValue(SideButton.Mute).sendActionsForControlEvents(UIControlEventTouchUpInside)
        assertEquals(listOf("pause", "next", "muted true"), player.commands)
        assertEquals("Play", overlay.playButton.accessibilityLabel)
        assertEquals("Unmute", overlay.sideButtons.getValue(SideButton.Mute).accessibilityLabel)
        // The first item can start again, so its button works too (#1760).
        assertFalse(overlay.previousButton.hidden)
        assertTrue(overlay.previousButton.enabled)
        assertTrue(overlay.nextButton.enabled)
        overlay.close()
    }

    @Test
    fun aDragOfTheSliderScrubsAndAnAdjustmentIsOneSeek() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 10.seconds))
        val overlay = overlay(player)
        assertTrue(overlay.showsSeekBar)
        // The slider itself waits for a window, so the test calls what its events call.
        assertNull(overlay.seekBar)

        // VoiceOver adjusts the slider with no finger down: the value changes, and that is one seek.
        overlay.seekMoved(0.5f, tracking = false)
        assertEquals(listOf("seek 50s KeyframeThenRefine"), player.commands)
        assertNull(overlay.model.state.value.scrubTarget)

        // A finger down starts a scrub where the thumb stands, and lifting it ends the scrub.
        overlay.seekTouched(0.25f)
        assertEquals(25.seconds, overlay.model.state.value.scrubTarget)
        assertEquals("0:25", overlay.scrubLabel.text)
        assertFalse(overlay.scrubLabel.hidden)
        overlay.seekMoved(0.75f, tracking = true)
        assertEquals("1:15", overlay.scrubLabel.text)
        overlay.seekReleased()
        assertNull(overlay.model.state.value.scrubTarget)
        assertTrue(overlay.scrubLabel.hidden)
        assertEquals("seek 1m 15s KeyframeThenRefine", player.commands.last())
        overlay.close()
    }

    @Test
    fun theBarShowsTheTimesAndTheBufferedRangesAndFollowsThePlayer() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 40.seconds, bufferedRanges = listOf(10.seconds..30.seconds, 50.seconds..100.seconds)))
        val overlay = overlay(player)
        assertEquals("0:40 / 1:40", overlay.timeLabel.text)
        val ranges = overlay.bufferedFrames()
        assertEquals(2, ranges.size)
        val first = ranges[0].useContents { size.width }
        val second = ranges[1].useContents { size.width }
        // 20 seconds and 50 seconds of the same bar.
        assertTrue(abs(second / first - 2.5) < 0.01, "$first then $second")

        player.progress.value = Progress(position = 50.seconds)
        assertEquals("0:50 / 1:40", overlay.timeLabel.text)
        assertEquals(0.5f, overlay.model.state.value.fraction)
        assertEquals(0, overlay.bufferedFrames().size)

        // A live item has no seek bar, and the bar is shorter for it.
        val tall = overlay.bar.frame.useContents { size.height }
        player.state.value = player.state.value.copy(duration = null)
        overlay.layoutIfNeeded()
        assertFalse(overlay.showsSeekBar)
        assertEquals("0:50", overlay.timeLabel.text)
        assertTrue(overlay.bar.frame.useContents { size.height } < tall)
        overlay.close()
    }

    @Test
    fun aTapOnThePictureShowsAndHidesTheBarAndSubtitlesStandAboveIt() {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val overlay = overlay(player)
        assertFalse(overlay.bar.hidden)
        // 8 of margin, 48 of seek bar and 44 of buttons, of 300 points.
        assertEquals(100f / 300f, overlay.model.barShare)
        assertEquals(listOf("inset 333"), player.calls)

        overlay.pictureTapped()
        assertTrue(overlay.bar.hidden)
        assertEquals("inset 0", player.calls.last())
        overlay.layoutIfNeeded()
        assertEquals(300.0, overlay.picture.frame.useContents { size.height })

        overlay.pictureTapped()
        assertFalse(overlay.bar.hidden)
        overlay.layoutIfNeeded()
        assertEquals(200.0, overlay.picture.frame.useContents { size.height })
        overlay.close()
    }

    @Test
    fun eachMenuButtonCarriesItsChoicesAndAChoiceReachesThePlayer() {
        val tracks = Tracks(
            all = listOf(
                TrackInfo(TrackId(1), TrackKind.Audio, "aac", language = "en"),
                TrackInfo(TrackId(2), TrackKind.Audio, "aac", language = "fr"),
            ),
            selectedAudio = TrackId(2),
        )
        val player = ScriptedControlsPlayer(playingSnapshot().copy(tracks = tracks))
        val overlay = overlay(player)
        val audio = overlay.sideButtons.getValue(SideButton.Audio)
        assertFalse(audio.hidden)
        assertTrue(audio.showsMenuAsPrimaryAction)
        assertEquals("Audio", audio.accessibilityLabel)
        val choices = assertNotNull(audio.menu).children.map { it as UIAction }
        assertEquals(player.state.value.tracks.audio.map { PlayerControlsStrings.Default.trackName(it) }, choices.map { it.title })
        assertEquals(listOf(UIMenuElementState.UIMenuElementStateOff, UIMenuElementState.UIMenuElementStateOn), choices.map { it.state })
        // An item with no subtitles and no variants has no button for either.
        assertTrue(overlay.sideButtons.getValue(SideButton.Subtitles).hidden)
        assertTrue(overlay.sideButtons.getValue(SideButton.Quality).hidden)
        assertFalse(overlay.sideButtons.getValue(SideButton.Speed).hidden)

        overlay.model.select(PlayerControlsMenu.Audio, 0)
        assertEquals("select Audio stream1", player.commands.last())
        overlay.close()
    }

    @Test
    fun everyButtonKeepsItsSizeInANarrowViewAndTheRestIsInOneMenu() {
        val tracks = Tracks(
            all = listOf(1, 2).map { TrackInfo(TrackId(it), TrackKind.Audio, "aac") } + TrackInfo(TrackId(3), TrackKind.Subtitle, "subrip"),
            variants = listOf(StreamVariant(index = 0, bitrate = 1_000_000), StreamVariant(index = 1, bitrate = 2_000_000)),
        )
        val items = List(2) { MediaItem("item$it.mp4") }
        val overlay = overlay(ScriptedControlsPlayer(playingSnapshot().copy(tracks = tracks, queue = items, queueIndex = 0, queueOrder = listOf(0, 1))))
        overlay.model.onFullScreen = {}
        overlay.model.onPictureInPicture = {}
        for (width in listOf(320.0, 360.0, 390.0)) {
            overlay.setFrame(CGRectMake(0.0, 0.0, width, 300.0))
            overlay.layoutIfNeeded()
            val shown = (listOf(overlay.previousButton, overlay.playButton, overlay.nextButton, overlay.moreButton) + overlay.sideButtons.values)
                .filterNot { it.hidden }
                .map { button -> button.frame.useContents { origin.x to size.width } }
                .sortedBy { it.first }
            assertTrue(shown.all { it.second == 44.0 }, "$width: $shown")
            assertTrue(shown.zipWithNext().all { (a, b) -> a.first + a.second <= b.first }, "$width: $shown")
            assertTrue(shown.first().first >= 0.0 && shown.last().let { it.first + it.second } <= width, "$width: $shown")
            assertFalse(overlay.sideButtons.getValue(SideButton.FullScreen).hidden)
            assertFalse(overlay.moreButton.hidden)
        }
        overlay.close()
    }

    @Test
    fun ownButtonsAreInTheRowsOrInTheMenuAndAKeyPressesEach() {
        val overlay = overlay(ScriptedControlsPlayer(playingSnapshot(), Progress(position = 30.seconds)))
        val pressed = mutableListOf<String>()
        val own = listOf("like", "share", "chapters", "cast", "report").mapIndexed { at, id ->
            PlayerControlsButton(id, id, HeartIcon, if (at == 1) PlayerControlsPlace.Top else PlayerControlsPlace.Bottom) { pressed += id }
        }
        overlay.model.buttons = own
        for ((width, inRows) in listOf(800.0 to 5, 260.0 to 4)) {
            overlay.setFrame(CGRectMake(0.0, 0.0, width, 300.0))
            overlay.layoutIfNeeded()
            assertEquals(inRows, overlay.ownButtons.size, "at $width")
            assertEquals(inRows == own.size, overlay.moreButton.hidden, "at $width")
            assertFalse(overlay.topBar.hidden)
            pressed.clear()
            for (at in 0L..4L) assertTrue(overlay.keyPressed(UIKeyboardHIDUsageKeyboard1 + at, shift = true))
            assertFalse(overlay.keyPressed(UIKeyboardHIDUsageKeyboard1 + 5L, shift = true))
            assertEquals(own.map { it.id }, pressed)
        }
        overlay.model.buttons = own.take(1).map { it.copy(name = "Unlike", isOn = true) }
        assertEquals("Unlike", overlay.ownButtons.values.single().accessibilityLabel)
        assertTrue(overlay.ownButtons.values.single().selected)
        assertTrue(overlay.topBar.hidden)
        overlay.close()
    }

    @Test
    fun theKeysOfAKeyboardDoWhatTheyDoOnTheDesktop() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 30.seconds))
        val overlay = overlay(player)
        assertTrue(overlay.keyPressed(UIKeyboardHIDUsageKeyboardSpacebar))
        assertTrue(overlay.keyPressed(UIKeyboardHIDUsageKeyboardRightArrow))
        assertTrue(overlay.keyPressed(UIKeyboardHIDUsageKeyboardM))
        // F is the application's key until it gives a full screen action.
        assertFalse(overlay.keyPressed(UIKeyboardHIDUsageKeyboardF))
        assertEquals(listOf("pause", "seek 40s KeyframeThenRefine", "muted true"), player.commands)
        overlay.close()
    }

    @Test
    fun everyIconBecomesATemplateImageOfItsSide() {
        ControlIconShapes.All.forEach { icon ->
            val image = iconImage(icon)
            assertEquals(24.0, image.size.useContents { width })
            assertEquals(UIImageRenderingMode.UIImageRenderingModeAlwaysTemplate, image.renderingMode)
        }
    }
}
