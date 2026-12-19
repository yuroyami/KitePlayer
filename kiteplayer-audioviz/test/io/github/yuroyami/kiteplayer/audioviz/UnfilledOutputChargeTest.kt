package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The timeline budget does not charge a frame for the analyser's shared zero arrays (#949). */
class UnfilledOutputChargeTest {

    private fun lastFrame(outputs: Int): SpectrumFrame {
        var last: SpectrumFrame? = null
        val analyzer = SpectrumAnalyzer(bandCount = 48, sampleRate = 48_000).apply {
            onAnalysis = { last = it }
            this.outputs = outputs
        }
        val frames = 48_000
        val stereo = FloatArray(frames * 2) { index ->
            val time = (index / 2).toFloat() / 48_000f
            if (index % 2 == 0) sin(time * 2_765f) * 0.4f else sin(time * 1_380f) * 0.3f
        }
        analyzer.feed(stereo, frames, channels = 2, ptsMicros = 0L)
        return assertNotNull(last)
    }

    @Test
    fun aFrameWithNoLargeOutputsIsChargedLessByExactlyThoseArrays() {
        val filled = lastFrame(AnalyserOutputs.ALL)
        val empty = lastFrame(0)
        val bins = assertNotNull(filled.power).binCount
        val saved = (bins + filled.scope.size + filled.scopeLeft.size + filled.scopeRight.size) * 4L
        assertEquals(filled.retainedPayloadBytes - saved, empty.retainedPayloadBytes)
    }

    @Test
    fun anEventCopyKeepsTheSameCharge() {
        val empty = lastFrame(0)
        assertEquals(empty.retainedPayloadBytes, empty.withEvents(beat = 1f).retainedPayloadBytes)
    }
}
