package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.audioviz.viz.drawTransitionLayers
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.TransitionBlend
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

class TransitionLayersTest {
    init { useSkiaGraphics() }

    @Test
    fun layersMatchImageMixingIncludingTransparency() {
        val blend = TransitionBlend()
        val from: DrawScope.() -> Unit = {
            drawRect(Color(0.8f, 0.1f, 0.2f, 0.65f))
            drawCircle(Color.White, 8f, Offset(12f, 16f))
        }
        val to: DrawScope.() -> Unit = {
            drawRect(Color(0.1f, 0.4f, 0.9f, 0.4f))
            drawCircle(Color.Green, 10f, Offset(44f, 30f))
        }
        val first = render(from)
        val second = render(to)
        val transitions = listOf(VizTransition.Crossfade, VizTransition.NoiseWipe, VizTransition.Iris, VizTransition.StrobeCut)
        for (transition in transitions) {
            assertTrue(blend.canDrawLayers(transition))
            for (progress in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                val expected = render {
                    drawRect(Color(0.15f, 0.18f, 0.2f))
                    drawRect(checkNotNull(blend.prepare(first, second, transition, progress, size.width, size.height)))
                }.toPixelMap()
                val actual = render {
                    drawRect(Color(0.15f, 0.18f, 0.2f))
                    drawTransitionLayers(blend, transition, progress, from, to)
                }.toPixelMap()
                var worst = 0f
                for (y in 0 until actual.height) for (x in 0 until actual.width) {
                    val a = actual[x, y]
                    val b = expected[x, y]
                    worst = maxOf(worst, abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue), abs(a.alpha - b.alpha))
                }
                assertTrue(worst < 0.025f, "$transition at $progress changed a channel by $worst")
            }
        }
    }

    /**
     * Each way starts on the outgoing picture and ends on the incoming one, and the iris opens from
     * the middle. The iris mask once had its edges swapped: it started on the new picture, ended
     * on the old one, and cut to the new one when the change finished (#1048).
     */
    @Test
    fun everyWayStartsOnTheOldPictureAndEndsOnTheNew() {
        val blend = TransitionBlend()
        val old = render { drawRect(Color.Black) }
        val new = render { drawRect(Color.White) }
        fun shown(transition: VizTransition, progress: Float) = render {
            drawRect(checkNotNull(blend.prepare(old, new, transition, progress, size.width, size.height)))
        }.toPixelMap()
        for (transition in listOf(VizTransition.Crossfade, VizTransition.NoiseWipe, VizTransition.Iris)) {
            val start = shown(transition, 0f)
            val end = shown(transition, 1f)
            for (y in 0 until start.height) for (x in 0 until start.width) {
                assertTrue(start[x, y].red < 0.02f, "$transition at the start shows ${start[x, y].red} of the new picture at $x, $y")
                assertTrue(end[x, y].red > 0.98f, "$transition at the end shows ${end[x, y].red} of the new picture at $x, $y")
            }
        }
        val half = shown(VizTransition.Iris, 0.5f)
        assertTrue(half[32, 24].red > 0.98f, "the iris shows the new picture in the middle first")
        assertTrue(half[0, 0].red < 0.02f, "the iris keeps the old picture in the corners until later")
    }

    /**
     * The zoom drawn as two layers, one per side, mixes as the zoom drawn in one pass. The directed
     * surface draws it that way so each side's front joins its own layer (#1048).
     */
    @Test
    fun zoomSidesMatchTheMixedZoom() {
        val blend = TransitionBlend()
        val first = render {
            drawRect(Color(0.8f, 0.1f, 0.2f))
            drawCircle(Color.White, 8f, Offset(12f, 16f))
        }
        val second = render {
            drawRect(Color(0.1f, 0.4f, 0.9f))
            drawCircle(Color.Green, 10f, Offset(44f, 30f))
        }
        for (progress in listOf(0f, 0.25f, 0.5f, 0.75f, 0.9f, 1f)) {
            val expected = render {
                drawRect(checkNotNull(blend.prepare(first, second, VizTransition.ZoomThrough, progress, size.width, size.height)))
            }.toPixelMap()
            val actual = render {
                val leaving = checkNotNull(blend.zoomed(first, progress, false, size.width, size.height))
                val arriving = checkNotNull(blend.zoomed(second, progress, true, size.width, size.height))
                drawTransitionLayers(blend, VizTransition.Crossfade, progress, { drawRect(leaving) }, { drawRect(arriving) })
            }.toPixelMap()
            var worst = 0f
            for (y in 0 until actual.height) for (x in 0 until actual.width) {
                val a = actual[x, y]
                val b = expected[x, y]
                worst = maxOf(worst, abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))
            }
            assertTrue(worst < 0.025f, "the zoom at $progress changed a channel by $worst")
        }
    }

    private fun render(draw: DrawScope.() -> Unit): ImageBitmap = ImageBitmap(64, 48).also {
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(it), Size(64f, 48f), draw)
    }
}
