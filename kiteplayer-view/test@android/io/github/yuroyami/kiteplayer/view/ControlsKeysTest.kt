@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * The key and pointer rules of the Android controls that need no view (#469). The host tests of
 * this module cannot build a view, so the views themselves are checked on a device.
 */
class ControlsKeysTest {

    @Test
    fun everyMediaKeyDoesWhatItSaysWhetherTheControlsShowOrNot() {
        for (hidden in listOf(true, false)) {
            val rows = mapOf(
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to PlayerControlsCommand.TogglePlay,
                KeyEvent.KEYCODE_HEADSETHOOK to PlayerControlsCommand.TogglePlay,
                KeyEvent.KEYCODE_MEDIA_PLAY to PlayerControlsCommand.Play,
                KeyEvent.KEYCODE_MEDIA_PAUSE to PlayerControlsCommand.Pause,
                KeyEvent.KEYCODE_MEDIA_STOP to PlayerControlsCommand.Pause,
                KeyEvent.KEYCODE_MEDIA_NEXT to PlayerControlsCommand.Next,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS to PlayerControlsCommand.Previous,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to PlayerControlsCommand.Forward,
                KeyEvent.KEYCODE_MEDIA_REWIND to PlayerControlsCommand.Back,
            )
            for ((key, command) in rows) assertEquals(ControlsKeyAction.Run(command), controlsKeyAction(key, hidden), "key $key")
        }
    }

    @Test
    fun theFirstArrowOrEnterOnlyShowsHiddenControls() {
        val wakeKeys = listOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )
        wakeKeys.forEach { key ->
            assertEquals(ControlsKeyAction.Wake, controlsKeyAction(key, hidden = true), "key $key")
            // With the controls up the key goes on to the button that has the focus.
            assertEquals(ControlsKeyAction.Use, controlsKeyAction(key, hidden = false), "key $key")
        }
        // Back and a letter are never taken, so the application keeps them.
        assertEquals(ControlsKeyAction.Pass, controlsKeyAction(KeyEvent.KEYCODE_BACK, hidden = true))
        assertEquals(ControlsKeyAction.Pass, controlsKeyAction(KeyEvent.KEYCODE_A, hidden = true))
        // A volume key shows nothing either.
        assertEquals(ControlsKeyAction.Pass, controlsKeyAction(KeyEvent.KEYCODE_VOLUME_UP, hidden = true))
    }

    @Test
    fun theLettersAndTheNumbersAreTheKeysOfTheShortcuts() {
        assertEquals(PlayerControlsKey.A, shortcutKeyOf(KeyEvent.KEYCODE_A))
        assertEquals(PlayerControlsKey.Z, shortcutKeyOf(KeyEvent.KEYCODE_Z))
        assertEquals(PlayerControlsKey.Digit0, shortcutKeyOf(KeyEvent.KEYCODE_0))
        assertEquals(PlayerControlsKey.Digit9, shortcutKeyOf(KeyEvent.KEYCODE_NUMPAD_9))
        assertEquals(PlayerControlsKey.Home, shortcutKeyOf(KeyEvent.KEYCODE_MOVE_HOME))
        assertNull(shortcutKeyOf(KeyEvent.KEYCODE_BACK))
        assertNull(shortcutKeyOf(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test
    fun leftAndRightMoveTheSeekBarTenSeconds() {
        assertEquals((-10).seconds, seekBarKeyStep(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(10.seconds, seekBarKeyStep(KeyEvent.KEYCODE_DPAD_RIGHT))
        // Up and down leave the bar, so focus can move to the buttons.
        assertNull(seekBarKeyStep(KeyEvent.KEYCODE_DPAD_UP))
        assertNull(seekBarKeyStep(KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun anInsetCountsOnlyAsFarAsTheViewReachesIntoIt() {
        assertEquals(48, insetInside(48, distance = 0))
        assertEquals(18, insetInside(48, distance = 30))
        assertEquals(0, insetInside(48, distance = 400))
        // A view that hangs over the edge of its window still has the whole inset.
        assertEquals(48, insetInside(48, distance = -20))
    }

    @Test
    fun aPointOnTheBarIsAFractionBetweenItsInsetEnds() {
        assertEquals(0f, barFractionAt(x = 0f, width = 220, inset = 10f))
        assertEquals(0f, barFractionAt(x = 10f, width = 220, inset = 10f))
        assertEquals(0.25f, barFractionAt(x = 60f, width = 220, inset = 10f))
        assertEquals(1f, barFractionAt(x = 500f, width = 220, inset = 10f))
        // A bar with no room between its ends answers the start and does not divide by zero.
        assertEquals(0f, barFractionAt(x = 5f, width = 20, inset = 10f))
    }
}
