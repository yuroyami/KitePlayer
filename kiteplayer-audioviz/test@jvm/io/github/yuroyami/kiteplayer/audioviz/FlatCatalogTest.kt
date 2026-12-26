package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlatCatalogTest {
    init { useSkiaGraphics() }

    @Test fun onlyTheRetainedPresetsAreSelectable() {
        assertEquals(listOf("Bars", "Ocean Mist", "Twin Bloom", "Contour", "Alchemy", "Entropy",
            "Pipe", "Thin Ice", "Glitch", "Odyssey", "Night Drive",
            "Silk", "Lines", "Honeycomb", "Fracture", "Iris"), VizCatalog.create().map { it.name })
    }

    @Test fun removedImplementationsAreNotPackaged() {
        val removed = listOf("Skidmark", "Sunburst", "Blur", "Fountain", "Gravity", "Sparkle",
            "Breath", "Tide", "Lantern", "Nebula", "Smoke", "Reactor", "RingFlight", "Mandala",
            "Drift", "Melt", "Lava", "PrismBurst", "OilSlick", "Ink", "LensRain", "Twist",
            "FlowField", "Phosphor", "FractalZoom", "BlobField", "Shatter", "RippleWell", "ReactionDiffusion", "SmokeRise", "SmokeVortices", "Aurora", "AuroraField", "Gemini", "Bloom", "Pulse",
            "Plasma", "PlasmaMaterialKt", "Stereogram", "Fireworks", "Muser", "Kaleidoscope", "WavySpiral",
            "Fluctus", "FluctusSurface", "FluctusSpectrum", "Threads")
        val root = "io.github.yuroyami.kiteplayer.audioviz.viz."
        for (name in removed) {
            val area = if (name == "BlobField" || name == "AuroraField") "shader" else "presets"
            assertTrue(runCatching { Class.forName("$root$area.$name") }.exceptionOrNull() is ClassNotFoundException,
                "$name must be deleted, not merely hidden from the picker")
        }
        // Musical Spectrum and the classes its axis and transform files held.
        for (name in listOf("MusicalSpectrum", "NoteAxis", "ConstantQBars", "PeakingBiquad", "BassCutStream",
            "NebulaField", "Marble")) {
            assertTrue(runCatching { Class.forName("${root}shader.$name") }.exceptionOrNull() is ClassNotFoundException,
                "$name must be deleted, not merely hidden from the picker")
        }
    }

    @Test fun theFormerNameOfNebulaFieldResolvesToAlchemy() {
        assertEquals("Alchemy", VizCatalog.canonicalName("Nebula Field"))
        assertTrue(VizCatalog.matchesSearch("Alchemy", "nebula"))
    }

    @Test fun theFormerNamesOfTheAlchemiesResolveAndEntropyFollowsAlchemy() {
        assertEquals("Alchemy", VizCatalog.canonicalName("Alchemy"))
        assertEquals("Alchemy", VizCatalog.canonicalName(" alchemy "))
        assertEquals("Alchemy", VizCatalog.canonicalName("Alchemy 1"))
        assertEquals("Entropy", VizCatalog.canonicalName("Alchemy 2"))
        val names = VizCatalog.create().map { it.name }
        assertEquals(names.indexOf("Alchemy") + 1, names.indexOf("Entropy"), "Entropy comes right after Alchemy")
        assertTrue(VizCatalog.matchesSearch("Alchemy", "alch") && VizCatalog.matchesSearch("Entropy", "alch"))
    }

    @Test fun formerNamesOfTheMergedDrawingsResolveToIris() {
        assertEquals("Iris", VizCatalog.canonicalName("Kaleidoscope"))
        assertEquals("Iris", VizCatalog.canonicalName("Wavy Spiral"))
        assertTrue(VizCatalog.matchesSearch("Iris", "kaleido"))
    }

    @Test fun theFormerNameOfMarbleResolvesToContour() {
        assertEquals("Contour", VizCatalog.canonicalName("Marble"))
        assertTrue(VizCatalog.matchesSearch("Contour", "marb"))
    }

    @Test fun theFormerNameOfFluctusResolvesToSilk() {
        assertEquals("Silk", VizCatalog.canonicalName("Fluctus"))
        assertEquals("Silk", VizCatalog.canonicalName(" fluctus "))
        assertTrue(VizCatalog.matchesSearch("Silk", "fluct"))
    }

    @Test fun theFormerNameOfThreadsResolvesToFracture() {
        assertEquals("Fracture", VizCatalog.canonicalName("Threads"))
        assertTrue(VizCatalog.matchesSearch("Fracture", "thread"))
    }

    @Test fun drawingsAndCatalogueExposeNoCategoryContract() {
        assertFalse(Visualization::class.java.methods.any { it.name == "getFamily" })
        assertFalse(VizCatalog::class.java.methods.any { it.name == "byFamily" })
        assertTrue(runCatching { Class.forName("io.github.yuroyami.kiteplayer.audioviz.viz.VizFamily") }
            .exceptionOrNull() is ClassNotFoundException)
    }
}
