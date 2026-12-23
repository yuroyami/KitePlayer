package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What one composed frame allocates on the drawing thread, for every drawing in the catalogue
 * (#682). Each drawing is rendered through the render harness as the window composes it, warmed
 * up, and then measured over a run of frames. The frames are analysed before the measurement, so
 * the analyser's own cost, which `AnalyserAllocationGateTest` bounds for each hop, is not in it.
 *
 * Only the managed heap is counted. Skia's native allocations are the framework's and are not.
 */
class FrameAllocationGateTest {
    init { useSkiaGraphics() }

    @Test
    fun everyDrawingStaysUnderTheBoundForAComposedFrame() {
        val player = RenderHarness.player(RenderHarness.Song.Lively, (WARM_UP + MEASURED) / 60f + 4f)
        val frames = List(WARM_UP + MEASURED) { player.next(1f / 60f) }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()
        val over = ArrayList<String>()
        for (drawing in VizCatalog.create()) {
            var before = 0L
            RenderHarness.forEachFrameOf(drawing, WIDTH, HEIGHT, WARM_UP + MEASURED, VizPalette.Prism, { frames[it] }) { _, step ->
                if (step == WARM_UP - 1) before = threads.getThreadAllocatedBytes(id)
            }
            val perFrame = (threads.getThreadAllocatedBytes(id) - before) / MEASURED
            println("${drawing.name}: $perFrame bytes a composed frame")
            val bound = BOUNDS[drawing.name]
            if (bound == null) over += "${drawing.name} has no bound here" else if (perFrame > bound) over += "${drawing.name} $perFrame of $bound"
        }
        assertTrue(over.isEmpty(), "over the bound in bytes a composed frame: ${over.joinToString()}")
    }

    private companion object {
        const val WIDTH = 160
        const val HEIGHT = 90
        const val WARM_UP = 40
        const val MEASURED = 40

        /**
         * The bytes each drawing may allocate for one composed frame. Each bound is about one and a half
         * times the reading on a Linux container on 2026-12-23, and at least 500 bytes over it, for
         * another JIT (#1259).
         */
        val BOUNDS = mapOf(
            "Bars" to 1_000L,
            "Ocean Mist" to 1_000L,
            "Twin Bloom" to 2_700L,
            "Contour" to 4_000L,
            "Alchemy 1" to 3_900L,
            "Alchemy 2" to 3_400L,
            "Pipe" to 3_500L,
            "Thin Ice" to 2_000L,
            "Glitch" to 1_700L,
            "Odyssey" to 4_100L,
            "Night Drive" to 9_500L,
            "Silk" to 1_100L,
            "Lines" to 5_000L,
            "Honeycomb" to 1_000L,
            "Fracture" to 1_400L,
            "Iris" to 2_600L,
        )
    }
}
