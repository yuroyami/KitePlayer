package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Fracture
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** The colours of a drawing follow a change of palette, and never flash saturated red on the way. */
class PaletteChangeTest {

    init { useSkiaGraphics() }

    /**
     * The first step of a change and the last one show what the steady palettes show. A drawing that
     * asks whether the palette is its own look cuts at one of them (#1463).
     */
    @Test
    fun aChangeOfPaletteFadesInEveryDrawing() {
        val names = VizCatalog.create().filter { artistLookOf(it) != null }.map { it.name }
        assertTrue(names.size >= 16, "only ${names.size} drawings have a look")
        val wrong = RenderHarness.inParallel(names) { name ->
            val look = artistLookOf(drawing(name))!!.palette
            val pairs = listOf(look to VizPalette.Sodium, VizPalette.Sodium to look, look to VizPalette.Prism)
            pairs.flatMap { (from, to) ->
                listOf(
                    "leaves ${from.name} for ${to.name}" to change(name, from, from.mixedWith(to, 0.002f)),
                    "reaches ${to.name} from ${from.name}" to change(name, to, from.mixedWith(to, 0.998f)),
                )
            }.filter { !(it.second < 0.004f) }.map { "$name ${it.first} with a step of ${it.second}" }
        }.flatten()
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** A loud hit after a quiet part takes Fracture through red in Prism and in its own colours, whatever the key (#1457). */
    @Test
    fun noLoudnessTurnsFractureSaturatedRed() {
        val wrong = ArrayList<String>()
        for (palette in listOf(VizPalette.Prism, VizPalette.Prism.turned(20f), VizPalette.Prism.turned(-20f), Fracture.LOOK.palette)) {
            for (level in 32..64 step 2) {
                val bands = FloatArray(BAND_COUNT) { level / 100f }
                val frame = SpectrumFrame(0L, bands, bands, FloatArray(256), level / 100f, 0.5f, 0.5f, 0.5f, 0f, 0f)
                var most = 0f
                RenderHarness.forEachFrameOf(Fracture(), 64, 36, 30, palette, source = { frame.copyAt(it) }) { bitmap, step ->
                    if (step == 29) for (pixel in pixels(bitmap)) {
                        val colour = Color(pixel)
                        if (colour.red > 0.25f) most = maxOf(most, redShare(colour))
                    }
                }
                if (most >= 0.8f) wrong += "${palette.name} at $level percent holds $most red"
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    private fun SpectrumFrame.copyAt(step: Int) =
        SpectrumFrame(step * 1_000_000L / 60, bands, peaks, scope, level, bass, mid, treble, beat, pulse)

    private fun drawing(name: String) = VizCatalog.create().first { it.name == name }

    /** The share of light that frame [AT] changes by when [then] replaces [steady] there. */
    private fun change(name: String, steady: VizPalette, then: VizPalette): Float {
        val pictures = listOf(steady, then).map { last ->
            var shown = IntArray(0)
            RenderHarness.forEachFrameOf(drawing(name), 96, 54, AT + 1, steady, paletteAt = { if (it == AT) last else steady },
                source = RenderHarness.player(RenderHarness.Song.Lively, 8f).let { player -> { player.next(1f / 60f) } }) { bitmap, step ->
                if (step == AT) shown = pixels(bitmap)
            }
            shown
        }
        var sum = 0L
        for (i in pictures[0].indices) for (shift in listOf(0, 8, 16)) {
            sum += abs((pictures[0][i] shr shift and 0xFF) - (pictures[1][i] shr shift and 0xFF))
        }
        return sum / (pictures[0].size * 3 * 255f)
    }

    private fun pixels(bitmap: ImageBitmap) = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }

    private companion object {
        const val AT = 240
    }
}
