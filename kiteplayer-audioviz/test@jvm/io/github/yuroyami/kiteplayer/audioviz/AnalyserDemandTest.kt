package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.DirectedVisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The surfaces tell the feed what their drawings read, and the analyser fills only that (#949). */
class AnalyserDemandTest {
    init { useSkiaGraphics() }

    private val worker = ManualVizDispatcher()
    private val feed = AudioVizFeed(worker)

    @AfterTest
    fun closeFeed() {
        feed.close()
        worker.runAll()
    }

    /** Draws nothing and reads only [needs]. */
    private class Reading(override val name: String, needs: Set<VizNeed>) : Visualization {
        override val mapping: VizMapping = VizMapping(drives = emptyList(), needs = needs)
        override val transitions: List<VizTransition> get() = listOf(VizTransition.Crossfade)
        override fun DrawScope.draw(state: VizRenderState) = Unit
    }

    @Test
    fun theFeedFillsTheUnionOfWhatItsSurfacesAskFor() {
        assertEquals(AnalyserOutputs.ALL, feed.wantedOutputs(), "with no surface an application may read frames itself")
        val first = feed.demand().apply { outputs = AnalyserOutputs.BINS }
        val second = feed.demand().apply { outputs = AnalyserOutputs.MONO_SCOPE }
        assertEquals(AnalyserOutputs.BINS or AnalyserOutputs.MONO_SCOPE, feed.wantedOutputs())
        first.release()
        assertEquals(AnalyserOutputs.MONO_SCOPE, feed.wantedOutputs())
        second.outputs = 0
        assertEquals(0, feed.wantedOutputs())
        second.release()
        assertEquals(AnalyserOutputs.ALL, feed.wantedOutputs())
    }

    @Test
    fun anOutputNoSurfaceAsksForReadsZero() {
        val demand = feed.demand().apply { outputs = AnalyserOutputs.STEREO_TRACES }
        val format = AudioFormat(48_000, 2, SampleFormat.F32)
        val block = FloatArray(2 * 1024)
        for (start in 0 until 48_000 step 1024) {
            for (i in 0 until 1024) {
                val value = (0.3 * sin(2 * PI * 440.0 * (start + i) / 48_000)).toFloat()
                block[2 * i] = value
                block[2 * i + 1] = 0.5f * value
            }
            feed.onAudio(Generation.Initial, Pts(start * 1_000_000L / 48_000), block, 1024, format)
            worker.runAll()
        }
        val frame = assertNotNull(feed.timeline.at(800_000L))
        assertTrue(frame.scopeLeft.any { it != 0f } && frame.scopeRight.any { it != 0f }, "the stereo traces asked for are filled")
        assertTrue(frame.scope.all { it == 0f }, "the mono scope no surface asked for reads zero")
        val power = assertNotNull(frame.power)
        assertTrue((0 until power.binCount).all { power.binMeanSquare(it) == 0f }, "the bins no surface asked for read zero")
        assertTrue((0 until power.bandCount).any { power.bandMeanSquare(it) > 0f }, "the band powers stay filled")
        demand.release()
    }

    @Test
    fun aViewAsksForWhatItsDrawingReadsAndLetsGoWhenItLeaves() {
        val state = AudioVizState(feed = feed, clock = { VizClockReading(0L) })
        state.framesPerSecond = 0
        state.drawing = Reading("bins", setOf(VizNeed.SpectrumBins))
        val scene = ImageComposeScene(160, 90, Density(1f), content = {
            KiteAudioViz(state, Modifier.size(160.dp, 90.dp), post = false)
        })
        try {
            scene.render(0L).close()
            scene.render(16_666_667L).close()
            assertEquals(AnalyserOutputs.BINS, feed.wantedOutputs())
        } finally {
            scene.close()
        }
        assertEquals(AnalyserOutputs.ALL, feed.wantedOutputs(), "a view that left still holds a demand")
    }

    @Test
    fun aChangeOfDrawingAsksForWhatBothDrawingsRead() {
        val director = VizDirector(
            listOf(Reading("bins", setOf(VizNeed.SpectrumBins)), Reading("traces", setOf(VizNeed.StereoTraces))),
            seed = 0L, minimumHoldSeconds = 0f,
        )
        // A section boundary starts a change at once; the change then runs for seconds.
        director.advance(boundary(), 1f / 60f)
        assertTrue(director.changing, "the boundary starts a change")
        val quiet = SpectrumFrame.silent(4, 4)
        val scene = ImageComposeScene(160, 90, Density(1f), content = {
            CompositionLocalProvider(LocalAnalyserFeed provides feed) {
                DirectedVisualizerSurface(director, { quiet }, VizPalette.Prism, Modifier.size(160.dp, 90.dp), post = false)
            }
        })
        try {
            scene.render(0L).close()
            scene.render(16_666_667L).close()
            assertTrue(director.changing, "the change is still under way")
            assertEquals(AnalyserOutputs.BINS or AnalyserOutputs.STEREO_TRACES, feed.wantedOutputs())
        } finally {
            scene.close()
        }
    }

    private fun boundary(): SpectrumFrame {
        val events = arrayOf(DeliveredAudioEvent(AudioEvent(Generation.Initial, 0L, 0L,
            AudioDetection(AudioEventKind.SectionBoundary, 1_000_000L, 1_000_000L, 0.5f, 0.9f, 0.5f)), 0L))
        return SpectrumFrame(1_000_000L, FloatArray(4), FloatArray(4), FloatArray(4), 0.5f, 0.5f, 0.5f, 0.5f,
            0f, 0f, mood = 0.5f, generation = Generation.Initial,
            events = AudioEventDelivery(Generation.Initial, 0L, 1_000_000L, events))
    }

    /** A composition that never applies leaves no demand behind (#1251). */
    @Test
    fun anAbandonedCompositionAsksForNothing() {
        val asked = runCatching {
            val scene = ImageComposeScene(16, 16, Density(1f), content = {
                CompositionLocalProvider(LocalAnalyserFeed provides feed) {
                    checkNotNull(rememberAnalyserDemand()).outputs = AnalyserOutputs.BINS
                    error("this composition is given up")
                }
            })
            try {
                scene.render(0L).close()
            } finally {
                scene.close()
            }
        }
        assertTrue(asked.isFailure)
        assertEquals(AnalyserOutputs.ALL, feed.wantedOutputs(), "the given up composition still asks for the bins alone")
    }
}
