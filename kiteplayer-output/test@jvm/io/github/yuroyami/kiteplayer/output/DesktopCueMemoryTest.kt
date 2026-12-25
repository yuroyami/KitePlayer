package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** A rasterizer that keeps what it drew gives the pixels and places of one that keeps nothing (#1833). */
class DesktopCueMemoryTest {

    @Test
    fun aKeptOverlayIsTheOneAFreshRasterizerDraws() {
        val layouts = listOf(
            CueLayout(),
            CueLayout(alignment = CueAlignment.BottomLeft),
            CueLayout(alignment = CueAlignment.TopCenter),
            CueLayout(alignment = CueAlignment.MiddleRight),
            CueLayout(positionX = 0.3f, positionY = 0.6f),
            CueLayout(positionX = 0.4f),
            CueLayout(lineNumber = 2),
            CueLayout(lineNumber = -1),
            CueLayout(lineNumber = -3),
        )
        val pool = List(18) { i ->
            val style = CueStyle(italic = i % 2 == 0, outlineWidthPx = (i % 3).toFloat())
            SubtitleCue.Text(0, 1_000_000, listOf(StyledSpan("line $i" + if (i % 4 == 0) "\nand more" else "", style)), layouts[i % layouts.size])
        }
        val random = Random(1833)
        val keeps = DesktopSubtitleRasterizer()
        repeat(60) { round ->
            val cues = pool.filter { random.nextInt(4) == 0 }
            val position = if (round % 20 < 15) 1f else 0.8f
            assertSameOverlay(
                DesktopSubtitleRasterizer().rasterize(cues, 640, 360, 1f, position),
                keeps.rasterize(cues, 640, 360, 1f, position),
                "round $round",
            )
        }
    }

    private fun assertSameOverlay(expected: List<OverlayImage>, actual: List<OverlayImage>, message: String) {
        assertEquals(expected.map { listOf(it.x, it.y, it.bitmap.width, it.bitmap.height) }, actual.map { listOf(it.x, it.y, it.bitmap.width, it.bitmap.height) }, message)
        for ((a, b) in expected.zip(actual)) assertContentEquals(a.bitmap.pixels, b.bitmap.pixels, message)
    }
}
