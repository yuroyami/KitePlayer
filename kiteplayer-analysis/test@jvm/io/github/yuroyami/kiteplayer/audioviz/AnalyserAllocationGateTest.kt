package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.ChannelLayout
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the live analyser allocates on the feeding thread for each 10 ms hop, for each set of
 * outputs the drawings on screen can ask for (#949). The analyser is set up as the feed sets it up,
 * fed 48 kHz stereo, warmed up, and then measured over 1,000 hops.
 */
class AnalyserAllocationGateTest {

    @Test
    fun allThreeOutputsStayUnderTheirBound() {
        val perHop = bytesPerHop(AnalyserOutputs.ALL)
        assertTrue(perHop <= ALL_BOUND, "all three outputs allocate $perHop bytes a hop, the bound is $ALL_BOUND")
    }

    @Test
    fun noStereoTracesStayUnderTheirBound() {
        val perHop = bytesPerHop(AnalyserOutputs.BINS or AnalyserOutputs.MONO_SCOPE)
        assertTrue(perHop <= NO_STEREO_BOUND, "no stereo traces allocate $perHop bytes a hop, the bound is $NO_STEREO_BOUND")
    }

    @Test
    fun noneOfTheThreeStaysUnderItsBound() {
        val perHop = bytesPerHop(0)
        assertTrue(perHop <= NONE_BOUND, "none of the three outputs allocate $perHop bytes a hop, the bound is $NONE_BOUND")
    }

    /** The surface blends two readings for every display frame, so a blend copies the bands and the peaks once each (#1316). */
    @Test
    fun aBlendMakesOneArrayOfBandsAndOneOfPeaks() {
        fun bytesPerBlend(bands: Int): Long {
            fun frame(ptsMicros: Long) = SpectrumFrame(ptsMicros = ptsMicros, bands = FloatArray(bands), peaks = FloatArray(bands), scope = FloatArray(0),
                level = 0f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f, hasTimestamp = true)
            val from = frame(0L)
            val to = frame(10_000L)
            repeat(200) { from.blend(to, 0.5f) }
            val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val id = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(id)
            repeat(100) { from.blend(to, 0.5f) }
            return (threads.getThreadAllocatedBytes(id) - before) / 100
        }
        val extra = 4_000
        val arrays = (bytesPerBlend(40 + extra) - bytesPerBlend(40)) / (4f * extra)
        assertTrue(arrays < 2.5f, "a blend makes $arrays arrays of the bands, one for the bands and one for the peaks are enough")
    }

    private fun bytesPerHop(outputs: Int): Long {
        val analyser = SpectrumAnalyzer(bandCount = 40, scopePoints = 256, sampleRate = RATE)
        analyser.outputs = outputs
        val chunks = music()
        var pts = 0L
        var chunk = 0
        fun hop() {
            analyser.feed(chunks[chunk], HOP, FORMAT, pts)
            pts += 10_000L
            chunk = (chunk + 1) % chunks.size
        }
        repeat(WARM_UP_HOPS) { hop() }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()
        val before = threads.getThreadAllocatedBytes(id)
        repeat(MEASURED_HOPS) { hop() }
        val after = threads.getThreadAllocatedBytes(id)
        val perHop = (after - before) / MEASURED_HOPS
        println("outputs $outputs: $perHop bytes a hop")
        return perHop
    }

    /** Two seconds of a chord with a beat and some noise, cut into hops, played round and round. */
    private fun music(): Array<FloatArray> {
        val random = Random(949)
        return Array(200) { index ->
            FloatArray(HOP * 2) { sample ->
                val frame = index * HOP + sample / 2
                val t = frame.toDouble() / RATE
                val beat = if (frame % (RATE / 2) < RATE / 20) 0.4 else 0.0
                val left = 0.2 * sin(2 * PI * 220.0 * t) + 0.15 * sin(2 * PI * 330.0 * t) + beat * sin(2 * PI * 60.0 * t)
                val right = 0.2 * sin(2 * PI * 277.0 * t) + 0.1 * sin(2 * PI * 440.0 * t) + beat * sin(2 * PI * 60.0 * t)
                val noise = (random.nextDouble() - 0.5) * 0.05
                ((if (sample % 2 == 0) left else right) + noise).toFloat()
            }
        }
    }

    private companion object {
        const val RATE = 48_000
        const val HOP = 480
        const val WARM_UP_HOPS = 2_000
        const val MEASURED_HOPS = 1_000
        val FORMAT = AudioFormat(RATE, 2, SampleFormat.F32, ChannelLayout.Unknown)

        // Each bound is the largest of three runs on a MacBook Air M2, plus a margin for another
        // JIT (#949). The old analyser allocated 13,142 to 13,163 bytes a hop for every set, so each
        // bound is red against it. "All three" has only 2 % of margin to stay below the old figure.
        const val ALL_BOUND = 12_900L // measured 12,651, old 13,163
        const val NO_STEREO_BOUND = 9_000L // measured 8,516, old 13,155
        const val NONE_BOUND = 3_600L // measured 3,363, old 13,142
    }
}
