package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.analyserOutputsOf
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every built-in drawing declares each analyser output it reads (#949).
 *
 * The analyser fills only the outputs the drawings on screen declare, and an output left out reads
 * zero. So each drawing plays the same song twice, once with all three outputs and once with only
 * the ones it declares, and every picture of the two runs must be the same.
 */
class DeclaredOutputsTest {

    init { useSkiaGraphics() }

    @Test
    fun everyDrawingDrawsTheSameWithOnlyTheOutputsItDeclares() {
        val indices = VizCatalog.create().indices.toList()
        val rows = RenderHarness.inParallel(indices) { index ->
            val outputs = analyserOutputsOf(DriverProbe.drawing(index))
            val full = pictures(index, AnalyserOutputs.ALL)
            val declared = pictures(index, outputs)
            val differing = full.indices.count { !full[it].contentEquals(declared[it]) }
            Triple(DriverProbe.drawing(index).name, outputs, differing)
        }
        for ((name, outputs, differing) in rows) println("declared outputs $name: bits $outputs, $differing pictures differ")
        val wrong = rows.filter { it.third > 0 }
        assertTrue(wrong.isEmpty(), "drawings that read an output they do not declare: " +
            wrong.joinToString { "${it.first} (bits ${it.second})" })
    }

    @Test
    fun aDrawingThatDeclaresNoneOfTheThreeGetsAllThree() {
        val plain = object : io.github.yuroyami.kiteplayer.audioviz.viz.Visualization {
            override val name: String = "Plain"
            override fun androidx.compose.ui.graphics.drawscope.DrawScope.draw(
                state: io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState,
            ) = Unit
        }
        assertEquals(AnalyserOutputs.ALL, analyserOutputsOf(plain))
    }

    /** Every [EVERY]th picture of a run, as pixels. */
    private fun pictures(index: Int, outputs: Int): List<IntArray> {
        val drawing = DriverProbe.drawing(index)
        val shader = drawing is ShaderPreset
        val width = if (shader) DriverProbe.SHADER_WIDTH else DriverProbe.WIDTH
        val height = if (shader) DriverProbe.SHADER_HEIGHT else DriverProbe.HEIGHT
        val player = SongPlayer(
            SyntheticSong.drumLoop(FRAMES / 60f + 4f), bandCount = 48,
            side = SyntheticSong.drumLoopSide(FRAMES / 60f + 4f), outputs = outputs,
        )
        val kept = ArrayList<IntArray>()
        RenderHarness.forEachFrameOf(
            drawing, width, height, FRAMES, VizPalette.Prism,
            source = { player.next(1f / 60f) }, future = { player.future },
        ) { bitmap, step ->
            if (step % EVERY == EVERY - 1) kept += IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
        }
        return kept
    }

    private companion object {
        const val FRAMES = 240
        const val EVERY = 30
    }
}
