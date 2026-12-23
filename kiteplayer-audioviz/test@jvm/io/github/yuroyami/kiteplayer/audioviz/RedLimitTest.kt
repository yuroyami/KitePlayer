package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * No drawing shows saturated red, in the palettes nearest to red and with the turn that a key gives
 * them (#1314). Nothing watches the finished picture for red at run time, so each drawing holds its
 * own colours.
 */
class RedLimitTest {

    init { useSkiaGraphics() }

    @Test
    fun noDrawingShowsSaturatedRed() {
        val names = VizCatalog.create().map { it.name }
        val wrong = RenderHarness.inParallel(names) { name ->
            val warm = listOf(VizPalette.Fire, VizPalette.Ember, VizPalette.Sunset)
            val own = artistLookOf(VizCatalog.create().first { it.name == name })?.palette
            val palettes = warm.flatMap { listOf(it.turned(20f), it.turned(-20f)) } + listOfNotNull(own)
            palettes.mapNotNull { palette ->
                var most = 0f
                RenderHarness.forEachFrame(VizCatalog.create().first { it.name == name }, 64, 36, 60, palette, RenderHarness.Song.Lively) { bitmap, step ->
                    if (step % 15 == 14) {
                        val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
                        // A red that is nearly black gives too little light to flash.
                        val red = pixels.count { pixel -> Color(pixel).let { it.red > 0.25f && redShare(it) >= SATURATED } }
                        most = maxOf(most, red.toFloat() / pixels.size)
                    }
                }
                if (most > MOST_AREA) "$name in ${palette.name} turned ${palette.keyTurn}: ${most * 100f} percent of the picture" else null
            }
        }.flatten()
        assertTrue(wrong.isEmpty(), "drawings that show saturated red:\n" + wrong.joinToString("\n"))
    }

    private companion object {
        /** Saturated red, WCAG 2.2. */
        const val SATURATED = 0.8f

        /** A few pixels where two colours meet are no area that can flash. */
        const val MOST_AREA = 0.001f
    }
}
