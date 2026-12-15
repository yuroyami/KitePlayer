package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.GroundKind
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The light that the flash guard allows reaches every drawing.
 *
 * The guard cannot dim a finished frame. It lowers `VizRenderState.lightScale`, and each drawing has
 * to scale its own light by it. A drawing that ignores the value keeps flashing when the guard asks
 * it to stop. Each drawing renders the same drum loop at full light and at half, and the half
 * render must be dimmer.
 */
class FlashGuardReachTest {

    init { useSkiaGraphics() }

    private fun meanLuma(index: Int, light: Float): Pair<String, Float> = meanLuma(DriverProbe.drawing(index), light)

    private fun meanLuma(drawing: io.github.yuroyami.kiteplayer.audioviz.viz.Visualization, light: Float): Pair<String, Float> {
        val (width, height) = if (drawing is ShaderPreset) {
            DriverProbe.SHADER_WIDTH to DriverProbe.SHADER_HEIGHT
        } else {
            DriverProbe.WIDTH to DriverProbe.HEIGHT
        }
        val player = RenderHarness.player(RenderHarness.Song.Lively, 8f)
        var shown = 0f
        RenderHarness.forEachFrameOf(
            drawing, width, height, FRAMES, VizPalette.Prism,
            source = { player.next(1f / 60f) },
            beforeDraw = { it.lightScale = light },
        ) { bitmap, step ->
            if (step != FRAMES - 1) return@forEachFrameOf
            val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
            var sum = 0f
            for (pixel in pixels) {
                sum += (0.2126f * ((pixel shr 16) and 255) + 0.7152f * ((pixel shr 8) and 255) +
                    0.0722f * (pixel and 255)) / 255f
            }
            shown = sum / pixels.size
        }
        return drawing.name to shown
    }

    @Test
    fun halfTheLightMakesEveryDrawingDimmer() {
        val indices = VizCatalog.create().indices.toList()
        val rows = RenderHarness.inParallel(indices) { index ->
            val (name, full) = meanLuma(index, 1f)
            val (_, half) = meanLuma(index, 0.5f)
            Triple(name, full, half)
        }
        for ((name, full, half) in rows) println("light $name: full $full, half $half, share ${if (full > 0f) half / full else 1f}")
        val stubborn = rows.filter { (_, full, half) -> full > MINIMUM && half > full * MOST_SHARE }
        assertTrue(
            stubborn.isEmpty(),
            "drawings that ignore the light the guard allows (limit $MOST_SHARE of full):\n" +
                stubborn.joinToString("\n") { (name, full, half) -> "$name: full $full, half $half" },
        )
    }

    /** The mean luma of the ground alone, drawn over the background, at one allowed light. */
    private fun groundLuma(drawing: Visualization, light: Float): Pair<String, Float>? {
        if (drawing.ground == null) return null
        val player = RenderHarness.player(RenderHarness.Song.Lively, 6f)
        var shown = 0f
        RenderHarness.forEachFrameOf(
            drawing, DriverProbe.WIDTH, DriverProbe.HEIGHT, 60, VizPalette.Prism,
            source = { player.next(1f / 60f) },
            groundAt = { it == 59 },
            onGround = { bitmap, _ ->
                val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
                var sum = 0f
                for (pixel in pixels) {
                    sum += (0.2126f * ((pixel shr 16) and 255) + 0.7152f * ((pixel shr 8) and 255) +
                        0.0722f * (pixel and 255)) / 255f
                }
                shown = sum / pixels.size
            },
            beforeDraw = { it.lightScale = light },
        ) { _, _ -> }
        return drawing.name to shown
    }

    @Test
    fun theGroundFollowsTheAllowedLightToo() {
        val indices = VizCatalog.create().indices.toList()
        // What the ground adds is what it lifts above the plain background it is drawn over.
        val background = VizPalette.Prism.background.let { 0.2126f * it.red + 0.7152f * it.green + 0.0722f * it.blue }
        val rows = RenderHarness.inParallel(indices) { index ->
            val full = groundLuma(DriverProbe.drawing(index), 1f) ?: return@inParallel null
            val half = groundLuma(DriverProbe.drawing(index), 0.5f)!!
            Triple(full.first, full.second - background, half.second - background)
        }.filterNotNull() + RenderHarness.inParallel(GroundKind.entries.toList()) { kind ->
            // The catalogue may have no ground left, so each kind is also read under a bare drawing.
            val full = groundLuma(GroundOnly(kind), 1f)!!
            val half = groundLuma(GroundOnly(kind), 0.5f)!!
            Triple(full.first, full.second - background, half.second - background)
        }
        for ((name, full, half) in rows) println("ground $name: added light at full $full, at half $half")
        val stubborn = rows.filter { (_, full, half) -> full > 0.002f && half > full * 0.75f }
        assertTrue(
            stubborn.isEmpty(),
            "grounds that ignore the light the guard allows:\n" +
                stubborn.joinToString("\n") { (name, full, half) -> "$name: full $full, half $half" },
        )
    }

