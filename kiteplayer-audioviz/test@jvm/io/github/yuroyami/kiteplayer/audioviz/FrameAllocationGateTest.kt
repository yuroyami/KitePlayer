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
            if (perFrame > BOUND) over += "${drawing.name} $perFrame"
        }
        assertTrue(over.isEmpty(), "over the bound of $BOUND bytes a composed frame: ${over.joinToString()}")
    }

    private companion object {
        const val WIDTH = 160
        const val HEIGHT = 90
        const val WARM_UP = 40
        const val MEASURED = 40

        /**
         * Set from the first measured result, on a Linux container on 2026-12-10: Bars allocated
         * 13,402 bytes a composed frame and Honeycomb 12,679, the rest between 1,083 and 8,501. The
         * bound leaves half again for another JIT.
         */
        const val BOUND = 20_000L
    }
}
