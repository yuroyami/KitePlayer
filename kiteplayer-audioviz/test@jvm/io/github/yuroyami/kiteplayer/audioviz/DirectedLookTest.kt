package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.DirectedVisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.SlotLooks
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A change of drawing under the Artist palette: each side wears its own colours, from the same
 * reading and the same instant (#1053).
 */
class DirectedLookTest {

    init { useSkiaGraphics() }

    /** Paints the whole view in its palette's middle colour and notes the instants it is drawn at. */
    private class Swatch(override val name: String, colour: Color) : Visualization, HasArtistLook {
        override val artistLook = ArtistLook(background = colour, low = colour, mid = colour, high = colour, cap = colour)
        override val post: PostSpec get() = PostSpec.Off
        val instants = ArrayList<Double>()
        val palettes = ArrayList<VizPalette>()
        override fun DrawScope.draw(state: VizRenderState) {
            if (state.deltaSeconds > 0f) instants += state.timeSeconds.toDouble()
            palettes += state.palette
            drawRect(state.palette.mid)
        }
    }

    private val frame = SpectrumFrame(ptsMicros = 0L, bands = FloatArray(8), peaks = FloatArray(8), scope = FloatArray(8),
        level = 0f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)

    private class Seen(val progress: Float, val changing: Boolean, val pixel: Int, val from: Swatch, val to: Swatch?)

    /** Renders a directed surface over [first] and [second] for [frames] frames and answers what each frame showed. */
    private fun run(
        first: Swatch,
        second: Swatch,
        frames: Int,
        reducedMotion: Boolean = false,
        onFrame: (Int, VizDirector) -> Unit = { _, _ -> },
    ): List<Seen> {
        val director = VizDirector(listOf(first, second), seed = 3L, minimumHoldSeconds = 0.5f).apply {
            maximumHoldSeconds = 0.5f
            preferred = VizTransition.Crossfade
            startWith(first.name)
        }
        val scene = ImageComposeScene(32, 18, Density(1f), content = {
            DirectedVisualizerSurface(director, { frame }, VizPalette.Artist, Modifier.fillMaxSize(),
                post = false, reducedMotion = reducedMotion)
        })
        val seen = ArrayList<Seen>()
        val pixels = IntArray(32 * 18)
        try {
            for (step in 0 until frames) {
                onFrame(step, director)
                val image = scene.render((step + 1L) * 16_666_667L).toComposeImageBitmap()
                image.readPixels(pixels)
                seen += Seen(director.progress, director.changing, pixels[9 * 32 + 16], director.current as Swatch, director.incoming as Swatch?)
            }
        } finally {
            scene.close()
        }
        return seen
    }

    private fun mix(a: Color, b: Color, t: Float): Color =
        Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

    private fun near(pixel: Int, colour: Color, tolerance: Int = 8): Boolean {
        val want = colour.toArgb()
        return abs((pixel shr 16 and 255) - (want shr 16 and 255)) <= tolerance &&
            abs((pixel shr 8 and 255) - (want shr 8 and 255)) <= tolerance &&
            abs((pixel and 255) - (want and 255)) <= tolerance
    }

    private fun hex(pixel: Int) = "#" + (pixel and 0xFFFFFF).toString(16).padStart(6, '0')

    @Test
    fun eachSideOfAChangeWearsItsOwnColours() {
        for (calm in listOf(false, true)) {
            val red = Swatch("Coral", Color(0xFFE87159))
            val blue = Swatch("Blue", Color(0xFF2050C0))
            val seen = run(red, blue, 240, reducedMotion = calm)
            val changing = seen.filter { it.changing }
            assertTrue(changing.isNotEmpty(), "the director never changed drawing")
            // Before the change, and once it has ended, one drawing in its own colours.
            assertTrue(near(seen.first().pixel, red.artistLook.mid), "the first drawing in its own colour, had ${hex(seen.first().pixel)}")
            val firstChange = seen.indexOfFirst { it.changing }
            val settled = seen.drop(firstChange).first { !it.changing }
            assertTrue(near(settled.pixel, blue.artistLook.mid), "the second drawing in its own colour, had ${hex(settled.pixel)}")
            // During the change, A at full and B over it at the progress: a straight mix, never darker.
            for (at in changing) {
                val wanted = mix(at.from.artistLook.mid, checkNotNull(at.to).artistLook.mid, at.progress)
                assertTrue(near(at.pixel, wanted, 10), "at progress ${at.progress} wanted ${hex(wanted.toArgb())}, had ${hex(at.pixel)} (calm $calm)")
            }
            assertTrue(changing.any { it.progress in 0.4f..0.6f }, "a frame near the middle of the change")
            // The arriving drawing never drew in the outgoing one's colours, nor the outgoing in the arriving's.
            assertTrue(blue.palettes.all { it === blue.artistLook.palette }, "the arriving drawing started on its own look")
            assertTrue(red.palettes.all { it === red.artistLook.palette }, "the outgoing drawing kept its own look")
        }
    }

    @Test
    fun eachSideSeesEachInstantOnce() {
        val red = Swatch("Coral", Color(0xFFE87159))
        val blue = Swatch("Blue", Color(0xFF2050C0))
        run(red, blue, 240)
        for (side in listOf(red, blue)) {
            assertTrue(side.instants.isNotEmpty(), "${side.name} was never drawn")
            assertEquals(side.instants.size, side.instants.toSet().size, "${side.name} saw one instant twice")
        }
        // While both were on screen, both were drawn at the same instants.
        val shared = red.instants.toSet().intersect(blue.instants.toSet())
        assertTrue(shared.size >= 10, "the two sides shared only ${shared.size} instants")
    }

    @Test
    fun aManualPickShowsItsOwnColoursAtOnce() {
        val red = Swatch("Coral", Color(0xFFE87159))
        val blue = Swatch("Blue", Color(0xFF2050C0))
        val director = VizDirector(listOf(red, blue), seed = 3L, minimumHoldSeconds = 600f).apply { startWith(red.name) }
        val scene = ImageComposeScene(32, 18, Density(1f), content = {
            DirectedVisualizerSurface(director, { frame }, VizPalette.Artist, Modifier.fillMaxSize(), post = false)
        })
        val pixels = IntArray(32 * 18)
        try {
            for (step in 0 until 20) scene.render((step + 1L) * 16_666_667L).close()
            director.show(blue)
            val image = scene.render(21L * 16_666_667L).toComposeImageBitmap()
            image.readPixels(pixels)
            assertTrue(near(pixels[9 * 32 + 16], blue.artistLook.mid), "a pick shows its own look on its first frame, had ${hex(pixels[9 * 32 + 16])}")
        } finally {
            scene.close()
        }
    }

    @Test
    fun theSlotLooksMoveWithTheirDrawings() {
        val red = Swatch("Coral", Color(0xFFE87159))
        val blue = Swatch("Blue", Color(0xFF2050C0))
        val green = Swatch("Green", Color(0xFF30A050))
        val looks = SlotLooks()
        assertSame(red.artistLook.palette, looks.steady.advance(VizPalette.Artist, red, frame, 1f / 60f))
        looks.arrive()
        for (step in 0 until 30) {
            assertSame(red.artistLook.palette, looks.steady.advance(VizPalette.Artist, red, frame, 1f / 60f))
            assertSame(blue.artistLook.palette, looks.arriving.advance(VizPalette.Artist, blue, frame, 1f / 60f))
        }
        // A cancelled change: another drawing arrives instead, and starts on its own look.
        looks.arrive()
        assertSame(green.artistLook.palette, looks.arriving.advance(VizPalette.Artist, green, frame, 1f / 60f))
        // Promotion: the arrived drawing keeps the resolver it built.
        val arrived = looks.arriving
        looks.promote()
        assertSame(arrived, looks.steady)
        assertSame(green.artistLook.palette, looks.steady.advance(VizPalette.Artist, green, frame, 1f / 60f))
        // An explicit palette is the same on both sides.
        looks.arrive()
        assertSame(VizPalette.Sunset, looks.steady.advance(VizPalette.Sunset, green, frame, 1f / 60f).let {
            var shown = it
            repeat(400) { shown = looks.steady.advance(VizPalette.Sunset, green, frame, 1f / 60f) }
            shown
        })
        assertSame(VizPalette.Sunset, looks.arriving.advance(VizPalette.Sunset, red, frame, 1f / 60f))
    }

    /**
     * Pairs of built-in drawings across a change. A drawing without a look of its own yet resolves
     * to Prism. Add a pair here as each drawing gets its look (#1048).
     */
    @Test
    fun builtInPairsResolvePerSide() {
        val catalogue = VizCatalog.create()
        val pairs = listOf("Bars" to "Silk", "Silk" to "Bars", "Alchemy 2" to "Night Drive", "Honeycomb" to "Bars")
            .plus(listOf("Ocean Mist" to "Bars", "Bars" to "Ocean Mist"))
            .plus(listOf("Fracture" to "Silk"))
            .plus(listOf("Lines" to "Silk"))
            .plus(listOf("Thin Ice" to "Silk", "Silk" to "Thin Ice"))
            .plus(listOf("Twin Bloom" to "Bars", "Silk" to "Twin Bloom"))
            .plus(listOf("Glitch" to "Bars", "Bars" to "Glitch"))
            .plus(listOf("Iris" to "Thin Ice", "Thin Ice" to "Iris"))
            .plus(listOf("Contour" to "Silk", "Bars" to "Contour"))
            .plus(listOf("Pipe" to "Iris", "Iris" to "Pipe"))
            .plus(listOf("Odyssey" to "Silk", "Bars" to "Odyssey"))
            .plus(listOf("Alchemy 2" to "Silk", "Bars" to "Alchemy 2"))
            .plus(listOf("Night Drive" to "Silk", "Bars" to "Night Drive"))
            .plus(listOf("Alchemy 1" to "Alchemy 2", "Bars" to "Alchemy 1"))
        for ((from, to) in pairs) {
            val a = catalogue.first { it.name == from }
            val b = catalogue.first { it.name == to }
            val looks = SlotLooks()
            looks.arrive()
            val shownA = looks.steady.advance(VizPalette.Artist, a, frame, 1f / 60f)
            val shownB = looks.arriving.advance(VizPalette.Artist, b, frame, 1f / 60f)
            assertSame(paletteFor(VizPalette.Artist, a), shownA, "$from in its own colours")
            assertSame(paletteFor(VizPalette.Artist, b), shownB, "$to in its own colours")
            for ((drawing, shown) in listOf(a to shownA, b to shownB)) {
                val own = artistLookOf(drawing)?.palette
                assertSame(own ?: VizPalette.Prism, shown, "${drawing.name} resolves to ${own?.name ?: "Prism"}")
            }
            // Bars and Silk both have a look now, so each side of their change keeps its own (#1058).
            if (setOf(from, to) == setOf("Bars", "Silk")) {
                assertTrue(artistLookOf(a) != null && artistLookOf(b) != null, "$from and $to each have a look")
                assertTrue(shownA !== shownB, "$from and $to show two different looks across the change")
            }
        }
    }
}