    /** The 99.5th percentile luma of the last 30 frames of a loud run at one allowed light. */
    private fun brightestMarks(index: Int, light: Float): Float {
        val drawing = DriverProbe.drawing(index)
        val (width, height) = if (drawing is ShaderPreset) {
            DriverProbe.SHADER_WIDTH to DriverProbe.SHADER_HEIGHT
        } else {
            DriverProbe.WIDTH to DriverProbe.HEIGHT
        }
        val player = RenderHarness.player(RenderHarness.Song.Lively, 8f)
        var sum = 0f
        var counted = 0
        RenderHarness.forEachFrameOf(
            drawing, width, height, FRAMES, VizPalette.Prism,
            source = { player.next(1f / 60f) },
            beforeDraw = { it.lightScale = light },
        ) { bitmap, step ->
            if (step < FRAMES - 30) return@forEachFrameOf
            val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
            val lumas = FloatArray(pixels.size) {
                (0.2126f * ((pixels[it] shr 16) and 255) + 0.7152f * ((pixels[it] shr 8) and 255) + 0.0722f * (pixels[it] and 255)) / 255f
            }
            lumas.sort()
            sum += lumas[(lumas.size * 0.995f).toInt().coerceAtMost(lumas.size - 1)]
            counted++
        }
        return sum / counted
    }

    /**
     * The mean cannot see a small mark that ignores the light, such as a ring or a glint that keeps a
     * floor under the allowed share. At a quarter of the light the brightest marks of these two must
     * fall to well under half.
     */
    @Test
    fun theBrightestMarksOfThinIceAndOceanMistFollowTheAllowedLight() {
        val catalogue = VizCatalog.create()
        for (name in listOf("Thin Ice", "Ocean Mist")) {
            val index = catalogue.indexOfFirst { it.name == name }
            val full = brightestMarks(index, 1f)
            val quarter = brightestMarks(index, 0.25f)
            assertTrue(quarter <= full * 0.4f, "$name: the brightest marks are $quarter at a quarter of the light and $full at full")
        }
    }

    /**
     * A drawing that scales only its ground by the allowed light, a fifth of its picture, and keeps
     * the rest at full strength, is caught (#780). It dims to about 0.9 of full at half the light,
     * which the old limit of 0.92 let through.
     */
    @Test
    fun aDrawingThatDimsOnlyItsGroundIsCaught() {
        val groundOnly = object : io.github.yuroyami.kiteplayer.audioviz.viz.Visualization {
            override val name: String = "ground only"
            override val transitions: List<io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition> get() = emptyList()
            override fun androidx.compose.ui.graphics.drawscope.DrawScope.draw(state: io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState) {
                val ground = size.height * 0.2f
                drawRect(androidx.compose.ui.graphics.Color.White.copy(alpha = state.lightScale.coerceIn(0f, 1f)), size = size.copy(height = ground))
                drawRect(
                    androidx.compose.ui.graphics.Color.White,
                    topLeft = androidx.compose.ui.geometry.Offset(0f, ground),
                    size = size.copy(height = size.height - ground),
                )
            }
        }
        val (_, full) = meanLuma(groundOnly, 1f)
        val (_, half) = meanLuma(groundOnly, 0.5f)
        assertTrue(half > full * MOST_SHARE, "the fixture dims more than its ground: full $full, half $half")
    }

    private companion object {
        /** Long enough for every trail and spring to settle. */
        const val FRAMES = 150

        /** A picture darker than this has no light to lose. */
        const val MINIMUM = 0.01f

        /**
         * Half the light must leave clearly less than the full picture. A drawing whose light is
         * its energy's light times the allowed share falls to about half; every drawing in the
         * catalogue is at 0.76 or under. At 0.92, the old limit, a drawing that scaled only a fifth
         * of its picture passed (#780). *Judgement.*
         */
        const val MOST_SHARE = 0.8f
    }
}

/** A drawing that is only a ground of one [kind], so the ground's own light can be read. */
private class GroundOnly(kind: GroundKind) : Layered("Ground ${kind.name}", VizEnergy.Mid, Kit(seed = 7L, groundKind = kind)) {
    override fun advance(state: VizRenderState) {}
    override fun DrawScope.drawEcho(state: VizRenderState) {}
}
