@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import io.github.yuroyami.kiteplayer.view.hidesPointer
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Hides the pointer of a mouse over this element once it has rested for [after] while [player] plays, and shows it
 * again when it moves, during a pause and when the item ends or fails. For a player without [KitePlayerControls],
 * which hide the pointer by themselves. On an iPad the system hides it, and the native macOS target of Compose has no
 * hidden pointer.
 */
@Composable
public fun Modifier.hidePointerWhilePlaying(player: KitePlayer?, after: Duration = 3.seconds): Modifier {
    if (player == null) return this
    val snapshot by player.state.collectAsState()
    return hidePointerWhilePlaying(snapshot, after)
}

@Composable
internal fun Modifier.hidePointerWhilePlaying(snapshot: PlayerSnapshot, after: Duration, icon: PointerIcon = HiddenPointer): Modifier {
    var moves by remember { mutableIntStateOf(0) }
    var rests by remember { mutableStateOf(false) }
    LaunchedEffect(moves, snapshot.playRequested, after) {
        rests = false
        delay(after)
        rests = true
    }
    return pointerInput(Unit) { onMouseMove { moves++ } }.pointerHides(hidesPointer(PlayerControlsOptions.Default, snapshot, controlsShow = !rests), icon)
}

/** Shows no pointer over this element while [hides]. */
internal fun Modifier.pointerHides(hides: Boolean, icon: PointerIcon = HiddenPointer): Modifier =
    pointerHoverIcon(if (hides) icon else PointerIcon.Default, overrideDescendants = hides)

/** The pointer with nothing in it, or the usual one where the platform has none. */
internal expect val HiddenPointer: PointerIcon

/** True where the wheel over the player also scrolls a page around it. */
internal expect val WheelScrollsPage: Boolean

/** How much the platform reports for one notch of a wheel. */
internal expect val WheelNotch: Float

/** Tells [onMove] of a mouse that moves, four times a second at most (#1496). */
internal suspend fun PointerInputScope.onMouseMove(onMove: () -> Unit) {
    awaitPointerEventScope {
        var toldAt: Long? = null
        // Kept here, because Compose tells no change of place for a mouse with no button down. It also
        // sends a Move for a mouse that rests when the layout under it changes, which counts for nothing.
        var last: Offset? = null
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
            val before = last
            last = mouse.position.takeIf { event.type != PointerEventType.Exit }
            if (event.type != PointerEventType.Move || before == null || mouse.position == before) continue
            if (toldAt?.let { mouse.uptimeMillis - it < 250 } == true) continue
            toldAt = mouse.uptimeMillis
            onMove()
        }
    }
}

/** Hands [turn] the notches that a wheel or a trackpad goes up, and keeps the ones it takes from what stands around. */
internal suspend fun PointerInputScope.onWheel(turn: (Float) -> Boolean) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type != PointerEventType.Scroll || event.changes.any { it.isConsumed }) continue
            val down = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat() / WheelNotch
            if (down != 0f && turn(-down)) event.changes.forEach { it.consume() }
        }
    }
}
