package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spatial audio on Android (#699): a surround source on headphones opens with its surround layout
 * only when the system's spatialiser says it places that layout, and the sink says so in its
 * output state. Otherwise it opens stereo, and the engine folds the mix. `Spatializer` is a stub on
 * a host JVM, so its answers come through the probe seam.
 */
class AudioTrackSpatialTest {

    private class Driver(override val bufferSizeInFrames: Int = 2048) : AudioTrackDriver {
        override val sessionId: Int get() = 1
        override fun onWriterThreadStart() = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun stop() = Unit
        override fun flush() = Unit
        override fun release() = Unit
        override fun setVolume(gain: Float) = Unit
        override fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int = sizeFloats
        override fun timestamp(): DriverTimestamp? = null
        override fun playbackHeadPosition(): Int = 0
    }

    private class FakeProbe(var route: Int?, var spatial: Boolean) : AudioOutputProbe {
        val asked = mutableListOf<Int>()
        var watcher: (() -> Unit)? = null
        var stopped = 0
        override fun routeChannelCount(): Int? = route
        override fun spatializes(sampleRate: Int, channels: Int, channelMask: Int, content: AudioContent): Boolean {
            asked += channels
            return spatial
        }
        override fun watch(onChange: () -> Unit): () -> Unit {
            watcher = onChange
            return { stopped++ }
        }
    }

    private object Clock : MonotonicClock {
        override fun nanos(): Long = 0L
    }

    private fun surround(channels: Int = 6) =
        AudioFormat(sampleRate = 48_000, channels = channels, sampleFormat = SampleFormat.F32)

    private fun sinkWith(probe: AudioOutputProbe?, opened: MutableList<Int>) =
        AudioTrackSink(
            { accepted, _ -> opened += accepted.channels; Driver() },
            Clock,
            HashMap(),
            probe,
        )

    @Test
    fun aSpatialisingHeadphoneRouteOpensTheSurroundLayoutAndSaysItIsSpatialised() = runBlocking {
        val opened = mutableListOf<Int>()
        val sink = sinkWith(FakeProbe(route = 2, spatial = true), opened)
        try {
            val accepted = sink.open(surround()) { _, _, _ -> 0 }
            assertEquals(6, accepted.channels)
            assertEquals(listOf(6), opened)
            val state = assertNotNull(sink.outputState)
            assertEquals(AudioOutputMode.Pcm, state.mode)
            assertEquals(6, state.channels)
            assertEquals(48_000, state.sampleRate)
            assertTrue(state.spatialized)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aHeadphoneRouteThatDoesNotSpatialiseOpensStereoForTheEngineToFold() = runBlocking {
        val opened = mutableListOf<Int>()
        val sink = sinkWith(FakeProbe(route = 2, spatial = false), opened)
        try {
            val accepted = sink.open(surround(8)) { _, _, _ -> 0 }
            assertEquals(2, accepted.channels)
            assertEquals(0x3L, accepted.channelLayoutMask)
            assertEquals(listOf(2), opened)
            val state = assertNotNull(sink.outputState)
            assertEquals(2, state.channels)
            assertFalse(state.spatialized)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aReceiverRouteGetsEveryChannelAndTheSpatialiserIsNotAsked() = runBlocking {
        val opened = mutableListOf<Int>()
        val probe = FakeProbe(route = 6, spatial = true)
        val sink = sinkWith(probe, opened)
        try {
            assertEquals(6, sink.open(surround()) { _, _, _ -> 0 }.channels)
            assertEquals(emptyList(), probe.asked)
            assertFalse(assertNotNull(sink.outputState).spatialized)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aStereoSourceNeverAsksTheSpatialiser() = runBlocking {
        val opened = mutableListOf<Int>()
        val probe = FakeProbe(route = 2, spatial = true)
        val sink = sinkWith(probe, opened)
        try {
            assertEquals(2, sink.open(surround(2)) { _, _, _ -> 0 }.channels)
            assertEquals(emptyList(), probe.asked)
            assertFalse(assertNotNull(sink.outputState).spatialized)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aSinkWithNoProbeOpensWhatIsAskedAsBefore() = runBlocking {
        val opened = mutableListOf<Int>()
        val sink = sinkWith(null, opened)
        try {
            assertEquals(6, sink.open(surround()) { _, _, _ -> 0 }.channels)
            assertFalse(sink.outputState?.spatialized ?: false)
        } finally {
            sink.close()
        }
    }

    @Test
    fun spatialAudioTurnedOnWhilePlayingAsksTheEngineForANewOutput() = runBlocking {
        val probe = FakeProbe(route = 2, spatial = false)
        val sink = sinkWith(probe, mutableListOf())
        try {
            sink.open(surround()) { _, _, _ -> 0 }
            val event = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) { sink.events.first { it is AudioSinkEvent.FormatChangeRequested } }
            }
            val onChange = assertNotNull(probe.watcher, "the sink did not watch the spatialiser")
            probe.spatial = true
            onChange()
            assertTrue(event.await() is AudioSinkEvent.FormatChangeRequested)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aChangeThatLeavesThePlanAloneAsksForNothing() = runBlocking {
        val probe = FakeProbe(route = 2, spatial = false)
        val sink = sinkWith(probe, mutableListOf())
        try {
            sink.open(surround()) { _, _, _ -> 0 }
            val event = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(300) { sink.events.first { it is AudioSinkEvent.FormatChangeRequested } }
            }
            assertNotNull(probe.watcher).invoke()
            assertNull(event.await())
        } finally {
            sink.close()
        }
    }

    @Test
    fun closeStopsTheWatch() = runBlocking {
        val probe = FakeProbe(route = 2, spatial = true)
        val sink = sinkWith(probe, mutableListOf())
        sink.open(surround()) { _, _, _ -> 0 }
        sink.close()
        assertEquals(1, probe.stopped)
        assertNull(sink.outputState)
    }

    @Test
    fun thePlanForEveryRequestAndRoute() {
        val yes = { _: Int -> true }
        val no = { _: Int -> false }
        assertEquals(ChannelPlan(6, true), planOutputChannels(6, 2, yes))
        assertEquals(ChannelPlan(2, false), planOutputChannels(6, 2, no))
        assertEquals(ChannelPlan(8, true), planOutputChannels(8, 2, yes))
        assertEquals(ChannelPlan(6, false), planOutputChannels(6, 6, yes))
        assertEquals(ChannelPlan(6, false), planOutputChannels(6, null, yes))
        assertEquals(ChannelPlan(1, false), planOutputChannels(1, 2, yes))
        assertEquals(ChannelPlan(2, false), planOutputChannels(5, 2, yes))
        assertEquals(ChannelPlan(2, false), planOutputChannels(5, 8, yes))
    }

    /** The layouts FFmpeg gives, and the speakers of each as Android numbers them (#1140). */
    private val layouts = listOf(
        Triple(2, 0x3L, 0xC), // FL FR
        Triple(3, 0x7L, 0x1C), // 3.0: FL FR FC
        Triple(3, 0xBL, 0x2C), // 2.1: FL FR LFE
        Triple(4, 0x107L, 0x41C), // 4.0: FL FR FC BC
        Triple(4, 0x33L, 0xCC), // quad: FL FR BL BR
        Triple(5, 0x37L, 0xDC), // 5.0: FL FR FC BL BR
        Triple(6, 0x3FL, 0xFC), // 5.1
        Triple(6, 0x60FL, 0x183C), // 5.1 side: FL FR FC LFE SL SR
        Triple(7, 0x70FL, 0x1C3C), // 6.1: FL FR FC LFE BC SL SR
        Triple(7, 0x637L, 0x18DC), // 7.0: FL FR FC BL BR SL SR
        Triple(8, 0x63FL, 0x18FC), // 7.1
    )

    @Test
    fun aReceiverGetsEveryLayoutOfTheSource() = runBlocking {
        for ((channels, mask, platform) in layouts) {
            assertEquals(platform, channelMaskFor(channels, mask), "the speakers of ${mask.toString(16)}")
            val opened = mutableListOf<Int>()
            val sink = sinkWith(FakeProbe(route = 8, spatial = false), opened)
            val source = AudioFormat(48_000, channels, SampleFormat.F32, channelLayoutMask = mask)
            val accepted = sink.open(source) { _, _, _ -> 0 }
            assertEquals(listOf(channels), opened)
            assertEquals(mask, accepted.channelLayoutMask, "the source's own layout, so nothing is mixed")
            sink.close()
        }
        // No front pair, a left speaker without its right one, and a count the mask does not have.
        for ((channels, mask) in listOf(3 to 0x34L, 3 to 0x13L, 5 to 0x3FL, 4 to 0x47L)) {
            assertNull(platformMaskOf(channels, mask), mask.toString(16))
        }
        assertEquals(ChannelPlan(5, false), planOutputChannels(5, 6, { false }, 0x37L))
        assertEquals(ChannelPlan(2, false), planOutputChannels(5, 2, { false }, 0x37L), "headphones still get the fold")
        assertEquals(ChannelPlan(2, false), planOutputChannels(5, 6, { false }, null), "a source that names no layout")
    }

    @Test
    fun aLayoutThePlatformRefusesOpensAsStereo() = runBlocking {
        val tried = mutableListOf<Int>()
        val sink = AudioTrackSink(
            { accepted, _ ->
                tried += accepted.channels
                require(accepted.channels <= 2) { "no such mask" }
                Driver()
            },
            Clock, HashMap(), FakeProbe(route = 8, spatial = false),
        )
        val accepted = sink.open(AudioFormat(48_000, 5, SampleFormat.F32, channelLayoutMask = 0x37L)) { _, _, _ -> 0 }
        assertEquals(listOf(5, 2), tried)
        assertEquals(2 to 0x3L, accepted.channels to accepted.channelLayoutMask)
        sink.close()
    }

    /** Android 15 and older take no rate above 192 kHz, and a DSD file decodes at 352.8 (#1117). */
    @Test
    fun aRateThePlatformRefusesOpensAtTheNextOneItTakes() = runBlocking {
        suspend fun openedAt(rate: Int, limit: Int): Int {
            val sink = AudioTrackSink(
                { accepted, _ -> if (accepted.sampleRate > limit) throw IllegalArgumentException("refused") else Driver() },
                Clock, HashMap(), null,
            )
            return sink.open(AudioFormat(rate, 2, SampleFormat.F32)) { _, _, _ -> 0 }.sampleRate.also { sink.close() }
        }
        assertEquals(176_400, openedAt(352_800, 192_000))
        assertEquals(192_000, openedAt(384_000, 192_000))
        assertEquals(176_400, openedAt(705_600, 192_000))
        assertEquals(48_000, openedAt(96_000, 48_000))
        assertEquals(44_100, openedAt(44_100, 192_000))
    }
}
