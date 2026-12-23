package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.Canvas
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderStats
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizQualityStep
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.audioviz.viz.hasTrail
import io.github.yuroyami.kiteplayer.audioviz.viz.simplifies
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.ChoiceGene
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gene
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.NumberGene
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * The settings for [state]: the drawing's own settings and its recipe, the palette, the finishing
 * pass, the render detail with a frame-time bar, reduced motion, and the director. A part of the
 * finishing pass or of the detail shows only while a drawing on screen uses it. Every control writes straight
 * into what the drawing reads on its next frame, so a change shows at once.
 *
 * [palettes] are the swatches offered: the built-in ones and [VizPalette.Artist] by default. Add one
 * made with `VizPalette.fromImage` to offer the album's colours. [labels] are the words, for an
 * application in another language.
 */
@Composable
public fun AudioVizSettings(
    state: AudioVizState,
    modifier: Modifier = Modifier,
    palettes: List<VizPalette> = DEFAULT_PALETTES,
    labels: AudioVizPanelLabels = DefaultPanelLabels,
) {
    // The drawing, its genes and the stats change without telling Compose, so the panel reads them
    // again twice a second.
    val tick by produceState(0) {
        while (true) {
            delay(500)
            value++
        }
    }
    val drawing = remember(tick, state.drawing, state.directed) { state.showing }

    Column(
        modifier
            .width(300.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xCC0B0E14))
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Heading(labels.tune(labels.nameOf(drawing.name)))
        Params(drawing.params, tick, labels)

        drawing.genes?.let { genes ->
            Heading(labels.recipe)
            Note(labels.recipeChanges(genes.changes))
            for (gene in genes.all) GeneControl(gene, tick, labels)
            PanelButton(labels.mutateNow) { state.mutate() }
        }

        Heading(labels.palette)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (palette in palettes) {
                Swatch(labels.nameOf(palette.name), paletteFor(palette, drawing), chosen = palette === state.palette) { state.palette = palette }
            }
        }
        Note(labels.nameOf(state.palette.name))

        // The drawing on screen, and the one on its way in.
        val shown = listOfNotNull(drawing, state.director.incoming.takeIf { state.directed })
        Finishing(state, shown.map { it.post.calmed(state.reducedMotion) }, labels)

        Heading(labels.detail)
        Detail(state, tick, shown, labels)

        Heading(labels.motion)
        Toggle(labels.reducedMotion, state.reducedMotion) { state.reducedMotion = it }

        Heading(labels.director)
        Toggle(labels.directed, state.directed) { state.directed = it }
        Transition(state, labels)
    }
}

/** The drawing's own settings, with a button that puts them back. */
@Composable
private fun Params(params: List<VizParam>, tick: Int, labels: AudioVizPanelLabels) {
    if (params.isEmpty()) {
        Note(labels.nothingToTune)
        return
    }
    var resets by remember(params) { mutableIntStateOf(0) }
    for (param in params) {
        if (!param.shownWhen()) continue
        val name = labels.nameOf(param.name)
        var value by remember(param) { mutableFloatStateOf(param.value) }
        LaunchedEffect(param, tick, resets) { value = param.value }
        if (param.toggle) {
            Toggle(name, value >= 0.5f) {
                param.value = if (it) 1f else 0f
                value = param.value
            }
        } else {
            val label = param.choices.getOrNull((value - param.min).roundToInt())?.let(labels.nameOf)
                ?: if (param.step >= 1f) value.roundToInt().toString() else value.hundredths()
            Note("$name  $label")
            Slider(name, value, param.min..param.max) {
                param.value = it
                value = param.value
            }
        }
    }
    PanelButton(labels.reset) {
        params.forEach { it.reset() }
        resets++
    }
}

