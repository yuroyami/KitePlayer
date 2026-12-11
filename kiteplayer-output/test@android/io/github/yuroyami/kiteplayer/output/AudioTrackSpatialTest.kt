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
        override fun spatializes(sampleRate: Int, channels: Int, content: AudioContent): Boolean {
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
}
