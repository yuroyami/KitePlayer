@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.view.PanelReading
import io.github.yuroyami.kiteplayer.view.PlayerControlsRow
import io.github.yuroyami.kiteplayer.view.PlayerControlsRowKind
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/**
 * A menu that stays open while its values change: the sound (#1744) or the subtitles (#1626). [onStep] gets the row and
 * where to go from its place at that moment, so two quick presses are two steps.
 */
@Composable
internal fun SettingsPanel(
    title: String,
    rows: List<PlayerControlsRow>,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    focusFirst: Boolean,
    onPress: (String) -> Unit,
    onStep: (String, (PlayerControlsRow) -> Int) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val first = remember { FocusRequester() }
    val text = TextStyle(color = style.contentColor, fontSize = style.textSize)
    val quiet = text.copy(color = style.contentColor.copy(alpha = 0.7f))
    val firstKey = rows.firstOrNull { it.kind.ordinal <= PlayerControlsRowKind.Button.ordinal }?.key
    Column(
        modifier
            .width(320.dp)
            .clip(MenuShape)
            .background(style.menuColor)
            .onKeyEvent { event ->
                val closes = event.type == KeyEventType.KeyDown && (event.key == Key.Escape || event.key == Key.Back)
                if (closes) onClose()
                closes
            },
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(title, Modifier.weight(1f).semantics { heading() }, style = quiet)
            PanelLine(style, Modifier.clickable(role = Role.Button, onClick = onClose)) { BasicText(labels.close, style = text) }
        }
        rows.firstOrNull { it.kind == PlayerControlsRowKind.Example }?.let { ExampleLine(it, style) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
            for (row in rows) key(row.key) {
                val focus = if (row.key == firstKey) Modifier.focusRequester(first) else Modifier
                when (row.kind) {
                    PlayerControlsRowKind.Example -> Unit
                    PlayerControlsRowKind.Text, PlayerControlsRowKind.Graph -> ReadingLine(row, style, text, quiet)
                    PlayerControlsRowKind.Heading ->
                        BasicText(row.label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, style = quiet)
                    PlayerControlsRowKind.Slider -> SliderLine(row, style, text, quiet, focus, onStep)
                    else -> {
                        val interaction = remember { MutableInteractionSource() }
                        val focused by interaction.collectIsFocusedAsState()
                        val press = when (row.kind) {
                            PlayerControlsRowKind.Switch -> Modifier.toggleable(row.isOn, interaction, LocalIndication.current, role = Role.Switch) { onPress(row.key) }
                            PlayerControlsRowKind.Choice -> Modifier.selectable(row.isOn, interaction, LocalIndication.current, role = Role.RadioButton) { onPress(row.key) }
                            else -> Modifier.clickable(interaction, LocalIndication.current, role = Role.Button) { onPress(row.key) }
                        }
                        PanelLine(style, focus.fillMaxWidth().border(2.dp, if (focused) style.focusColor else Color.Transparent).then(press)) {
                            Canvas(Modifier.size(16.dp)) {
                                if (!row.isOn) return@Canvas
                                val w = size.width
                                drawLine(style.accentColor, Offset(w * 0.15f, w * 0.55f), Offset(w * 0.4f, w * 0.8f), 2.dp.toPx(), StrokeCap.Round)
                                drawLine(style.accentColor, Offset(w * 0.4f, w * 0.8f), Offset(w * 0.85f, w * 0.25f), 2.dp.toPx(), StrokeCap.Round)
                            }
                            BasicText(row.label, Modifier.padding(start = 12.dp), style = text)
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(focusFirst) {
        if (focusFirst && firstKey != null) first.requestFocus()
    }
}

/** The statistics of [source], read once a second for as long as this is composed. */
@Composable
internal fun rememberReading(source: ControlsSource, size: () -> IntSize?): PanelReading {
    fun view() = size()?.let { VideoSize(it.width, it.height) }
    var reading by remember(source) { mutableStateOf(PanelReading.first(source.stats(), source.progress, view(), copies = true)) }
    LaunchedEffect(source) {
        while (true) {
            delay(1.seconds)
            reading = reading.next(source.stats(), source.progress, view())
        }
    }
    return reading
}

/** Puts text into the clipboard of the platform. */
@Suppress("DEPRECATION")
@Composable
internal fun rememberTextCopy(): (String) -> Unit {
    // The clipboard that replaces it takes an entry that each platform makes in its own way.
    val clipboard = LocalClipboardManager.current
    return { clipboard.setText(AnnotatedString(it)) }
}

/** A name and a value, and for a graph the last minute under them. The focus stops at a graph, so the keys can scroll to it. */
@Composable
private fun ReadingLine(row: PlayerControlsRow, style: KitePlayerControlsStyle, text: TextStyle, quiet: TextStyle) {
    val graph = row.kind == PlayerControlsRowKind.Graph
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (graph) Modifier.focusable(interactionSource = interaction) else Modifier)
            .border(2.dp, if (focused) style.focusColor else Color.Transparent)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row {
            BasicText(row.label, Modifier.padding(end = 12.dp), style = quiet)
            BasicText(row.value, Modifier.weight(1f), style = text.copy(textAlign = TextAlign.End))
        }
        if (graph) {
            Canvas(Modifier.fillMaxWidth().height(48.dp).padding(vertical = 4.dp)) {
                drawLine(style.trackColor, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
                // Now is at the right edge, a minute ago at the left.
                val step = size.width / 60
                val from = 60 - (row.points.size - 1)
                for (index in 1 until row.points.size) {
                    fun at(point: Int) = Offset((from + point) * step, size.height * (1 - row.points[point]))
                    drawLine(style.accentColor, at(index - 1), at(index), 2.dp.toPx(), StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun PanelLine(style: KitePlayerControlsStyle, modifier: Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.heightIn(min = style.buttonSize).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

/** A line of text as large as the subtitles are now, over the box they have. It does not scroll away. */
@Composable
private fun ExampleLine(row: PlayerControlsRow, style: KitePlayerControlsStyle) {
    Box(Modifier.fillMaxWidth().height(72.dp).background(Color(0xFF5F6368)).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        BasicText(
            row.label,
            Modifier.background(Color(row.backgroundColor)).padding(horizontal = 4.dp),
            style = TextStyle(color = Color.White, fontSize = style.textSize * row.textScale, textAlign = TextAlign.Center),
            maxLines = 1,
        )
    }
}

/** The name and the value of a slider over the slider itself, between a button for one step less and one for one more. */
@Composable
private fun SliderLine(
    row: PlayerControlsRow,
    style: KitePlayerControlsStyle,
    text: TextStyle,
    quiet: TextStyle,
    focus: Modifier,
    onStep: (String, (PlayerControlsRow) -> Int) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val now by rememberUpdatedState(row)
    val step by rememberUpdatedState(onStep)
    fun move(by: Int) = step(now.key) { it.step + by }
    fun moveTo(fraction: Float) = step(now.key) { (fraction * it.lastStep).roundToInt() }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp).clearAndSetSemantics {}) {
        BasicText(row.label, Modifier.weight(1f), style = text)
        BasicText(row.value, style = quiet)
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StepMark(more = false, style, row.step > 0) { move(-1) }
            Canvas(
                focus
                    .weight(1f)
                    .height(style.buttonSize)
                    .semantics {
                        contentDescription = row.label
                        stateDescription = row.value
                        progressBarRangeInfo = ProgressBarRangeInfo(row.step.toFloat(), 0f..row.lastStep.toFloat(), steps = (row.lastStep - 1).coerceAtLeast(0))
                        setProgress { wanted ->
                            if (!wanted.isFinite()) return@setProgress false
                            step(now.key) { wanted.roundToInt() }
                            true
                        }
                    }
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (event.key) {
                            Key.DirectionLeft -> move(-1)
                            Key.DirectionRight -> move(1)
                            else -> return@onKeyEvent false
                        }
                        true
                    }
                    .focusable(interactionSource = interaction)
                    .pointerInput(row.key) {
                        val radius = ThumbRadius.toPx()
                        detectTapGestures { moveTo(((it.x - radius) / (size.width - 2 * radius)).coerceIn(0f, 1f)) }
                    }
                    // Only a sideways finger moves it, so one that scrolls the panel changes nothing.
                    .pointerInput(row.key) {
                        val radius = ThumbRadius.toPx()
                        detectHorizontalDragGestures { change, _ ->
                            change.consume()
                            moveTo(((change.position.x - radius) / (size.width - 2 * radius)).coerceIn(0f, 1f))
                        }
                    },
            ) {
                val radius = ThumbRadius.toPx()
                val y = size.height / 2
                val thickness = style.seekBarThickness.toPx()
                val at = Offset(radius + (size.width - 2 * radius) * row.step / row.lastStep.coerceAtLeast(1), y)
                if (focused) drawCircle(style.focusColor, radius + 3.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                drawLine(style.trackColor, Offset(radius, y), Offset(size.width - radius, y), thickness, StrokeCap.Round)
                drawLine(style.accentColor, Offset(radius, y), at, thickness, StrokeCap.Round)
                drawCircle(style.accentColor, radius * 0.75f, at)
            }
            StepMark(more = true, style, row.step < row.lastStep) { move(1) }
        }
    }
}

/** A minus or a plus for a finger. The keys and a screen reader move the slider itself. */
@Composable
private fun StepMark(more: Boolean, style: KitePlayerControlsStyle, enabled: Boolean, onPress: () -> Unit) {
    val press by rememberUpdatedState(onPress)
    Canvas(Modifier.size(style.buttonSize).clearAndSetSemantics {}.pointerInput(Unit) { detectTapGestures { press() } }) {
        val color = if (enabled) style.contentColor else style.disabledColor
        val half = 6.dp.toPx()
        drawLine(color, center - Offset(half, 0f), center + Offset(half, 0f), 2.dp.toPx(), StrokeCap.Round)
        if (more) drawLine(color, center - Offset(0f, half), center + Offset(0f, half), 2.dp.toPx(), StrokeCap.Round)
    }
}
