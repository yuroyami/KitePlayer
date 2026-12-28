@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Fingers on the picture: double taps, a hold and a drag up (#1621, #1622). */
@OptIn(ExperimentalTestApi::class)
class PictureTouchTest {
    private val playing = PlayerSnapshot(
        status = PlaybackStatus.Playing, playRequested = true, media = MediaItem("film.mkv"), duration = 100.seconds, seekable = true,
    )

    private fun check(options: PlayerControlsOptions = PlayerControlsOptions(), shows: Boolean = false, test: ComposeUiTest.(ScriptedTarget, ControlsVisibility) -> Unit) =
        runComposeUiTest {
            val target = ScriptedTarget(playing)
            val shown = ControlsVisibility(shows)
            setContent {
                Controls(remember { target.source() }, Modifier.size(640.dp, 360.dp), shown, DefaultControlsStyle, DefaultControlsLabels, null, null, options = options)
            }
            waitForIdle()
            test(target, shown)
        }

    private fun ComposeUiTest.tap(x: Float, wait: Long = 100) {
        onRoot().performTouchInput {
            advanceEventTime(wait)
            down(Offset(width * x, height * 0.3f))
            advanceEventTime(20)
            up()
        }
        waitForIdle()
    }

    private val ScriptedTarget.seeks get() = calls.count { it.startsWith("requestSeek") || it.startsWith("seek") }

    @Test
    fun twoTapsOnASideSkipAndLeaveTheControlsHidden() = check { target, shown ->
        tap(0.9f)
        assertTrue(shown.visible)
        assertEquals(0, target.seeks)
        tap(0.9f)
        assertFalse(shown.visible)
        assertEquals(1, target.seeks, "${target.calls}")
        assertEquals("+0:10", shown.note?.text)
        tap(0.9f)
        assertEquals("+0:20", shown.note?.text)
        tap(0.9f, wait = 2_000)
        assertTrue(shown.visible)
        assertEquals(2, target.seeks)
    }

    @Test
    fun twoClicksOfAMouseSkipNothing() = check { target, _ ->
        repeat(2) { onRoot().performMouseInput { moveTo(Offset(600f, 100f)); press(); release() } }
        waitForIdle()
        assertEquals(0, target.seeks)
    }

    @Test
    fun aRestingFingerRunsTheFilmFaster() = check { target, shown ->
        onRoot().performTouchInput { down(Offset(100f, 100f)) }
        mainClock.advanceTimeBy(700)
        waitForIdle()
        assertEquals(2.0, target.snapshot.value.speed)
        assertTrue(shown.note != null)
        onRoot().performTouchInput { up() }
        waitForIdle()
        assertEquals(1.0, target.snapshot.value.speed)
        assertEquals(null, shown.note)
        assertFalse(shown.visible, "the end of a hold is no tap")
    }

    @Test
    fun aDragUpOnTheRightChangesTheVolumeWhereTheOptionSaysSo() {
        fun drag(options: PlayerControlsOptions, expected: Boolean) = check(options) { target, shown ->
            target.snapshot.value = playing.copy(volume = 0.125f)
            waitForIdle()
            onRoot().performTouchInput {
                down(Offset(width * 0.8f, height * 0.7f))
                repeat(10) { moveBy(Offset(0f, -height * 0.025f)) }
                up()
            }
            waitForIdle()
            assertEquals(expected, target.snapshot.value.volume > 0.3f, "${target.snapshot.value.volume}")
            if (expected) assertFalse(shown.visible)
        }
        drag(PlayerControlsOptions(), expected = false)
        drag(PlayerControlsOptions(dragsLevels = true), expected = true)
    }

    @Test
    fun theButtonsBesidePlayStep() = check(PlayerControlsOptions(stepLength = 5.seconds), shows = true) { target, _ ->
        target.progress.value = target.progress.value.copy(position = 50.seconds)
        waitForIdle()
        onNodeWithContentDescription("Forward 5 seconds").performTouchInput { down(center); up() }
        onNodeWithContentDescription("Back 5 seconds").performTouchInput { down(center); up() }
        waitForIdle()
        assertEquals(2, target.seeks, "${target.calls}")
    }
}
