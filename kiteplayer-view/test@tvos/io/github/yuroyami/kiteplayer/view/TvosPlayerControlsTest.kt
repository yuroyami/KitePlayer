@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIControlEventPrimaryActionTriggered
import platform.UIKit.UIMenuElement
import platform.UIKit.accessibilityLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The tvOS controls, against a scripted player and real UIKit objects in the simulator (#774). */
class TvosPlayerControlsTest {

    private val unconfined = CoroutineScope(Dispatchers.Unconfined)

    private fun overlay(player: ScriptedControlsPlayer): TvosControlsOverlayView {
        val model = PlayerControlsModel(player, unconfined, PlayerControlsStrings.Default, 1.hours, DefaultControlsSpeeds, unconfined)
        return TvosControlsOverlayView(model, unconfined).also {
            it.setFrame(CGRectMake(0.0, 0.0, 1920.0, 1080.0))
            it.layoutIfNeeded()
        }
    }

    private val ScriptedControlsPlayer.commands: List<String> get() = calls.filterNot { it.startsWith("inset") }

    @Test
    fun aRemotePressOnAButtonReachesThePlayer() {
        val items = List(2) { MediaItem("item$it.mp4") }
        val player = ScriptedControlsPlayer(
            playingSnapshot().copy(queue = items, queueIndex = 0, queueOrder = listOf(0, 1)),
            Progress(position = 40.seconds),
        )
        val overlay = overlay(player)
        assertEquals("Pause", overlay.playButton.accessibilityLabel)
        overlay.playButton.sendActionsForControlEvents(UIControlEventPrimaryActionTriggered)
        overlay.backButton.sendActionsForControlEvents(UIControlEventPrimaryActionTriggered)
        overlay.nextButton.sendActionsForControlEvents(UIControlEventPrimaryActionTriggered)
        assertEquals("pause", player.commands.first())
        assertTrue(player.commands.any { it.startsWith("seek 30s") }, "the back button seeks 10 seconds back: ${player.commands}")
        assertEquals("next", player.commands.last())
        assertEquals("Play", overlay.playButton.accessibilityLabel)
        overlay.close()
    }

    @Test
    fun theBarShowsTheTimesAndHidesThePreviousButtonWithoutAQueue() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 40.seconds))
        val overlay = overlay(player)
        assertFalse(overlay.bar.hidden)
        assertTrue(overlay.previousButton.hidden)
        assertTrue(overlay.nextButton.hidden)
        assertFalse(overlay.backButton.hidden)
        assertEquals("0:40 / 1:40", overlay.timeLabel.text)
        assertEquals(0.4f, overlay.progress.progress, 0.01f)
        overlay.model.hide()
        assertTrue(overlay.bar.hidden)
        overlay.close()
    }

    @Test
    fun theRemotePressesEveryOwnButtonAndNoneIsWithoutAPlace() {
        val overlay = overlay(ScriptedControlsPlayer(playingSnapshot(), Progress(position = 40.seconds)))
        val pressed = mutableListOf<String>()
        overlay.model.buttons = List(16) { at -> PlayerControlsButton("b$at", "b$at", HeartIcon) { pressed += "b$at" } }
        overlay.layoutIfNeeded()
        assertFalse(overlay.topBar.hidden, "the ones with no place at the bottom stand at the top")
        val frames = overlay.ownButtons.values.map { button -> (button.superview == overlay.bar) to button.frame.useContents { origin.x } }
        assertEquals(16, frames.toSet().size, "$frames")
        overlay.ownButtons.values.forEach { it.sendActionsForControlEvents(UIControlEventPrimaryActionTriggered) }
        assertEquals(List(16) { "b$it" }, pressed)
        overlay.model.buttons = emptyList()
        assertTrue(overlay.topBar.hidden)
        overlay.close()
    }

    /** Every button has an icon and words of its own, and subtitles stand above the bar (#1369). */
    @Test
    fun noTwoButtonsLookOrSoundTheSame() {
        val items = List(2) { MediaItem("item$it.mp4") }
        val player = ScriptedControlsPlayer(playingSnapshot().copy(queue = items, queueIndex = 0, queueOrder = listOf(0, 1)))
        val overlay = overlay(player)
        val row = listOf(overlay.previousButton, overlay.backButton, overlay.playButton, overlay.forwardButton, overlay.nextButton)
        assertEquals(listOf("Previous", "Back 10 seconds", "Pause", "Forward 10 seconds", "Next"), row.map { it.accessibilityLabel })
        val icons = row.map { button -> assertNotNull(button.currentImage) }
        icons.forEachIndexed { at, icon -> assertFalse(icons.drop(at + 1).any { it == icon }, "icon $at is there twice") }
        assertEquals(overlay.bar.bounds.useContents { size.height } / 1080.0, overlay.model.barShare.toDouble(), 0.001)
        assertTrue(player.calls.any { it.startsWith("inset") }, "${player.calls}")
        val frames = row.map { it.frame.useContents { origin.x to origin.x + size.width } }
        frames.zipWithNext { a, b -> assertTrue(a.second <= b.first, "$frames") }
        overlay.close()
    }

    @Test
    fun threePressesBehindAHiddenBarSeekThreeTimes() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 40.seconds))
        val overlay = overlay(player)
        overlay.model.hide()
        assertTrue(overlay.canBecomeFocused(), "the presses of the remote go to the view with the focus")
        repeat(3) { overlay.stepHidden(PlayerControlsModel.SeekStep) }
        assertEquals(3, player.commands.count { it.startsWith("seek") }, "${player.commands}")
        assertTrue(overlay.bar.hidden, "a step does not show the bar, which would take the next press")
        assertFalse(overlay.stepLabel.hidden)
        overlay.model.poke()
        assertTrue(overlay.stepLabel.hidden)
        assertFalse(overlay.canBecomeFocused())
        assertEquals(listOf<Any?>(overlay.playButton), overlay.preferredFocusEnvironments())
        overlay.close()
    }

    @Test
    fun aMenuTurnsSubtitlesOn() {
        val tracks = Tracks(
            all = listOf(TrackInfo(id = TrackId(3), kind = TrackKind.Subtitle, title = "Signs", language = null, codec = "ass", isDefault = false)),
        )
        val overlay = overlay(ScriptedControlsPlayer(playingSnapshot().copy(tracks = tracks)))
        val button = overlay.menuButtons[SideButton.Subtitles] ?: return // Before tvOS 17 a button shows no menu.
        assertFalse(button.hidden)
        assertEquals(listOf("Off", "Signs"), assertNotNull(button.menu).children.map { (it as UIMenuElement).title })
        assertTrue(overlay.menuButtons.getValue(SideButton.Audio).hidden)
        overlay.close()
    }
}