/** One gene of the recipe: a slider for a number, a tick box for a switch, chips for a choice. */
@Composable
private fun GeneControl(gene: Gene, tick: Int, labels: AudioVizPanelLabels) {
    val name = labels.nameOf(gene.name)
    when (gene) {
        is NumberGene -> {
            var value by remember(gene) { mutableFloatStateOf(gene.target) }
            // Follows the song's own changes; while a finger drags, the two are the same number.
            LaunchedEffect(gene, tick) { value = gene.target }
            Note("$name  ${value.hundredths()}")
            Slider(name, value, gene.min..gene.max) {
                value = it
                gene.target = it
            }
        }
        is ChoiceGene if gene.options == 2 -> Toggle(name, gene.value == 1) { gene.choose(if (it) 1 else 0) }
        is ChoiceGene -> {
            Note(name)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (option in 0 until gene.options) {
                    Chip("${option + 1}", labels.option(name, option + 1, gene.options), chosen = gene.value == option) { gene.choose(option) }
                }
            }
        }
    }
}

/** The parts of the finishing pass that one of [passes] uses. The others would change nothing on screen (#1181). */
@Composable
private fun Finishing(state: AudioVizState, passes: List<PostSpec>, labels: AudioVizPanelLabels) {
    if (passes.all { it.isOff }) return
    val switches = state.switches
    Heading(labels.finishing)
    if (passes.any { it.bloom > 0f }) {
        Toggle(labels.glow, switches.bloom) { state.switches = switches.copy(bloom = it) }
    }
    if (passes.any { it.aberration > 0f }) {
        Toggle(labels.fringes, switches.aberration) { state.switches = switches.copy(aberration = it) }
    }
    if (passes.any { it.vignette > 0f }) {
        Toggle(labels.corners, switches.vignette) { state.switches = switches.copy(vignette = it) }
    }
    if (passes.any { it.grain > 0f }) Toggle(labels.grain, switches.grain) { state.switches = switches.copy(grain = it) }
    if (passes.any { it.glitch }) {
        Toggle(labels.tear, switches.glitch) { state.switches = switches.copy(glitch = it) }
    }
    if (passes.any { it.scanlines > 0f }) {
        Toggle(labels.screenLines, switches.scanlines) { state.switches = switches.copy(scanlines = it) }
    }
    if (switches != PostSwitches.All) PanelButton(labels.allBackOn) { state.switches = PostSwitches.All }
}

/** What a frame may cost and where its time goes, with only the controls that act on one of [shown]. */
@Composable
private fun Detail(state: AudioVizState, tick: Int, shown: List<Visualization>, labels: AudioVizPanelLabels) {
    var scale by remember(state) { mutableFloatStateOf(state.quality.scale) }
    var dynamic by remember(state) { mutableStateOf(state.quality.dynamic) }
    if (shown.any { it.hasTrail }) {
        Note(labels.trailShare((scale * 100).roundToInt()))
        Slider(labels.trailResolution, scale, 0.25f..1f) {
            scale = it
            state.quality.scale = it
        }
    }
    if (shown.any { it.simplifies }) {
        Toggle(labels.simplify, dynamic) {
            dynamic = it
            state.quality.dynamic = it
        }
    }
    // A new bar each tick: the stats change without telling Compose, so nothing else would redraw it.
    key(tick) { FrameBar(state.stats, state.refreshMillis) }
    Note(labels.timing(state.stats))
}

/** How the director changes drawings: one way every time, or whichever way the music asks for. */
@Composable
private fun Transition(state: AudioVizState, labels: AudioVizPanelLabels) {
    var preferred by remember(state) { mutableStateOf(state.director.preferred) }
    // Reduced motion allows no flash, and the strobe alternates the whole screen. The director
    // ignores a strobe then, so the panel shows that nothing is chosen rather than the strobe.
    val shown = preferred?.takeUnless { state.reducedMotion && it == VizTransition.StrobeCut }
    fun step(by: Int) {
        val all = listOf<VizTransition?>(null) +
            VizTransition.entries.filter { !state.reducedMotion || it != VizTransition.StrobeCut }
        preferred = all[(all.indexOf(shown) + by + all.size) % all.size]
        state.director.preferred = preferred
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PanelButton(labels.back) { step(-1) }
        Note(shown?.let { labels.nameOf(it.name) } ?: labels.musicDecides)
        PanelButton(labels.next) { step(1) }
    }
}

