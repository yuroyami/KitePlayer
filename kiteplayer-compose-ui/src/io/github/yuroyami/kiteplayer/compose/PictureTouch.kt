@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import io.github.yuroyami.kiteplayer.view.HOLD_MILLIS
import io.github.yuroyami.kiteplayer.view.PictureBrightness
import io.github.yuroyami.kiteplayer.view.PictureHold
import io.github.yuroyami.kiteplayer.view.PictureLevels
import io.github.yuroyami.kiteplayer.view.PictureTaps
import io.github.yuroyami.kiteplayer.view.PlayerControlsNote
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import io.github.yuroyami.kiteplayer.view.PlayerControlsStrings
import io.github.yuroyami.kiteplayer.view.stepNote
import kotlin.math.abs

/** The brightness that a drag over the picture changes, or null on a platform that gives an application none. */
@Composable
internal expect fun rememberPictureBrightness(): PictureBrightness?

/** What a finger on the picture does besides a scrub: taps that skip, a hold and a level (#1621, #1622). */
internal class PictureTouch(private val source: ControlsSource, private val seekBar: SeekBarState, private val visibility: ControlsVisibility) {
    var options: PlayerControlsOptions = PlayerControlsOptions.Default
    var words: PlayerControlsStrings = PlayerControlsStrings.Default
    var brightness: PictureBrightness? = null
    private val taps = PictureTaps()
    private val holding = PictureHold()

    /** Where and when a finger came down last, and null after a mouse, a key or a screen reader. */
    private var down: Pair<Float, Long>? = null

    suspend fun watchDowns(scope: PointerInputScope) = scope.awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        down = if (first.type == PointerType.Touch && size.width > 0) first.position.x / size.width to first.uptimeMillis else null
    }

    /** The picture was tapped, or pressed in another way. */
    fun tapped() {
        val at = down.also { down = null }
        val steps = if (at != null && options.doubleTapSteps && seekBar.seekable) taps.tap(at.first, at.second, visibility.visible) else 0
        if (steps == 0) return visibility.toggle()
        if (abs(steps) == 1 && !taps.shownBefore) visibility.hide() else if (taps.shownBefore) visibility.show()
        seekBar.stepBy(if (steps < 0) -options.stepLength else options.stepLength)
        visibility.note(stepNote(steps, options.stepLength, words))
    }

    suspend fun hold(scope: PointerInputScope) = scope.awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        if (first.type != PointerType.Touch) return@awaitEachGesture
        val ended = withTimeoutOrNull(HOLD_MILLIS) {
            while (true) {
                val event = awaitPointerEvent()
                val finger = event.changes.firstOrNull { it.id == first.id }
                val moved = finger != null && (finger.position - first.position).getDistance() > viewConfiguration.touchSlop
                if (finger == null || !finger.pressed || finger.isConsumed || moved || event.changes.size > 1) break
            }
        }
        val speed = options.holdSpeed
        if (ended != null || !holding.begin(speed, source.snapshot, ::setSpeed)) return@awaitEachGesture
        visibility.note(PlayerControlsNote(words.speedName(speed!!)), stays = true)
        try {
            // Taken before the picture sees them, so the finger that lets go is no tap.
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        } finally {
            holding.end(::setSpeed)
            visibility.note(null)
        }
    }

    private fun setSpeed(speed: Double) = source.send("setSpeed") { setSpeed(speed) }

    fun beginLevel(at: Offset, width: Float, height: Float, edge: Float): PictureLevels? =
        PictureLevels.begin(at.x, at.y, width, height, edge, source.snapshot.volume, source.target.volumeCeiling, brightness)

    fun moveLevel(levels: PictureLevels, up: Float) {
        visibility.note(
            levels.move(up, words) { value ->
                source.send("setVolume") { setVolume(value) }
                if (value > 0f && up > 0f && source.snapshot.muted) source.send("setMuted") { setMuted(false) }
            },
        )
    }
}
