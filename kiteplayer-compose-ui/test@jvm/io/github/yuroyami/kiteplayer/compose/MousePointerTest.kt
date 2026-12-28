// Compose keeps the service that a scene sets its pointer through to itself.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerIconService
import androidx.compose.ui.platform.LocalPointerIconService
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The pointer of a mouse over a player (#1698). */
@OptIn(ExperimentalTestApi::class)
class MousePointerTest {
    private val playing = PlayerSnapshot(status = PlaybackStatus.Playing, playRequested = true, media = MediaItem("film.mkv"))
    private val hidden = Icon("hidden")

    private class Icon(val name: String) : PointerIcon

    /** What the scene shows, as Compose itself sets it. */
    private class Service : PointerIconService {
        var shown: PointerIcon = PointerIcon.Default
        override fun getIcon(): PointerIcon = shown
        override fun setIcon(value: PointerIcon?) {
            shown = value ?: PointerIcon.Default
        }
        override fun getStylusHoverIcon(): PointerIcon? = null
        override fun setStylusHoverIcon(value: PointerIcon?) = Unit
    }

    private fun check(content: @Composable (PlayerSnapshot, PointerIcon) -> Unit) = runComposeUiTest {
        val service = Service()
        var snapshot by mutableStateOf(playing)
        mainClock.autoAdvance = false
        setContent { CompositionLocalProvider(LocalPointerIconService provides service) { content(snapshot, hidden) } }
        fun wait(millis: Long) = mainClock.advanceTimeBy(millis)
        onRoot().performMouseInput { moveTo(Offset(50f, 50f)); moveTo(Offset(60f, 50f)) }
        wait(1_000)
        assertEquals(PointerIcon.Default, service.shown)
        wait(3_000)
        assertEquals(hidden, service.shown)
        onRoot().performMouseInput { moveTo(Offset(70f, 50f)) }
        wait(100)
        assertEquals(PointerIcon.Default, service.shown)
        wait(4_000)
        assertEquals(hidden, service.shown)
        snapshot = playing.copy(status = PlaybackStatus.Paused, playRequested = false)
        wait(100)
        assertEquals(PointerIcon.Default, service.shown)
        wait(10_000)
        assertEquals(PointerIcon.Default, service.shown)
    }

    @Test
    fun thePointerHidesOverAPlayerWithNoControls() = check { snapshot, icon ->
        Box(Modifier.size(200.dp).hidePointerWhilePlaying(snapshot, 3.seconds, icon))
    }

    @Test
    fun thePointerHidesWithTheControls() = check { snapshot, icon ->
        val target = remember { ScriptedTarget(snapshot) }
        target.snapshot.value = snapshot
        val shown = remember { ControlsVisibility() }
        ControlsTimeout(shown, snapshot.playRequested, 3.seconds)
        Controls(
            remember { target.source() }, Modifier.size(640.dp, 360.dp), shown, DefaultControlsStyle, DefaultControlsLabels, null, null,
            additions = ControlsAdditions(hiddenPointer = icon),
        )
    }
}
