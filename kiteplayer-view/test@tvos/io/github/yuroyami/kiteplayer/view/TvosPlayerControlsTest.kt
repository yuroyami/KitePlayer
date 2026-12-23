@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Progress
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIControlEventPrimaryActionTriggered
import platform.UIKit.accessibilityLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
}
