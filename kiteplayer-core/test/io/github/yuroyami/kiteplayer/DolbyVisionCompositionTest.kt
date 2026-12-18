package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Who composes a Dolby Vision profile 5 picture (#459): the decoder, on the CPU, unless the
 * renderer composes in its shader. A swap between the two kinds of renderer builds the path again.
 */
class DolbyVisionCompositionTest {

    private val profile5 = MediaScript(videoDolbyVision = DolbyVisionInfo(profile = 5, level = 1, baseLayerCompatibility = 0))

    private fun composing(inner: RecordingRenderer): VideoRenderer = object : VideoRenderer by inner {
        override val composesDolbyVision: Boolean = true
    }

    @Test
    fun aRendererThatDoesNotComposeGetsComposedFrames() = runTest {
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile5)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        assertEquals(listOf<Boolean?>(null), harness.faults.dolbyVisionComposition, "the decoder is never asked to stop composing")
        assertTrue(harness.renderer!!.count > 0)
        harness.close()
    }

    @Test
    fun aRendererThatComposesTakesTheFramesUncomposed() = runTest {
        val inner = RecordingRenderer()
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile5, renderer = null)
        harness.core.attachRenderer(composing(inner))
        harness.open()
        harness.core.play()
        harness.run(300.milliseconds)
        assertEquals(listOf<Boolean?>(false), harness.faults.dolbyVisionComposition)
        assertTrue(inner.count > 0)
        harness.close()
    }

    @Test
    fun aStreamThatPlaysAloneIsComposedByNoOne() = runTest {
        val profile8 = MediaScript(videoDolbyVision = DolbyVisionInfo(profile = 8, level = 6, baseLayerCompatibility = 1))
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile8, renderer = null)
        harness.core.attachRenderer(composing(RecordingRenderer()))
        harness.open()
        harness.core.play()
        harness.run(300.milliseconds)
        assertEquals(listOf<Boolean?>(null), harness.faults.dolbyVisionComposition, "its base layer is already HDR10")
        harness.close()
    }

    @Test
    fun aSwapToARendererThatDoesNotComposeBuildsTheDecoderAgain() = runTest {
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile5, renderer = null)
        harness.core.attachRenderer(composing(RecordingRenderer()))
        harness.open()
        harness.core.play()
        harness.run(300.milliseconds)
        val plain = RecordingRenderer()
        harness.core.attachRenderer(plain)
        harness.run(500.milliseconds)
        assertEquals(listOf(false, null), harness.faults.dolbyVisionComposition, "the new decoder composes on the CPU")
        assertTrue(plain.count > 0, "the new renderer draws")
        harness.close()
    }

    @Test
    fun aSwapToARendererThatComposesBuildsTheDecoderAgain() = runTest {
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile5, renderer = null)
        harness.core.attachRenderer(RecordingRenderer())
        harness.open()
        harness.core.play()
        harness.run(300.milliseconds)
        val inner = RecordingRenderer()
        harness.core.attachRenderer(composing(inner))
        harness.run(500.milliseconds)
        assertEquals(listOf(null, false), harness.faults.dolbyVisionComposition)
        assertTrue(inner.count > 0)
        harness.close()
    }

    @Test
    fun aSwapBetweenTwoRenderersThatComposeKeepsTheDecoder() = runTest {
        val harness = CoreHarness(this, faults = FaultPlan(), script = profile5, renderer = null)
        harness.core.attachRenderer(composing(RecordingRenderer()))
        harness.open()
        harness.core.play()
        harness.run(300.milliseconds)
        harness.core.attachRenderer(composing(RecordingRenderer()))
        harness.run(300.milliseconds)
        assertEquals(listOf<Boolean?>(false), harness.faults.dolbyVisionComposition)
        harness.close()
    }
}
