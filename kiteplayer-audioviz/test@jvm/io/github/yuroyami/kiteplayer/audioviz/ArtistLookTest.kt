package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.LookResolver
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.resolvedFor
import java.lang.management.ManagementFactory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The Artist palette: one object that each drawing resolves to its own colours (#1053). */
class ArtistLookTest {

    init { useSkiaGraphics() }

    /** A drawing with a look of its own, for the resolver alone. */
    private class Looked(name: String = "Looked") : Visualization, HasArtistLook {
        override val name: String = name
        override val artistLook = ArtistLook(
            background = Color(0xFF203040), low = Color(0xFF102030), mid = Color(0xFFE87159),
            high = Color(0xFFF0C080), cap = Color(0xFFFFF2D2),
        )
        override fun DrawScope.draw(state: VizRenderState) {}
    }

    /** A drawing without a look, as one from outside this library is. */
    private class Plain : Visualization {
        override val name: String = "Plain"
        override fun DrawScope.draw(state: VizRenderState) {}
    }

    private val frame = SpectrumFrame(ptsMicros = 0L, bands = FloatArray(4), peaks = FloatArray(4), scope = FloatArray(4),
        level = 0f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)

    private fun keyed(confidence: Float) = SpectrumFrame(ptsMicros = 0L, bands = FloatArray(4), peaks = FloatArray(4),
        scope = FloatArray(4), level = 0f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f, keyHue = 0.5f, keyConfidence = confidence)

    @Test
    fun artistIsOneObjectOutsideTheTwelveEntries() {
        assertSame(VizPalette.Artist, VizPalette.Artist)
        assertEquals("Artist's palette", VizPalette.Artist.name)
        assertEquals(12, VizPalette.entries.size)
        assertEquals(
            listOf("Classic", "Fire", "Ambience", "Prism", "Vapor", "Ember", "Ice", "Acid", "Mono", "Sodium", "Ultraviolet", "Sunset"),
            VizPalette.entries.map { it.name },
        )
        assertFalse(VizPalette.entries.any { it === VizPalette.Artist }, "Artist is not one of the entries")
    }

    @Test
    fun artistOnItsOwnIsNeutral() {
        val artist = VizPalette.Artist
        for (colour in listOf(artist.low, artist.mid, artist.high, artist.cap, artist.background)) {
            assertTrue(abs(colour.red - colour.green) < 0.01f && abs(colour.green - colour.blue) < 0.01f, "Artist's own stops are grey, had $colour")
        }
        assertTrue(artist.low.red < artist.mid.red && artist.mid.red < artist.high.red, "the grey ramp still runs dark to light")
    }

    @Test
    fun artistResolvesToTheLookAndOtherwiseToPrism() {
        val looked = Looked()
        assertSame(looked.artistLook.palette, paletteFor(VizPalette.Artist, looked))
        assertSame(VizPalette.Prism, paletteFor(VizPalette.Artist, Plain()))
    }

    @Test
    fun anExplicitPaletteAlwaysWins() {
        val looked = Looked()
        assertSame(VizPalette.Prism, paletteFor(VizPalette.Prism, looked), "an explicit Prism stays Prism")
        assertSame(VizPalette.Fire, paletteFor(VizPalette.Fire, looked))
        // Recognised by identity only: a palette that only carries the name is an ordinary one.
        val namesake = VizPalette.fromColors("Artist's palette", listOf(Color.Red, Color.Blue, Color.Green))
        assertSame(namesake, paletteFor(namesake, looked))
        assertSame(namesake, LookResolver().advance(namesake, looked, frame, 1f / 60f))
    }

    @Test
    fun aSavedPrismSelectionStaysPrism() {
        // The default is Artist now (see the test above); an explicit Prism choice still wins.
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.palette = VizPalette.Prism
        assertSame(VizPalette.Prism, state.palette)
    }

    @Test
    fun aSteadyTargetAllocatesNothing() {
        val looked = Looked()
        val resolver = LookResolver()
        val first = resolver.advance(VizPalette.Artist, looked, frame, 1f / 60f)
        repeat(1_000) { resolver.advance(VizPalette.Artist, looked, frame, 1f / 60f) }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        var last = first
        repeat(10_000) { last = resolver.advance(VizPalette.Artist, looked, frame, 1f / 60f) }
        val allocated = threads.getThreadAllocatedBytes(id) - before
        assertSame(first, last)
        assertSame(looked.artistLook.palette, last)
        assertTrue(allocated < 4_096, "10,000 steady steps allocated $allocated bytes")
    }

    @Test
    fun aChangeOfPaletteFadesIntoTheLook() {
        val looked = Looked()
        val resolver = LookResolver()
        assertSame(VizPalette.Fire, resolver.advance(VizPalette.Fire, looked, frame, 1f / 60f))
        // No tempo: three seconds.
        var shown = VizPalette.Fire
        repeat(90) { shown = resolver.advance(VizPalette.Artist, looked, frame, 1f / 60f) }
        assertNotSame(VizPalette.Fire, shown)
        assertNotSame(looked.artistLook.palette, shown)
        val halfway = shown.mid
        val from = VizPalette.Fire.mid
        val to = looked.artistLook.palette.mid
        assertTrue(distance(halfway, from) > 0.05f && distance(halfway, to) > 0.05f, "halfway sits between the two: $from, $halfway, $to")
        repeat(120) { shown = resolver.advance(VizPalette.Artist, looked, frame, 1f / 60f) }
        assertSame(looked.artistLook.palette, shown, "the fade ends on the look itself")
    }

    @Test
    fun aNewDrawingStartsOnItsOwnLook() {
        val resolver = LookResolver()
        val first = Looked("First")
        val second = Looked("Second")
        repeat(10) { resolver.advance(VizPalette.Artist, first, frame, 1f / 60f) }
        assertSame(second.artistLook.palette, resolver.advance(VizPalette.Artist, second, frame, 1f / 60f))
    }

    @Test
    fun theLookDoesNotLeanTowardsTheKey() {
        val looked = Looked()
        val artist = LookResolver()
        val explicit = LookResolver()
        var own = looked.artistLook.palette
        var chosen = VizPalette.Classic
        repeat(240) {
            own = artist.advance(VizPalette.Artist, looked, keyed(1f), 1f / 60f)
            chosen = explicit.advance(VizPalette.Classic, looked, keyed(1f), 1f / 60f)
        }
        assertSame(looked.artistLook.palette, own, "a drawing's own colours stay locked")
        assertNotSame(VizPalette.Classic, chosen, "an explicit palette still leans towards a clear key")
    }

    @Test
    fun thePublicRenderCallsResolveArtist() {
        val looked = Looked()
        val state = VizRenderState(frame, 1f, 1f / 60f, VizPalette.Artist)
        state.resolvedFor(Plain()).let { assertSame(VizPalette.Prism, it.palette) }
        val resolved = state.resolvedFor(looked)
        assertSame(looked.artistLook.palette, resolved.palette)
        assertEquals(state.timeSeconds, resolved.timeSeconds)
        assertEquals(state.deltaSeconds, resolved.deltaSeconds)
        assertEquals(state.lightScale, resolved.lightScale)
        val prism = VizRenderState(frame, 1f, 1f / 60f, VizPalette.Prism)
        assertSame(prism, prism.resolvedFor(looked), "an explicit palette needs no copy")
    }

    @Test
    fun aNewStateStartsOnTheArtistPaletteAndEveryDrawingHasALook() {
        assertTrue(AudioVizState(clock = { VizClockReading(0L) }).palette === VizPalette.Artist, "a new state starts on Artist")
        val lookless = VizCatalog.create().filter { artistLookOf(it) == null }.map { it.name }
        assertTrue(lookless.isEmpty(), "every drawing has its own Artist look, missing: $lookless")
    }

    @Test
    fun thePanelOffersArtistAsANamedChoice() {
        val state = AudioVizState(clock = { VizClockReading(0L) })
        state.palette = VizPalette.Artist
        val scene = ImageComposeScene(480, 6000, Density(1f), content = { AudioVizSettings(state) })
        try {
            scene.render(0L).close()
            val all = nodes(scene)
            // The panel opens on a random drawing, and a drawing's choice controls are radio buttons
            // too, so count only the buttons named after a palette.
            val names = (VizPalette.entries + VizPalette.Artist).map { it.name }.toSet()
            val swatches = all.filter {
                it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull() in names
            }
            val artist = swatches.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Artist's palette") == true }
            assertTrue(artist != null, "the default panel offers the Artist's palette")
            assertEquals(true, artist.config.getOrNull(SemanticsProperties.Selected))
            assertEquals(13, swatches.size, "the twelve palettes and Artist")
            assertEquals(1, swatches.count { it.config.getOrNull(SemanticsProperties.Selected) == true })
        } finally {
            scene.close()
        }
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return out
    }

    private fun distance(a: Color, b: Color): Float = abs(a.red - b.red) + abs(a.green - b.green) + abs(a.blue - b.blue)
}