/**
 * One frame of a display that refreshes every [refreshMillis] as a bar, with the time spent on the
 * ground, the drawing, the front, the echo and the finishing pass laid along it. Anything past the
 * end is a dropped frame.
 */
@Composable
private fun FrameBar(stats: RenderStats, refreshMillis: Float) {
    Canvas(Modifier.size(260.dp, 10.dp).clip(RoundedCornerShape(5.dp))) {
        drawRect(Color(0xFF1B2029))
        val perMilli = size.width / refreshMillis
        var from = 0f
        val parts = listOf(
            stats.ground to GROUND,
            stats.scene to SCENE,
            stats.front to FRONT,
            stats.warp to ECHO,
            stats.post to FINISH,
        )
        for ((millis, colour) in parts) {
            val wide = (millis * perMilli).coerceAtMost(size.width - from)
            drawRect(colour, topLeft = Offset(from, 0f), size = Size(wide, size.height))
            from += wide
        }
    }
}

internal fun timing(stats: RenderStats): String =
    "Ground ${stats.ground.hundredths()}, drawing ${stats.scene.hundredths()}, front ${stats.front.hundredths()}, " +
        "echo ${stats.warp.hundredths()}, finishing ${stats.post.hundredths()} ms. " +
        "Frame ${stats.frame.hundredths()} of ${stats.budget.hundredths()} ms, ${quality(stats)}"

/** What the governor gave up for the numbers beside it (#682), in words. */
private fun quality(stats: RenderStats): String {
    val steps = stats.givenUp
    if (steps.isEmpty()) return "full quality"
    return "given up: " + steps.joinToString(", ") {
        when (it) {
            VizQualityStep.Glow -> "glow"
            VizQualityStep.EchoResolution -> "echo at ${(stats.scale * 100f).toInt()} percent"
            VizQualityStep.BoundedPool -> "half the spawned things"
            VizQualityStep.OutgoingSceneRate -> "outgoing drawing at half rate"
        }
    }
}

/** The swatches the panel offers when the caller names none: the twelve built-in palettes, then Artist. */
private val DEFAULT_PALETTES: List<VizPalette> = VizPalette.entries + VizPalette.Artist

/**
 * A small strip painted with the ramp of [shows], outlined when it is [chosen]. For Artist, [shows]
 * is the look of the drawing on screen.
 */
@Composable
private fun Swatch(name: String, shows: VizPalette, chosen: Boolean, onPick: () -> Unit) {
    Box(
        Modifier
            .size(TouchSize)
            // A named choice of one, as the panel's chips are, so a screen reader says which
            // palette each swatch is and which one is in use (#959).
            .selectable(selected = chosen, role = Role.RadioButton, onClick = onPick)
            .semantics { contentDescription = name },
        Alignment.Center,
    ) {
        Canvas(
            Modifier
                .size(44.dp, 22.dp)
                .clip(RoundedCornerShape(4.dp))
                .border(if (chosen) 2.dp else 0.dp, PanelColors.Bright, RoundedCornerShape(4.dp)),
        ) {
            drawRect(Brush.horizontalGradient(List(8) { shows.ramp(it / 7f) }))
        }
    }
}

private fun Float.hundredths(): String = ((this * 100).roundToInt() / 100.0).toString()

private val GROUND = Color(0xFF4CD28A)
private val SCENE = Color(0xFF4C9AFF)
private val FRONT = Color(0xFF4DD8E8)
private val ECHO = Color(0xFFB44DE8)
private val FINISH = Color(0xFFFFB84D)
