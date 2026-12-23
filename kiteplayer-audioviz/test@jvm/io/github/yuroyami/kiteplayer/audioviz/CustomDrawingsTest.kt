package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Drawings of an application are drawings like the others: directed, browsed and shown twice (#1299). */
class CustomDrawingsTest {
    init { useSkiaGraphics() }

    private fun music(step: Int, section: Boolean): SpectrumFrame {
        val frame = SpectrumFrame(step * 10_000L, FloatArray(4), FloatArray(4), FloatArray(4), 0.5f, 0.5f, 0.5f, 0.5f, 0f, 0f, mood = 0.5f)
        if (!section) return frame
        val hit = AudioEvent(frame.generation, frame.analysisRevision, 0L,
            AudioDetection(AudioEventKind.SectionBoundary, frame.ptsMicros, frame.ptsMicros, 0.5f, 0.9f, 0.5f))
        return frame.withDeliveredEvents(AudioEventDelivery(frame.generation, frame.analysisRevision,
            frame.ptsMicros, arrayOf(DeliveredAudioEvent(hit, 0L))))
    }

    /** A plain [colour] with a band over it that is wider with each step. */
    private class Plain(override val name: String, private val colour: Color, private val made: MutableList<Plain>) : Visualization {
        override val transitions: List<VizTransition> get() = listOf(VizTransition.Crossfade)
        private var last = Double.NaN
        var steps = 0

        init { made += this }

        override fun DrawScope.draw(state: VizRenderState) {
            if (state.instant != last) {
                last = state.instant
                steps++
            }
            drawRect(colour)
            drawRect(Color.Black, size = Size(size.width * steps / 1000f, size.height * 0.1f))
        }
    }

    @Test
    fun theDirectorTheBrowserAndASecondViewShowACustomDrawing() {
        val made = ArrayList<Plain>()
        val state = AudioVizState(
            drawings = { listOf(VizCatalog.create().first(), Plain("red", Color.Red, made), Plain("blue", Color.Blue, made)) },
            clock = { VizClockReading(0L) },
        )
        assertEquals(listOf("Bars", "red", "blue"), state.catalogue.map { it.name })
        val own = made.toList()
        state.director.startWith("Bars")
        state.directed = true
        // Fifteen seconds of music with a section change at nine, which the director answers.
        for (step in 0 until 1_500) state.director.advance(music(step, section = step == 900), 0.01f)
        assertTrue(!state.director.changing, "the change of drawing takes under six seconds")
        val shown = own.first { it.name == state.director.current.name }
        val colour = if (shown.name == "red") 0xFF0000 else 0x0000FF

        val scene = ImageComposeScene(400, 1_000, Density(1f)) {
            Column {
                KiteAudioViz(state, Modifier.size(320.dp, 180.dp), post = false)
                KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false)
                AudioVizBrowser(state, Modifier.size(400.dp, 700.dp))
            }
        }
        try {
            var time = 0L
            fun frames(count: Int) {
                repeat(count) {
                    scene.render(time).close()
                    time += 16_666_667L
                }
            }
            frames(10)
            val before = shown.steps
            frames(60)
            assertTrue(shown.steps - before in 55..61, "two views stepped the drawing ${shown.steps - before} times in 60 frames")
            val image = scene.render(time)
            val picture = image.toComposeImageBitmap().toAwtImage()
            image.close()
            assertEquals(colour, picture.getRGB(300, 90) and 0xFFFFFF, "the main view")
            assertEquals(colour, picture.getRGB(150, 225) and 0xFFFFFF, "the second view")
            val tiles = made.filter { it !in own && it.steps > 0 }
            assertEquals(setOf("red", "blue"), tiles.map { it.name }.toSet(), "the tiles that drew in the browser")
        } finally {
            scene.close()
        }
    }

    @Test
    fun twoDrawingsOfOneNameAreRefused() {
        val made = ArrayList<Plain>()
        assertFailsWith<IllegalArgumentException> {
            AudioVizState(drawings = { listOf(Plain("red", Color.Red, made), Plain("red", Color.Blue, made)) }, clock = { VizClockReading(0L) })
        }
    }
}
