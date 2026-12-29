@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.view.readableMarks

/**
 * A seek bar that shows the shape of the sound (#1723): a bar for each short part, high where it is loud, with the played
 * part in [KitePlayerControlsStyle.accentColor]. It moves with a tap, a drag, the arrow keys and a screen reader, as the bar
 * of [KitePlayerControls] does, and shows where chapters begin and the markers that ask for a dot.
 *
 * [levels] go from silence at 0 to full scale at 1, evenly spread over the item. `Waveforms` of `kiteplayer-ffmpeg` computes them:
 *
 * ```kotlin
 * val levels by produceState(FloatArray(0), item) {
 *     Waveforms.filling(item, buckets = 200).collect { value = it.peaks }
 * }
 * KitePlayerWaveformBar(player, levels, Modifier.fillMaxWidth().height(56.dp))
 * ```
 *
 * The bar shows at once, with low bars where [levels] has nothing yet. Pass a new array for each change, because a change
 * inside one is not seen.
 *
 * [bars] is how many bars it draws, for example 40 round ones for a voice message, and null fills the width with thin ones.
 * [fitsLoudest] makes the loudest bar as high as the space, so a quiet recording can be read too. Without it the
 * heights compare from one item to the next.
 *
 * While [player] is null, or its item has no length, the bar shows [levels] and takes no presses. That is the bar of a
 * message that does not play.
 */
@Composable
public fun KitePlayerWaveformBar(
    player: KitePlayer?,
    levels: FloatArray,
    modifier: Modifier = Modifier,
    bars: Int? = null,
    fitsLoudest: Boolean = true,
    style: KitePlayerControlsStyle = DefaultControlsStyle,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
) {
    WaveformBar(if (player == null) null else rememberControlsSource(player), levels, modifier, bars, fitsLoudest, style, labels)
}

@Composable
internal fun WaveformBar(
    source: ControlsSource?,
    levels: FloatArray,
    modifier: Modifier = Modifier,
    bars: Int? = null,
    fitsLoudest: Boolean = true,
    style: KitePlayerControlsStyle = DefaultControlsStyle,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
) {
    require(bars == null || bars > 0) { "a waveform needs at least one bar, was $bars" }
    val sized = modifier.fillMaxWidth().defaultMinSize(minHeight = SeekBarHeight)
    val cache = remember(levels, fitsLoudest) { WaveformBars(levels, fitsLoudest) }
    val state = if (source == null) null else rememberSeekBarState(source)
    if (state?.span == null) {
        Canvas(sized.semantics { contentDescription = labels.seekBar }) { drawBars(cache.of(barCount(bars)), 0f, size.width, style.trackColor) }
        return
    }
    val fraction = state.fraction
    val buffered = state.buffered
    val chapters = state.chapterMarks
    val dots = state.markerDots
    SeekableBar(state, used = {}, labels, sized, inset = 0.dp) { focused ->
        val heights = cache.of(barCount(bars))
        val played = fraction * size.width
        drawBars(heights, played, size.width, style.trackColor)
        buffered.forEach { drawBars(heights, maxOf(played, it.start * size.width), it.endInclusive * size.width, style.bufferedColor) }
        drawBars(heights, 0f, played, style.accentColor)
        for (mark in readableMarks(chapters, 12.dp.toPx() / size.width)) {
            drawRect(BarGap, Offset(mark * size.width - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
        }
        dots.forEach { drawCircle(BarDot, 3.dp.toPx(), Offset(it * size.width, 3.dp.toPx())) }
        if (focused) drawFocusRing(style, 3.dp.toPx(), size.height - 6.dp.toPx())
    }
}

/** How many bars fit, 3 dp wide with 2 dp between, or as many as [asked]. */
private fun DrawScope.barCount(asked: Int?): Int = asked ?: (size.width / 5.dp.toPx()).toInt().coerceIn(1, 2_000)

/** Draws the part of the bars between [from] and [to], in pixels, so a bar can be half played. */
private fun DrawScope.drawBars(heights: FloatArray, from: Float, to: Float, color: Color) {
    if (to <= from) return
    val place = size.width / heights.size
    val wide = (place * 0.6f).coerceAtMost(6.dp.toPx())
    val first = (from / place).toInt().coerceIn(0, heights.size - 1)
    val last = (to / place).toInt().coerceIn(0, heights.size - 1)
    clipRect(left = from, right = to) {
        for (bar in first..last) {
            val high = (heights[bar] * size.height).coerceIn(wide.coerceAtMost(size.height), size.height)
            drawRoundRect(color, Offset(bar * place + (place - wide) / 2, (size.height - high) / 2), Size(wide, high), CornerRadius(wide / 2))
        }
    }
}

/** The heights of the bars, kept until their number changes, because the bar is drawn at every tick of the position. */
private class WaveformBars(private val levels: FloatArray, private val fitsLoudest: Boolean) {
    private var made = FloatArray(0)

    fun of(count: Int): FloatArray {
        if (made.size != count) made = barHeights(levels, count, fitsLoudest)
        return made
    }
}

/**
 * [levels] as the heights of [count] bars, from 0 to 1. Each bar is as high as the loudest level it stands for, and one with
 * no level of its own takes the one at its place. Nothing louder than a twentieth of full scale leaves the bars low, so
 * the noise of a silent file does not fill them.
 */
internal fun barHeights(levels: FloatArray, count: Int, fitsLoudest: Boolean): FloatArray {
    if (levels.isEmpty()) return FloatArray(count)
    val heights = FloatArray(count) { bar ->
        val from = (bar.toLong() * levels.size / count).toInt()
        val until = ((bar + 1L) * levels.size / count).toInt().coerceAtLeast(from + 1)
        var most = 0f
        // A level that is no number counts as silence.
        for (i in from until until) if (levels[i] > most) most = levels[i]
        most.coerceAtMost(1f)
    }
    val loudest = if (fitsLoudest) heights.max().coerceAtLeast(QUIETEST_FULL) else 1f
    for (i in heights.indices) heights[i] = heights[i] / loudest
    return heights
}

private const val QUIETEST_FULL = 0.05f
