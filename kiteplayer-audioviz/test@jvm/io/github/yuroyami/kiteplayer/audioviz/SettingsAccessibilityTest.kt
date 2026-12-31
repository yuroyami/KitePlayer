package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.audioviz.viz.hasTrail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a screen reader and a keyboard meet in the settings panel (#959). The palette swatches were
 * unnamed clickable pictures with no selected state, and a slider took no focus, so the keyboard and
 * a television remote skipped it, on a touch target 22 dp high.
 */
class SettingsAccessibilityTest {
    init { useSkiaGraphics() }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return out
    }

    @Test
    fun eachSwatchIsANamedChoiceAndEachSliderTakesFocus() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        // Not every drawing has a slider. This one has its Decay.
        state.drawing = state.catalogue.first { it.name == "Entropy" }
        val palettes = VizPalette.entries.take(3)
        state.palette = palettes[1]
        val scene = ImageComposeScene(480, 6000, Density(1f), content = { AudioVizSettings(state, palettes = palettes) })
        try {
            scene.render(0L).close()
            val all = nodes(scene)
            for (palette in palettes) {
                val swatch = all.firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(palette.name) == true &&
                        node.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton
                }
                assertTrue(swatch != null, "no named radio button for the palette ${palette.name}")
                assertEquals(palette == state.palette, swatch.config.getOrNull(SemanticsProperties.Selected), "${palette.name} says the wrong selected state")
            }
            val sliders = all.filter { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null }
            assertTrue(sliders.isNotEmpty(), "the panel shows no slider")
            for (slider in sliders) {
                assertTrue(slider.config.getOrNull(SemanticsProperties.Focused) != null, "a slider takes no focus")
                assertTrue(slider.boundsInRoot.height >= 48f, "a slider's touch target is ${slider.boundsInRoot.height} dp high")
            }
        } finally {
            scene.close()
        }
    }

    private fun labels(state: AudioVizState, labels: AudioVizPanelLabels = AudioVizPanelLabels()): Set<String> =
        labels(state) { AudioVizSettings(state, labels = labels) }

    private fun labels(state: AudioVizState, content: @Composable () -> Unit): Set<String> {
        val scene = ImageComposeScene(480, 6000, Density(1f), content = content)
        try {
            scene.render(0L).close()
            return nodes(scene).flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }.toSet()
        } finally {
            scene.close()
        }
    }

    /** A control that changes nothing on screen is not shown (#1181). */
    @Test
    fun thePanelShowsOnlyWhatTheDrawingUses() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        val finishing = mapOf<String, (PostSpec) -> Boolean>(
            "Glow round bright parts" to { it.bloom > 0f },
            "Colour fringes at the edges" to { it.aberration > 0f },
            "Darker corners" to { it.vignette > 0f },
            "Film grain" to { it.grain > 0f },
            "Tear when a drop lands" to { it.glitch },
            "Old screen lines" to { it.scanlines > 0f },
        )
        val shown = HashSet<String>()
        for (drawing in state.catalogue) {
            state.drawing = drawing
            val labels = labels(state)
            for ((label, uses) in finishing) {
                assertEquals(uses(drawing.post), label in labels, "${drawing.name}: $label")
                if (label in labels) shown += label
            }
            assertEquals(drawing.hasTrail, "Trail resolution" in labels, "${drawing.name}: the trail's resolution")
            assertTrue("Reduced motion" in labels, "${drawing.name}: no switch for reduced motion")
        }
        assertEquals(setOf("Glow round bright parts", "Darker corners"), shown)

        state.drawing = Finished()
        val all = labels(state)
        assertTrue(all.containsAll(finishing.keys), "a drawing that uses every part gets ${all.intersect(finishing.keys)}")
        assertTrue("Trail resolution" in all && "Simplify the drawing while frames run slow" in all)
        state.reducedMotion = true
        assertTrue("Tear when a drop lands" !in labels(state), "reduced motion takes the tear out by itself")
    }

    /** A finger gets 48 dp of every control, whatever is drawn inside it (#1322). */
    @Test
    fun everyControlIsLargeEnoughForAFinger() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        val roles = HashSet<Role>()
        for (drawing in state.catalogue) {
            state.drawing = drawing
            state.switches = PostSwitches(bloom = false)
            val scene = ImageComposeScene(480, 6000, Density(1f), content = { AudioVizSettings(state) })
            try {
                scene.render(0L).close()
                for (node in nodes(scene)) {
                    val role = node.config.getOrNull(SemanticsProperties.Role) ?: continue
                    roles += role
                    assertTrue(node.size.height >= 48 && node.size.width >= 48, "${drawing.name}: a $role is ${node.size} on a screen of 1 px per dp")
                }
            } finally {
                scene.close()
            }
        }
        assertTrue(roles.containsAll(setOf(Role.Button, Role.Checkbox, Role.RadioButton)), "only $roles were measured")
    }

    /** An application in another language leaves no English word on either panel (#1318). */
    @Test
    fun aTranslationReachesEveryWord() {
        fun no(text: String) = text.map { if (it.isLetter()) 'x' else it }.joinToString("")
        val labels = AudioVizPanelLabels(
            tune = { "xx $it" }, nothingToTune = "xx", reset = "xx", recipe = "xx", recipeChanges = { "xx $it" },
            mutateNow = "xx", palette = "xx", finishing = "xx", glow = "xx", fringes = "xx", corners = "xx", grain = "xx",
            tear = "xx", screenLines = "xx", allBackOn = "xx", detail = "xx", trailResolution = "xx",
            trailShare = { "xx $it" }, simplify = "xx", timing = { "xx" }, motion = "xx", reducedMotion = "xx",
            director = "xx", directed = "xx", musicDecides = "xx", back = "xx", next = "xx",
            option = { group, number, count -> "$group $number/$count" }, browse = "xx", searchHint = "xx",
            browseNote = { "xx $it" }, nameOf = ::no,
        )
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.switches = PostSwitches(bloom = false)
        val drawings = state.catalogue + Finished()
        for (drawing in drawings) {
            state.drawing = drawing
            for (label in labels(state, labels)) {
                assertTrue(label.none { it.isLetter() && it != 'x' }, "${drawing.name}: \"$label\" is not translated")
            }
        }
        state.director.preferred = VizTransition.Crossfade
        assertTrue("Crossfade" !in labels(state, labels))
        for (label in labels(state) { AudioVizBrowser(state, labels = labels) }) {
            assertTrue(label.none { it.isLetter() && it != 'x' }, "browser: \"$label\" is not translated")
        }
    }

    private class Finished : Visualization {
        override val name: String get() = "finished"
        override val transitions: List<VizTransition> get() = emptyList()
        override val trail: Float get() = 0.9f
        override val post: PostSpec get() = PostSpec.Retro
        override fun DrawScope.draw(state: VizRenderState) = Unit
    }
}
