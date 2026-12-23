package io.github.yuroyami.kiteplayer.view

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The shapes of the control icons, and their drawing through the raster surface. */
class ControlIconTest {

    @Test
    fun everyIconStaysInsideItsGrid() {
        assertEquals(14, ControlIconShapes.All.size)
        ControlIconShapes.All.forEach { icon ->
            assertTrue(icon.isNotEmpty())
            icon.forEach { layer ->
                val box = assertNotNull(layer.path.bounds())
                assertTrue(box.minX >= 0.0 && box.minY >= 0.0 && box.maxX <= 24.0 && box.maxY <= 24.0, "$box")
            }
        }
    }

    @Test
    fun theArcsTurnClockwiseOnScreen() {
        // The dial of the speed icon is the top half of its circle, not the bottom.
        val dial = assertNotNull(ControlIconShapes.Speed.first().path.bounds())
        assertTrue(dial.minY < 10.0 && dial.maxY <= 17.01, "$dial")
        // The first wave of the volume icon runs from (15, 9) to (15, 15), bulging right.
        val wave = assertNotNull(ControlIconShapes.Volume[1].path.bounds())
        assertTrue(wave.maxX > 16.5 && wave.minX > 14.0, "$wave")
    }

    @Test
    fun anIconIsDrawnInItsColourAndNowhereElse() {
        val pixels = ControlIconRaster.draw(ControlIconShapes.Pause, 48, WHITE)
        assertEquals(48, pixels.width)
        // Inside the left bar (6..10 by 5..19 on the grid), between the bars, and in a corner.
        assertEquals(WHITE, pixels.argbAt(16, 24))
        assertEquals(0, pixels.argbAt(24, 24))
        assertEquals(0, pixels.argbAt(1, 1))
        // A colour with alpha keeps it.
        assertEquals(0x61, ControlIconRaster.draw(ControlIconShapes.Pause, 48, 0x61FFFFFF).argbAt(16, 24) ushr 24)
    }

    @Test
    fun theEvenOddRuleCutsTheHoleOfTheSubtitlesScreen() {
        val pixels = ControlIconRaster.draw(ControlIconShapes.Subtitles, 24, WHITE)
        // The frame at (3, 12) is filled. The screen inside it at (19, 8) is not.
        assertEquals(WHITE, pixels.argbAt(3, 12))
        assertEquals(0, pixels.argbAt(19, 8))
    }

    @Test
    fun aStrokeIsTwoGridUnitsWide() {
        // The middle slider line of the quality icon runs at y = 12, from x = 4 to 20.
        val pixels = ControlIconRaster.draw(ControlIconShapes.Quality, 24, WHITE)
        assertEquals(WHITE, pixels.argbAt(18, 11))
        assertEquals(WHITE, pixels.argbAt(18, 12))
        assertEquals(0, pixels.argbAt(18, 9))
        assertEquals(0, pixels.argbAt(18, 14))
    }

    @Test
    fun theCacheDrawsEachIconSizeAndColourOnce() {
        var drawn = 0
        val cache = ControlIconCache(capacity = 2) { drawn++; it }
        val first = cache.get(ControlIconShapes.Play, 24, WHITE)
        assertSame(first, cache.get(ControlIconShapes.Play, 24, WHITE))
        assertEquals(1, drawn)
        cache.get(ControlIconShapes.Play, 48, WHITE)
        cache.get(ControlIconShapes.Play, 24, 0x61FFFFFF)
        assertEquals(3, drawn)
        // The capacity holds: the oldest image went first.
        assertEquals(2, cache.size)
        cache.get(ControlIconShapes.Play, 48, WHITE)
        assertEquals(3, drawn)
    }

    @Test
    fun anEmptyIconSideIsRefused() {
        assertFailsWith<IllegalArgumentException> { ControlIconRaster.draw(ControlIconShapes.Play, 0, WHITE) }
    }

    private companion object {
        const val WHITE = 0xFFFFFFFF.toInt()
    }
}
