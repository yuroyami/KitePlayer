@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The seek bar with the shape of the sound (#1723). */
class KitePlayerWaveformBarTest {
    private val style = KitePlayerControlsStyle(accentColor = Color.Red, trackColor = Color.Blue, bufferedColor = Color.Green)
    private val song = PlayerSnapshot(status = PlaybackStatus.Paused, duration = 100.seconds, seekable = true)
    private val target = ScriptedTarget(song, Progress(position = 50.seconds))
    private var levels by mutableStateOf(FloatArray(40) { 1f })

    private fun ComposeUiTest.show(withPlayer: Boolean = true, bars: Int? = 40, fitsLoudest: Boolean = true) = setContent {
        Box(Modifier.width(400.dp).background(Color.Black)) {
            WaveformBar(if (withPlayer) target.source() else null, levels, Modifier.height(100.dp), bars, fitsLoudest, style)
        }
    }

    private fun ComposeUiTest.bar() = onNodeWithContentDescription("Seek")

    private fun ComposeUiTest.pixels(): PixelMap = bar().captureToImage().toPixelMap()

    /** How many pixels of the middle of bar [index] of 40 are not the background. */
    private fun PixelMap.heightOf(index: Int): Int = (0 until height).count { this[index * 10 + 5, it] != Color.Black }

    @Test
    fun aLoudAQuietAndAHalfReadShapeAreDrawn() = runComposeUiTest {
        show(fitsLoudest = false)
        assertTrue(pixels().heightOf(3) >= 98)
        levels = FloatArray(40) { 0.1f }
        waitForIdle()
        assertTrue(pixels().heightOf(3) in 8..12, "${pixels().heightOf(3)}")
        levels = FloatArray(40) { if (it < 20) 1f else 0f }
        waitForIdle()
        val half = pixels()
        assertTrue(half.heightOf(10) >= 98 && half.heightOf(30) in 1..8, "${half.heightOf(10)} ${half.heightOf(30)}")
    }

    @Test
    fun aQuietRecordingFillsTheBarUnlessItIsSilent() = runComposeUiTest {
        levels = FloatArray(40) { 0.1f }
        show()
        assertTrue(pixels().heightOf(3) >= 98)
        levels = FloatArray(40) { 0.005f }
        waitForIdle()
        assertTrue(pixels().heightOf(3) in 1..12)
    }

    @Test
    fun thePlayedPartAndTheBufferedPartHaveTheirColours() = runComposeUiTest {
        target.progress.value = Progress(position = 50.seconds, bufferedAhead = 25.seconds)
        show()
        val pixels = pixels()
        assertEquals(listOf(Color.Red, Color.Green, Color.Blue), listOf(105, 255, 385).map { pixels[it, 50] })
        // Half of the bar at the position is played.
        target.progress.value = Progress(position = 51.25.seconds)
        waitForIdle()
        val split = pixels()
        assertEquals(Color.Red to Color.Blue, split[203, 50] to split[207, 50])
    }

    @Test
    fun itSeeksByATapAKeyAndAScreenReader() = runComposeUiTest {
        show()
        bar().performTouchInput { click(Offset(width * 0.25f, height / 2f)) }
        waitForIdle()
        assertTrue(target.callsSoFar().any { it.startsWith("seek 25s") }, "${target.callsSoFar()}")
        bar().requestFocus()
        bar().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        assertTrue(target.callsSoFar().any { it.startsWith("seek 1m") }, "${target.callsSoFar()}")
        bar().performSemanticsAction(SemanticsActions.SetProgress) { it(80f) }
        waitForIdle()
        assertTrue(target.callsSoFar().any { it.startsWith("seek 1m 20s") }, "${target.callsSoFar()}")
        assertEquals("0:50 of 1:40", bar().fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }

    @Test
    fun aChapterCutsTheShape() = runComposeUiTest {
        target.snapshot.value = song.copy(chapters = listOf(Chapter(start = 0.seconds), Chapter(index = 1, start = 26.25.seconds)))
        show()
        val pixels = pixels()
        // The chapter begins in the middle of a played bar.
        assertEquals(Color.Red, pixels[103, 50])
        assertTrue(pixels[105, 50].red < 0.5f, "${pixels[105, 50]}")
    }

    @Test
    fun withNoPlayerItShowsTheShapeAndTakesNoPress() = runComposeUiTest {
        show(withPlayer = false)
        assertEquals(Color.Blue, pixels()[5, 50])
        assertNull(bar().fetchSemanticsNode().config.getOrNull(SemanticsActions.SetProgress))
    }

    @Test
    fun levelsFoldIntoBarsByTheirLoudest() {
        assertContentEquals(floatArrayOf(0.5f, 1f), barHeights(floatArrayOf(0.2f, 0.4f, 0.8f, 0.1f), 2, true))
        assertContentEquals(floatArrayOf(0.4f, 0.4f, 0.8f, 0.8f), barHeights(floatArrayOf(0.4f, 0.8f), 4, false))
        assertContentEquals(floatArrayOf(0f, 1f), barHeights(floatArrayOf(Float.NaN, 7f), 2, false))
        assertContentEquals(FloatArray(3), barHeights(FloatArray(0), 3, true))
    }
}
